package com.vettid.core.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** (C4, GC #22003) One camera switch at a time; only its own running capture's failure is a camera failure. */
class CameraSwitchTest {
    private var now = 0L
    private val s = CameraSwitch({ now })

    /** A double tap: the second switch does not start, and the stack's "already in progress" stops nothing. */
    @Test
    fun aSecondSwitchWhileOneRunsDoesNothing() {
        val first = s.begin()
        assertNotEquals(CameraSwitch.NONE, first)
        assertEquals("a second tap while one runs", CameraSwitch.NONE, s.begin())
        s.done(first)
        assertNotEquals("after the first ends, a new one may start", CameraSwitch.NONE, s.begin())
    }

    @Test
    fun aSwitchFailingForItsRunningCaptureIsTheCameraFailing() {
        val id = s.begin()
        assertEquals(SwitchError.FAILED, s.error(id, startedGen = 4, captureGen = 4, capturing = true, same = true))
        assertFalse("it ended the switch", s.switching)
    }

    /** Stale errors are no failure: another capturer, the camera off, Camera off and on meanwhile. */
    @Test
    fun staleErrors() {
        assertEquals("a capturer let go since", SwitchError.NONE, s.error(s.begin(), 4, 4, capturing = true, same = false))
        assertEquals("its capture stopped: let go", SwitchError.LET_GO, s.error(s.begin(), 4, 5, capturing = false, same = true))
        assertEquals("stopped, same capture", SwitchError.LET_GO, s.error(s.begin(), 4, 4, capturing = false, same = true))
        // (GC #22027 item 2) Camera off and on during the switch: the capture restarted, on either camera.
        assertEquals("restarted", SwitchError.RESTART, s.error(s.begin(), 4, 6, capturing = true, same = true))
        assertFalse(s.switching)
    }

    /** (GC #22021 item 1) A switch never answered holds the next back for the timeout only; its late answer ends nothing. */
    @Test
    fun aSwitchNeverAnsweredTimesOut() {
        val old = s.begin()
        now = CameraSwitch.TIMEOUT_MS - 1
        assertEquals("still running", CameraSwitch.NONE, s.begin())
        assertTrue(s.switching)
        now = CameraSwitch.TIMEOUT_MS
        assertFalse(s.switching)
        val next = s.begin()
        assertNotEquals(CameraSwitch.NONE, next)
        s.done(old)
        assertTrue("the old one's late answer does not end the new one", s.switching)
        assertEquals("nor its late error, on the same capture", SwitchError.NONE, s.error(old, 4, 4, capturing = true, same = true))
        assertTrue(s.switching)
        s.done(next)
        assertFalse(s.switching)
    }

    /** (GC #22019) Camera on reopens a camera let go; Camera off never does, nor a voice track or one still held. */
    @Test
    fun onlyCameraOnReopens() {
        assertTrue(CallCamera.shouldReopen(live = true, on = true, cameraTrack = true, hasCapturer = false))
        assertFalse("Camera off", CallCamera.shouldReopen(live = true, on = false, cameraTrack = true, hasCapturer = false))
        assertFalse("not live", CallCamera.shouldReopen(live = false, on = true, cameraTrack = true, hasCapturer = false))
        assertFalse("not a camera track", CallCamera.shouldReopen(live = true, on = true, cameraTrack = false, hasCapturer = false))
        assertFalse("still held", CallCamera.shouldReopen(live = true, on = true, cameraTrack = true, hasCapturer = true))
    }
}

