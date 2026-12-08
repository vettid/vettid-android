package com.vettid.core.calls

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What [CallCamera] needs of the media stack: a video source and its track, the phone's cameras and their capturers.
 * Kept apart from the stack ([WebRtcCameraStack]) so that the camera's own rules are tested on the JVM.
 */
internal interface CameraStack<T : CameraTrack> {
    /** A new video source, fed by a capturer or by [CameraSource.feedBlack]. */
    fun createSource(): CameraSource

    /** A new track of [source] (one of this stack's), [enabled] or not; [selfView]: its frames go to the self-view too. */
    fun createTrack(source: CameraSource, enabled: Boolean, selfView: Boolean): T

    /** The facings of the phone's cameras (front true, back false); empty without a usable camera. */
    fun facings(): Set<Boolean>

    /** The first camera facing the other way from [front], or null. */
    fun otherCamera(front: Boolean): String?

    /**
     * A capturer (not initialised yet) of the first camera facing [front], or of any camera; null without one. It writes
     * into [source]; [onStopped] is told when the camera stops on its own (an error, a disconnect, a freeze). Throws
     * where the stack has no video.
     */
    fun open(front: Boolean, source: CameraSource, onStopped: () -> Unit): OpenedCamera?

    /** The textures the capturers wrote into (none made: nothing). */
    fun disposeTextures()
}

/** A capturer [CameraStack.open] made, and whether its camera faces the member. */
internal class OpenedCamera(val capturer: CameraCapturer, val front: Boolean)

/** A video source. */
internal interface CameraSource {
    /** One black frame into the source, as the camera's would come. */
    fun feedBlack()

    fun dispose()
}

/** A video track. */
internal interface CameraTrack {
    fun setEnabled(enabled: Boolean)

    fun dispose()
}

/** The capturer's own calls. All but [initialize] are made on the camera's thread ([CameraOps]). */
internal interface CameraCapturer {
    fun initialize()

    /**
     * Whether the camera's frames reach the source: shut until opened, and shut from any thread without waiting for the
     * camera's thread, whatever it is doing (a start already running there, a stop queued behind it): no frame after the
     * one it may be handing over at that moment. The source's own frames ([CameraSource.feedBlack]) never go through it.
     */
    fun frames(open: Boolean)

    fun startCapture(width: Int, height: Int, fps: Int)

    fun stopCapture()

    fun dispose()

    /** To camera [name]; [done] is told the facing once switched, [error] a failure. */
    fun switchCamera(name: String, done: (Boolean) -> Unit, error: (String?) -> Unit)
}

/** The camera's timers: the black frames' ticks and the start's deadline. */
internal interface CameraTicker {
    /** [task] now and every [periodMs]; the answer cancels it. */
    fun every(periodMs: Long, task: () -> Unit): () -> Unit

    /** [task] once, in [delayMs]. */
    fun after(delayMs: Long, task: () -> Unit)

    /** No more ticks. */
    fun shutdownNow()
}

/** [CameraTicker] on a thread of its own. */
internal class ThreadTicker : CameraTicker {
    private val exec = Executors.newSingleThreadScheduledExecutor { Thread(it, "vettid-call-black-frames") }

    override fun every(periodMs: Long, task: () -> Unit): () -> Unit {
        val future = exec.scheduleAtFixedRate(task, 0, periodMs, TimeUnit.MILLISECONDS)
        return { future.cancel(false) }
    }

    override fun after(delayMs: Long, task: () -> Unit) {
        exec.schedule(task, delayMs, TimeUnit.MILLISECONDS)
    }

    override fun shutdownNow() {
        exec.shutdownNow()
    }
}
