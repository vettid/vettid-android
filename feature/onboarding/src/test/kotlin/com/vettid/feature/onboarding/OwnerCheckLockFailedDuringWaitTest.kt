package com.vettid.feature.onboarding

import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.OwnerCheckOutcome
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/**
 * ANDROID-PLAN 0.1.124 "A `vault.lock` that fails shows today's notice": a check answered with a backoff starts the wait, the
 * member's Lock vault fails during it, and the failure is the screen's message at once while the wait goes on counting down.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnerCheckLockFailedDuringWaitTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val vault = FakeVault(AppPhase.Unlocked)

    private val held = OwnerCheckView(OwnerCheckState.HELD, Instant.now().minusSeconds(60), 86_400, 2, hold = true, holdOffUntil = null)

    @Test
    fun aLockThatFailsDuringTheWaitIsTheMessageWhileTheWaitCountsOn() = runTest {
        vault.ownerCheck.value = held
        vault.checkResults.add(OwnerCheckOutcome.Backoff(120))
        val vm = OwnerCheckViewModel(vault, vault)
        vm.start(OwnerCheckMode.GATED)
        runCurrent()
        vm.setPin("40281795")
        vm.setPassword("correct horse")
        vm.submit()
        runCurrent()
        assertTrue("the backoff's wait runs", vm.uiState.value.waitSeconds > 0)

        vault.fail["lock"] = VaultFailure(FailureKind.NETWORK)
        vm.lockVault()
        runCurrent()
        val s = vm.uiState.value
        assertEquals(OwnerCheckMessage.Failed(FailureKind.NETWORK, null, null), s.message)
        val left = s.waitSeconds
        assertTrue("the wait is still running beside the failure", left > 0)

        advanceTimeBy(2_000)
        runCurrent()
        assertTrue("the wait counts on", vm.uiState.value.waitSeconds < left)
        assertEquals(OwnerCheckMessage.Failed(FailureKind.NETWORK, null, null), vm.uiState.value.message)
    }
}
