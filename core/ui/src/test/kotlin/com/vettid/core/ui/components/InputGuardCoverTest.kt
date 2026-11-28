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
}
