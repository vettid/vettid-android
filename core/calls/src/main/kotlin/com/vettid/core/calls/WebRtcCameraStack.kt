package com.vettid.core.calls

import android.content.Context
import org.webrtc.Camera2Enumerator
import org.webrtc.CapturerObserver
import org.webrtc.CameraVideoCapturer
import org.webrtc.EglBase
import org.webrtc.JavaI420Buffer
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** [CameraStack] on libwebrtc: [factory]'s sources and tracks, and the phone's cameras ([context], [egl]; null: no video). */
internal class WebRtcCameraStack(
    private val factory: PeerConnectionFactory,
    private val context: Context?,
    private val egl: EglBase?,
) : CameraStack<WebRtcCameraStack.Track> {
    private var textures: SurfaceTextureHelper? = null

    /** A video track of the stack, as the engine adds it to its peer connection. */
    class Track(val video: VideoTrack) : CameraTrack {
        override fun setEnabled(enabled: Boolean) {
            video.setEnabled(enabled)
        }

        override fun dispose() = video.dispose()
    }

    private class Source(val video: VideoSource) : CameraSource {
        /** I420: luma 16, chroma 128. */
        override fun feedBlack() {
            val buffer = JavaI420Buffer.allocate(BLACK_WIDTH, BLACK_HEIGHT)
            fill(buffer.dataY, CallCamera.BLACK_LUMA)
            fill(buffer.dataU, CallCamera.NEUTRAL_CHROMA)
            fill(buffer.dataV, CallCamera.NEUTRAL_CHROMA)
            val frame = VideoFrame(buffer, 0, System.nanoTime())
            try {
                video.capturerObserver.onFrameCaptured(frame)
            } finally {
                frame.release()
            }
        }

        override fun dispose() = video.dispose()

        private fun fill(b: ByteBuffer, value: Byte) {
            val d = b.duplicate()
            while (d.hasRemaining()) d.put(value)
        }
    }

    private class Capturer(
        private val capturer: CameraVideoCapturer,
        private val helper: SurfaceTextureHelper,
        private val context: Context,
        private val source: VideoSource,
    ) : CameraCapturer {
        private val passing = AtomicBoolean(false)

        override fun initialize() = capturer.initialize(helper, context, Gated(source.capturerObserver, passing))

        override fun frames(open: Boolean) = passing.set(open)

        override fun startCapture(width: Int, height: Int, fps: Int) = capturer.startCapture(width, height, fps)

        override fun stopCapture() = capturer.stopCapture()

        override fun dispose() = capturer.dispose()

        override fun switchCamera(name: String, done: (Boolean) -> Unit, error: (String?) -> Unit) {
            val handler = object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) = done(isFrontCamera)

                override fun onCameraSwitchError(errorDescription: String?) = error(errorDescription)
            }
            capturer.switchCamera(handler, name)
        }
    }

    /** The source's observer as the camera writes into it: its frames only while [passing]; the rest always. */
    internal class Gated(private val observer: CapturerObserver, private val passing: AtomicBoolean) : CapturerObserver {
        override fun onCapturerStarted(success: Boolean) = observer.onCapturerStarted(success)

        override fun onCapturerStopped() = observer.onCapturerStopped()

        override fun onFrameCaptured(frame: VideoFrame) {
            if (passing.get()) observer.onFrameCaptured(frame)
        }
    }

    override fun createSource(): CameraSource = Source(factory.createVideoSource(false))

    // Only this stack's own sources come back here.
    override fun createTrack(source: CameraSource, enabled: Boolean, selfView: Boolean): Track {
        val track = factory.createVideoTrack(TRACK_ID, (source as Source).video)
        track.setEnabled(enabled)
        // The member's own picture, to the call screen's self-view (shown only while the camera is on).
        if (selfView) track.addSink(CallVideo.self)
        return Track(track)
    }

    override fun facings(): Set<Boolean> = context?.let { facings(it) } ?: emptySet()

    override fun otherCamera(front: Boolean): String? {
        val ctx = context ?: return null
        val cameras = Camera2Enumerator(ctx)
        return runCatching { cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) != front } }.getOrNull()
    }

    override fun open(front: Boolean, source: CameraSource, onStopped: () -> Unit): OpenedCamera? {
        val ctx = checkNotNull(context) { "no video here" }
        val eglContext = checkNotNull(egl) { "no video here" }.eglBaseContext
        val helper = textures ?: SurfaceTextureHelper.create("vettid-camera", eglContext).also { textures = it }
        val cameras = Camera2Enumerator(ctx)
        val name = cameras.deviceNames.firstOrNull { cameras.isFrontFacing(it) == front } ?: cameras.deviceNames.firstOrNull()
            ?: return null
        // The facing of the camera actually opened (a phone with a rear camera only is never mirrored).
        val facing = cameras.isFrontFacing(name)
        val made = cameras.createCapturer(name, events(onStopped))
        return OpenedCamera(Capturer(made, helper, ctx, (source as Source).video), facing)
    }

    override fun disposeTextures() {
        textures?.dispose()
        textures = null
    }

    companion object {
        /** The facings of the phone's cameras (front true, back false); empty without a usable camera. */
        fun facings(ctx: Context): Set<Boolean> = runCatching {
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

        /** Black frames while the camera is off: small (chosen). */
        private const val BLACK_WIDTH = 320
        private const val BLACK_HEIGHT = 240
    }
}
