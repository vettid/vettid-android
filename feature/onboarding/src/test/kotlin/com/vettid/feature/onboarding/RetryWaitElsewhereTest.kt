package com.vettid.feature.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.RecoveryOpenOutcome
import com.vettid.core.data.vault.ReleaseView
import com.vettid.core.data.vault.UpdateProgress
import com.vettid.core.data.vault.UpdateStep
import com.vettid.core.testing.FakeVault
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * (Owner a, #28178, as the unlock screen) The release update's failed steps and the recovery's lost-ok pane keep their
 * generic text, add the existing "Try again in …" line as a countdown, and leave the PIN usable (the wait is advice).
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp")
class RetryWaitElsewhereTest {
    @get:Rule
    val rule = createComposeRule()

    private fun rel(n: Long) = ReleaseView(n, "%02d".format(n).repeat(48), "active", null, "https://vettid.org/r/$n")

    private val flowActions = object : ReleaseUpdateFlowActions {
        override fun setPin(v: String) = Unit
        override fun retry() = Unit
        override fun askAbandon() = Unit
        override fun dismissAbandon() = Unit
        override fun confirmAbandon() = Unit
        override fun finish() = Unit
    }

    private fun update(step: UpdateStep, failure: FailureKind, wait: Long) = ReleaseUpdateFlowUiState(
        progress = UpdateProgress(step, rel(4), rel(5), failure = failure, failureCode = "retry", retryUntilMs = if (wait > 0) 1 else 0),
        retryWaitSeconds = wait,
    )

    @Test
    fun theUpdatesFailedStepShowsTheWaitBesideItsText() {
        rule.setContent { ReleaseUpdateFlowContent(update(UpdateStep.FAILED, FailureKind.RETRY, 90), flowActions) }
        rule.onNodeWithTag("release_update_failed").assertExists()
        rule.onNodeWithTag("release_update_retry_wait").assertExists()
        rule.onNodeWithText("Try again in 1:30.").assertExists()
        rule.onNodeWithTag("release_update_pin").assertIsEnabled()
    }

    @Test
    fun theNewReleasesFailedStepShowsTheWaitBesideItsText() {
        rule.setContent { ReleaseUpdateFlowContent(update(UpdateStep.NEW_RELEASE_FAILED, FailureKind.RETRY, 90), flowActions) }
        rule.onNodeWithTag("release_update_new_failed").assertExists()
        rule.onNodeWithTag("release_update_retry_wait").assertExists()
        rule.onNodeWithTag("release_update_pin").assertIsEnabled()
    }

    @Test
    fun noUpdateLineBesideAnotherFailureOrWithoutAWait() {
        var state by mutableStateOf(update(UpdateStep.FAILED, FailureKind.NETWORK, 90))
        rule.setContent { ReleaseUpdateFlowContent(state, flowActions) }
        rule.onNodeWithTag("release_update_failed").assertExists()
        rule.onNodeWithTag("release_update_retry_wait").assertDoesNotExist()
        state = update(UpdateStep.FAILED, FailureKind.RETRY, 0)
        rule.waitForIdle()
        rule.onNodeWithTag("release_update_retry_wait").assertDoesNotExist()
    }

    private fun lostOk(code: String, wait: Long) {
        val vault = FakeVault()
        val vm = RecoveryOpenViewModel(vault, vault)
        val state = RecoveryOpenUiState(
            step = OpenStep.FINISH, lostOk = true, pin = "975310",
            outcome = RecoveryOpenOutcome(code, 2, opened = true, attemptUsed = false, retryAfterSeconds = wait),
            retryWaitSeconds = wait,
        )
        rule.setContent { RecoveryOpenPane(state, vm) }
    }

    @Test
    fun theLostOkPaneShowsTheWaitBesideItsText() {
        lostOk("retry", 120)
        rule.onNodeWithText("Your vault could not be opened from this phone just now", substring = true).assertExists()
        rule.onNodeWithTag("open_finish_retry_wait").assertExists()
        rule.onNodeWithText("Try again in 2:00.").assertExists()
        rule.onNodeWithTag("open_finish").assertIsEnabled()
        rule.onNodeWithTag("open_finish_pin").assertIsEnabled()
    }

    @Test
    fun noLostOkLineBesideAnotherAnswer() {
        lostOk("bad_pin", 120)
        rule.onNodeWithTag("open_finish_retry_wait").assertDoesNotExist()
    }
}
