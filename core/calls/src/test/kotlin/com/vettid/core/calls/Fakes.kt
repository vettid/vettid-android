package com.vettid.core.calls

import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.CallCandidate
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import java.time.Instant

const val CALL_ID = "01JB2Z6V9K3M4N5P6Q7R8S9T50"

/** (C4) An open video section, as an SDP with video carries it. */
const val VIDEO_SECTION = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendrecv\r\na=rtpmap:96 VP8/90000\r\n"
const val GLARE_ID = "01JB2Z6V9K3M4N5P6Q7R8S9T4Z"
const val OTHER_ID = "01JB2Z6V9K3M4N5P6Q7R8S9T4Y"
val T0: Instant = Instant.parse("2026-10-12T10:00:00Z")

fun candidate(n: Int) = CallCandidate("candidate:$n 1 udp 2122260223 192.0.2.$n 50000 typ host", "0", 0)

/** A media engine that records what it was asked, in order, and says what the test tells it to. */
class FakeEngine(override val suites: List<MediaSuite> = listOf(MediaSuite.AES_128_GCM)) : MediaEngine {
    val calls = mutableListOf<String>()
    val channel = Channel<MediaEvent>(Channel.UNLIMITED)
    override val events: Flow<MediaEvent> = channel.receiveAsFlow()
    var closed = false
    var suite: MediaSuite? = null
    var sendKey: ByteArray? = null
    var receiveKey: ByteArray? = null
    val remote = mutableListOf<CallCandidate>()
    var micOff = false
    var onKeys: () -> Unit = {}

    /** What applying the other side's SDP does (an engine that finds media outside the frame encryption throws). */
    var onRemoteSdp: () -> Unit = {}

    fun emit(e: MediaEvent) {
        channel.trySend(e)
    }

    /** The suite the cryptors were made for (createOffer, acceptOffer). Like the real engine, never remade. */
    var madeFor: MediaSuite? = null

    /** When set, the offer is made only once the test lets it (a hang-up or a lock while it is being made). */
    var offerGate: Channel<Unit>? = null

    override suspend fun createOffer(suite: MediaSuite): String {
        check(suite in suites) { "suite ${suite.id}" }
        madeFor = suite
        offerGate?.receive()
        calls += "createOffer"
        return "v=0\r\ns=offer\r\nm=audio 9 X 111\r\n"
    }

    override suspend fun startGathering(servers: List<CallWire.IceServer>) {
        calls += "startGathering(${servers.size})"
    }

    override suspend fun acceptAnswer(sdp: String) {
        calls += "acceptAnswer"
        onRemoteSdp()
    }

    /** How long acceptOffer takes (the real engine's runs on its worker for 100 ms or more). */
    var acceptOfferMs = 0L

    override suspend fun acceptOffer(sdp: String, servers: List<CallWire.IceServer>, suite: MediaSuite): String {
        if (acceptOfferMs > 0) kotlinx.coroutines.delay(acceptOfferMs)
        check(suite in suites) { "suite ${suite.id}" }
        madeFor = suite
        calls += "acceptOffer"
        onRemoteSdp()
        return "v=0\r\ns=answer\r\nm=audio 9 X 111\r\n"
    }

    /** (C4) The video keys the engine was handed with audio's (copies), or null. */
    var sendVideoKey: ByteArray? = null
    var receiveVideoKey: ByteArray? = null

    override suspend fun setKeys(suite: MediaSuite, send: ByteArray, receive: ByteArray, sendVideo: ByteArray, receiveVideo: ByteArray) {
        sendVideoKey = sendVideo.copyOf()
        receiveVideoKey = receiveVideo.copyOf()
        sendVideo.fill(0)
        receiveVideo.fill(0)
        setKeys(suite, send, receive)
    }

    override suspend fun setKeys(suite: MediaSuite, send: ByteArray, receive: ByteArray) {
        calls += "setKeys"
        if (suite != madeFor) {
            send.fill(0)
            receive.fill(0)
            throw MediaNotEncryptedException("keys for suite ${suite.id}, cryptors made for ${madeFor?.id}")
        }
        this.suite = suite
        sendKey = send.copyOf()
        receiveKey = receive.copyOf()
        send.fill(0)
        receive.fill(0)
        onKeys()
    }

    override suspend fun addRemoteCandidates(candidates: List<CallCandidate>) {
        calls += "addRemoteCandidates(${candidates.size})"
        remote += candidates
    }

    override fun setMuted(muted: Boolean) {
        micOff = muted
    }

    /** (C2) Held back until the first decrypted frame (VAULT-MESSAGING "Key confirmation"). */
    var holding = false

    override fun setHeld(held: Boolean) {
        holding = held
    }

    var streams = 1

    /** (C4) The video streams the stack reports, by SSRC: packets received so far. */
    val videoPackets = mutableMapOf<Long, Long>()

    /** The candidate pair the stack reports: relayed, direct, or none yet (null). */
    var relayed: Boolean? = null

    override suspend fun diagnostics(): MediaDiagnostics? = MediaDiagnostics(
        packetsSent = 1,
        inboundAudioStreams = streams,
        inboundVideoStreams = videoPackets.size,
        inboundVideoPackets = videoPackets.toMap(),
        local = relayed?.let { CandidateInfo(if (it) "relay" else "host", "udp", "wifi") },
        remote = relayed?.let { CandidateInfo("host", "udp", "") },
    )

    override fun close() {
        closed = true
        calls += "close"
    }

    // (C4) Updates.

    /** What applying an update answer does (throw: an answer that cannot be used). */
    var onUpdateAnswer: () -> Unit = {}

    /** What preparing an update answer does (throw: an offer that cannot be answered). */
    var onPrepareUpdateAnswer: () -> Unit = {}

    // (C4) Video: off unless the test turns it on. What was asked of video is recorded apart from [calls].

    /** Whether this engine has video. */
    var videoCapable = false
    override val video: Boolean get() = videoCapable

    /** The video asked for, in order: "offer", "answer(accept)", "answer(decline)", "update(video)", "update(audio)". */
    val videoCalls = mutableListOf<String>()

    /** The member's camera, as last set. */
    var cameraOn: Boolean? = null

    /** (GC #21845 item 4) A camera facing each way. */
    var canSwitch = false
    override val canSwitchCamera: Boolean get() = canSwitch

    override suspend fun createOffer(suite: MediaSuite, video: Boolean): String {
        if (video) videoCalls += "offer"
        val sdp = createOffer(suite)
        return if (video) sdp + VIDEO_SECTION else sdp
    }

    override suspend fun acceptOffer(
        sdp: String,
        servers: List<CallWire.IceServer>,
        suite: MediaSuite,
        offerMedia: String,
        acceptVideo: Boolean,
    ): String {
        if (offerMedia == CallWire.MEDIA_VIDEO) videoCalls += if (acceptVideo) "answer(accept)" else "answer(decline)"
        videoLive = offerMedia == CallWire.MEDIA_VIDEO && acceptVideo
        negotiatedVideo = videoLive
        return acceptOffer(sdp, servers, suite)
    }

    override suspend fun acceptAnswer(sdp: String, offerMedia: String) {
        videoLive = offerMedia == CallWire.MEDIA_VIDEO && sdp.contains("m=video 9")
        negotiatedVideo = videoLive
        acceptAnswer(sdp)
    }

    // (GC #21959) As the engine: an own update that makes a new video transceiver (this side's section not live) is an
    // add; an answer is an add when the other side's video m-line is new to the call as last negotiated (an offer that
    // reuses the section, a restart during a drop still pending here, is none).
    private var videoLive = false
    private var negotiatedVideo = false
    private var preparedLive = false
    override var updateAddsVideo = false

    override suspend fun createUpdateOffer(iceRestart: Boolean, video: Boolean): String {
        videoCalls += if (video) "update(video)" else "update(audio)"
        updateAddsVideo = video && !videoLive
        if (!video) videoLive = false // a drop stops the section at once
        createUpdateOffer(iceRestart)
        return UPDATE_SDP + if (video) UPDATE_VIDEO else ""
    }

    override suspend fun acceptUpdateAnswer(sdp: String, media: String) {
        acceptUpdateAnswer(sdp)
        videoLive = media == CallWire.MEDIA_VIDEO
        negotiatedVideo = videoLive
    }

    override suspend fun prepareUpdateAnswer(sdp: String, offerMedia: String, acceptVideo: Boolean): String {
        if (offerMedia == CallWire.MEDIA_VIDEO) videoCalls += if (acceptVideo) "answer(accept)" else "answer(decline)"
        updateAddsVideo = offerMedia == CallWire.MEDIA_VIDEO && !negotiatedVideo
        preparedLive = offerMedia == CallWire.MEDIA_VIDEO && acceptVideo
        prepareUpdateAnswer(sdp)
        // (GC #21941) Well formed for this device's own check: the video section open only when it is accepted.
        return when {
            offerMedia == CallWire.MEDIA_VIDEO && acceptVideo -> UPDATE_SDP + UPDATE_VIDEO
            offerMedia == CallWire.MEDIA_VIDEO -> UPDATE_SDP + UPDATE_VIDEO_REJECTED
            else -> UPDATE_SDP
        }
    }

    /** (C4) How many times the camera was switched. */
    var switches = 0

    private var front = true

    /** (GC #21981) The stack's switch fails: the camera stops. */
    var switchFails = false

    override fun switchCamera() {
        switches++
        if (switchFails) {
            emit(MediaEvent.CameraStopped)
            return
        }
        front = !front
        emit(MediaEvent.Camera(front))
    }

    override fun setCameraOn(on: Boolean) {
        cameraOn = on
    }

    /** What making an own update offer does (throw: an offer that breaks a rule). */
    var onCreateUpdateOffer: () -> Unit = {}

    override suspend fun createUpdateOffer(iceRestart: Boolean): String {
        calls += "updateOffer(restart=$iceRestart)"
        onCreateUpdateOffer()
        return "v=0\r\ns=update\r\nm=audio 9 X 111\r\n"
    }

    /** When set, applying an update answer waits until the test lets it. */
    var acceptGate: Channel<Unit>? = null

    override suspend fun acceptUpdateAnswer(sdp: String) {
        acceptGate?.receive()
        calls += "updateAnswer"
        onUpdateAnswer()
    }

    override suspend fun prepareUpdateAnswer(sdp: String): String {
        calls += "prepareUpdateAnswer"
        onPrepareUpdateAnswer()
        return "v=0\r\ns=update-answer\r\nm=audio 9 X 111\r\n"
    }

    /** When set, committing an answer waits until the test lets it; [onCommitUpdateAnswer] then runs (throw: it fails). */
    var commitGate: Channel<Unit>? = null
    var onCommitUpdateAnswer: () -> Unit = {}

    override suspend fun commitUpdateAnswer() {
        commitGate?.receive()
        calls += "commitUpdateAnswer"
        onCommitUpdateAnswer()
        videoLive = preparedLive
        negotiatedVideo = preparedLive
    }

    override suspend fun rollbackUpdate() {
        calls += "rollbackUpdate"
    }
}

/** Engines in the order the machine asked for them. */
class FakeEngines(
    override val suites: List<MediaSuite> = listOf(MediaSuite.AES_128_GCM),
    private val make: () -> MediaEngine = { FakeEngine(suites) },
) : MediaEngineFactory {
    /** (GC #21845 item 4) A phone with a usable camera unless a test says not. */
    override var video: Boolean = true

    val created = mutableListOf<MediaEngine>()
    var config: MediaConfig? = null

    /** Called with each engine made (a test sets an engine up as it is created). */
    var onCreate: (MediaEngine) -> Unit = {}

    override fun create(config: MediaConfig): MediaEngine {
        this.config = config
        return make().also {
            created += it
            onCreate(it)
        }
    }

    val last: FakeEngine get() = created.last() as FakeEngine
}

/** Signalling that records what was sent and delivers what the test gives it. */
open class FakeSignalling : CallSignalling {
    val channel = Channel<SignalEvent>(Channel.UNLIMITED)
    override val events: Flow<SignalEvent> get() = kotlinx.coroutines.flow.flow {
        for (e in channel) {
            emit(e)
            afterNext?.let {
                afterNext = null
                it()
            }
        }
    }

    /**
     * Run once, right after the next event is in the machine's inbox and before the machine handles it: a lock begun
     * there puts its hang-up behind that event, as when the event was already waiting when the lock began.
     */
    var afterNext: (() -> Unit)? = null
    val sent = mutableListOf<String>()
    val ice = mutableListOf<List<CallCandidate>>()
    var startResult: () -> PlacedCall = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList()) }
    var startGate: Channel<Unit>? = null

    /** (C2) As if the vault were C2. */
    var c2 = false
    override val formTwo: Boolean get() = c2
    var answerResult: () -> MediaKeys = { fourKeys(MediaSuite.AES_128_GCM, 1, 2) }

    fun deliver(e: SignalEvent) {
        channel.trySend(e)
    }

    /** What the machine said of whether the last start's call is still wanted. */
    var wanted: (() -> Boolean)? = null

    override suspend fun start(connectionId: String, sdp: String, suites: List<MediaSuite>, wanted: () -> Boolean): PlacedCall {
        this.wanted = wanted
        return start(connectionId, sdp, suites)
    }

    /** (0.97.0) Whether the start tells the machine its call id before it goes ([CallSignalling.start]'s `onCallId`). */
    var tellIds = false

    /** (0.97.0) Whether the start tells it only after [startGate] lets it go (a hang-up handled before the id is told). */
    var tellLate = false

    /** What the start throws after telling the id, instead of answering (a start that fails). */
    var startFailure: Exception? = null

    override suspend fun start(
        connectionId: String,
        sdp: String,
        suites: List<MediaSuite>,
        wanted: () -> Boolean,
        onCallId: (String) -> Unit,
        notPlaced: (String) -> Unit,
    ): PlacedCall = try {
        placing(connectionId, sdp, suites, wanted, onCallId)
    } catch (e: Exception) {
        if (failureNotPlaced && e === startFailure) notPlaced(startResult().callId)
        throw e
    }

    private suspend fun placing(
        connectionId: String,
        sdp: String,
        suites: List<MediaSuite>,
        wanted: () -> Boolean,
        onCallId: (String) -> Unit,
    ): PlacedCall {
        if (tellIds && !tellLate) onCallId(startResult().callId)
        if (tellLate) {
            sent += "start($connectionId, ${suites.map { it.id }})"
            startGate?.receive()
            onCallId(startResult().callId)
            startGate?.receive() // the answer waits for a second go
            startFailure?.let { throw it }
            return startResult()
        }
        startFailure?.let { f ->
            this.wanted = wanted
            sent += "start($connectionId, ${suites.map { it.id }})"
            startGate?.receive()
            throw f
        }
        return start(connectionId, sdp, suites, wanted)
    }

    /** (0.97.0) Whether [startFailure] is first told as no call ([CallSignalling.start]'s `notPlaced`): a refusal. */
    var failureNotPlaced = false

    override suspend fun start(connectionId: String, sdp: String, suites: List<MediaSuite>): PlacedCall {
        sent += "start($connectionId, ${suites.map { it.id }})"
        startGate?.receive()
        return startResult()
    }

    override suspend fun answer(callId: String, sdp: String, suites: List<MediaSuite>): MediaKeys {
        sent += "answer($callId)"
        return answerResult()
    }

    override suspend fun ringing(callId: String) {
        sent += "ringing($callId)"
    }

    override suspend fun ice(callId: String, candidates: List<CallCandidate>) {
        sent += "ice(${candidates.size})"
        ice += candidates
    }

    override suspend fun end(callId: String, reason: String) {
        sent += "end($callId, $reason)"
    }

    /** (C4) What each update offer gets from the vault, by `seq`: a window, or the exception thrown. */
    var updateOfferResult: (seq: Int) -> com.vettid.core.vault.UpdateWindow =
        { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }

    /** (C4) What each update answer gets from the vault: returns (`{}`) or throws. */
    var updateAnswerResult: (seq: Int) -> Unit = {}

    /** (C4) When set, an update offer's answer from the vault waits until the test lets it. */
    var updateGate: Channel<Unit>? = null

    override suspend fun updateOffer(callId: String, seq: Int, media: String, sdp: String): com.vettid.core.vault.UpdateWindow {
        sent += "updateOffer($seq, $media)"
        updateGate?.receive()
        return updateOfferResult(seq)
    }

    /** (C4) When set, an update answer's response from the vault waits until the test lets it. */
    var updateAnswerGate: Channel<Unit>? = null

    /** (C4) The window each update answer was sent with. */
    val answerWindows = mutableListOf<java.time.Duration>()

    override suspend fun updateAnswer(callId: String, seq: Int, media: String, sdp: String, window: java.time.Duration) {
        sent += "updateAnswer($seq, $media)"
        answerWindows += window
        updateAnswerGate?.receive()
        updateAnswerResult(seq)
    }

    /** The calls the machine let go ([CallSignalling.drop]), in order; not in [sent]: nothing is sent for them. */
    val dropped = mutableListOf<String>()

    override fun drop(callId: String) {
        dropped += callId
    }
}

/**
 * Two devices' signalling joined as two vaults would join them, with the real negotiation and key derivation of
 * `:core:crypto` in between, and hooks for someone on the path who changes the SDP.
 */
class Exchange {
    var onOffer: (String) -> String = { it }
    var onAnswer: (String) -> String = { it }
    private val kCall = ByteArray(32) { (it + 3).toByte() }
    private var offered: List<Int> = emptyList()
    private var offerSdp = ""

    /** What the callee's engine can do (its signalling checks an offer against it before it rings). */
    var calleeSuites: List<MediaSuite> = listOf(MediaSuite.AES_128_GCM)
    val caller = End(true)
    val callee = End(false)

    inner class End(private val isCaller: Boolean) : FakeSignalling() {
        private val peer get() = if (isCaller) callee else caller

        override suspend fun start(connectionId: String, sdp: String, suites: List<MediaSuite>): PlacedCall {
            sent += "start"
            offered = CallMedia.offerOf(MediaSuite.formOne(suites))
            offerSdp = onOffer(CallMedia.sdpWithOffer(sdp, offered))
            val ringFor = java.time.Duration.ofSeconds(45)
            // As CallApi.callIncoming: the callee's suite is fixed when the offer is checked (form 1: suite 1), and
            // an offer without one it can do does not ring.
            val chosen = runCatching { CallMedia.choose(CallMedia.offeredIn(offerSdp), MediaSuite.formOne(calleeSuites)) }.getOrNull()
            if (chosen != null) {
                val sdpForEngine = CallMedia.sdpWithout(offerSdp)
                peer.deliver(SignalEvent.Offer(CALL_ID, "peer", sdpForEngine, T0.plusSeconds(45), ringFor, emptyList(), chosen.chosen))
            }
            return PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList())
        }

        override suspend fun answer(callId: String, sdp: String, suites: List<MediaSuite>): MediaKeys {
            sent += "answer"
            val chosen = try {
                CallMedia.choose(CallMedia.offeredIn(offerSdp), MediaSuite.formOne(suites))
            } catch (e: com.vettid.core.crypto.CryptoException) {
                throw CallSecurityException("media suites", e)
            }
            val answerSdp = onAnswer(CallMedia.sdpWithChoice(sdp, chosen.chosen))
            // The caller's device checks the answer against the list it sent.
            val atCaller = runCatching { CallMedia.chosenIn(answerSdp, offered) }.getOrNull()
            if (atCaller == null) {
                peer.deliver(SignalEvent.AnswerRejected(callId))
            } else {
                peer.deliver(SignalEvent.Answer(callId, CallMedia.sdpWithout(answerSdp), keys(atCaller, caller = true)))
            }
            return keys(chosen, caller = false)
        }

        override suspend fun end(callId: String, reason: String) {
            super.end(callId, reason)
            peer.deliver(SignalEvent.End(callId, reason))
        }

        override suspend fun ringing(callId: String) {
            super.ringing(callId)
            peer.deliver(SignalEvent.Ringing(callId))
        }
    }

    private fun keys(n: CallMedia.Negotiated, caller: Boolean): MediaKeys {
        val a = CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLER, CALL_ID)
        val b = CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLEE, CALL_ID)
        val av = CallMedia.videoDirectionKey(kCall, n, CallMedia.DIRECTION_CALLER, CALL_ID)
        val bv = CallMedia.videoDirectionKey(kCall, n, CallMedia.DIRECTION_CALLEE, CALL_ID)
        return if (caller) MediaKeys(n.chosen, a, b, av, bv) else MediaKeys(n.chosen, b, a, bv, av)
    }

    /**
     * What the two media stacks would do once both have their keys: with the same suite and matching keys, media
     * flows; otherwise each receiver fails to decrypt.
     */
    fun connect(a: FakeEngine, b: FakeEngine) {
        val ok = a.suite == b.suite && a.sendKey.contentEquals(b.receiveKey) && a.receiveKey.contentEquals(b.sendKey)
        for (e in listOf(a, b)) {
            e.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
            e.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, if (ok) CryptorState.OK else CryptorState.DECRYPTION_FAILED))
        }
    }
}

/** (C4) A call's four keys for a test: audio's [send] and [receive] fills, video's 7 and 8. */
fun fourKeys(suite: MediaSuite, send: Int, receive: Int) =
    MediaKeys(suite, ByteArray(32) { send.toByte() }, ByteArray(32) { receive.toByte() }, ByteArray(32) { 7 }, ByteArray(32) { 8 })

/** (C4) A well-formed update SDP of this device's (one Opus section), and its video sections. */
const val UPDATE_SDP = "v=0\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\na=rtpmap:111 opus/48000/2\r\n"
const val UPDATE_VIDEO = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=mid:1\r\na=rtpmap:96 VP8/90000\r\n"
const val UPDATE_VIDEO_REJECTED = "m=video 0 UDP/TLS/RTP/SAVPF 96\r\na=mid:1\r\na=rtpmap:96 VP8/90000\r\n"
