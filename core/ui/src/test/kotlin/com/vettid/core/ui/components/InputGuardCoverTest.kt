package com.vettid.core.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** (#17918) While the check covers, a secret that registers its wipe is wiped at once (a window that ran after the wait). */
class InputGuardCoverTest {
    @Test
    fun aWiperRegisteredWhileCoveringIsCalledAtOnce() {
        val guard = InputGuard()
        var wiped = 0
        guard.cover()
        assertTrue(guard.covering)
        guard.addWiper { wiped++ }
        assertEquals(1, wiped)
    }

    @Test
    fun aWiperRegisteredOutsideTheCoverWaitsForIt() {
        val guard = InputGuard()
        var wiped = 0
        guard.addWiper { wiped++ }
        assertEquals(0, wiped)
        guard.cover()
        assertEquals(1, wiped)
        guard.uncover()
        assertFalse(guard.covering)
        guard.addWiper { wiped++ }
        assertEquals(1, wiped)
    }

    @Test
    fun aWindowIsOpeningUntilItsContentRan() {
        val guard = InputGuard()
        val report = WindowReport(guard)
        report.opening()
        report.opening()
        assertTrue(guard.windowsOpening)
        report.ready()
        assertFalse(guard.windowsOpening)
        report.ready()
        assertFalse(guard.windowsOpening)
    }

    /** (#17918) Two windows opening: the check waits for both, and one window's second report does not end the other's. */
    @Test
    fun twoWindowsAreCountedApart() {
        val guard = InputGuard()
        val a = WindowReport(guard)
        val b = WindowReport(guard)
        a.opening()
        b.opening()
        a.ready()
        a.ready()
        assertTrue("b still opening", guard.windowsOpening)
        b.ready()
        assertFalse(guard.windowsOpening)
    }
}
