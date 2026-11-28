package com.vettid.feature.credential

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** (#17934) Confirm closed with nothing sent because the daily check cleared an entry: the form says so (owner-approved text). */
@RunWith(RobolectricTestRunner::class)
class NewCredentialEntriesClearedTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun theFormSaysTheEntriesWereCleared() {
        rule.setContent { NewCredentialContent(NewCredentialUiState(entriesCleared = true), NewCredentialActions()) }
        rule.onNodeWithTag("new_credential_entries_cleared").assertIsDisplayed()
        rule.onNodeWithText("Your entries were cleared for the daily check. Type them again.").assertIsDisplayed()
        // Announced: the notice's text is in a polite live region.
        rule.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
                hasText("Your entries were cleared for the daily check.", substring = true),
        ).assertExists()
    }

    @Test
    fun withoutThatNothingIsSaid() {
        rule.setContent { NewCredentialContent(NewCredentialUiState(), NewCredentialActions()) }
        rule.onNodeWithTag("new_credential_entries_cleared").assertDoesNotExist()
    }
}
