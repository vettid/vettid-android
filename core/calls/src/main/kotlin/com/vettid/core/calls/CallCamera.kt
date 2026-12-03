package com.vettid.core.calls

import android.content.Context
import android.os.SystemClock
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.EglBase
import org.webrtc.JavaI420Buffer
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * (C4, VAULT-MESSAGING 0.98.0 "Video frames") The video source of a call: the member's camera, or the stack's black
 * frames while the camera is off (the track stays enabled and its frames are encrypted as the camera's: a cryptor is
 * never disabled, and no signal tells the other side, owner decision GC #21162). Used only on the engine's worker
 * ([post] puts the black frames' ticks there). The camera starts only when [track] is asked for with `camera` (the
 * member's own choice) and the member wants it; never by itself.
 */
internal class CallCamera(
    private val factory: PeerConnectionFactory,
    private val context: Context?,
    private val egl: EglBase?,
    private val post: (() -> Unit) -> Unit,
    /** (GC #21845 item 4) The camera opened faces the member ([Boolean] true) or away: told at each open and switch. */
    private val onFacing: (Boolean) -> Unit = {},
    /** (GC #21845 item 4) The camera stopped on its own (an error, taken by another app, frozen): it is off now. */
    private val onFailed: () -> Unit = {},
) {
    private var source: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var capturer: CameraVideoCapturer? = null
    private var capturing = false
    private var textures: SurfaceTextureHelper? = null
    /** The machine's word (off until it says on): an add's offer, a hold or the background never capture. */
    private var wanted = false

    /** The decrypt hold (GC #21795): a track made while it holds starts disabled. */
    private var held = false
    private var front = true
    private val ticker = Executors.newSingleThreadScheduledExecutor { Thread(it, "vettid-call-black-frames") }

    /** (GC #22278 item 5) The capturer's calls, in order, never on the engine's worker. */
    private val ops = CameraOps()
    private var blackFrames: ScheduledFuture<*>? = null

    /** A new video track: with [camera] the member's camera (or black frames while it is off), else no frames at all. */
    fun track(camera: Boolean): VideoTrack {
        stop()
        // After the old capturer's stop and dispose (queued by stop()): it may still be writing into this source.
        val oldTrack = videoTrack
        val oldSource = source
        ops.run {
            oldTrack?.dispose()
            oldSource?.dispose()
        }
        val s = factory.createVideoSource(false)
        source = s
        cameraTrack = camera
        if (camera) {
            val ctx = checkNotNull(context) { "no video here" }
            val eglContext = checkNotNull(egl) { "no video here" }.eglBaseContext
            val helper = textures ?: SurfaceTextureHelper.create("vettid-camera", eglContext).also { textures = it }
            capturer = openInitialized(ctx, helper, s)
        }
        return factory.createVideoTrack(TRACK_ID, s).also {
            it.setEnabled(!held) // the hold may come before the track (GC #21795)
            // The member's own picture, to the call screen's self-view (shown only while the camera is on).
            if (camera) it.addSink(CallVideo.self)
            videoTrack = it
            if (camera) apply() // (GC #22027 item 3) black frames when no camera was found
        }
    }

    /** Whether the phone has a camera this call can use: without one the engine offers and takes no video. */
    val available: Boolean get() = knownFacings().isNotEmpty()

    /** (GC #21845 item 4) Whether the phone has a camera facing each way: Switch camera is offered only then. */
    val canSwitch: Boolean get() = knownFacings().size == 2

    /** The cameras' facings, kept once found; an empty answer (the camera service not ready) is asked again (GC #21900). */
    @Volatile
    private var facingsSeen: Set<Boolean>? = null

    private fun knownFacings(): Set<Boolean> =
        facingsSeen ?: context?.let { facings(it) }?.takeIf { it.isNotEmpty() }?.also { facingsSeen = it } ?: emptySet()

    /** (GC #22003) One switch at a time, judged against its capture. */
    private val switching = CameraSwitch(SystemClock::elapsedRealtime)

    /** The current track is a camera track: Camera on (re)opens the camera if it was let go. */
    private var cameraTrack = false

    /** Bumped at each start and stop of capture: a camera event from another capture is stale (GC #21900, #21938). */
    @Volatile
    private var captureGen = 0

    /**
     * (The pair on #473) The answering device's hold until its first decrypted frame covers the camera too: the track is
     * disabled (the stack's black frames, still encrypted) while held.
     */
    fun setHeld(held: Boolean) {
        this.held = held
        videoTrack?.setEnabled(!held)
    }

    /**
     * The member's camera on (or off: black frames). Applied only when [active] (the call has a live video section with
     * this camera's track); else only kept, for the next one.
     */
    fun setWanted(on: Boolean, active: Boolean) {
        wanted = on
        if (shouldReopen(active && videoTrack != null, on, cameraTrack, capturer != null)) reopen()
        val live = active && videoTrack != null
        if (live && capturer != null) apply()
    }

    /**
     * (GC #22003) The camera let go after a failed switch, opened fresh (its facing read again at the open). (GC #22019)
     * One that cannot be opened is the camera failing: off, and told.
     */
    private fun reopen() {
        val ctx = context
        val helper = textures
        val s = source
        if (ctx != null && helper != null && s != null) {
            capturer = runCatching { openInitialized(ctx, helper, s) }.getOrNull()
        }
        if (capturer == null) {
            wanted = false
            onFailed()
        }
    }

    private fun letGo() {
        capturer?.let { c -> ops.run { c.dispose() } }
        capturer = null
    }

    /**
     * The other camera, only while capturing (the screen offers it only then; the stack refuses a switch of a camera
     * that is not running), and one switch at a time ([CameraSwitch]: a second tap while one runs does nothing). [done]
     * is told the camera in use once the stack has switched. A switch that fails for its own running capture is the
     * camera failing (GC #21981); any other error (a stale one) changes nothing.
     */
    @Suppress("ReturnCount") // no camera, not running, no context, no camera the other way, one running
    fun switch(done: (Boolean) -> Unit) {
        val cam = capturer ?: return
        if (!capturing) return
        // (GC #21900 item 2) The first camera facing the other way: the stack's own switch cycles through every camera
        // (a second rear one included), so a tap could seem to do nothing.
        val ctx = context ?: return
        val cameras = Camera2Enumerator(ctx)
        val other = runCatching { cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) != front } }.getOrNull() ?: return
        val id = switching.begin()
        if (id == CameraSwitch.NONE) return
        val startedGen = captureGen
        val handler =
            object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) = post {
                    switching.done(id)
                    // (GC #22021 item 2) Only for the capturer in use: one let go since says nothing of the camera now.
                    if (capturer === cam) {
                        front = isFrontCamera
                        done(isFrontCamera)
                    }
                }

                // (GC #21981, #22003) A switch that fails for its own running capture is the camera failing: its capture
                // stopped, off, and told; the capturer is let go (it may be left on the other camera), and Camera on
                // opens it fresh. A stale error is no failure ([CameraSwitch.error]).
                override fun onCameraSwitchError(errorDescription: String?) = post {
                    when (switching.error(id, startedGen, captureGen, capturing, capturer === cam)) {
                        SwitchError.FAILED -> failed(letGo = true)
                        SwitchError.LET_GO -> letGo()
                        SwitchError.RESTART -> restart()
                        SwitchError.NONE -> Unit
                    }
                }
            }
        ops.run { cam.switchCamera(handler, other) }
    }

    /**
     * (GC #22027 item 2) The capture running again after Camera off and on while a switch failed: it may be on either
     * camera, so it stops, the capturer is let go and a fresh one opened (its facing read again), and the capture starts
     * on it. One that cannot be opened is the camera failing ([reopen]): black frames, off, and told.
     */
    private fun restart() {
        if (capturing) capturer?.let { c -> ops.run { c.stopCapture() } }
        capturing = false
        captureGen++
        letGo()
        reopen()
        apply()
    }

    /**
     * No frames: the camera and the black frames stop (video dropped or rejected), and the camera is let go, so that
     * nothing can start it again until a new camera track is made.
     */
    fun stop() {
        stopBlack()
        if (capturing) capturer?.let { c -> ops.run { c.stopCapture() } }
        capturing = false
        captureGen++ // an event of the capture stopped here is stale
        cameraTrack = false // (GC #22019) nothing reopens after a deliberate stop
        capturer?.let { c -> ops.run { c.dispose() } }
        capturer = null
    }

    /**
     * At the call's end: everything of the camera let go, after the capturer's own stop, on the camera's thread. Waits at
     * most [waitMs] for it: false when the camera is still stuck, and then its track, source and textures are left to the
     * process (disposing what a stuck capturer may still write into is worse), and the engine keeps its factory too.
     */
    fun close(waitMs: Long = CLOSE_WAIT_MS, after: () -> Unit = {}): Boolean {
        runCatching(::stop)
        runCatching { ticker.shutdownNow() }
        val done = ops.drain(waitMs)
        val track = videoTrack
        val src = source
        val helper = textures
        val rest = {
            for (step in listOf<() -> Unit>({ track?.dispose() }, { src?.dispose() }, { helper?.dispose() }, after)) {
                runCatching(step)
            }
        }
        // (review M2) Still stuck: the rest is let go behind the camera's own stop, on its thread, once it comes unstuck
        // (the helper's thread is what ends the stuck open, so it is never disposed before).
        if (done) rest() else ops.run(rest)
        ops.shutdown()
        return done
    }

    /**
     * A camera opened and initialised on [s], or null without one; (GC #22027 item 3) a capturer whose initialisation
     * throws is disposed, and its facing told only once it is ready.
     */
    private fun openInitialized(ctx: Context, helper: SurfaceTextureHelper, s: VideoSource): CameraVideoCapturer? {
        val made = open(ctx) ?: return null
        runCatching { made.initialize(helper, ctx, s.capturerObserver) }
            .onFailure { ops.run { made.dispose() } }
            .getOrThrow()
        onFacing(front)
        return made
    }

    private fun open(ctx: Context): CameraVideoCapturer? {
        val cameras = Camera2Enumerator(ctx)
        val name = cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) == front } ?: cameras.deviceNames.firstOrNull()
            ?: return null
        // The facing of the camera actually opened (a phone with a rear camera only is never mirrored).
        front = cameras.isFrontFacing(name)
        var made: CameraVideoCapturer? = null
        made = cameras.createCapturer(
            name,
            events {
                // The capture this event belongs to: the one running when it fired. Its own capture since stopped on
                // purpose (capturing false), or a newer one started, is not stopped by it (GC #21938 nit).
                val gen = captureGen
                post { if (capturer === made && capturing && gen == captureGen) failed() }
            },
        )
        return made
    }

    /** The camera stopped on its own: off (black frames, still encrypted) until the member turns it on again. */
    private fun failed(letGo: Boolean = false) {
        if (capturing) capturer?.let { c -> ops.run { c.stopCapture() } }
        capturing = false
        captureGen++
        wanted = false
        if (letGo) letGo()
        startBlack()
        onFailed()
    }

    private fun apply() {
        // (GC #22027 item 3) No camera (none found, or one that could not be opened again): black frames.
        val cam = capturer ?: return startBlack()
        if (wanted) {
            if (!capturing) {
                captureGen++
                val gen = captureGen
                // (review M1) The black frames go only once the start has run: one queued behind a stuck stop keeps them,
                // and one that throws, or has not run within the stack's open timeout, is the camera failing.
                ops.run {
                    val ok = runCatching { cam.startCapture(WIDTH, HEIGHT, FPS) }.isSuccess
                    post { if (gen == captureGen && capturer === cam) if (ok) started(gen) else failed() }
                }
                runCatching {
                    ticker.schedule(
                        { post { if (gen == captureGen && capturer === cam && startedGen != gen) failed() } },
                        START_WAIT_MS,
                        TimeUnit.MILLISECONDS,
                    )
                }
                capturing = true
                onFacing(front) // as it reopens (after a failed switch too)
            }
        } else {
            if (capturing) ops.run { cam.stopCapture() }
            capturing = false
            captureGen++ // an event of the capture stopped on purpose is stale
            startBlack()
        }
    }

    /** The capture of [gen] has started: its frames take the black frames' place. */
    private var startedGen = -1

    private fun started(gen: Int) {
        startedGen = gen
        stopBlack()
    }

    private fun startBlack() {
        if (blackFrames != null) return
        blackFrames = ticker.scheduleAtFixedRate({ post(::feedBlack) }, 0, BLACK_FRAME_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopBlack() {
        blackFrames?.cancel(false)
        blackFrames = null
    }

    /** One black frame (I420: luma 16, chroma 128) into the source, as the camera's would come. */
    private fun feedBlack() {
        val s = source ?: return
        val buffer = JavaI420Buffer.allocate(BLACK_WIDTH, BLACK_HEIGHT)
        fill(buffer.dataY, BLACK_LUMA)
        fill(buffer.dataU, NEUTRAL_CHROMA)
        fill(buffer.dataV, NEUTRAL_CHROMA)
        val frame = VideoFrame(buffer, 0, System.nanoTime())
        try {
            s.capturerObserver.onFrameCaptured(frame)
        } finally {
            frame.release()
        }
    }

    private fun fill(b: ByteBuffer, value: Byte) {
        val d = b.duplicate()
        while (d.hasRemaining()) d.put(value)
    }

    companion object {
        /** (GC #22278 item 5) How long the call's end waits for the camera's own stop before it goes on without it. */
        const val CLOSE_WAIT_MS = 2_000L

        /** (review M1) A start that has not run by then (the stack's own open timeout is 10 s) is the camera failing. */
        const val START_WAIT_MS = 12_000L

        /**
         * (GC #22019) Camera on, with the camera let go after a failed switch, opens it again: only for a live camera
         * track wanted on. Camera off never reopens it.
         */
        internal fun shouldReopen(live: Boolean, on: Boolean, cameraTrack: Boolean, hasCapturer: Boolean): Boolean =
            live && on && cameraTrack && !hasCapturer

        /** Whether the phone has a usable camera at all (the call buttons are hidden without one). */
        fun hasCamera(ctx: Context): Boolean = facings(ctx).isNotEmpty()

        /** The facings of the phone's cameras (front true, back false); empty without a usable camera. */
        private fun facings(ctx: Context): Set<Boolean> = runCatching {
            val cameras = Camera2Enumerator(ctx)
            cameras.deviceNames.map { cameras.isFrontFacing(it) }.toSet()
        }.getOrDefault(emptySet())

        /** The stack's camera events: an error, a disconnect (another app took it) or a freeze is [stopped]. */
        private fun events(stopped: () -> Unit) = object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(errorDescription: String?) = stopped()

            override fun onCameraDisconnected() = stopped()

            override fun onCameraFreezed(errorDescription: String?) = stopped()

            override fun onCameraOpening(cameraName: String?) = Unit

            override fun onFirstFrameAvailable() = Unit

            override fun onCameraClosed() = Unit
        }

        private const val TRACK_ID = "vettid-video"
        private const val WIDTH = 1280
        private const val HEIGHT = 720
        private const val FPS = 30

        /** Black frames while the camera is off: small, 15 a second (chosen). */
        private const val BLACK_WIDTH = 320
        private const val BLACK_HEIGHT = 240
        private const val BLACK_FRAME_MS = 66L
        const val BLACK_LUMA: Byte = 16
        const val NEUTRAL_CHROMA: Byte = -128
    }
}
