package com.vettid.core.calls

import android.content.Context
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
    private var blackFrames: ScheduledFuture<*>? = null

    /** A new video track: with [camera] the member's camera (or black frames while it is off), else no frames at all. */
    fun track(camera: Boolean): VideoTrack {
        stop()
        videoTrack?.dispose()
        source?.dispose()
        val s = factory.createVideoSource(false)
        source = s
        if (camera) {
            val ctx = checkNotNull(context) { "no video here" }
            val eglContext = checkNotNull(egl) { "no video here" }.eglBaseContext
            val helper = textures ?: SurfaceTextureHelper.create("vettid-camera", eglContext).also { textures = it }
            capturer = open(ctx)?.also { it.initialize(helper, ctx, s.capturerObserver) }
        }
        return factory.createVideoTrack(TRACK_ID, s).also {
            it.setEnabled(!held) // the hold may come before the track (GC #21795)
            // The member's own picture, to the call screen's self-view (shown only while the camera is on).
            if (camera) it.addSink(CallVideo.self)
            videoTrack = it
            if (camera) apply()
        }
    }

    /** Whether the phone has a camera this call can use: without one the engine offers and takes no video. */
    val available: Boolean by lazy {
        context?.let { runCatching { Camera2Enumerator(it).deviceNames.isNotEmpty() }.getOrDefault(false) } ?: false
    }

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
        if (active && videoTrack != null && capturer != null) apply()
    }

    /**
     * The other camera, only while capturing (the screen offers it only then; the stack refuses a switch of a camera
     * that is not running). [done] is told the camera in use once the stack has switched; a failure (one camera, a
     * switch already going) changes nothing.
     */
    fun switch(done: (Boolean) -> Unit) {
        val cam = capturer ?: return
        if (!capturing) return
        cam.switchCamera(
            object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) = post {
                    front = isFrontCamera
                    done(isFrontCamera)
                }

                override fun onCameraSwitchError(errorDescription: String?) = Unit
            },
        )
    }

    /**
     * No frames: the camera and the black frames stop (video dropped or rejected), and the camera is let go, so that
     * nothing can start it again until a new camera track is made.
     */
    fun stop() {
        stopBlack()
        if (capturing) runCatching { capturer?.stopCapture() }
        capturing = false
        runCatching { capturer?.dispose() }
        capturer = null
    }

    /** At the call's end: everything of the camera let go. */
    fun close() {
        for (step in listOf<() -> Unit>(
            ::stop,
            { videoTrack?.dispose() },
            { source?.dispose() },
            { textures?.dispose() },
            { ticker.shutdownNow() },
        )) {
            runCatching(step)
        }
    }

    private fun open(ctx: Context): CameraVideoCapturer? {
        val cameras = Camera2Enumerator(ctx)
        val name = cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) == front } ?: cameras.deviceNames.firstOrNull()
        return name?.let { cameras.createCapturer(it, null) }
    }

    private fun apply() {
        val cam = capturer ?: return
        if (wanted) {
            stopBlack()
            if (!capturing) {
                cam.startCapture(WIDTH, HEIGHT, FPS)
                capturing = true
            }
        } else {
            if (capturing) runCatching { cam.stopCapture() }
            capturing = false
            startBlack()
        }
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

    private companion object {
        const val TRACK_ID = "vettid-video"
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val FPS = 30

        /** Black frames while the camera is off: small, 15 a second (chosen). */
        const val BLACK_WIDTH = 320
        const val BLACK_HEIGHT = 240
        const val BLACK_FRAME_MS = 66L
        const val BLACK_LUMA: Byte = 16
        const val NEUTRAL_CHROMA: Byte = -128
    }
}
