package com.vettid.feature.onboarding

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** (owner a, GC #20806) The cancel's notice on the comparison screen: each text as given, and none without a notice. */
@RunWith(RobolectricTestRunner::class)
class TransferInCancelNoticeScreenTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val actions = object : TransferInActions {
        override fun scan() = Unit
        override fun paste() = Unit
        override fun back() = false
        override fun scanned(text: String) = Unit
        override fun setInput(v: String) = Unit
        override fun submitInput() = Unit
        override fun cancel() = Unit
        override fun again() = Unit
        override fun finish() = Unit
    }

    private fun show(notice: CancelNotice?) {
        rule.setContent {
            TransferInContent(
                TransferInUiState(step = TransferInStep.COMPARE, sas = "042817", secondsLeft = 300, cancelNotice = notice),
                actions,
                onLeave = {},
            )
        }
    }

    @Test
    fun refused() {
        show(CancelNotice.REFUSED)
        rule.onNodeWithText("The move can't be stopped now; it ends in a few minutes.").assertExists()
    }

    @Test
    fun notReached() {
        show(CancelNotice.NOT_REACHED)
        rule.onNodeWithText("Couldn't cancel the move. Try again.").assertExists()
    }

    @Test
    fun noNoticeNoLine() {
        show(null)
        rule.onNodeWithTag("transfer_cancel_notice").assertDoesNotExist()
    }

    /** (#491 pair) Whether the cancel took is not known: the line, and no code or countdown, even with a code still held. */
    @Test
    fun anUnknownCancelShowsNoCode() {
        rule.setContent {
            TransferInContent(
                TransferInUiState(
                    step = TransferInStep.COMPARE, sas = "042817", secondsLeft = 300, cancelNotice = CancelNotice.UNKNOWN,
                    cancelUnknown = true,
                ),
                actions,
                onLeave = {},
            )
        }
        rule.onNodeWithText("VettID couldn't confirm the cancel. Try again.").assertExists()
        rule.onNodeWithText("042817", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("waiting_old_phone").assertDoesNotExist()
        // (#491 pair, M2) Nothing invites an approval on the old phone.
        rule.onNodeWithText("Compare the code").assertDoesNotExist()
        rule.onNodeWithText("Your old phone shows a code too", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Canceling the move").assertExists()
        rule.onNodeWithTag("transfer_cancelling").assertDoesNotExist()
    }

    /** (#491 pair, Low) A retry from the unknown state on its way says so. */
    @Test
    fun aRetryFromUnknownShowsItsProgress() {
        rule.setContent {
            TransferInContent(
                TransferInUiState(
                    step = TransferInStep.COMPARE, cancelNotice = CancelNotice.NOT_REACHED, cancelUnknown = true, busy = true,
                    abandoning = true,
                ),
                actions,
                onLeave = {},
            )
        }
        rule.onNodeWithTag("transfer_cancelling").assertExists()
    }

    /** (#491 pair) From the unknown state nothing is waiting: the confirmation offers a plain close, not "Keep waiting". */
    @Test
    fun theConfirmationFromUnknownHasNoKeepWaiting() {
        rule.setContent {
            TransferInContent(
                TransferInUiState(
                    step = TransferInStep.COMPARE, cancelNotice = CancelNotice.UNKNOWN, cancelUnknown = true, confirmCancel = true,
                ),
                actions,
                onLeave = {},
            )
        }
        rule.onNodeWithText("Keep waiting").assertDoesNotExist()
        rule.onNodeWithText("Not now").assertExists()
    }

    /** (#491 pair) A stopped device: its line, and Back as the only button. */
    @Test
    fun aStoppedDeviceOffersOnlyBack() {
        rule.setContent {
            TransferInContent(
                TransferInUiState(
                    step = TransferInStep.COMPARE, cancelNotice = CancelNotice.STOPPED, cancelUnknown = true, cancelStopped = true,
                ),
                actions,
                onLeave = {},
            )
        }
        rule.onNodeWithText("VettID couldn't save this", substring = true).assertExists()
        rule.onNodeWithText("Back").assertExists()
        rule.onNodeWithText("Cancel").assertDoesNotExist()
    }
}
