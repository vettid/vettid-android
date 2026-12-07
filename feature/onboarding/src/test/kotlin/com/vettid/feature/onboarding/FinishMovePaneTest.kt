package com.vettid.feature.onboarding

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.testing.FakeVault
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** "Finish the move" refused for want of a usable user_guid: the unlock screen's recover-or-erase words, not "not yet". */
@RunWith(RobolectricTestRunner::class)
class FinishMovePaneTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun aPhoneWithoutAUserGuidIsToldItCannotOpenTheVault() {
        val vm = FinishMoveViewModel(FakeVault(AppPhase.Unlocked))
        val state = FinishMoveUiState(failure = FailureKind.NOT_SUPPORTED, noUserGuid = true)
        rule.setContent { FinishMovePane(state, vm, onDone = {}) }
        rule.onNodeWithTag("finish_move_no_user_guid").assertExists()
        rule.onNodeWithText("This phone cannot open your vault").assertExists()
        rule.onNodeWithText("does not support this yet", substring = true).assertDoesNotExist()
        rule.onNodeWithTag("finish_move_later").assertExists()
        // No PIN to type and no "Finish the move" to try again; "Later" stays.
        rule.onNodeWithTag("finish_move_pin").assertIsNotEnabled()
        rule.onNodeWithTag("finish_move_go").assertIsNotEnabled()
        rule.onNodeWithTag("finish_move_later").assertIsEnabled()
    }

    /** Another refusal keeps the PIN and the button. */
    @Test
    fun anotherRefusalCanBeTriedAgain() {
        val vm = FinishMoveViewModel(FakeVault(AppPhase.Unlocked))
        rule.setContent { FinishMovePane(FinishMoveUiState(pin = "975310", failure = FailureKind.NETWORK), vm, onDone = {}) }
        rule.onNodeWithTag("finish_move_pin").assertIsEnabled()
        rule.onNodeWithTag("finish_move_go").assertIsEnabled()
    }

    /** (#17934) A typed character this PIN field drops is said under it (owner-approved text). */
    @Test
    fun aDroppedCharacterIsSaid() {
        val vm = FinishMoveViewModel(FakeVault(AppPhase.Unlocked))
        rule.setContent { FinishMovePane(FinishMoveUiState(), vm, onDone = {}) }
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("finish_move_pin").performTextInput("97a")
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertExists()
    }

    @Test
    fun anotherRefusalKeepsItsOwnText() {
        val vm = FinishMoveViewModel(FakeVault(AppPhase.Unlocked))
        rule.setContent { FinishMovePane(FinishMoveUiState(failure = FailureKind.NOT_SUPPORTED), vm, onDone = {}) }
        rule.onNodeWithTag("finish_move_no_user_guid").assertDoesNotExist()
        rule.onNodeWithText("does not support this yet", substring = true).assertExists()
    }

    /**
     * (#19922, VAULT-MESSAGING §3.6.5) Under the shell's guard (which the root hands the dialog's window), a typed PIN is input
     * the daily check waits for, and the check covering wipes it.
     */
    @Test
    fun aTypedPinIsHeldAndWipedWhenTheCheckCovers() {
        val vm = FinishMoveViewModel(FakeVault(AppPhase.Unlocked))
        val guard = com.vettid.core.ui.components.InputGuard()
        rule.setContent {
            val state by vm.uiState.collectAsState()
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalInputGuard provides guard) {
                FinishMovePane(state, vm, onDone = {})
            }
        }
        rule.waitForIdle()
        org.junit.Assert.assertFalse("nothing typed: nothing held", guard.active)
        rule.onNodeWithTag("finish_move_pin").performTextInput("975310")
        rule.waitForIdle()
        org.junit.Assert.assertTrue("a typed PIN is held", guard.active)
        rule.runOnIdle { guard.cover() }
        rule.waitForIdle()
        org.junit.Assert.assertEquals("", vm.uiState.value.pin)
        org.junit.Assert.assertFalse(guard.active)
    }

    /** (#19922) The check's wipe blanks the PIN only: a failure's reason is still there when the check has passed. */
    @Test
    fun theWipeKeepsTheFailure() {
        val vm = FinishMoveViewModel(FakeVault(AppPhase.Unlocked))
        vm.setPin("975310")
        val field = FinishMoveViewModel::class.java.getDeclaredField("state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<FinishMoveUiState>
        flow.value = flow.value.copy(failure = FailureKind.NETWORK)
        vm.wipePin()
        org.junit.Assert.assertEquals("", vm.uiState.value.pin)
        org.junit.Assert.assertEquals(FailureKind.NETWORK, vm.uiState.value.failure)
        org.junit.Assert.assertTrue(FinishMoveUiState(pin = "1").holdsInput)
        org.junit.Assert.assertTrue("a finish running holds the check", FinishMoveUiState(busy = true).holdsInput)
        org.junit.Assert.assertFalse(FinishMoveUiState().holdsInput)
    }
}
