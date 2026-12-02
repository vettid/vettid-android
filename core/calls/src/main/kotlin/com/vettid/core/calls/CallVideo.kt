package com.vettid.core.calls

import android.content.Context
import android.view.View
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * (C4, ANDROID-PLAN 0.1.148 "What the member sees") The call's two pictures, for the call screen: the other side's
 * video and this phone's own camera (the self-view). The engine feeds each into its slot; the screen asks for a view of
 * one and releases it when it goes. The media stack's types stay in this module: the screen gets plain views.
 *
 * Frames are only passed on to the view in front, never kept.
 */
object CallVideo {
    enum class Picture { SELF, REMOTE }

    internal class Slot : VideoSink {
        @Volatile
        var target: VideoSink? = null

        override fun onFrame(frame: VideoFrame) {
            target?.onFrame(frame)
        }
    }

    internal val self = Slot()
    internal val remote = Slot()

    private fun slot(which: Picture) = if (which == Picture.SELF) self else remote

    /**
     * A view of [which], drawn in the calls' own EGL context, until [release]. With no media stack in the process yet
     * (no call has started), a blank view.
     */
    fun view(context: Context, which: Picture): View {
        val stack = SharedStack.existing() ?: return View(context)
        return SurfaceViewRenderer(context).apply {
            // (GC #21845 item 7) The picture itself is secure, whatever the window flag's timing.
            setSecure(true)
            init(stack.egl.eglBaseContext, null)
            setEnableHardwareScaler(true)
            if (which == Picture.SELF) {
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                // The small self-view is drawn over the other side's.
                setZOrderMediaOverlay(true)
            } else {
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            }
            slot(which).target = this
        }
    }

    /** The self-view mirrors the front camera (chosen; not in the spec), not the rear one. */
    fun mirror(view: View, on: Boolean) {
        (view as? SurfaceViewRenderer)?.setMirror(on)
    }

    /** The view is gone: no frame goes to it any more, and its surface is released. */
    fun release(view: View, which: Picture) {
        val renderer = view as? SurfaceViewRenderer ?: return
        val s = slot(which)
        if (s.target === renderer) s.target = null
        renderer.release()
    }
}
