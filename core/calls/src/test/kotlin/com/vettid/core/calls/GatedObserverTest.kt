package com.vettid.core.calls

import org.junit.Assert.assertEquals
import org.junit.Test
import org.webrtc.CapturerObserver
import org.webrtc.VideoFrame
import java.util.concurrent.atomic.AtomicBoolean

/** The media stack's side of the camera's frame gate: the camera's frames pass only while it is open; the rest always. */
class GatedObserverTest {
    private val events = mutableListOf<String>()
    private val observer = object : CapturerObserver {
        override fun onCapturerStarted(success: Boolean) {
            events += "started $success"
        }

        override fun onCapturerStopped() {
            events += "stopped"
        }

        override fun onFrameCaptured(frame: VideoFrame) {
            events += "frame"
        }
    }
    private val passing = AtomicBoolean(false)
    private val gated = WebRtcCameraStack.Gated(observer, passing)

    private fun frame() = VideoFrame(FakeBuffer(), 0, 0L)

    @Test
    fun framesPassOnlyWhileOpen() {
        gated.onFrameCaptured(frame())
        assertEquals("shut: dropped", emptyList<String>(), events)
        passing.set(true)
        gated.onFrameCaptured(frame())
        assertEquals("open: passed", listOf("frame"), events)
        passing.set(false)
        gated.onFrameCaptured(frame())
        assertEquals("shut again: dropped", listOf("frame"), events)
    }

    @Test
    fun theCapturersEventsPassEitherWay() {
        for (open in listOf(false, true)) {
            events.clear()
            passing.set(open)
            gated.onCapturerStarted(true)
            gated.onCapturerStopped()
            assertEquals("open $open", listOf("started true", "stopped"), events)
        }
    }

    private class FakeBuffer : VideoFrame.Buffer {
        override fun getWidth() = 2

        override fun getHeight() = 2

        override fun toI420(): VideoFrame.I420Buffer = error("not used")

        override fun retain() = Unit

        override fun release() = Unit

        override fun cropAndScale(cropX: Int, cropY: Int, cropW: Int, cropH: Int, scaleW: Int, scaleH: Int): VideoFrame.Buffer =
            error("not used")
    }
}
