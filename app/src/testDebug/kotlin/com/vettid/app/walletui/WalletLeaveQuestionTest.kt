package com.vettid.app.walletui

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** (Owner b, GC #20067) The wallet build's leave question: the owner's words, Discard discards, Cancel cancels. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WalletLeaveQuestionTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun theQuestionAsksWithTheOwnersWordsAndEachButtonDoesItsOwn() {
        val taps = mutableListOf<String>()
        rule.setContent { WalletLeaveQuestion(onDiscard = { taps += "discard" }, onCancel = { taps += "cancel" }) }
        rule.onNodeWithTag("wallet_send_leave_confirm").assertExists()
        rule.onNodeWithText("Discard this payment?").assertExists()
        rule.onNodeWithText("What you typed is dropped. Nothing was signed or sent.").assertExists()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("cancel"), taps)
        rule.onNodeWithText("Discard").performClick()
        assertEquals(listOf("cancel", "discard"), taps)
    }
}
