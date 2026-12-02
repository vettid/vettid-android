package com.vettid.feature.approvals

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.vettid.core.data.social.AnswerOutcome
import com.vettid.core.data.social.Approval
import com.vettid.core.ui.components.ShellChrome
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/** (GC #20099, owner-approved texts #22416) Each outcome's line under its request's row; none without one. */
@RunWith(RobolectricTestRunner::class)
class AnswerOutcomeRowTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = Instant.parse("2026-10-04T12:00:00Z")
    private val auth = Approval.Authentication("a1", "c1", null, now, null, "Sam")

    private fun shown(outcome: AnswerOutcome?) {
        val state = ApprovalsUiState(
            loading = false, approvals = listOf(auth), outcomes = outcome?.let { mapOf(auth.key to it) } ?: emptyMap(),
        )
        rule.setContent { ApprovalsScreen(state, ShellChrome("Sam", onMenuClick = {}, onAvatarClick = {})) }
    }

    @Test
    fun notSent() {
        shown(AnswerOutcome.NOT_SENT)
        rule.onNodeWithText("Your answer wasn't sent. Open it to try again.").assertIsDisplayed()
    }

    @Test
    fun notAccepted() {
        shown(AnswerOutcome.NOT_ACCEPTED)
        rule.onNodeWithText("Your answer wasn't accepted. Open it to see why.").assertIsDisplayed()
    }

    @Test
    fun askedAgain() {
        shown(AnswerOutcome.ASKED_AGAIN)
        rule.onNodeWithText("Asked again. Open it to answer.").assertIsDisplayed()
    }

    @Test
    fun noOutcomeNoLine() {
        shown(null)
        rule.onNodeWithTag("approval_${auth.key}").assertIsDisplayed()
        rule.onNodeWithTag("approval_outcome_${auth.key}").assertDoesNotExist()
    }
}
