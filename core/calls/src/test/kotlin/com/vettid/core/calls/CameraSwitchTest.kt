package com.vettid.core.calls

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** (C4, GC #22003) One camera switch at a time; only its own running capture's failure is a camera failure. */
class CameraSwitchTest {
    /** A double tap: the second switch does not start, and the stack's "already in progress" stops nothing. */
    @Test
    fun aSecondSwitchWhileOneRunsDoesNothing() {
        val s = CameraSwitch()
        assertTrue(s.begin(captureGen = 1))
        assertFalse("a second tap while one runs", s.begin(captureGen = 1))
        s.done()
        assertTrue("after the first ends, a new one may start", s.begin(captureGen = 1))
    }

    @Test
    fun aSwitchFailingForItsRunningCaptureIsTheCameraFailing() {
        val s = CameraSwitch()
        s.begin(captureGen = 4)
        assertTrue(s.error(captureGen = 4, capturing = true))
        assertFalse("it ended the switch", s.switching)
    }

    /** A real failure, then Camera off and on: the old switch's late error does not stop the new capture. */
    @Test
    fun aStaleErrorStopsNothing() {
        val s = CameraSwitch()
        s.begin(captureGen = 4)
        assertFalse("another capture runs now", s.error(captureGen = 6, capturing = true))
        s.begin(captureGen = 6)
        assertFalse("its capture stopped", s.error(captureGen = 6, capturing = false))
        assertFalse("no switch of ours running", CameraSwitch().error(captureGen = 6, capturing = true))
    }
}
