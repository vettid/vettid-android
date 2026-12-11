package com.vettid.core.ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** "Get the update" (ANDROID-PLAN 0.1.153 §4): the owner-approved texts, and what is left on screen when no app opens it. */
@RunWith(RobolectricTestRunner::class)
class GetTheUpdateTest {
    @get:Rule
    val rule = createComposeRule()

    private fun show(link: UpdateLink?) = rule.setContent {
        CompositionLocalProvider(LocalUpdateLink provides link) {
            NoticeCard(NoticeKind.WARNING, "Couldn't unlock", "Update the app")
            GetTheUpdate()
        }
    }

    @Test
    fun anOpenedAddressLeavesTheButtonAndNoNotice() {
        var opened = 0
        show {
            opened++
            null
        }
        rule.onNodeWithText("Get the update").assertIsDisplayed().performClick()
        assertEquals(1, opened)
        rule.onNodeWithTag("get_the_update_failed").assertDoesNotExist()
    }

    @Test
    fun withNoAppForTheAddressTheMessageAndButtonStayAndTheNoticeNamesIt() {
        var opened = 0
        show {
            opened++
            "https://vettid.org/download/"
        }
        rule.onNodeWithTag("get_the_update").performClick()
        rule.onNodeWithText("Couldn't open https://vettid.org/download/. Go there from another device or browser.").assertExists()
        rule.onNodeWithText("Update the app").assertExists()
        // The button stays and can be tried again.
        rule.onNodeWithText("Get the update").assertIsDisplayed().performClick()
        assertEquals(2, opened)
    }

    @Test
    fun withoutALinkNothingIsShown() {
        show(null)
        rule.onNodeWithTag("get_the_update").assertDoesNotExist()
    }
}
