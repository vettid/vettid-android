package com.vettid.feature.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.RecoveryOpenOutcome
import com.vettid.core.data.vault.ReleaseUpdateOffer
import com.vettid.core.data.vault.ReleaseView
import com.vettid.core.data.vault.SetupStage
import com.vettid.core.data.vault.UpdateProgress
import com.vettid.core.data.vault.UpdateStep
import com.vettid.core.testing.FakeReleaseUpdates
import com.vettid.core.testing.FakeVault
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

/**
 * (Owner a, #28178, as the unlock screen since #27426) A refused relay registration's `retry_after` on the release update's
 * failed steps and on the recovery's lost-ok pane: counted down, advice only (nothing held).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RetryWaitElsewhereViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val models = mutableListOf<ViewModel>()

    /** Countdowns run on the test's scheduler; ended first, so one that never ends fails its assertion instead of hanging. */
    private fun runStopping(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            models.forEach { it.viewModelScope.cancel() }
        }
    }

    private fun rel(n: Long) = ReleaseView(n, "%02d".format(n).repeat(48), "active", null, "https://vettid.org/r/$n")

    private fun TestScope.flow(updates: FakeReleaseUpdates) =
        ReleaseUpdateFlowViewModel(updates).also {
            it.elapsed = { testScheduler.currentTime }
            models += it
        }

    /** A `retry` refused now (the test's clock, as the manager reads elapsedRealtime), its wait of [seconds]. */
    private fun TestScope.retrying(step: UpdateStep, seconds: Long) = UpdateProgress(
        step, rel(4), rel(5), failure = FailureKind.RETRY, failureCode = "retry",
        retryUntilMs = testScheduler.currentTime + seconds * 1000, vaultOpen = false,
    )

    @Test
    fun theUpdatesFailedStepCountsTheWaitDownAndHoldsNothing() = runStopping {
        val updates = FakeReleaseUpdates(ReleaseUpdateOffer(rel(4), rel(5)))
        val vm = flow(updates)
        updates.progress.value = retrying(UpdateStep.FAILED, 90)
        runCurrent()
        assertEquals(90L, vm.uiState.value.retryWaitSeconds)
        assertEquals("the advice became a hold", 0L, vm.uiState.value.waitSeconds)
        assertTrue("the PIN was held for advice", vm.uiState.value.pinAllowed)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(60L, vm.uiState.value.retryWaitSeconds)
        vm.setPin("246813")
        vm.retry()
        assertEquals("a new attempt kept the old countdown", 0L, vm.uiState.value.retryWaitSeconds)
        assertEquals(listOf("retry:246813"), updates.calls.filter { it.startsWith("retry") })
        // The new attempt is under way: the old wait goes at once.
        updates.progress.value = retrying(UpdateStep.FAILED, 90).copy(step = UpdateStep.APPROVING, failure = null, retryUntilMs = 0)
        runCurrent()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
    }

    /** A new attempt's own `retry` refusal, after `retry()` dropped the old countdown, brings the advice back with its new wait. */
    @Test
    fun aNewAttemptsRefusalBringsTheAdviceBack() = runStopping {
        val updates = FakeReleaseUpdates(ReleaseUpdateOffer(rel(4), rel(5)))
        val vm = flow(updates)
        updates.progress.value = retrying(UpdateStep.FAILED, 90)
        runCurrent()
        assertEquals(90L, vm.uiState.value.retryWaitSeconds)
        vm.setPin("246813")
        vm.retry()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
        updates.progress.value = retrying(UpdateStep.FAILED, 90).copy(step = UpdateStep.APPROVING, failure = null, retryUntilMs = 0)
        runCurrent()
        advanceTimeBy(10_000)
        updates.progress.value = retrying(UpdateStep.FAILED, 45)
        runCurrent()
        assertEquals("the new refusal's advice did not come back", 45L, vm.uiState.value.retryWaitSeconds)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals("the new wait is not counted down", 30L, vm.uiState.value.retryWaitSeconds)
    }

    @Test
    fun theNewReleasesFailedStepCountsTheWaitDownToItsEnd() = runStopping {
        val updates = FakeReleaseUpdates(ReleaseUpdateOffer(rel(4), rel(5)))
        val vm = flow(updates)
        var slept = 0L
        vm.elapsed = { testScheduler.currentTime + slept }
        updates.progress.value = retrying(UpdateStep.NEW_RELEASE_FAILED, 3600)
        runCurrent()
        assertEquals(3600L, vm.uiState.value.retryWaitSeconds)
        assertTrue(vm.uiState.value.pinAllowed)
        // Deep sleep counts: the next step shows what is really left, rounded up.
        slept = 3_000_500
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(599L, vm.uiState.value.retryWaitSeconds)
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
    }

    /**
     * A screen shown again later (a new view model over the same failed step) counts down what is left of the wait, from its
     * end, not the whole wait again; one shown after the wait ended shows none.
     */
    @Test
    fun aLaterViewModelShowsWhatIsLeft() = runStopping {
        val updates = FakeReleaseUpdates(ReleaseUpdateOffer(rel(4), rel(5)))
        updates.progress.value = retrying(UpdateStep.FAILED, 90)
        advanceTimeBy(30_000)
        val late = flow(updates)
        runCurrent()
        assertEquals("a later screen restarted the wait", 60L, late.uiState.value.retryWaitSeconds)
        advanceTimeBy(61_000)
        runCurrent()
        assertEquals(0L, late.uiState.value.retryWaitSeconds)
        val after = flow(updates)
        runCurrent()
        assertEquals("a wait that had ended came back", 0L, after.uiState.value.retryWaitSeconds)
    }

    /** A wrong PIN's and a backoff's seconds are the PIN step's hold (waitSeconds), never advice beside a `retry`'s text. */
    @Test
    fun aBadPinOrABackoffShowsNoAdvice() = runStopping {
        val updates = FakeReleaseUpdates(ReleaseUpdateOffer(rel(4), rel(5)))
        val vm = flow(updates)
        for (kind in listOf(FailureKind.BAD_PIN, FailureKind.BACKOFF)) {
            updates.progress.value = UpdateProgress(UpdateStep.BAD_PIN, rel(4), rel(5), failure = kind, waitSeconds = 30)
            runCurrent()
            assertEquals(kind.name, 0L, vm.uiState.value.retryWaitSeconds)
            assertEquals(kind.name, 30L, vm.uiState.value.waitSeconds)
        }
    }

    /** Only a `retry`'s wait is advice to show; another failure's seconds are not counted down here. */
    @Test
    fun noCountdownBesideAnotherFailure() = runStopping {
        val updates = FakeReleaseUpdates(ReleaseUpdateOffer(rel(4), rel(5)))
        val vm = flow(updates)
        updates.progress.value = retrying(UpdateStep.FAILED, 90).copy(failure = FailureKind.NETWORK, failureCode = null)
        runCurrent()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
    }

    private val vault = FakeVault(AppPhase.Setup(SetupStage.RECOVERING)).apply { phoneSecret = true }

    private fun TestScope.recovery() = RecoveryOpenViewModel(vault, vault).also {
        it.elapsed = { testScheduler.currentTime }
        models += it
    }

    @Test
    fun theLostOkPaneCountsTheWaitDownAndThePinStaysUsable() = runStopping {
        val vm = recovery()
        advanceUntilIdle()
        vm.finishLostOk()
        vault.lostOkOutcomes.add(RecoveryOpenOutcome("retry", 2, opened = true, attemptUsed = false, retryAfterSeconds = 120))
        vm.setPin("975310")
        vm.send()
        runCurrent()
        val s = vm.uiState.value
        assertEquals(OpenStep.FINISH, s.step)
        assertEquals("retry", s.outcome?.code)
        assertEquals(120L, s.retryWaitSeconds)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(60L, vm.uiState.value.retryWaitSeconds)
        vm.setPin("975310")
        assertTrue("the PIN was held for advice", vm.uiState.value.pinValid)
        // The member's own try before the end: sent, and the countdown goes at once.
        vault.lostOkOutcomes.add(RecoveryOpenOutcome("bad_pin", 2, opened = true, attemptUsed = false))
        vm.send()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
        runCurrent()
        assertEquals(2, vault.calls.count { it == "resumeLostOk" })
        assertEquals("bad_pin", vm.uiState.value.outcome?.code)
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
    }

    @Test
    fun goingBackToTheOpenDropsTheWait() = runStopping {
        val vm = recovery()
        advanceUntilIdle()
        vm.finishLostOk()
        vault.lostOkOutcomes.add(RecoveryOpenOutcome("retry", 2, opened = true, attemptUsed = false, retryAfterSeconds = 120))
        vm.setPin("975310")
        vm.send()
        runCurrent()
        assertEquals(120L, vm.uiState.value.retryWaitSeconds)
        vm.finishLostOk()
        assertEquals("the lost-ok pane opened again kept the old wait", 0L, vm.uiState.value.retryWaitSeconds)
        vault.lostOkOutcomes.add(RecoveryOpenOutcome("retry", 2, opened = true, attemptUsed = false, retryAfterSeconds = 120))
        vm.setPin("975310")
        vm.send()
        runCurrent()
        assertEquals(120L, vm.uiState.value.retryWaitSeconds)
        vm.again()
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("a dropped wait came back", 0L, vm.uiState.value.retryWaitSeconds)
    }

    @Test
    fun aRetryWithoutAWaitShowsNone() = runStopping {
        val vm = recovery()
        advanceUntilIdle()
        vm.finishLostOk()
        vault.lostOkOutcomes.add(RecoveryOpenOutcome("retry", 2, opened = true, attemptUsed = false))
        vm.setPin("975310")
        vm.send()
        runCurrent()
        assertEquals("retry", vm.uiState.value.outcome?.code)
        assertEquals(0L, vm.uiState.value.retryWaitSeconds)
    }
}
