package com.vettid.app.calls

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** (C4, GC #21845 item 1) The camera's "in front" is the call screen seen: not under the app lock or the daily check. */
class CallScreenSeenTest {
    @Test
    fun theLockAndTheDailyCheckHideTheCallScreen() = runTest {
        val front = MutableStateFlow(false)
        val cover = MutableStateFlow(false)
        val gated = MutableStateFlow(false)
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { callScreenSeen(front, cover, gated).collect { seen += it } }
        runCurrent()
        front.value = true // back in front, no lock
        runCurrent()
        front.value = false // to the background; the lock's timeout passes there: the cover is up before the return
        runCurrent()
        cover.value = true
        runCurrent()
        front.value = true // the return: only the lock screen shows, never "seen" for a moment
        runCurrent()
        assertEquals("not seen under the lock", false, seen.last())
        cover.value = false // unlocked
        runCurrent()
        gated.value = true // the daily check is due
        runCurrent()
        assertEquals(listOf(false, true, false, true, false), seen)
    }
}
