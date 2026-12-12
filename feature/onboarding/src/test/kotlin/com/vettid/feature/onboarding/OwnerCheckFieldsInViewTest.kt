package com.vettid.feature.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import com.vettid.core.data.vault.WaitingCounts
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * R33: on a Pixel Fold's outer screen (1080 x 2364 at 390 dpi, about 443 x 970 dp) the waiting card and the lock lines put the
 * PIN and password below the fold, under a disabled Check. The fields are scrolled into view when they appear.
 */
@RunWith(RobolectricTestRunner::class)
// Shorter than the Fold's outer screen, so the fields are below the fold here whatever Robolectric's fonts measure.
@Config(qualifiers = "w443dp-h560dp-xxhdpi")
class OwnerCheckFieldsInViewTest {
    @get:Rule
    val rule = createComposeRule()

    private val actions = object : OwnerCheckActions {
        override fun setPin(v: String) = Unit
        override fun setPassword(v: String) = Unit
        override fun setHoldOff(choice: HoldOffChoice) = Unit
        override fun submit() = Unit
        override fun lockVault() = Unit
    }

    @Test
    fun theFieldsAreScrolledIntoViewUnderALongWaitingCard() {
        val now = Instant.now()
        val view = OwnerCheckView(
            OwnerCheckState.HELD, now.minusSeconds(60), 86_400, 0, hold = true, holdOffUntil = null,
            waiting = WaitingCounts(messages = 12, requests = 3, calls = 2, other = 5),
            idleLockAt = now.plusSeconds(7_200),
        )
        rule.setContent { OwnerCheckContent(OwnerCheckUiState(mode = OwnerCheckMode.GATED, view = view), actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_pin").assertIsDisplayed()
        rule.onNodeWithTag("owner_check_password").assertIsDisplayed()
    }

    /** Holding off: the warning and its choices stay where the member reads them first; the fields are not scrolled to. */
    @Test
    fun holdingOffKeepsTheWarningInView() {
        val now = Instant.now()
        val view = OwnerCheckView(
            OwnerCheckState.HELD, now.minusSeconds(60), 86_400, 0, hold = true, holdOffUntil = null,
            waiting = WaitingCounts(messages = 12, requests = 3, calls = 2, other = 5),
            idleLockAt = now.plusSeconds(7_200),
        )
        rule.setContent { OwnerCheckContent(OwnerCheckUiState(mode = OwnerCheckMode.HOLD_OFF, view = view), actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("hold_off_warning").assertIsDisplayed()
    }

    /** A check whose answer was lost: the line saying it may have counted, under the fields, is brought into view. */
    @Test
    fun aMaybeCountedLineIsBroughtIntoView() {
        val now = Instant.now()
        val view = OwnerCheckView(
            OwnerCheckState.HELD, now.minusSeconds(60), 86_400, 1, hold = true, holdOffUntil = null,
            waiting = WaitingCounts(messages = 12, requests = 3, calls = 2, other = 5),
            idleLockAt = now.plusSeconds(7_200),
        )
        val state = OwnerCheckUiState(mode = OwnerCheckMode.GATED, view = view, message = OwnerCheckMessage.MaybeCounted(2))
        rule.setContent { OwnerCheckContent(state, actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_maybe_counted").assertIsDisplayed()
    }

    /**
     * (#17918) During a backoff the wait line takes the "maybe counted" line's place: the fields are brought into view instead,
     * not a line that is not there. (A failure shows beside the wait, and is brought itself: below.)
     */
    @Test
    fun duringABackoffTheFieldsAreBroughtIntoViewInsteadOfTheMessage() {
        val now = Instant.now()
        val view = OwnerCheckView(
            OwnerCheckState.HELD, now.minusSeconds(60), 86_400, 0, hold = true, holdOffUntil = null,
            waiting = WaitingCounts(messages = 12, requests = 3, calls = 2, other = 5),
            idleLockAt = now.plusSeconds(7_200),
        )
        val state = OwnerCheckUiState(
            mode = OwnerCheckMode.GATED, view = view, message = OwnerCheckMessage.MaybeCounted(2), waitSeconds = 30,
        )
        rule.setContent { OwnerCheckContent(state, actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_maybe_counted").assertDoesNotExist()
        rule.onNodeWithTag("owner_check_password").assertIsDisplayed()
    }

    /** A Lock vault that failed during a backoff shows beside the wait line: its notice, not the fields, is brought into view. */
    @Test
    fun aFailureDuringABackoffIsBroughtIntoView() {
        val now = Instant.now()
        val view = OwnerCheckView(
            OwnerCheckState.HELD, now.minusSeconds(60), 86_400, 0, hold = true, holdOffUntil = null,
            waiting = WaitingCounts(messages = 12, requests = 3, calls = 2, other = 5),
            idleLockAt = now.plusSeconds(7_200),
        )
        val state = OwnerCheckUiState(
            mode = OwnerCheckMode.GATED, view = view, message = OwnerCheckMessage.Failed(FailureKind.NETWORK, null), waitSeconds = 30,
        )
        rule.setContent { OwnerCheckContent(state, actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsDisplayed()
    }

    private fun longView(): OwnerCheckView {
        val now = Instant.now()
        return OwnerCheckView(
            OwnerCheckState.HELD, now.minusSeconds(60), 86_400, 0, hold = true, holdOffUntil = null,
            waiting = WaitingCounts(messages = 12, requests = 3, calls = 2, other = 5),
            idleLockAt = now.plusSeconds(7_200),
        )
    }

    private val failed = OwnerCheckMessage.Failed(FailureKind.NETWORK, null)

    /** A second Lock vault that fails the same way, after the member scrolled away, is brought into view again. */
    @Test
    fun aSecondFailedLockIsBroughtIntoViewAgain() {
        var state by mutableStateOf(
            OwnerCheckUiState(mode = OwnerCheckMode.GATED, view = longView(), message = failed, waitSeconds = 30, lockFailures = 1),
        )
        rule.setContent { OwnerCheckContent(state, actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsDisplayed()
        rule.onNodeWithTag("owner_check_waiting").performScrollTo() // the top of the screen
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsNotDisplayed()
        state = state.copy(waitSeconds = 29) // a tick of the wait brings nothing
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsNotDisplayed()
        state = state.copy(lockFailures = 2)
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsDisplayed()
    }

    /** A backoff's wait, then a Lock vault that fails during it: the failure is brought into view. */
    @Test
    fun aBackoffThenAFailedLockBringsTheFailure() {
        var state by mutableStateOf(
            OwnerCheckUiState(mode = OwnerCheckMode.GATED, view = longView(), message = OwnerCheckMessage.Backoff, waitSeconds = 30),
        )
        rule.setContent { OwnerCheckContent(state, actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_password").assertIsDisplayed()
        state = state.copy(message = failed, lockFailures = 1)
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsDisplayed()
    }

    /**
     * While the vault is probably locked there are no fields: a failed Lock vault still shows. (The whole screen fits without
     * the fields here, so this checks only that the card is on screen; whether it is scrolled to is the other tests'.)
     */
    @Test
    fun aFailedLockWhileProbablyLockedIsShown() {
        val state = OwnerCheckUiState(
            mode = OwnerCheckMode.GATED, view = longView(), message = failed, watch = LockWatch.CHECKING, lockFailures = 1,
        )
        rule.setContent { OwnerCheckContent(state, actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsDisplayed()
    }

    /** Holding off, a Lock vault the member tapped that failed is brought into view, below the warning and its choices. */
    @Test
    fun holdingOffAFailedLockIsBroughtIntoView() {
        var state by mutableStateOf(OwnerCheckUiState(mode = OwnerCheckMode.HOLD_OFF, view = longView()))
        rule.setContent { OwnerCheckContent(state, actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("hold_off_warning").assertIsDisplayed()
        state = state.copy(message = failed, lockFailures = 1)
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsDisplayed()
        // At the top of the screen the card is below the fold: it was in view above because it was brought.
        rule.onNodeWithTag("hold_off_warning").performScrollTo()
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_failed").assertIsNotDisplayed()
    }

    /** Holding off, a failure shown as the screen opens (no tap of the member's) leaves the warning in view. */
    @Test
    fun holdingOffAFailureAtTheOpeningKeepsTheWarningInView() {
        val state = OwnerCheckUiState(mode = OwnerCheckMode.HOLD_OFF, view = longView(), message = failed)
        rule.setContent { OwnerCheckContent(state, actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("hold_off_warning").assertIsDisplayed()
    }

    /** With checks already failed, the "checks left" line under the fields is the group's last: it is brought into view too. */
    @Test
    fun theChecksLeftLineIsBroughtIntoViewWithTheFields() {
        val now = Instant.now()
        val view = OwnerCheckView(
            OwnerCheckState.HELD, now.minusSeconds(60), 86_400, 3, hold = true, holdOffUntil = null,
            waiting = WaitingCounts(messages = 12, requests = 3, calls = 2, other = 5),
            idleLockAt = now.plusSeconds(7_200),
        )
        rule.setContent { OwnerCheckContent(OwnerCheckUiState(mode = OwnerCheckMode.GATED, view = view), actions, onCancel = {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("owner_check_left").assertIsDisplayed()
        rule.onNodeWithTag("owner_check_password").assertIsDisplayed()
    }
}
