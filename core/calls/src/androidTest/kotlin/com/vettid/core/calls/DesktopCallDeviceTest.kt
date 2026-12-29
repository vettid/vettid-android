package com.vettid.core.calls

import android.Manifest
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.CallCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.FrameCryptorKeyProvider
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * SPIKE DC0, NEVER MERGED (CALLS-PLAN §14.4): the phone's side of one encrypted audio call with the desktop rig, as
 * vettid-desktop `spike/dc0/INTERFACE.md` describes it. The engine is the app's own [WebRtcMediaEngine]; only its
 * stack is made here, so that the tone can enter where the microphone does and be read where the speaker is fed.
 *
 * - **Tone in:** the audio device module's `AudioBufferCallback` overwrites every buffer the microphone filled, before
 *   the stack's own processing (echo, noise, gain) sees it. Nothing the room says leaves the phone.
 * - **Tone out:** the module's `PlaybackSamplesReadyCallback`, the samples given to the speaker (played as media at
 *   volume 0). There is no acoustic path.
 *
 * Every key is a TEST value of the interface. No VettID app is touched (the APK is `com.vettid.core.calls.test`), and
 * no address, ICE credential or key is reported.
 */
@RunWith(AndroidJUnit4::class)
class DesktopCallDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val volume = context.getSystemService(AudioManager::class.java)
    private var before = 0

    @Before
    fun setUp() {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        before = volume.getStreamVolume(AudioManager.STREAM_MUSIC)
        volume.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        // The keys below are the interface's only if this build derives the same ones.
        assertEquals(VECTOR_CALLER, Bytes.hex(directionKey(K_CALL, CallMedia.DIRECTION_CALLER, CALL_ID)))
        assertEquals(VECTOR_CALLEE, Bytes.hex(directionKey(K_CALL, CallMedia.DIRECTION_CALLEE, CALL_ID)))
    }

    @After
    fun tearDown() = volume.setStreamVolume(AudioManager.STREAM_MUSIC, before, 0)

    /** One call with the rig, which leads: connect to 127.0.0.1:47600 (`adb reverse`), do what its hello says. */
    @Test
    fun callWithTheDesktop() = runBlocking {
        val line = Line(connect())
        val lead = JSONObject(withTimeout(HELLO_MS) { line.read() } ?: error("no hello"))
        check(lead.getString("t") == "hello" && lead.getInt("v") == 1) { "not this interface's hello" }
        val you = lead.getJSONObject("you")
        check(you.getString("role") != lead.getString("role")) { "both sides have the same role" }
        line.send(JSONObject().put("t", "hello").put("v", 1).put("role", you.getString("role")).put("engine", "WebRtcMediaEngine"))
        val mine = Side(line, lead, you).run()
        Log.i(TAG, mine.toString())
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("vettid", mine.toString()) })
        assertTrue("a run without an error: ${mine.getString("ended_by")}", !mine.getString("ended_by").startsWith("error"))
    }

    /** This file against itself, on one phone: the interface without the desktop. */
    @Test
    fun againstItself() {
        for (role in listOf(CallMedia.DIRECTION_CALLER, CallMedia.DIRECTION_CALLEE)) {
            val (a, b) = loop(role) { }
            assertTrue("the leader heard: $a", heard(a))
            assertTrue("the other heard: $b", heard(b))
        }
        val wrong = loop(CallMedia.DIRECTION_CALLER) { it.put("tx_key", "wrong") }
        assertEquals("the leader hears nothing under a wrong key", 0, wrong.first.getJSONObject("heard").getInt("tone"))
        assertTrue(wrong.first.getJSONArray("states").toString().contains("receive:DecryptionFailed"))
        assertTrue(heard(wrong.second))
        val none = loop(CallMedia.DIRECTION_CALLER) { it.put("tx_key", "none") }
        assertEquals("nothing without a key", 0, none.first.getJSONObject("heard").getInt("tone"))
        assertTrue(none.second.getJSONArray("states").toString().contains("send:MissingKey"))
        val bye = loop(CallMedia.DIRECTION_CALLER) { it.put("bye_at", 5) }
        assertEquals("the peer's bye", bye.first.getString("ended_by"))
        assertEquals("this side's bye", bye.second.getString("ended_by"))
        val rekey = loop(CallMedia.DIRECTION_CALLER, rekeyAt = 5) { }
        assertEquals("done", rekey.second.getString("rekey"))
        assertTrue("heard throughout: $rekey", heard(rekey.first) && heard(rekey.second))
    }

    private fun loop(role: String, rekeyAt: Int? = null, peer: (JSONObject) -> Unit): Pair<JSONObject, JSONObject> = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName(HOST))
        val other = if (role == CallMedia.DIRECTION_CALLER) CallMedia.DIRECTION_CALLEE else CallMedia.DIRECTION_CALLER
        fun side(r: String) = JSONObject().put("role", r).put("tx_key", "right").put("rx_key", "right").put("bye_at", JSONObject.NULL).put("rekey_late", 0)
        val hello = JSONObject().put("t", "hello").put("v", 1).put("role", role).put("case", "self").put("secs", SELF_SECS)
            .put("call_id", CALL_ID).put("ice", JSONArray()).put("relay_only", false).put("you", side(other).also(peer))
        server.use { s ->
            coroutineScope {
                val a = async(Dispatchers.IO) {
                    val line = Line(s.accept())
                    line.send(hello)
                    check(JSONObject(line.read()!!).getString("role") == other)
                    Side(line, hello, side(role), rekeyAt).run()
                }
                val b = async(Dispatchers.IO) {
                    val line = Line(Socket(HOST, s.localPort))
                    val lead = JSONObject(line.read()!!)
                    line.send(JSONObject().put("t", "hello").put("v", 1).put("role", other).put("engine", "self"))
                    Side(line, lead, lead.getJSONObject("you")).run()
                }
                (a.await() to b.await()).also { Log.i(TAG, "self $role: ${it.first} ${it.second}") }
            }
        }
    }

    /** INTERFACE.md §4: at least 90 of 100 frames carry the tone in every whole second between the first and the last. */
    private fun heard(result: JSONObject): Boolean {
        val s = result.getJSONObject("heard").getJSONArray("tone_per_s")
        val per = (0 until s.length()).map { s.getInt(it) }.dropWhile { it == 0 }.drop(1).dropLast(1)
        return per.size >= SELF_MIN_SECS && per.all { it >= 90 }
    }

    private suspend fun connect(): Socket = withTimeout(CONNECT_MS) {
        while (true) {
            runCatching { Socket(HOST, PORT) }.onSuccess { return@withTimeout it }
            delay(500)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    /** JSON objects, one per line. */
    private class Line(private val socket: Socket) : Closeable {
        private val input = socket.getInputStream().bufferedReader()
        private val output = socket.getOutputStream()
        private val lines = Channel<String>(Channel.UNLIMITED)
        private val lock = Mutex()

        init {
            socket.tcpNoDelay = true
            Thread({
                runCatching { while (true) lines.trySend(input.readLine() ?: break) }
                lines.close()
            }, "dc0-line").apply { isDaemon = true }.start()
        }

        /** The next line, or null once the connection is gone. */
        suspend fun read(): String? = lines.receiveCatching().getOrNull()

        suspend fun send(o: JSONObject) = lock.withLock {
            runCatching {
                output.write((o.toString() + "\n").toByteArray())
                output.flush()
            }
            Unit
        }

        override fun close() = socket.close()
    }

    /** One side of one call. [me] is this side's part of the hello, [lead] the whole of it. */
    private inner class Side(private val line: Line, private val lead: JSONObject, private val me: JSONObject, private val rekeyAt: Int? = null) {
        private val start = System.nanoTime()
        private val caller = me.getString("role") == CallMedia.DIRECTION_CALLER
        private val callId = lead.getString("call_id")
        private val ice = servers(lead.getJSONArray("ice"))
        private val sound = Sound(if (caller) CALLER_HZ else CALLEE_HZ, if (caller) CALLEE_HZ else CALLER_HZ, start)
        private val engine = engine(sound, lead.optBoolean("relay_only"))
        private val states = CopyOnWriteArrayList<String>()
        private val ended = CompletableDeferred<String>()
        private val theirs = CompletableDeferred<Unit>()
        private val early = mutableListOf<CallCandidate>()
        private var remoteSet = false
        private val media = Mutex()
        private var rekey: String? = null

        suspend fun run(): JSONObject = coroutineScope {
            val jobs = mutableListOf<Job>()
            var stats = JSONArray()
            try {
                jobs += launch(Dispatchers.IO) { engine.events.collect(::event) }
                if (caller) {
                    val offer = engine.createOffer(SUITE)
                    keys(K_CALL)
                    line.send(JSONObject().put("t", "offer").put("sdp", CallMedia.sdpWithOffer(offer, OFFERED)))
                    engine.startGathering(ice)
                }
                jobs += launch(Dispatchers.IO) { listen(this@coroutineScope, jobs) }
                if (!me.isNull("bye_at")) jobs += launch { at(me.getDouble("bye_at")); end("this side's bye", bye = true) }
                rekeyAt?.let { t -> jobs += launch { at(t.toDouble()); line.send(JSONObject().put("t", "rekey").put("gen", 2)); keys(K_CALL_2) } }
                jobs += launch { at(lead.getDouble("secs")); end("time") }
                ended.await()
                stats = runCatching { stats() }.getOrElse { JSONArray().put("failed: ${it.javaClass.simpleName}") }
            } catch (e: Exception) {
                ended.complete("error: ${e.javaClass.simpleName}: ${e.message}")
            }
            sound.stop()
            val result = JSONObject().put("t", "result").put("role", me.getString("role")).put("case", lead.getString("case"))
                .put("ended_by", ended.await()).put("heard", sound.result()).put("states", JSONArray(states.toList())).put("stats", stats)
            rekey?.let { result.put("rekey", it) }
            line.send(result)
            withTimeoutOrNull(RESULT_MS) { theirs.await() }
            jobs.forEach { it.cancel() }
            engine.close()
            line.close()
            delay(CLOSE_MS)
            result
        }

        private suspend fun at(secs: Double) = delay(((secs * 1e9 - (System.nanoTime() - start)) / 1e6).toLong().coerceAtLeast(0))

        private suspend fun end(by: String, bye: Boolean = false) {
            if (ended.complete(by) && bye) line.send(JSONObject().put("t", "bye"))
        }

        private suspend fun event(e: MediaEvent) {
            when (e) {
                is MediaEvent.LocalCandidate -> line.send(
                    JSONObject().put("t", "cand").put("candidate", e.candidate.candidate)
                        .put("sdp_mid", e.candidate.sdpMid).put("sdp_mline_index", e.candidate.sdpMLineIndex),
                )
                is MediaEvent.Cryptor -> states += "${e.direction.name.lowercase()}:${camel(e.state.name)}"
                is MediaEvent.Failed -> end("error: engine: ${e.what}")
                else -> Unit
            }
        }

        private suspend fun listen(scope: CoroutineScope, jobs: MutableList<Job>) {
            while (true) {
                val o = JSONObject(line.read() ?: break)
                try {
                    when (o.getString("t")) {
                        "offer" -> media.withLock { offered(o.getString("sdp")) }
                        "answer" -> media.withLock { answered(o.getString("sdp")) }
                        "cand" -> media.withLock {
                            val c = CallCandidate(o.getString("candidate"), o.optString("sdp_mid", "0"), o.optInt("sdp_mline_index", 0))
                            if (remoteSet) engine.addRemoteCandidates(listOf(c)) else early += c
                        }
                        "rekey" -> jobs += scope.launch {
                            delay((me.optDouble("rekey_late", 0.0) * 1000).toLong())
                            // The engine's own second setKeys: refused is a finding, not a fault of the test.
                            rekey = runCatching { keys(K_CALL_2) }.fold({ "done" }, { "refused" })
                        }
                        "bye" -> end("the peer's bye")
                        "result" -> {
                            end("time")
                            theirs.complete(Unit)
                        }
                    }
                } catch (e: Exception) {
                    end("error: ${o.optString("t")}: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            end("connection closed")
            theirs.complete(Unit)
        }

        private suspend fun offered(sdp: String) {
            check(SUITE.id in CallMedia.offeredIn(sdp)) { "offer_refused" }
            CallMedia.requireOneOpusAudioSection(sdp)
            val answer = engine.acceptOffer(CallMedia.sdpWithout(sdp), ice, SUITE)
            keys(K_CALL)
            line.send(JSONObject().put("t", "answer").put("sdp", CallMedia.sdpWithChoice(answer, SUITE)))
            flush()
        }

        private suspend fun answered(sdp: String) {
            check(CallMedia.chosenIn(sdp, OFFERED).chosen == SUITE) { "answer_refused" }
            CallMedia.requireOneOpusAudioSection(sdp)
            engine.acceptAnswer(CallMedia.sdpWithout(sdp))
            flush()
        }

        private suspend fun flush() {
            remoteSet = true
            engine.addRemoteCandidates(early.toList())
            early.clear()
        }

        /**
         * Both keys right (or wrong): the engine's own `setKeys`, as a call does it. `none` and `late:N` need one key
         * without the other, which the engine never does: those go to its key provider directly.
         */
        private suspend fun keys(kCall: ByteArray) {
            val tx = me.getString("tx_key")
            val rx = me.getString("rx_key")
            val own = me.getString("role")
            val other = lead.getString("role").takeIf { it != own } ?: lead.getJSONObject("you").getString("role")
            fun key(kind: String, direction: String) = directionKey(if (kind == "wrong") K_WRONG else kCall, direction, callId)
            if (listOf(tx, rx).all { it == "right" || it == "wrong" }) {
                engine.setKeys(SUITE, key(tx, own), key(rx, other))
                return
            }
            val provider = field("provider").get(engine) as FrameCryptorKeyProvider
            for ((kind, id, direction) in listOf(Triple(tx, "send", own), Triple(rx, "receive", other))) {
                if (kind == "none") continue
                if (kind.startsWith("late:")) at(kind.removePrefix("late:").toDouble())
                check(provider.setKey(id, 0, key(kind, direction))) { "key refused" }
            }
        }

        /** Counts and types only: no address, no ICE user or password. */
        private suspend fun stats(): JSONArray {
            val pc = field("connection").get(engine) as? PeerConnection ?: return JSONArray()
            val report = CompletableDeferred<Collection<org.webrtc.RTCStats>>()
            pc.getStats { r -> report.complete(r.statsMap.values.toList()) }
            val all = withTimeoutOrNull(RESULT_MS) { report.await() } ?: return JSONArray()
            val types = all.filter { it.type == "local-candidate" || it.type == "remote-candidate" }.associate { it.id to it.members["candidateType"] }
            val out = JSONArray()
            for (s in all) {
                val m = s.members
                when (s.type) {
                    "inbound-rtp" -> out.put(
                        JSONObject().put("in", m["kind"]).put("mid", m["mid"]).put("ssrc", m["ssrc"]).put("packets", m["packetsReceived"])
                            .put("lost", m["packetsLost"]).put("jitter", m["jitter"]).put("bytes", m["bytesReceived"]).put("concealed", m["concealedSamples"]),
                    )
                    "outbound-rtp" -> out.put(JSONObject().put("out", m["kind"]).put("ssrc", m["ssrc"]).put("packets", m["packetsSent"]).put("bytes", m["bytesSent"]))
                    "candidate-pair" -> if (m["nominated"] == true) {
                        out.put(
                            JSONObject().put("pair", m["state"]).put("rtt", m["currentRoundTripTime"])
                                .put("local", types[m["localCandidateId"]]).put("remote", types[m["remoteCandidateId"]]),
                        )
                    }
                    "transport" -> out.put(JSONObject().put("dtls", m["dtlsState"]).put("tls", m["tlsVersion"]).put("srtp", m["srtpCipher"]))
                }
            }
            return out
        }
    }

    /** The tone sent and what was heard: 10 ms frames, INTERFACE.md §4. */
    private class Sound(private val sendHz: Double, private val hearHz: Double, private val start: Long) :
        JavaAudioDeviceModule.AudioBufferCallback, JavaAudioDeviceModule.PlaybackSamplesReadyCallback {
        private var phase = 0.0
        private var frames = 0
        private var loud = 0
        private var tone = 0
        private var first: Double? = null
        private val perSecond = sortedMapOf<Int, Int>()
        private var stopped = false

        override fun onBuffer(buffer: ByteBuffer, audioFormat: Int, channelCount: Int, sampleRate: Int, bytesRead: Int, captureTimeNs: Long): Long {
            val out = buffer.duplicate().order(ByteOrder.nativeOrder())
            val step = 2 * PI * sendHz / sampleRate
            var i = 0
            while (i + 2 * channelCount <= bytesRead) {
                val v = (AMPLITUDE * sin(phase)).toInt().toShort()
                repeat(channelCount) { c -> out.putShort(i + 2 * c, v) }
                phase = (phase + step) % (2 * PI)
                i += 2 * channelCount
            }
            return captureTimeNs
        }

        @Synchronized
        override fun onWebRtcAudioTrackSamplesReady(samples: JavaAudioDeviceModule.AudioSamples) {
            if (stopped) return
            val s = ByteBuffer.wrap(samples.data).order(ByteOrder.nativeOrder()).asShortBuffer()
            val channels = samples.channelCount
            val size = samples.sampleRate / 100
            val t = (System.nanoTime() - start) / 1e9
            for (f in 0 until s.remaining() / channels / size) {
                val x = DoubleArray(size) { s.get((f * size + it) * channels).toDouble() }
                val energy = x.sumOf { it * it }
                frames++
                if (sqrt(energy / size) <= MIN_RMS) continue
                loud++
                if (share(x, samples.sampleRate, energy) < 0.5) continue
                tone++
                if (first == null) first = t
                perSecond.merge(t.toInt(), 1, Int::plus)
            }
        }

        /** The share of [energy] at [hearHz] (Goertzel). */
        private fun share(x: DoubleArray, rate: Int, energy: Double): Double {
            val w = 2 * PI * hearHz / rate
            val c = 2 * cos(w)
            var s1 = 0.0
            var s2 = 0.0
            for (v in x) {
                val s0 = v + c * s1 - s2
                s2 = s1
                s1 = s0
            }
            return 2 * (s1 * s1 + s2 * s2 - c * s1 * s2) / (x.size * energy)
        }

        @Synchronized
        fun stop() {
            stopped = true
        }

        @Synchronized
        fun result(): JSONObject {
            val last = perSecond.keys.lastOrNull() ?: -1
            return JSONObject().put("hz", hearHz).put("frames", frames).put("loud", loud).put("tone", tone)
                .put("first_tone_s", first ?: JSONObject.NULL).put("tone_per_s", JSONArray((0..last).map { perSecond[it] ?: 0 }))
        }
    }

    /** The app's engine on a stack as SharedStack makes it, but for the two audio callbacks (and no video codecs). */
    private fun engine(sound: Sound, relayOnly: Boolean): WebRtcMediaEngine {
        WebRtcRuntime.start(context, MediaConfig())
        val audio = JavaAudioDeviceModule.builder(context).setAudioBufferCallback(sound).setPlaybackSamplesReadyCallback(sound)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .createAudioDeviceModule()
        val stack = PeerConnectionFactory.builder().setAudioDeviceModule(audio).createPeerConnectionFactory()
        return WebRtcMediaEngine.onStack(stack, audio).also { if (relayOnly) field("relayOnly").setBoolean(it, true) }
    }

    private fun field(name: String) = WebRtcMediaEngine::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun servers(a: JSONArray) = (0 until a.length()).map { i ->
        val s = a.getJSONObject(i)
        val urls = s.getJSONArray("urls")
        CallWire.IceServer((0 until urls.length()).map(urls::getString), s.optString("username").ifEmpty { null }, s.optString("credential").ifEmpty { null })
    }

    private fun directionKey(kCall: ByteArray, direction: String, callId: String) =
        CallMedia.directionKey(kCall, CallMedia.Negotiated(SUITE, OFFERED), direction, callId)

    private fun camel(s: String) = s.lowercase().split('_').joinToString("") { w -> w.replaceFirstChar(Char::uppercase) }

    private companion object {
        const val TAG = "VettIDDesktopCall"
        const val HOST = "127.0.0.1"
        const val PORT = 47600
        const val CALL_ID = "dc0-test-call-0001"
        val SUITE = MediaSuite.AES_128_GCM
        val OFFERED = listOf(SUITE.id)

        /** TEST ONLY, INTERFACE.md §2. */
        val K_CALL = ByteArray(32) { 0x71 }
        val K_CALL_2 = ByteArray(32) { 0x72 }
        val K_WRONG = ByteArray(32) { 0x73 }
        const val VECTOR_CALLER = "834ca17ad5ebb9881edcc7943fc08036c2637da03839a51c6980a9287ccdf422"
        const val VECTOR_CALLEE = "862094123691c206b4dc95b43f636984be3e109ce64559e2ea92328fdf82277d"
        const val CALLER_HZ = 440.0
        const val CALLEE_HZ = 660.0
        const val AMPLITUDE = 8000
        const val MIN_RMS = 300.0
        const val CONNECT_MS = 120_000L
        const val HELLO_MS = 30_000L
        const val RESULT_MS = 5_000L
        const val CLOSE_MS = 1_000L
        const val SELF_SECS = 12
        const val SELF_MIN_SECS = 2
    }
}
