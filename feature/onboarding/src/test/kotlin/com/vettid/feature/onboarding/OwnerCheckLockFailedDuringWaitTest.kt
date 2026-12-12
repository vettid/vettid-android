package com.vettid.feature.onboarding

import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.OwnerCheckOutcome
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.VaultProbe
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private val network = OwnerCheckMessage.Failed(FailureKind.NETWORK, null, null)

    /** The gated screen with one check sent and answered with [answer]. */
    private fun TestScope.checked(answer: OwnerCheckOutcome, failures: Int = 2): OwnerCheckViewModel {
        vault.ownerCheck.value = held.copy(failures = failures)
        vault.checkResults.add(answer)
        val vm = OwnerCheckViewModel(vault, vault)
        vm.start(OwnerCheckMode.GATED)
        runCurrent()
        vm.setPin("40281795")
        vm.setPassword("correct horse")
        vm.submit()
        runCurrent()
        return vm
    }

    /** Each failed Lock vault counts (the screen brings each into view once); a new lock clears the old failure first. */
    @Test
    fun aNewLockClearsTheOldFailureAndEachFailureCounts() = runTest {
        val vm = checked(OwnerCheckOutcome.Backoff(120))
        vault.fail["lock"] = VaultFailure(FailureKind.NETWORK)
        vm.lockVault()
        runCurrent()
        assertEquals(network, vm.uiState.value.message)
        assertEquals(1, vm.uiState.value.lockFailures)
        vault.fail["lock"] = VaultFailure(FailureKind.NETWORK) // a scripted failure is used once
        vm.lockVault()
        runCurrent()
        assertEquals(network, vm.uiState.value.message)
        assertEquals(2, vm.uiState.value.lockFailures)
        vm.lockVault()
        runCurrent()
        assertNull("a lock that went through leaves no earlier failure", vm.uiState.value.message)
        assertEquals(AppPhase.Locked, vault.phase.value)
    }

    /** The vault confirmed locked (the manager's flag): the failure goes with the wait. */
    @Test
    fun aConfirmedLockDropsTheFailure() = runTest {
        val vm = checked(OwnerCheckOutcome.Backoff(120))
        vault.fail["lock"] = VaultFailure(FailureKind.NETWORK)
        vm.lockVault()
        runCurrent()
        vault.lockedByOwnerCheck.value = true
        runCurrent()
        assertTrue(vm.uiState.value.locked)
        assertNull(vm.uiState.value.message)
    }

    /** Probably locked, Lock vault fails, then a read finds the vault open: the failure stays (the vault is open). */
    @Test
    fun anOpenReadKeepsAFailedLock() = runTest {
        val vm = checked(OwnerCheckOutcome.BadPassword(0, estimated = true), failures = 9)
        assertEquals(LockWatch.CHECKING, vm.uiState.value.watch)
        vault.fail["lock"] = VaultFailure(FailureKind.NETWORK)
        vm.lockVault()
        runCurrent()
        assertEquals(network, vm.uiState.value.message)
        vault.probeResults.add(VaultProbe.OPEN)
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(LockWatch.NONE, vm.uiState.value.watch)
        assertEquals(network, vm.uiState.value.message)
    }

    /** Probably locked, Lock vault fails, then a read finds the vault locked: the lock text, no failure. */
    @Test
    fun aLockedReadDropsAFailedLock() = runTest {
        val vm = checked(OwnerCheckOutcome.BadPassword(0, estimated = true), failures = 9)
        vault.fail["lock"] = VaultFailure(FailureKind.NETWORK)
        vm.lockVault()
        runCurrent()
        vault.probeResults.add(VaultProbe.LOCKED)
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(vm.uiState.value.locked)
        assertNull(vm.uiState.value.message)
    }
}
