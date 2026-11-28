package com.vettid.core.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * (#17934) A PIN field that drops a typed character (anything but 0-9, such as another script's digits) says so under the field,
 * with the owner-approved text, announced politely; the next entry without one takes the line away.
 */
@RunWith(RobolectricTestRunner::class)
class PinDigitsOnlyTest {
    @get:Rule
    val rule = createComposeRule()

    private var pin by mutableStateOf("")

    /** ARABIC-INDIC DIGIT ONE, a digit a keyboard may type that the vault refuses. */
    private val arabicOne = 0x661.toChar().toString()

    @Test
    fun aDroppedCharacterIsSaidUntilTheNextEntry() {
        rule.setContent {
            SecretField(pin, { pin = it }, "Vault PIN", isPin = true, modifier = Modifier.testTag("pin"))
        }
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("pin").performTextInput(arabicOne)
        assertEquals("", pin)
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertTextEquals("Use the digits 0 to 9.")
        val live = rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.LiveRegion)
        assertEquals(LiveRegionMode.Polite, live)
        rule.onNodeWithTag("pin").performTextReplacement("9")
        assertEquals("9", pin)
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertDoesNotExist()
    }

    /** The daily check's wipe empties the field, and the line goes with what was typed. */
    @Test
    fun theChecksWipeTakesTheLineAway() {
        val guard = InputGuard()
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalInputGuard provides guard) {
                SecretField(pin, { pin = it }, "Vault PIN", isPin = true, modifier = Modifier.testTag("pin"))
            }
        }
        rule.onNodeWithTag("pin").performTextInput("12")
        rule.onNodeWithTag("pin").performTextInput(arabicOne)
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertExists()
        rule.runOnIdle { guard.wipeSecrets() }
        rule.waitForIdle()
        assertEquals("", pin)
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun aPasswordFieldSaysNothing() {
        var pw by mutableStateOf("")
        rule.setContent { SecretField(pw, { pw = it }, "Password", modifier = Modifier.testTag("pw")) }
        rule.onNodeWithTag("pw").performTextInput("a" + arabicOne)
        rule.onNodeWithTag("pin_digits_only", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun theRuleIsTheVaultsDigits() {
        assertTrue(dropsPinCharacters("12a"))
        assertTrue(dropsPinCharacters(arabicOne + 0x662.toChar()))
        assertTrue(dropsPinCharacters("12 3"))
        assertFalse(dropsPinCharacters("0123456789"))
        assertFalse(dropsPinCharacters(""))
    }
}
