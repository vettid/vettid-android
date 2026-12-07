package com.vettid.core.calls

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.call.CallFrames
import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.FrameCipher
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.CallCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.FrameCryptor
import org.webrtc.FrameCryptorAlgorithm
import org.webrtc.FrameCryptorFactory
import org.webrtc.FrameCryptorKeyDerivationAlgorithm
import org.webrtc.FrameCryptorKeyProvider
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The media stack's process-wide start (`io.github.webrtc-sdk:android`, pinned in this module's build file). The
 * native library is loaded by the first call of a process, never before. Nothing of the stack's logging is switched
 * on, and [MediaLogGuard] is asked first.
 */
internal object WebRtcRuntime {
    /** The stack's field trial for a post-quantum DTLS key exchange (X25519MLKEM768 first, DTLS 1.3). */
    const val DTLS_PQC_TRIAL = "WebRTC-EnableDtlsPqc/Enabled/"

    /** Null until the stack has been started; then whether the trial is on in this process. */
    @Volatile
    var dtlsPqcTrial: Boolean? = null
        private set

    @Synchronized
    fun start(context: Context, config: MediaConfig): Boolean {
        MediaLogGuard.check()
        dtlsPqcTrial?.let { return it }
        val options = PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
        // Deprecated upstream in favour of a per-factory setting this library version does not expose to Java yet.
        @Suppress("DEPRECATION")
        if (config.dtlsPqcTrial) options.setFieldTrials(DTLS_PQC_TRIAL)
        PeerConnectionFactory.initialize(options.createInitializationOptions())
        dtlsPqcTrial = config.dtlsPqcTrial
        return config.dtlsPqcTrial
    }
}

/**
 * The one peer connection factory and audio device module of the process, made on first use and kept.
 *
 * Why not one per call: no factory churn per call, and no two audio modules competing for the microphone while an
 * old call closes and a new one starts. This is NOT what fixes the calls that ended `NO_ADDRESS` on a working Wi-Fi
 * (2 of 5 on the test phone): the stack's network monitor starts and stops with each gathering, not with the factory,
 * so a kept factory can still be asked to gather before the phone's addresses are reported. That is fixed by
 * gathering continually ([WebRtcMediaEngine.configuration]) and by letting only the GATHER timer end a call without an address
 * ([CallMachine]); keep both, whatever happens to this object.
 *
 * What is shared is only the stack's plumbing. Everything that differs between a plain build and a test build is
 * per engine ([MediaFaults] and the checks in [WebRtcMediaEngine.factory]), and the one process-wide option, the DTLS
 * trial, is fixed by [WebRtcRuntime.start] before the first factory exists (the first engine of a process decides it,
 * as before). So there is no second factory to keep: a plain build can never be handed a fault-capable one, because
 * a factory has no fault in it.
 *
 * The audio device module is shared too (the builder takes one module per factory). It opens the microphone and the
 * speaker only while a track is live, which a closing call ends; neither the module nor the factory is disposed
 * (they live as long as the process). [WebRtcMediaEngine.close] disposes everything else of a call.
 */
internal object SharedStack {
    /**
     * (C4) [egl] is the one EGL context of the process's calls: the video encoders and decoders use it, and so does the
     * call screen's renderer (the decoded frames are textures of this context).
     */
    class Stack(val factory: PeerConnectionFactory, val audioDevice: JavaAudioDeviceModule, val egl: EglBase)

    private var stack: Stack? = null

    /** (C4) The stack if a call has made it, for the call screen's views; null before any call. */
    @Synchronized
    fun existing(): Stack? = stack

    @Synchronized
    fun get(app: Context): Stack = stack ?: run {
        val audioDevice = JavaAudioDeviceModule.builder(app).createAudioDeviceModule()
        val egl = EglBase.create()
        // (C4) The codecs of CALLS-PLAN §4: VP8 and H.264 (hardware where the phone has it, the stack's software VP8
        // otherwise). Which of them a call may use is set per transceiver (VAULT-MESSAGING 0.98.0 "Sections").
        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDevice)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, false, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        Stack(factory, audioDevice, egl).also { stack = it }
    }
}

/**
 * [MediaEngine] on libwebrtc with LiveKit's frame cryptor: one audio-only (Opus) peer connection whose sender and
 * receiver each carry a frame cryptor, enabled before any SDP is applied, keyed per direction
 * (docs/calls/CALL-MEDIA.md §4, §7).
 *
 * Everything of the stack is touched on one worker thread, except the camera capturer's own calls, which run in order
 * on a camera thread of their own ([CameraOps]) so that a stuck camera never holds the worker. The engine never sees an
 * address it does not pass on and keeps no key: [setKeys] hands the keys to the stack's key provider and wipes them.
 *
 * NOT exercised by unit tests (it needs the native library): the two-phone tests of C1 are its test, and
 * `FrameFormatDeviceTest` (androidTest) runs two engines against each other on one phone and reads every frame they
 * send.
 */
@Suppress("TooManyFunctions")
class WebRtcMediaEngine private constructor(
    private val factory: PeerConnectionFactory,
    private val audioDevice: JavaAudioDeviceModule,
    private val pqcTrial: Boolean,
    private val faults: MediaFaults,
    /** True for the process-wide stack ([SharedStack]): shared by every call, so a call never disposes it. */
    private val sharedStack: Boolean = false,
    /** Test builds only: [MediaConfig.relayOnly]. */
    private val relayOnly: Boolean = false,
    /** (C4) The app's context, for the camera; null: no video ([video] false). */
    private val appContext: Context? = null,
    /** (C4) The stack's EGL context ([SharedStack.Stack.egl]), for the camera's frames; null: no video. */
    private val egl: EglBase? = null,
) : MediaEngine {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "vettid-call-media") }
    private val closed = AtomicBoolean(false)
    private val channel = Channel<MediaEvent>(Channel.UNLIMITED)

    override val suites: List<MediaSuite> = SUITES
    override val events: Flow<MediaEvent> = channel.receiveAsFlow()
    override val video: Boolean get() = appContext != null && egl != null && camera.available

    override val canSwitchCamera: Boolean get() = video && camera.canSwitch

    private var connection: PeerConnection? = null
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    private var provider: FrameCryptorKeyProvider? = null
    private var installed: MediaSuite? = null
    private var senderCryptor: FrameCryptor? = null
    private var receiverCryptor: FrameCryptor? = null

    // (C4) Video, on the worker. The video transceiver is found by its sender's id, as the audio one is.
    private val camera = CallCamera(
        WebRtcCameraStack(factory, appContext, egl),
        post = { onWorker(it) },
        onFacing = { channel.trySend(MediaEvent.Camera(it)) },
        onFailed = { channel.trySend(MediaEvent.CameraStopped) },
    )
    private var videoSenderId: String? = null
    private var videoSenderCryptor: FrameCryptor? = null
    private var videoReceiverCryptor: FrameCryptor? = null

    /** Cryptors of video transceivers since stopped: kept enabled on them, and released at [close]. */
    private val oldVideoCryptors = mutableListOf<FrameCryptor>()

    /** ("Nonce uniqueness of video") The video SSRCs of this call's own senders, checked on each local description. */
    private val ssrcs = VideoSsrcs()

    /** Whether the call has had a video section: it is then in every later SDP ("Sections"). */
    private var videoExisted = false


    /**
     * The sender id of the transceiver that carries the cryptors. Never the transceiver object itself: every call of
     * `PeerConnection.getTransceivers` disposes the objects it returned before, so a kept one is dead after the next
     * look (it is found again by this id).
     */
    private var senderId: String? = null
    private var pendingOffer: SessionDescription? = null
    private var found = 0

    @Volatile
    private var moved = false

    /** What the member wants, kept for a track that does not exist yet (muting while it rings must hold). */
    @Volatile
    private var wantMuted = false

    @Volatile
    private var sendState = CryptorState.NEW

    @Volatile
    private var receiveState = CryptorState.NEW

    override suspend fun createOffer(suite: MediaSuite): String = createOffer(suite, video = false)

    override suspend fun createOffer(suite: MediaSuite, video: Boolean): String = on {
        check(suite in suites) { "suite ${suite.id} is not one this engine can do" }
        check(!video || this.video) { "no video here" }
        val pc = open(emptyList())
        val t = pc.addTransceiver(
            newTrack(),
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf(STREAM_ID)),
        )
        opusOnly(t)
        encrypt(t, suite)
        if (video) addVideoSender(pc, camera = true)
        val created = CompletableDeferred<SessionDescription>()
        pc.createOffer(describing(created), MediaConstraints())
        created
    }.await().also {
        // ("Nonce uniqueness of video") Checked before it is announced or applied.
        on {
            ssrcs.check(it.description)
            pendingOffer = it
        }
    }.description.let { announced(it, media(video)) }

    /** The other side's SDP as the stack gets it: without `a=ssrc` lines (rule 2 of CALL-MEDIA.md §7). */
    private fun remote(sdp: String): String = if (faults.keepRemoteSsrc) sdp else CallMedia.sdpWithoutSsrc(sdp)

    /**
     * This device's SDP as it is sent: a rejected video section trimmed to the allowed codecs, then checked against
     * "Sections" and the signed [media] (the same check as the other side's, GC #21537).
     */
    private fun announced(sdp: String, media: String = CallWire.MEDIA_AUDIO): String {
        val out = if (faults.misstateOwnSsrc) MediaFaultSdp.misstateSsrc(sdp) else sdp
        return CallMedia.trimRejectedVideo(out).also { ownSections(it, media) }
    }

    /**
     * (GC #21941 item 2) "Sections" for this device's own SDP: any failure is media outside the encryption, a history
     * mismatch included (the split is for the other side's SDP only).
     */
    private fun ownSections(sdp: String, media: String) {
        try {
            CallMedia.requireSections(sdp, media, videoExisted)
        } catch (e: com.vettid.core.crypto.CryptoException) {
            throw MediaNotEncryptedException("sections").apply { initCause(e) }
        }
    }

    /** "Sections" for the other side's SDP of [media], against the call's history ([checkSections] in the companion). */
    private fun checkSections(sdp: String, media: String) = checkSections(sdp, media, videoExisted)

    private fun media(video: Boolean) = if (video) CallWire.MEDIA_VIDEO else CallWire.MEDIA_AUDIO

    override suspend fun startGathering(servers: List<CallWire.IceServer>) {
        on {
            val pc = checkNotNull(connection) { "no offer" }
            val offer = checkNotNull(pendingOffer) { "no offer" }
            if (servers.isNotEmpty()) check(pc.setConfiguration(rtc(servers))) { "servers refused" }
            val set = CompletableDeferred<Unit>()
            pc.setLocalDescription(Sdp(onSet = { set.complete(Unit) }, onError = { set.completeExceptionally(MediaException(it)) }), offer)
            set
        }.await()
    }

    override suspend fun acceptAnswer(sdp: String) = acceptAnswer(sdp, CallWire.MEDIA_AUDIO)

    override suspend fun acceptAnswer(sdp: String, offerMedia: String) {
        on {
            // An answer to a video offer may take video or not; to an audio offer, never.
            val media = if (offerMedia == CallWire.MEDIA_VIDEO) CallMedia.mediaOf(sdp) else CallWire.MEDIA_AUDIO
            checkSections(sdp, media)
            val pc = checkNotNull(connection) { "no offer" }
            val set = CompletableDeferred<Unit>()
            pc.setRemoteDescription(
                Sdp(onSet = { set.complete(Unit) }, onError = { set.completeExceptionally(MediaException(it)) }),
                SessionDescription(SessionDescription.Type.ANSWER, remote(sdp)),
            )
            set
        }.await()
        on {
            val pc = checkNotNull(connection) { "no offer" }
            requireAllMediaEncrypted(pc)
            settleVideo(pc)
        }
    }

    override suspend fun acceptOffer(sdp: String, servers: List<CallWire.IceServer>, suite: MediaSuite): String =
        acceptOffer(sdp, servers, suite, CallWire.MEDIA_AUDIO, acceptVideo = false)

    override suspend fun acceptOffer(
        sdp: String,
        servers: List<CallWire.IceServer>,
        suite: MediaSuite,
        offerMedia: String,
        acceptVideo: Boolean,
    ): String {
        val pc = on {
            check(suite in suites) { "suite ${suite.id} is not one this engine can do" }
            checkSections(sdp, offerMedia)
            val pc = open(servers)
            // A sender with its track and a receiver exist before the offer is applied (the offer's audio section
            // takes this transceiver), so both cryptors are in place and enabled before any SDP.
            pc.addTrack(newTrack(), listOf(STREAM_ID))
            val t = pc.transceivers.first { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO }
            encrypt(t, suite)
            // The same for video (GC #21537 note 3): the offer's video section takes a transceiver that already
            // carries its cryptors. The camera starts only when the member chose video.
            if (offerMedia == CallWire.MEDIA_VIDEO) addVideoReceiver(pc, camera = acceptVideo && video)
            pc
        }
        on {
            val set = CompletableDeferred<Unit>()
            pc.setRemoteDescription(
                Sdp(onSet = { set.complete(Unit) }, onError = { set.completeExceptionally(MediaException(it)) }),
                SessionDescription(SessionDescription.Type.OFFER, remote(sdp)),
            )
            set
        }.await()
        val withVideo = offerMedia == CallWire.MEDIA_VIDEO && acceptVideo && video
        val answer = on {
            adoptOfferedSection(pc)
            requireVideoNotMoved(pc)
            requireAllMediaEncrypted(pc)
            if (offerMedia == CallWire.MEDIA_VIDEO && !withVideo) rejectVideo(pc)
            val created = CompletableDeferred<SessionDescription>()
            pc.createAnswer(describing(created), MediaConstraints())
            created
        }.await()
        on {
            ssrcs.check(answer.description) // before it is applied or announced
            val set = CompletableDeferred<Unit>()
            pc.setLocalDescription(Sdp(onSet = { set.complete(Unit) }, onError = { set.completeExceptionally(MediaException(it)) }), answer)
            set
        }.await()
        return announced(answer.description, media(withVideo))
    }

    /** (C4) The answer [prepareUpdateAnswer] made, kept until its vault has accepted it. */
    private var preparedAnswer: SessionDescription? = null

    private suspend fun setLocal(pc: PeerConnection, d: SessionDescription) {
        on {
            val set = CompletableDeferred<Unit>()
            pc.setLocalDescription(Sdp(onSet = { set.complete(Unit) }, onError = { set.completeExceptionally(MediaException(it)) }), d)
            set
        }.await()
    }

    private suspend fun setRemote(pc: PeerConnection, d: SessionDescription) {
        on {
            val set = CompletableDeferred<Unit>()
            pc.setRemoteDescription(Sdp(onSet = { set.complete(Unit) }, onError = { set.completeExceptionally(MediaException(it)) }), d)
            set
        }.await()
    }

    override suspend fun createUpdateOffer(iceRestart: Boolean): String = createUpdateOffer(iceRestart, video = false)

    override suspend fun createUpdateOffer(iceRestart: Boolean, video: Boolean): String {
        val pc = on { checkNotNull(connection) { "no call" } }
        on {
            check(!video || this.video) { "no video here" }
            val live = liveVideo(pc)
            beginUpdate(added = video && live == null)
            // Added (again: a new transceiver, on the same m-line position, with a new mid and SSRC, GC #21242), or
            // dropped at once: the camera off and the section stopped, whatever comes of the offer (GC #21315).
            if (video && live == null) addVideoSender(pc, camera = true)
            if (!video && live != null) stopVideo(live)
        }
        val offer = on {
            val created = CompletableDeferred<SessionDescription>()
            val constraints = MediaConstraints()
            if (iceRestart) constraints.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            pc.createOffer(describing(created), constraints)
            created
        }.await()
        on { ssrcs.check(offer.description) } // before it is applied or announced
        setLocal(pc, offer)
        return announced(offer.description, media(video))
    }

    override suspend fun acceptUpdateAnswer(sdp: String) = acceptUpdateAnswer(sdp, CallWire.MEDIA_AUDIO)

    override suspend fun acceptUpdateAnswer(sdp: String, media: String) {
        val pc = on {
            checkSections(sdp, media)
            checkNotNull(connection) { "no call" }
        }
        setRemote(pc, SessionDescription(SessionDescription.Type.ANSWER, remote(sdp)))
        on {
            updateBegun = false
            updateAdded = null
            requireAllMediaEncrypted(pc)
            settleVideo(pc)
            addHeldRemote(pc)
        }
    }

    override suspend fun prepareUpdateAnswer(sdp: String): String = prepareUpdateAnswer(sdp, CallWire.MEDIA_AUDIO, acceptVideo = false)

    override suspend fun prepareUpdateAnswer(sdp: String, offerMedia: String, acceptVideo: Boolean): String {
        val pc = on {
            checkSections(sdp, offerMedia)
            val pc = checkNotNull(connection) { "no call" }
            val adds = offerMedia == CallWire.MEDIA_VIDEO && liveVideo(pc) == null
            beginUpdate(added = adds)
            // An offer that adds video takes a transceiver that already carries its cryptors (GC #21537 note 3).
            if (adds) addVideoReceiver(pc, camera = acceptVideo && video)
            pc
        }
        setRemote(pc, SessionDescription(SessionDescription.Type.OFFER, remote(sdp)))
        val withVideo = offerMedia == CallWire.MEDIA_VIDEO && acceptVideo && video
        on {
            // (GC #21959) An add only if the receiver made for it took the offer's video m-line (a new mid). An offer
            // that reuses the call's section (a restart during a drop still pending here) leaves it unassociated.
            madeVideo = updateAdded?.let { id -> pc.transceivers.firstOrNull { it.sender.id() == id }?.mid } != null
            requireVideoNotMoved(pc)
            requireAllMediaEncrypted(pc)
            if (!withVideo) liveVideo(pc)?.let(::stopVideo)
            // The other side dropped video: the camera off here too.
            settleVideo(pc)
            addHeldRemote(pc)
        }
        val answer = on {
            val created = CompletableDeferred<SessionDescription>()
            pc.createAnswer(describing(created), MediaConstraints())
            created
        }.await()
        on {
            ssrcs.check(answer.description) // before it is announced (and applied at its commit)
            preparedAnswer = answer
            preparedMedia = media(withVideo)
        }
        return announced(answer.description, media(withVideo))
    }

    /** (C4) The media of [preparedAnswer]. */
    private var preparedMedia = CallWire.MEDIA_AUDIO

    /** The video sender the update in progress added (undone if it is rolled back), and the history before it. */
    private var updateAdded: String? = null
    private var existedBeforeUpdate = false

    /** (GC #21941 nit) An update began and has not been settled: its rollback undoes the SSRC record. */
    private var updateBegun = false

    private fun beginUpdate(added: Boolean) {
        ssrcs.begin()
        updateBegun = true
        existedBeforeUpdate = videoExisted
        updateAdded = null
        madeVideo = false
        pendingAdd = added
    }

    /** Set by [beginUpdate]: the next video sender made belongs to the update in progress. */
    private var pendingAdd = false

    /** (GC #21959) The update in progress made a new video transceiver ([updateAddsVideo]). */
    @Volatile
    private var madeVideo = false

    override val updateAddsVideo: Boolean get() = madeVideo

    override suspend fun commitUpdateAnswer() {
        val pc = on { checkNotNull(connection) { "no call" } }
        val answer = on { checkNotNull(preparedAnswer) { "no prepared answer" }.also { preparedAnswer = null } }
        setLocal(pc, answer)
        on {
            updateBegun = false
            updateAdded = null
            settleVideo(pc)
        }
    }

    override suspend fun rollbackUpdate() {
        val pc = on { checkNotNull(connection) { "no call" } }
        val state = on {
            // (GC #21889 item 8) Only when there is something to undo: a prepared answer dropped, or a description
            // pending; an already stable connection keeps its current sender.
            if (updateBegun) ssrcs.undo()
            updateBegun = false
            preparedAnswer = null
            // Video this update added goes with it: its transceiver (never negotiated) and the camera, and the call is
            // again one that has (or has not) had video, as before the update.
            updateAdded?.let { id -> pc.transceivers.firstOrNull { it.sender.id() == id && !it.isStopped }?.let(::stopVideo) }
            if (updateAdded != null) videoExisted = existedBeforeUpdate
            updateAdded = null
            pc.signalingState()
        }
        val rollback = SessionDescription(SessionDescription.Type.ROLLBACK, "")
        when (state) {
            PeerConnection.SignalingState.HAVE_LOCAL_OFFER -> setLocal(pc, rollback)
            PeerConnection.SignalingState.HAVE_REMOTE_OFFER -> {
                setRemote(pc, rollback)
                // Candidates of the generation restored, kept while the offer was pending, go now.
                on { addHeldRemote(pc) }
            }
            else -> Unit // already stable: nothing to undo
        }
        // Whatever the rollback restored: a section no longer live takes the camera with it.
        on { settleVideo(pc) }
    }

    override suspend fun setKeys(suite: MediaSuite, send: ByteArray, receive: ByteArray) =
        setAllKeys(suite, send, receive, null, null)

    override suspend fun setKeys(suite: MediaSuite, send: ByteArray, receive: ByteArray, sendVideo: ByteArray, receiveVideo: ByteArray) =
        setAllKeys(suite, send, receive, sendVideo, receiveVideo)

    /** All the call's keys in one hand-over (GC #21537 note 2): the video ones too when given; every array wiped after. */
    private suspend fun setAllKeys(
        suite: MediaSuite,
        send: ByteArray,
        receive: ByteArray,
        sendVideo: ByteArray?,
        receiveVideo: ByteArray?,
    ) {
        try {
            on {
                MediaLogGuard.check()
                // The cryptors were made for the call's suite before any SDP (createOffer, acceptOffer) and are
                // never remade: a new cryptor starts disabled, and a disabled one passes clear frames. Keys for
                // another suite end the call as not encrypted (fail closed); nothing is sent or played under them.
                val made = checkNotNull(installed) { "no media yet" }
                if (suite != made) throw MediaNotEncryptedException("keys for suite ${suite.id}, cryptors made for suite ${made.id}")
                val keys = checkNotNull(provider) { "no media yet" }
                if (faults.wrongSendKey) for (i in send.indices) send[i] = (send[i].toInt() xor BYTE_MASK).toByte()
                var taken = keys.setKey(SEND_ID, CallFrames.KEY_INDEX, send) && keys.setKey(RECEIVE_ID, CallFrames.KEY_INDEX, receive)
                if (sendVideo != null && receiveVideo != null) {
                    // The video keys under their own participant ids, so a video key never overwrites an audio key.
                    taken = taken && keys.setKey(SEND_VIDEO_ID, CallFrames.KEY_INDEX, sendVideo) &&
                        keys.setKey(RECEIVE_VIDEO_ID, CallFrames.KEY_INDEX, receiveVideo)
                }
                check(taken) { "keys refused" }
            }
        } finally {
            Bytes.wipe(send, receive)
            sendVideo?.fill(0)
            receiveVideo?.fill(0)
        }
    }

    /** (C4) The other device's candidates for a description not applied yet (an ICE restart's): see [IceUfrags]. */
    private val heldRemote = IceUfrags.Held()

    private fun remoteUfrags(pc: PeerConnection): Set<String> = pc.remoteDescription?.description?.let(IceUfrags::ofSdp).orEmpty()

    override suspend fun addRemoteCandidates(candidates: List<CallCandidate>) {
        on {
            val pc = connection ?: return@on
            for (c in heldRemote.take(candidates, remoteUfrags(pc))) {
                pc.addIceCandidate(IceCandidate(c.sdpMid ?: "", c.sdpMLineIndex ?: 0, c.candidate))
            }
        }
    }

    /** (C4) After an update's remote description: the candidates kept for it are added. Runs on the worker. */
    private fun addHeldRemote(pc: PeerConnection) {
        for (c in heldRemote.release(remoteUfrags(pc))) pc.addIceCandidate(IceCandidate(c.sdpMid ?: "", c.sdpMLineIndex ?: 0, c.candidate))
    }

    override fun setMuted(muted: Boolean) {
        wantMuted = muted
        onWorker { track?.setEnabled(!wantMuted && !held) }
    }

    /** (C2) The answering device's hold until its first decrypted frame: see [MediaEngine.setHeld]. */
    @Volatile
    private var held = false

    override fun setHeld(held: Boolean) {
        this.held = held
        onWorker {
            track?.setEnabled(!wantMuted && !this.held)
            camera.setHeld(this.held)
        }
    }

    override suspend fun diagnostics(): MediaDiagnostics? {
        val report = on {
            val pc = connection
            val d = CompletableDeferred<List<StatEntry>?>()
            if (pc == null) {
                d.complete(null)
            } else {
                pc.getStats { r -> d.complete(r.statsMap.values.map { StatEntry(it.id, it.type, it.members) }) }
            }
            d
        }.await() ?: return null
        return MediaDiagnostics.from(report)
            .copy(dtlsPqcTrial = pqcTrial, sendCryptor = sendState, receiveCryptor = receiveState, cryptorsMoved = moved)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker.execute {
            // Each step on its own: one that throws must not keep the microphone or the keys from being let go.
            // (GC #22278 item 5) The camera's end, after the audio's, waits a bounded time for its own stop (off this
            // worker before); still stuck, the factory its source belongs to is disposed behind it, once it comes unstuck.
            val steps = listOf<() -> Unit>(
                { connection?.close() },
                { senderCryptor?.dispose() },
                { receiverCryptor?.dispose() },
                // (GC #21537 note 5) The video cryptors are released as audio's are.
                { videoSenderCryptor?.dispose() },
                { videoReceiverCryptor?.dispose() },
                { oldVideoCryptors.forEach { it.dispose() } },
                { connection?.dispose() },
                { track?.dispose() },
                { source?.dispose() },
                { provider?.dispose() },
                { camera.close(after = { if (!sharedStack) factory.dispose() }) },
                { if (!sharedStack) audioDevice.release() },
            )
            for (step in steps) runCatching(step)
            channel.close()
        }
        worker.shutdown()
    }

    // --- on the worker ---

    /** This call's configuration: the one place that builds it, so every use carries [relayOnly]. */
    private fun rtc(servers: List<CallWire.IceServer>) = configuration(servers, relayOnly)

    private fun open(servers: List<CallWire.IceServer>): PeerConnection {
        check(connection == null) { "this engine already has a call" }
        val pc = checkNotNull(factory.createPeerConnection(rtc(servers), Events())) { "no peer connection" }
        connection = pc
        return pc
    }

    private fun newTrack(): AudioTrack {
        val audioSource = factory.createAudioSource(MediaConstraints())
        source = audioSource
        return factory.createAudioTrack(TRACK_ID, audioSource).also {
            it.setEnabled(!wantMuted && !held)
            track = it
        }
    }

    /**
     * The offer's audio section should have taken the transceiver that already carries the cryptors. If the stack
     * gave it another one, the track and the cryptors move there, still before the answer exists and before any
     * media ([MediaDiagnostics.cryptorsMoved] says so, for the phone tests).
     */
    private fun adoptOfferedSection(pc: PeerConnection) {
        val all = pc.transceivers
        val offered = all.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO && it.mid != null }
        checkNotNull(offered) { "the offer has no audio" }
        if (offered.sender.id() == senderId) return
        val stale = all.firstOrNull { it.sender.id() == senderId }
        check(offered.sender.setTrack(track, false)) { "the audio track was refused" }
        offered.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV
        encrypt(offered, checkNotNull(installed) { "no cryptors yet" })
        stale?.stop()
        moved = true
    }

    /**
     * After the other side's SDP has been applied: the connection has exactly one live transceiver, and it is the
     * one whose sender and receiver carry the frame cryptors, both enabled. An SDP with another media section (the
     * signalling refuses those before they get here: this is the second lock) would have given the stack a receiver
     * with no cryptor, whose audio would play under DTLS-SRTP alone.
     */
    private fun requireAllMediaEncrypted(pc: PeerConnection) {
        val live = pc.transceivers.filterNot { it.isStopped }
        if (!onlyEncryptedSections(live)) throw MediaNotEncryptedException("${live.size} media sections")
        val video = live.any { it.sender.id() == videoSenderId }
        if (!encrypting(senderCryptor, receiverCryptor) || video && !encrypting(videoSenderCryptor, videoReceiverCryptor)) {
            throw MediaNotEncryptedException("frame encryption is off")
        }
    }

    /** (C4) One audio transceiver, and at most the one video transceiver that carries the video cryptors. */
    private fun onlyEncryptedSections(live: List<RtpTransceiver>): Boolean {
        val mine = senderId ?: return false
        val allowed = setOfNotNull(mine, videoSenderId)
        return live.count { it.sender.id() == mine } == 1 && live.all { it.sender.id() in allowed } && live.size <= 2
    }

    /** Both cryptors of a section enabled (the sender's may be off only in a test build's fault). */
    private fun encrypting(sender: FrameCryptor?, receiver: FrameCryptor?): Boolean =
        (sender?.isEnabled == true || faults.sendUnencrypted) && receiver?.isEnabled == true

    // --- (C4) video, on the worker ---

    /** The live (not stopped) video transceiver this engine made, or null. */
    private fun liveVideo(pc: PeerConnection): RtpTransceiver? {
        val id = videoSenderId ?: return null
        return pc.transceivers.firstOrNull { it.sender.id() == id && !it.isStopped }
    }

    /** A video sender of this device's own: a new transceiver, its codecs, its bitrate and its cryptors, then the SDP. */
    private fun addVideoSender(pc: PeerConnection, camera: Boolean) {
        val t = pc.addTransceiver(
            this.camera.track(camera).video,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf(STREAM_ID)),
        )
        prepareVideo(t)
    }

    /**
     * For an offer with video from the other side: a track added as audio's is (the offer's video section takes its
     * transceiver), with its cryptors, before the offer is applied. [camera]: the member chose video; else the track
     * has no camera and the section is rejected before the answer.
     */
    private fun addVideoReceiver(pc: PeerConnection, camera: Boolean) {
        pc.addTrack(this.camera.track(camera).video, listOf(STREAM_ID))
        val t = pc.transceivers.last { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && !it.isStopped }
        prepareVideo(t)
    }

    private fun prepareVideo(t: RtpTransceiver) {
        // The other side's picture, once its frames decrypt, to the call screen (the receiver's track exists from now).
        (t.receiver.track() as? VideoTrack)?.addSink(CallVideo.remote)
        videoCodecs(t)
        limitVideo(t)
        encryptVideo(t)
        videoExisted = true
        if (pendingAdd) {
            updateAdded = t.sender.id()
            madeVideo = true // an own add's transceiver takes a new mid at its offer; an answer's is checked after the offer
            pendingAdd = false
        }
    }

    /** (GC #21537 note 3) The other side's video section took the transceiver that carries the video cryptors. */
    private fun requireVideoNotMoved(pc: PeerConnection) {
        val id = videoSenderId ?: return
        val video = pc.transceivers.filter {
            it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && it.mid != null && !it.isStopped
        }
        if (video.any { it.sender.id() != id }) throw MediaNotEncryptedException("the video section took another transceiver")
    }

    /** No video in the answer: the section rejected before it is made, and nothing of the camera kept on. */
    private fun rejectVideo(pc: PeerConnection) {
        liveVideo(pc)?.let(::stopVideo)
    }

    /** Video stops: the camera and the black frames end, and the transceiver stops (its section becomes `port 0`). */
    private fun stopVideo(t: RtpTransceiver) {
        camera.stop()
        runCatching { t.stop() }
    }

    /** After a description: a video section the other side rejected turns the camera off here too. */
    private fun settleVideo(pc: PeerConnection) {
        if (videoSenderId != null && liveVideo(pc) == null) camera.stop()
    }

    /** VP8 first, then H.264, with the stack's repair and redundancy formats; never anything else (GC #21242). */
    private fun videoCodecs(t: RtpTransceiver) {
        val caps = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        val chosen = VIDEO_CODECS.flatMap { n -> caps.filter { it.name.equals(n, ignoreCase = true) } }
        check(chosen.any { it.name.equals("VP8", true) || it.name.equals("H264", true) } && t.setCodecPreferences(chosen).isSuccess) {
            "no video codec"
        }
    }

    /** At most [MAX_VIDEO_BPS] (VAULT-MESSAGING 0.98.0 "Bandwidth"), on a relayed and a direct path alike. */
    private fun limitVideo(t: RtpTransceiver) {
        val p = t.sender.parameters
        // One encoding: no simulcast layer the limit (or the SSRC check) would miss.
        check(p.encodings.size == 1) { "video encodings: ${p.encodings.size}" }
        p.encodings.forEach { it.maxBitrateBps = MAX_VIDEO_BPS }
        check(t.sender.setParameters(p)) { "the video bitrate was refused" }
    }

    /** The video cryptors, under the video keys' participant ids, enabled before any SDP with this section. */
    private fun encryptVideo(t: RtpTransceiver) {
        val keys = checkNotNull(provider) { "no media yet" }
        videoSenderCryptor?.let { oldVideoCryptors += it }
        videoReceiverCryptor?.let { oldVideoCryptors += it }
        videoSenderId = t.sender.id()
        val aesGcm = FrameCryptorAlgorithm.AES_GCM
        videoSenderCryptor = FrameCryptorFactory.createFrameCryptorForRtpSender(factory, t.sender, SEND_VIDEO_ID, aesGcm, keys).apply {
            setObserver { _, state -> cryptor(MediaDirection.SEND, state, video = true) }
            setEnabled(!faults.sendUnencrypted)
            check(isEnabled || faults.sendUnencrypted) { "the video sender's frame encryption is off" }
        }
        val decrypting = FrameCryptorFactory.createFrameCryptorForRtpReceiver(factory, t.receiver, RECEIVE_VIDEO_ID, aesGcm, keys)
        videoReceiverCryptor = decrypting.apply {
            setObserver { _, state -> cryptor(MediaDirection.RECEIVE, state, video = true) }
            setEnabled(true)
            check(isEnabled) { "the video receiver's frame encryption is off" }
        }
    }

    override fun setCameraOn(on: Boolean) = onWorker {
        // Only for a video section that is live: with none, the choice is kept for the next one, and nothing starts.
        camera.setWanted(on, active = connection?.let(::liveVideo) != null)
    }

    override fun switchCamera() = onWorker { camera.switch { front -> channel.trySend(MediaEvent.Camera(front)) } }

    /** Offers Opus alone: nothing else can be negotiated. */
    private fun opusOnly(t: RtpTransceiver) {
        val opus = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO).codecs
            .filter { it.name.equals("opus", ignoreCase = true) }
        check(opus.isNotEmpty() && t.setCodecPreferences(opus).isSuccess) { "Opus is not available" }
    }

    /**
     * A frame cryptor on the sender and on the receiver of [t], both enabled at once (a new cryptor is created
     * disabled, and a disabled cryptor passes frames through in the clear). Without a key the sender sends nothing
     * and the receiver plays nothing.
     */
    private fun encrypt(t: RtpTransceiver, suite: MediaSuite) {
        check(suite.frameCipher == FrameCipher.AES_GCM && suite in suites) { "suite ${suite.id}" }
        senderCryptor?.dispose()
        receiverCryptor?.dispose()
        // One key provider for the call: the video cryptors made before an audio section moved keep theirs.
        val keys = provider?.takeIf { installed == suite } ?: keyProvider(suite).also {
            provider?.dispose()
            provider = it
        }
        senderId = t.sender.id()
        installed = suite
        val aesGcm = FrameCryptorAlgorithm.AES_GCM
        senderCryptor = FrameCryptorFactory.createFrameCryptorForRtpSender(factory, t.sender, SEND_ID, aesGcm, keys).apply {
            setObserver { _, state -> cryptor(MediaDirection.SEND, state) }
            setEnabled(!faults.sendUnencrypted)
            check(isEnabled || faults.sendUnencrypted) { "the sender's frame encryption is off" }
        }
        receiverCryptor = FrameCryptorFactory.createFrameCryptorForRtpReceiver(factory, t.receiver, RECEIVE_ID, aesGcm, keys).apply {
            setObserver { _, state -> cryptor(MediaDirection.RECEIVE, state) }
            setEnabled(true)
            check(isEnabled) { "the receiver's frame encryption is off" }
        }
    }

    private fun cryptor(direction: MediaDirection, state: FrameCryptor.FrameCryptionState, video: Boolean = false) {
        val mapped = when (state) {
            FrameCryptor.FrameCryptionState.NEW -> CryptorState.NEW
            FrameCryptor.FrameCryptionState.OK -> CryptorState.OK
            FrameCryptor.FrameCryptionState.MISSINGKEY -> CryptorState.MISSING_KEY
            FrameCryptor.FrameCryptionState.DECRYPTIONFAILED -> CryptorState.DECRYPTION_FAILED
            FrameCryptor.FrameCryptionState.ENCRYPTIONFAILED -> CryptorState.ENCRYPTION_FAILED
            FrameCryptor.FrameCryptionState.INTERNALERROR -> CryptorState.INTERNAL_ERROR
            // No ratchet is configured: a ratcheted key is not something this call can have.
            else -> CryptorState.UNKNOWN
        }
        if (!video) if (direction == MediaDirection.SEND) sendState = mapped else receiveState = mapped
        channel.trySend(MediaEvent.Cryptor(direction, mapped, video))
    }

    /** Runs [block] on the worker thread without blocking the caller's. */
    private suspend fun <T> on(block: () -> T): T = suspendCancellableCoroutine { continuation ->
        try {
            check(!closed.get()) { "the call's media is closed" }
            worker.execute { continuation.resumeWith(runCatching(block)) }
        } catch (e: IllegalStateException) {
            continuation.resumeWith(Result.failure(e))
        } catch (e: RejectedExecutionException) {
            continuation.resumeWith(Result.failure(IllegalStateException("the call's media is closed", e)))
        }
    }

    private fun onWorker(block: () -> Unit) {
        if (!closed.get()) worker.execute { runCatching(block) }
    }

    private class MediaException(what: String) : IllegalStateException(what)

    private fun describing(created: CompletableDeferred<SessionDescription>) =
        Sdp(onCreated = { created.complete(it) }, onError = { created.completeExceptionally(MediaException(it)) })

    private class Sdp(
        private val onCreated: (SessionDescription) -> Unit = {},
        private val onSet: () -> Unit = {},
        private val onError: (String) -> Unit,
    ) : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = onCreated(description)
        override fun onSetSuccess() = onSet()

        // The stack's text may quote the SDP: only that it failed goes on.
        override fun onCreateFailure(error: String) = onError("the description could not be made")
        override fun onSetFailure(error: String) = onError("the description was refused")
    }

    @Suppress("TooManyFunctions") // The stack's observer interface: most of it is not used by an audio-only call.
    private inner class Events : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            val mapped = when (state) {
                PeerConnection.PeerConnectionState.NEW -> MediaConnection.NEW
                PeerConnection.PeerConnectionState.CONNECTING -> MediaConnection.CONNECTING
                PeerConnection.PeerConnectionState.CONNECTED -> MediaConnection.CONNECTED
                PeerConnection.PeerConnectionState.DISCONNECTED -> MediaConnection.DISCONNECTED
                PeerConnection.PeerConnectionState.FAILED -> MediaConnection.FAILED
                PeerConnection.PeerConnectionState.CLOSED -> MediaConnection.CLOSED
            }
            channel.trySend(MediaEvent.Connection(mapped))
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) channel.trySend(MediaEvent.GatheringDone(found))
        }

        override fun onIceCandidate(candidate: IceCandidate) {
            found++
            channel.trySend(MediaEvent.LocalCandidate(CallCandidate(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex)))
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    companion object {
        /**
         * "Sections" for the other side's [sdp] of [media] against [videoExisted]. A failure only of the history (it
         * passes with the history unknown) is [VideoHistoryMismatchException] (GC #21889 item 3); any other is
         * [MediaNotEncryptedException].
         */
        internal fun checkSections(sdp: String, media: String, videoExisted: Boolean) {
            try {
                CallMedia.requireSections(sdp, media, videoExisted)
            } catch (e: com.vettid.core.crypto.CryptoException) {
                val historyOnly = runCatching { CallMedia.requireSections(sdp, media, videoExisted = null) }.isSuccess
                if (historyOnly) throw VideoHistoryMismatchException("the video section against the call's history")
                throw MediaNotEncryptedException("sections").apply { initCause(e) }
            }
        }

        /**
         * What this media stack can do, in [MediaSuite.PREFERENCE] order: AES-256-GCM and AES-128-GCM frames. The
         * key provider takes the frame key's length since `io.github.webrtc-sdk:android` 150.7871.04
         * (webrtc-sdk/webrtc PR #302), and [keyProvider] passes each suite's ([frameKeyBits]). Both derivations and
         * the frame format are checked against the native library on phones (`FrameFormatDeviceTest`).
         *
         * What a call **offers** and **chooses** is this list cut down further by the call's form (VAULT-MESSAGING
         * §10.10 "Call forms", rules 1 and 3): every `call.start` that carries form 1 offers suite 1 only
         * (`MediaSuite.formOne`, `CallSignalling.offerable`), until form 1 is retired.
         */
        val SUITES: List<MediaSuite> = listOf(MediaSuite.AES_256_GCM, MediaSuite.AES_128_GCM)

        /** Decryption failures after which the receiver reports DECRYPTION_FAILED (about a fifth of a second of audio). */
        const val FAILURE_TOLERANCE = 10
        private const val KEY_RING = 1
        private const val AES_128_BITS = 128
        private const val AES_256_BITS = 256
        private const val BYTE_MASK = 0xFF
        private const val STREAM_ID = "vettid"
        private const val TRACK_ID = "audio0"
        private const val SEND_ID = "send"
        private const val RECEIVE_ID = "receive"

        /** (C4) The video cryptors' participant ids in the same key provider ("Video frames"). */
        private const val SEND_VIDEO_ID = "send-video"
        private const val RECEIVE_VIDEO_ID = "receive-video"

        /** (C4) The order of video codecs, and the only ones: CALLS-PLAN §4, the lead's ruling GC #21242. */
        private val VIDEO_CODECS = listOf("VP8", "H264", "rtx", "red", "ulpfec")

        /** 2 Mbit/s (VAULT-MESSAGING 0.98.0 "Bandwidth"; chosen; not in the spec). */
        private const val MAX_VIDEO_BPS = 2_000_000

        /**
         * Per-participant keys (one per direction), HKDF with the suite's frame label as salt, no automatic
         * ratchet, no "unencrypted" magic trailer (a frame that does not decrypt is never played), a key ring of
         * one, and the suite's frame-key length (docs/calls/CALL-MEDIA.md §4).
         */
        internal fun keyProvider(suite: MediaSuite): FrameCryptorKeyProvider {
            check(suite in SUITES) { "suite ${suite.id}" }
            return FrameCryptorFactory.createFrameCryptorKeyProvider(
                false,
                suite.frameLabel.toByteArray(Charsets.US_ASCII),
                0,
                ByteArray(0),
                FAILURE_TOLERANCE,
                KEY_RING,
                true,
                FrameCryptorKeyDerivationAlgorithm.HKDF,
                frameKeyBits(suite),
            )
        }

        /**
         * The key provider's `keySize` for [suite]: its frame key's length in bits. Only 128 and 256 pass: the
         * library takes **any other value as 128 without a word** (`KeyProviderOptions::frame_key_bits`), so no
         * value it would quietly turn into another suite ever reaches it.
         */
        internal fun frameKeyBits(suite: MediaSuite): Int {
            val bits = suite.frameKeySize * Byte.SIZE_BITS
            check(bits == AES_128_BITS || bits == AES_256_BITS) { "suite ${suite.id}: a frame key of $bits bits" }
            return bits
        }

        /**
         * The peer connection's configuration for one call's [servers]. TURN ports are pruned by priority: once a
         * relay allocation on a network is ready, the lower-priority ones on that network (one per TURN URL) are
         * released instead of being kept for the whole call, since the TURN server reserves capacity for each.
         */
        internal fun configuration(servers: List<CallWire.IceServer>, relayOnly: Boolean = false) = PeerConnection.RTCConfiguration(
            servers.map { s ->
                PeerConnection.IceServer.builder(s.urls).apply {
                    if (s.username != null && s.credential != null) setUsername(s.username).setPassword(s.credential)
                }.createIceServer()
            },
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            // Not GATHER_ONCE: a round that completes before the phone's network has reported its addresses would
            // be the only round and the call would have none. Continual gathering gathers again when a network
            // appears or changes (which is also what a call that moves from Wi-Fi to mobile data needs).
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            // ICE over TCP between two phones is of no use; relayed candidates (TURN over TCP or TLS) are not affected.
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            turnPortPrunePolicy = PeerConnection.PortPrunePolicy.PRUNE_BASED_ON_PRIORITY
            // Test builds only: no host or server-reflexive candidate is gathered, so only a relayed path can connect.
            if (relayOnly) iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }

        /**
         * FOR THE DEVICE TEST ONLY: an engine on a stack the test built itself (one whose packets it can read).
         * Nothing in the app calls it; [factory] is the only way an app gets an engine.
         */
        @VisibleForTesting
        internal fun onStack(
            stack: PeerConnectionFactory,
            audioDevice: JavaAudioDeviceModule,
            context: Context? = null,
            egl: EglBase? = null,
        ): WebRtcMediaEngine = WebRtcMediaEngine(stack, audioDevice, false, MediaFaults(), appContext = context, egl = egl)

        /** A factory of engines for [context]'s process. Creating an engine loads the native library if needed. */
        fun factory(context: Context, testBuild: Boolean = false): MediaEngineFactory = object : MediaEngineFactory {
            override val suites: List<MediaSuite> = SUITES

            // (GC #21845 item 4) Video only on a phone with a usable camera: known before any engine, for the buttons.
            // Kept once a camera is found; "none" is asked again (a camera service not ready yet hides nothing for good).
            @Volatile
            private var cameraSeen = false

            override val video: Boolean
                get() = cameraSeen || CallCamera.hasCamera(context.applicationContext).also { if (it) cameraSeen = true }

            override fun create(config: MediaConfig): MediaEngine {
                // The check next to the dangerous code: whatever asked, a build that was not made for the phone
                // tests makes no engine that breaks a rule on purpose or uses the experimental DTLS trial.
                val plain = config.plain
                check(testBuild || plain) { "a test configuration in a build that is not a test build" }
                val app = context.applicationContext
                val pqc = WebRtcRuntime.start(app, config)
                val stack = SharedStack.get(app)
                return WebRtcMediaEngine(
                    stack.factory, stack.audioDevice, pqc, config.faults, sharedStack = true, relayOnly = config.relayOnly,
                    appContext = app, egl = stack.egl,
                )
            }
        }
    }
}
