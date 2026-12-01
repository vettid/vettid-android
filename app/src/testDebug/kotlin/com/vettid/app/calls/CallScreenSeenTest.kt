package com.vettid.app.calls

import com.vettid.core.data.lock.AppLockState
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
        val lock = MutableStateFlow(AppLockState.DISABLED)
        val gated = MutableStateFlow(false)
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { callScreenSeen(front, lock, gated).collect { seen += it } }
        runCurrent()
        front.value = true // back in front, no lock
        runCurrent()
        lock.value = AppLockState.LOCKED // returned past the lock's timeout: only the lock screen shows
        runCurrent()
        lock.value = AppLockState.UNLOCKED
        runCurrent()
        gated.value = true // the daily check is due
        runCurrent()
        gated.value = false
        runCurrent()
        lock.value = AppLockState.PENDING // not known yet: covered (fails closed)
        runCurrent()
        assertEquals(listOf(false, true, false, true, false, true, false), seen)
    }
}
