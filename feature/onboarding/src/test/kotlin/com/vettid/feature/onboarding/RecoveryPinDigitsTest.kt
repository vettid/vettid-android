package com.vettid.feature.onboarding

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import com.vettid.core.testing.FakeVault
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** (#17934) The recovery's PIN fields say a typed character they drop (owner-approved text). */
@RunWith(RobolectricTestRunner::class)
class RecoveryPinDigitsTest {
    @get:Rule
    val rule = createComposeRule()

    private fun typeInto(step: OpenStep, tag: String) {
        val vault = FakeVault()
        val vm = RecoveryOpenViewModel(vault, vault)
        rule.setContent { RecoveryOpenPane(RecoveryOpenUiState(step = step), vm) }
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag(tag).performTextInput("97a")
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertExists()
    }

    @Test
    fun theOpensPinFieldSaysIt() = typeInto(OpenStep.ENTER, "open_pin")

    @Test
    fun theFinishsPinFieldSaysIt() = typeInto(OpenStep.FINISH, "open_finish_pin")
}
