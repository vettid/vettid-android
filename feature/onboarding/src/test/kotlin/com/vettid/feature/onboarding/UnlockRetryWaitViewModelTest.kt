package com.vettid.feature.onboarding

import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.UnlockAttempt
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** (Owner a, #28177) A refused relay registration's `retry_after` on the unlock screen: counted down, advice only. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnlockRetryWaitViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val vault = FakeVault(AppPhase.Locked)

    /** (Owner a, #28177) A refused relay registration's wait is counted down, and Unlock stays usable meanwhile. */
    @Test
    fun aRefusedRegistrationCountsItsWaitDownAndHoldsNothing() = runTest {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 120)
        val vm = unlockOnTestClock(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        advanceTimeBy(1)
        val s = vm.uiState.value
        assertEquals(UnlockMessage.Failed(FailureKind.RETRY, "retry"), s.message)
        assertEquals(120L, s.retryWaitSeconds)
        assertEquals("nothing is held by the vault's advice", 0L, s.serviceWaitSeconds)
        assertTrue("Unlock was held for advice the vault doesn't enforce", s.pinAllowed)
        advanceTimeBy(60_000)
        assertEquals(60L, vm.uiState.value.retryWaitSeconds)
        vm.setPin("40281795")
        assertEquals("typing stopped the countdown", 60L, vm.uiState.value.retryWaitSeconds)
        assertTrue(vm.uiState.value.submitAllowed)
        vm.submit() // the member's own try before the end: sent, and the countdown goes at once
        runCurrent()
        assertEquals("a new attempt kept the old countdown", 0L, vm.uiState.value.retryWaitSeconds)
        advanceUntilIdle()
        assertEquals(2, vault.calls.count { it == "unlock" })
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
        assertEquals(AppPhase.Unlocked, vault.phase.value)
    }

    /** The countdown runs out by itself, and nothing retries meanwhile. */
    @Test
    fun aRefusedRegistrationsWaitRunsOutAndRetriesNothing() = runTest {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 5)
        val vm = unlockOnTestClock(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        advanceUntilIdle()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
        assertEquals(1, vault.calls.count { it == "unlock" })
    }
}
