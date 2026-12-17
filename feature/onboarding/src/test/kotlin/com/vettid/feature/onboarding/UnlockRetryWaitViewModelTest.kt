package com.vettid.feature.onboarding

import androidx.lifecycle.viewModelScope
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.LockNotice
import com.vettid.core.data.vault.MoveUnconfirmed
import com.vettid.core.data.vault.UnlockAttempt
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** (Owner a, #28178) A refused relay registration's `retry_after` on the unlock screen: counted down, advice only. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnlockRetryWaitViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val vault = FakeVault(AppPhase.Locked)
    private val models = mutableListOf<UnlockViewModel>()

    private fun TestScope.made(v: FakeVault): UnlockViewModel = unlockOnTestClock(v).also { models += it }

    /**
     * The view models' scopes run on the test's scheduler, which the test's end drains: a countdown that never ends would
     * hang it. Ended here first, so such a countdown fails its assertion instead.
     */
    private fun runStopping(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            models.forEach { it.viewModelScope.cancel() }
        }
    }

    private companion object {
        val ASKED: java.time.Instant = java.time.Instant.parse("2026-12-15T10:00:00Z")
    }

    /** (Owner a, #28178) A refused relay registration's wait is counted down, and Unlock stays usable meanwhile. */
    @Test
    fun aRefusedRegistrationCountsItsWaitDownAndHoldsNothing() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 120)
        val vm = made(vault)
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
        assertEquals("typing changed the countdown", 60L, vm.uiState.value.retryWaitSeconds)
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
    fun aRefusedRegistrationsWaitRunsOutAndRetriesNothing() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 5)
        val vm = made(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        assertEquals(5L, vm.uiState.value.retryWaitSeconds)
        // Bounded in virtual time: a countdown that never ends fails here instead of hanging the test.
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
        assertEquals(1, vault.calls.count { it == "unlock" })
    }

    /**
     * The wait is counted on a clock that counts deep sleep: after the phone slept 50 minutes of an hour's wait, the next step
     * (and a return to the screen, at once) shows what is really left, not 59 minutes.
     */
    @Test
    fun aWaitCountsTheTimeThePhoneSlept() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 3600)
        val vm = made(vault)
        var slept = 0L
        vm.elapsed = { testScheduler.currentTime + slept }
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        assertEquals(3600L, vm.uiState.value.retryWaitSeconds)
        slept = 3_000_500
        vm.setVisible(true)
        // 599.5 s left shows as 600: rounded up, so it never reads 0 before the end.
        assertEquals("a return showed the time before the sleep", 600L, vm.uiState.value.retryWaitSeconds)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(599L, vm.uiState.value.retryWaitSeconds)
        slept = 4_000_000 // past the end: the next step ends it
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
        vm.setVisible(false)
        advanceTimeBy(10_000)
        assertEquals(1, vault.calls.count { it == "unlock" })
    }

    /**
     * "Lock again" on the OpenedAgain notice, then the fresh lock's notices: the earlier attempt's `retry` text and countdown
     * go, and do not run on beside ConfirmedLate.
     */
    @Test
    fun aFreshLockDropsTheEarlierAttemptsAdvice() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 120)
        vault.lockNotice.value = LockNotice.OpenedAgain
        val vm = made(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        assertEquals(UnlockMessage.Failed(FailureKind.RETRY, "retry"), vm.uiState.value.message)
        assertEquals(120L, vm.uiState.value.retryWaitSeconds)
        vm.lockAgain()
        runCurrent()
        assertEquals("Lock again kept the old attempt's countdown", 0L, vm.uiState.value.retryWaitSeconds)
        vault.lockNotice.value = LockNotice.Unconfirmed(java.time.Instant.now(), 0)
        runCurrent()
        vault.lockNotice.value = LockNotice.ConfirmedLate
        advanceTimeBy(5_000)
        runCurrent()
        val s = vm.uiState.value
        assertEquals(LockNotice.ConfirmedLate, s.lock)
        assertEquals("the old attempt's text stayed after the fresh lock", null, s.message)
        assertEquals("the old attempt's countdown ran on after the fresh lock", 0L, s.retryWaitSeconds)
    }

    /** A lock that lands while an attempt is on its way: its `retry`, answered after, sets neither text nor countdown. */
    @Test
    fun aRetryAnsweredAfterAFreshLockIsNotShown() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 120)
        val gate = CompletableDeferred<Unit>()
        vault.unlockGate = gate
        val vm = made(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        vault.lockNotice.value = LockNotice.Unconfirmed(java.time.Instant.now(), 0)
        runCurrent()
        gate.complete(Unit)
        advanceTimeBy(1_000)
        runCurrent()
        val s = vm.uiState.value
        assertEquals(false, s.busy)
        assertEquals("an attempt overtaken by a lock set its text", null, s.message)
        assertEquals("an attempt overtaken by a lock set its countdown", 0L, s.retryWaitSeconds)
    }

    /**
     * An earlier lock still being tried (its notice's attempts grow) or ending (ConfirmedLate) while an attempt is on its way:
     * not a new lock, so the `retry` text and its countdown show.
     */
    @Test
    fun anEarlierLocksRetriesAndEndDoNotHideARetry() = runStopping {
        for (later in listOf(LockNotice.Unconfirmed(ASKED, 1), LockNotice.ConfirmedLate)) {
            val v = FakeVault(AppPhase.Locked)
            v.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 120)
            v.lockNotice.value = LockNotice.Unconfirmed(ASKED, 0)
            val gate = CompletableDeferred<Unit>()
            v.unlockGate = gate
            val vm = made(v)
            advanceUntilIdle()
            vm.setPin("40281795")
            vm.submit()
            runCurrent()
            v.lockNotice.value = later
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals("$later hid the retry text", UnlockMessage.Failed(FailureKind.RETRY, "retry"), vm.uiState.value.message)
            assertEquals("$later hid the countdown", 120L, vm.uiState.value.retryWaitSeconds)
            v.lockNotice.value = LockNotice.ConfirmedLate
            runCurrent()
            assertEquals("an earlier lock's end hid the countdown", 120L, vm.uiState.value.retryWaitSeconds)
            vm.setPin("40281795")
            vm.submit() // ends this round's view model's ticker
            advanceUntilIdle()
        }
    }

    /** The last second shows as 1 until the end itself: never 0 before the wait is over. */
    @Test
    fun theLastHalfSecondShowsAsOne() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 2)
        val vm = made(vault)
        var slept = 0L
        vm.elapsed = { testScheduler.currentTime + slept }
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        slept = 1_500
        vm.setVisible(true)
        assertEquals(1L, vm.uiState.value.retryWaitSeconds)
        slept = 1_999
        vm.setVisible(true)
        assertEquals(1L, vm.uiState.value.retryWaitSeconds)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
    }

    /**
     * A fresh lock (a new Unconfirmed, which runs the drop) leaves another failure's text alone: only the `retry` advice is
     * the attempt's to drop. "Lock again" runs the same drop.
     */
    @Test
    fun aFreshLockKeepsAnotherFailuresText() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.OTHER, "oops")
        val vm = made(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        val before = vm.uiState.value.message
        assertTrue(before != null)
        vault.lockNotice.value = LockNotice.Unconfirmed(ASKED, 0)
        runCurrent()
        assertEquals("a fresh lock dropped another failure's text", before, vm.uiState.value.message)
        vm.lockAgain()
        runCurrent()
        assertEquals("Lock again dropped another failure's text", before, vm.uiState.value.message)
    }

    /** A second Unconfirmed asked at another time is a new lock: the `retry` text and countdown go. */
    @Test
    fun anUnconfirmedAskedAgainIsANewLock() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 120)
        vault.lockNotice.value = LockNotice.Unconfirmed(ASKED, 0)
        val vm = made(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        assertEquals(120L, vm.uiState.value.retryWaitSeconds)
        vault.lockNotice.value = LockNotice.Unconfirmed(ASKED.plusSeconds(1), 0)
        runCurrent()
        assertEquals("a new lock kept the retry text", null, vm.uiState.value.message)
        assertEquals("a new lock kept the countdown", 0L, vm.uiState.value.retryWaitSeconds)
    }

    /** A failure other than `retry` answered after a fresh lock keeps its text: only the advice is dropped. */
    @Test
    fun anotherFailureAnsweredAfterAFreshLockIsShown() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.OTHER, "oops")
        val gate = CompletableDeferred<Unit>()
        vault.unlockGate = gate
        val vm = made(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        vault.lockNotice.value = LockNotice.Unconfirmed(ASKED, 0)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(UnlockMessage.Failed(FailureKind.OTHER, "oops"), vm.uiState.value.message)
    }

    /** A new attempt stops the earlier countdown's ticker: nothing writes the old wait back while it is on its way. */
    @Test
    fun aNewAttemptStopsTheTicker() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 120)
        val vm = made(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        assertEquals(120L, vm.uiState.value.retryWaitSeconds)
        vault.unlockGate = CompletableDeferred() // the second attempt stays on its way
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals("the old countdown's ticker ran on after a new attempt", 0L, vm.uiState.value.retryWaitSeconds)
    }

    /** A wait longer than an hour, whatever path brought it, is shown as the hour, with no overflow. */
    @Test
    fun aWaitIsCappedAtAnHourWhereTheCountdownStarts() = runStopping {
        for (asked in listOf(7_200L, Long.MAX_VALUE)) {
            val v = FakeVault(AppPhase.Locked)
            v.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = asked)
            val vm = made(v)
            advanceUntilIdle()
            vm.setPin("40281795")
            vm.submit()
            runCurrent()
            assertEquals("$asked", 3_600L, vm.uiState.value.retryWaitSeconds)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("$asked", 3_599L, vm.uiState.value.retryWaitSeconds)
            vm.setPin("40281795")
            vm.submit() // ends this view model's ticker
            // Bounded in virtual time: a ticker the new attempt left running fails here instead of running on.
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("$asked: the countdown ran on after a new attempt", 0L, vm.uiState.value.retryWaitSeconds)
        }
    }

    /** A wrong PIN's answer is no relay refusal: its backoff is the PIN's wait, and no retry advice is shown beside it. */
    @Test
    fun aWrongPinShowsNoRetryAdvice() = runStopping {
        vault.unlockResults += UnlockAttempt.BadPin(retryAfterSeconds = 30)
        val vm = made(vault)
        advanceUntilIdle()
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        val s = vm.uiState.value
        assertEquals(UnlockMessage.BadPin, s.message)
        assertEquals("the wrong PIN's backoff", 30L, s.waitSeconds)
        assertEquals("a wrong PIN started the retry advice", 0L, s.retryWaitSeconds)
    }

    /** A `retry` that asks for no wait, or a negative one, shows no countdown. */
    @Test
    fun aZeroOrNegativeWaitShowsNone() = runStopping {
        for (asked in listOf(0L, -5L)) {
            val v = FakeVault(AppPhase.Locked)
            v.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = asked)
            val vm = made(v)
            advanceUntilIdle()
            vm.setPin("40281795")
            vm.submit()
            runCurrent()
            assertEquals("$asked", UnlockMessage.Failed(FailureKind.RETRY, "retry"), vm.uiState.value.message)
            assertEquals("$asked showed a countdown", 0L, vm.uiState.value.retryWaitSeconds)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("$asked showed a countdown later", 0L, vm.uiState.value.retryWaitSeconds)
        }
    }

    /** (0.1.54 point 3) The way back stays usable during the advice: like Unlock, it is held by nothing the vault doesn't enforce. */
    @Test
    fun theWayBackStaysUsableDuringTheAdvice() = runStopping {
        vault.unlockResults += UnlockAttempt.Failed(FailureKind.RETRY, "retry", retryAfterSeconds = 120)
        vault.moveUnconfirmed.value = MoveUnconfirmed(4, "04".repeat(48), 5, "05".repeat(48), failed = true)
        val vm = made(vault)
        advanceUntilIdle()
        assertTrue("setup: the way back is offered", vm.uiState.value.returnOffered)
        vm.setPin("40281795")
        vm.submit()
        runCurrent()
        assertEquals("setup: the advice", 120L, vm.uiState.value.retryWaitSeconds)
        assertTrue("the advice held the way back", vm.uiState.value.returnPinAllowed)
        vm.setPin("40281795")
        assertTrue("the advice held the way back's PIN", vm.uiState.value.returnSubmitAllowed)
    }
}
