package com.vettid.core.calls

import android.content.Context
import android.os.SystemClock

/**
 * (C4, VAULT-MESSAGING 0.98.0 "Video frames") The video source of a call: the member's camera, or the stack's black
 * frames while the camera is off (the track stays enabled and its frames are encrypted as the camera's: a cryptor is
 * never disabled, and no signal tells the other side, owner decision GC #21162). Its state is kept on the engine's
 * worker ([post] puts the black frames' ticks and the camera's answers there); the capturer's own calls run in order on
 * the camera's thread ([CameraOps]), so the worker never waits on the camera. The camera starts only when [track] is
 * asked for with `camera` (the member's own choice) and the member wants it; never by itself.
 */
internal class CallCamera<T : CameraTrack>(
    private val stack: CameraStack<T>,
    private val post: (() -> Unit) -> Unit,
    /** (GC #21845 item 4) The camera opened faces the member ([Boolean] true) or away: told at each open and switch. */
    private val onFacing: (Boolean) -> Unit = {},
    /** (GC #21845 item 4) The camera stopped on its own (an error, taken by another app, frozen): it is off now. */
    private val onFailed: () -> Unit = {},
    /** (GC #22278 item 5) The capturer's calls, in order, never on the engine's worker. */
    private val ops: CameraOps = CameraOps(),
    private val ticker: CameraTicker = ThreadTicker(),
) {
    private var source: CameraSource? = null
    private var videoTrack: T? = null
    private var capturer: CameraCapturer? = null
    private var capturing = false
    /** The machine's word (off until it says on): an add's offer, a hold or the background never capture. */
    private var wanted = false

    /** The decrypt hold (GC #21795): a track made while it holds starts disabled. */
    private var held = false
    private var front = true

    /** Cancels the black frames' ticks while they run. */
    private var blackFrames: (() -> Unit)? = null

    /** A new video track: with [camera] the member's camera (or black frames while it is off), else no frames at all. */
    fun track(camera: Boolean): T {
        stop()
        // After the old capturer's stop and dispose (queued by stop()): it may still be writing into this source.
        val oldTrack = videoTrack
        val oldSource = source
        ops.run {
            oldTrack?.dispose()
            oldSource?.dispose()
        }
        val s = stack.createSource()
        source = s
        cameraTrack = camera
        if (camera) capturer = openInitialized(s)
        // The hold may come before the track (GC #21795); the member's own picture goes to the self-view.
        return stack.createTrack(s, enabled = !held, selfView = camera).also {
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
        facingsSeen ?: stack.facings().takeIf { it.isNotEmpty() }?.also { facingsSeen = it } ?: emptySet()

    /** (GC #22003) One switch at a time, judged against its capture. */
    private val switching = CameraSwitch(SystemClock::elapsedRealtime)

    /** The current track is a camera track: Camera on (re)opens the camera if it was let go. */
    private var cameraTrack = false

    /**
     * Bumped at each start and stop of capture, before the stop is queued: a camera event from another capture is stale
     * (GC #21900, #21938), and so is a start still queued on the camera's thread, which then does not run.
     */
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
        val s = source
        if (s != null) capturer = runCatching { openInitialized(s) }.getOrNull()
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
    @Suppress("ReturnCount") // no camera, not running, no camera the other way, one running
    fun switch(done: (Boolean) -> Unit) {
        val cam = capturer ?: return
        if (!capturing) return
        // (GC #21900 item 2) The first camera facing the other way: the stack's own switch cycles through every camera
        // (a second rear one included), so a tap could seem to do nothing.
        val other = stack.otherCamera(front) ?: return
        val id = switching.begin()
        if (id == CameraSwitch.NONE) return
        val startedGen = captureGen
        ops.run {
            cam.switchCamera(
                other,
                done = { isFrontCamera ->
                    post {
                        switching.done(id)
                        // (GC #22021 item 2) Only for the capturer in use: one let go since says nothing of the camera now.
                        if (capturer === cam) {
                            front = isFrontCamera
                            done(isFrontCamera)
                        }
                    }
                },
                // (GC #21981, #22003) A switch that fails for its own running capture is the camera failing: its capture
                // stopped, off, and told; the capturer is let go (it may be left on the other camera), and Camera on
                // opens it fresh. A stale error is no failure ([CameraSwitch.error]).
                error = {
                    post {
                        when (switching.error(id, startedGen, captureGen, capturing, capturer === cam)) {
                            SwitchError.FAILED -> failed(letGo = true)
                            SwitchError.LET_GO -> letGo()
                            SwitchError.RESTART -> restart()
                            SwitchError.NONE -> Unit
                        }
                    }
                },
            )
        }
    }

    /**
     * (GC #22027 item 2) The capture running again after Camera off and on while a switch failed: it may be on either
     * camera, so it stops, the capturer is let go and a fresh one opened (its facing read again), and the capture starts
     * on it. One that cannot be opened is the camera failing ([reopen]): black frames, off, and told.
     */
    private fun restart() {
        capturer?.frames(false)
        captureGen++
        if (capturing) capturer?.let { c -> ops.run { c.stopCapture() } }
        capturing = false
        letGo()
        reopen()
        apply()
    }

    /**
     * No frames: the camera and the black frames stop (video dropped or rejected), and the camera is let go, so that
     * nothing can start it again until a new camera track is made.
     */
    fun stop() {
        capturer?.frames(false) // its frames stop now, whatever the camera's thread is doing
        stopBlack()
        captureGen++ // an event of the capture stopped here is stale, and a start still queued does not run
        if (capturing) capturer?.let { c -> ops.run { c.stopCapture() } }
        capturing = false
        cameraTrack = false // (GC #22019) nothing reopens after a deliberate stop
        capturer?.let { c -> ops.run { c.dispose() } }
        capturer = null
    }

    /**
     * At the call's end: everything of the camera let go, after the capturer's own stop, on the camera's thread. Waits at
     * most [waitMs] for it: false when the camera is still stuck, and then its track, source and textures are let go
     * behind the camera's stop, on its thread, once it comes unstuck, and [after] with them (disposing what a stuck
     * capturer may still write into is worse).
     */
    fun close(waitMs: Long = CLOSE_WAIT_MS, after: () -> Unit = {}): Boolean {
        runCatching(::stop)
        runCatching { ticker.shutdownNow() }
        val done = ops.drain(waitMs)
        val track = videoTrack
        val src = source
        val rest = {
            for (step in listOf<() -> Unit>({ track?.dispose() }, { src?.dispose() }, stack::disposeTextures, after)) {
                runCatching(step)
            }
        }
        // Still stuck: the rest is let go behind the camera's own stop, on its thread, once it comes unstuck (the
        // textures' thread is what ends the stuck open, so they are never disposed before).
        if (done) rest() else ops.run(rest)
        ops.shutdown()
        return done
    }

    /**
     * A camera opened and initialised on [s], or null without one; (GC #22027 item 3) a capturer whose initialisation
     * throws is disposed, and its facing told only once it is ready.
     */
    private fun openInitialized(s: CameraSource): CameraCapturer? {
        var made: CameraCapturer? = null
        val opened = stack.open(front, s) {
            // The capture this event belongs to: the one running when it fired. Its own capture since stopped on
            // purpose (capturing false), or a newer one started, is not stopped by it (GC #21938 nit).
            val gen = captureGen
            post { if (capturer === made && capturing && gen == captureGen) failed() }
        } ?: return null
        made = opened.capturer
        // The facing of the camera actually opened (a phone with a rear camera only is never mirrored).
        front = opened.front
        runCatching { opened.capturer.initialize() }
            .onFailure { ops.run { opened.capturer.dispose() } }
            .getOrThrow()
        onFacing(front)
        return opened.capturer
    }

    /** The camera stopped on its own: off (black frames, still encrypted) until the member turns it on again. */
    private fun failed(letGo: Boolean = false) {
        capturer?.frames(false)
        captureGen++
        if (capturing) capturer?.let { c -> ops.run { c.stopCapture() } }
        capturing = false
        wanted = false
        if (letGo) letGo()
        startBlack()
        onFailed()
    }

    private fun apply() {
        // (GC #22027 item 3) No camera (none found, or one that could not be opened again): black frames.
        val cam = capturer ?: return startBlack()
        if (wanted) {
            if (!capturing) start(cam)
        } else {
            // Its frames stop now: a start that already ran on the camera's thread may still open the camera before the
            // stop queued behind it runs.
            cam.frames(false)
            captureGen++ // an event of the capture stopped on purpose is stale, and a start still queued does not run
            if (capturing) ops.run { cam.stopCapture() }
            capturing = false
            startBlack()
        }
    }

    /**
     * The capture of [cam] started. The black frames go only once the start has run: one queued behind a stuck stop keeps
     * them, and one that throws, or has not run within the stack's open timeout, is the camera failing. A start that a
     * stop, a failure or the call's end has overtaken while it waited does not run: the camera stays shut.
     */
    private fun start(cam: CameraCapturer) {
        captureGen++
        val gen = captureGen
        // Opened here on the worker, never in the op below: there it would come after the op's own generation check, and
        // a Camera off decided in between would shut the gate before it opened, letting the camera's frames through.
        cam.frames(true)
        ops.run {
            if (gen != captureGen) return@run
            val ok = runCatching { cam.startCapture(WIDTH, HEIGHT, FPS) }.isSuccess
            post { if (gen == captureGen && capturer === cam) if (ok) started(gen) else failed() }
        }
        runCatching {
            ticker.after(START_WAIT_MS) {
                post { if (gen == captureGen && capturer === cam && startedGen != gen) failed() }
            }
        }
        capturing = true
        onFacing(front) // as it reopens (after a failed switch too)
    }

    /** The capture of [gen] has started: its frames take the black frames' place. */
    private var startedGen = -1

    private fun started(gen: Int) {
        startedGen = gen
        stopBlack()
    }

    private fun startBlack() {
        if (blackFrames != null) return
        blackFrames = ticker.every(BLACK_FRAME_MS) { post(::feedBlack) }
    }

    private fun stopBlack() {
        blackFrames?.invoke()
        blackFrames = null
    }

    /** One black frame into the source, as the camera's would come. */
    private fun feedBlack() {
        source?.feedBlack()
    }

    companion object {
        /** (GC #22278 item 5) How long the call's end waits for the camera's own stop before it goes on without it. */
        const val CLOSE_WAIT_MS = 2_000L

        /** A start that has not run by then (the stack's own open timeout is 10 s) is the camera failing. */
        const val START_WAIT_MS = 12_000L

        /**
         * (GC #22019) Camera on, with the camera let go after a failed switch, opens it again: only for a live camera
         * track wanted on. Camera off never reopens it.
         */
        internal fun shouldReopen(live: Boolean, on: Boolean, cameraTrack: Boolean, hasCapturer: Boolean): Boolean =
            live && on && cameraTrack && !hasCapturer

        /** Whether the phone has a usable camera at all (the call buttons are hidden without one). */
        fun hasCamera(ctx: Context): Boolean = WebRtcCameraStack.facings(ctx).isNotEmpty()

        private const val WIDTH = 1280
        private const val HEIGHT = 720
        private const val FPS = 30

        /** Black frames while the camera is off: 15 a second (chosen). */
        private const val BLACK_FRAME_MS = 66L
        const val BLACK_LUMA: Byte = 16
        const val NEUTRAL_CHROMA: Byte = -128
    }
}
