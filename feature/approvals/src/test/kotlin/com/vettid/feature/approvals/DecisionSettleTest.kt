package com.vettid.feature.approvals

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.vettid.core.data.social.Approval
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/**
 * (owner decision a, GC #20668) A request's screen takes no decision for a second after it opens: a tap meant for the screen it
 * replaced cannot land on Approve, Allow or Deny.
 */
@RunWith(RobolectricTestRunner::class)
class DecisionSettleTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = Instant.now()
    private val session = Approval.DeviceRequest(
        "device.session.pending", "s1", "Build bot", "agent", null, now, now.plusSeconds(600), deviceId = "A", seconds = 3_600,
    )

    @Test
    fun theDecisionsAreDisabledWhileSettling() {
        rule.setContent {
            ApprovalDetailScreen(ApprovalDetailUiState(key = session.key, approval = session, settling = true), DecisionActions())
        }
        rule.onNodeWithText("Allow").assertIsNotEnabled()
        rule.onNodeWithText("Deny").assertIsNotEnabled()
    }

    @Test
    fun theDecisionsAreEnabledOnceSettled() {
        rule.setContent {
            ApprovalDetailScreen(ApprovalDetailUiState(key = session.key, approval = session), DecisionActions())
        }
        rule.onNodeWithText("Allow").assertIsEnabled()
        rule.onNodeWithText("Deny").assertIsEnabled()
    }

    @Test
    fun itSettlesAfterASecond() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val settled by rememberDecisionSettled()
            Text(if (settled) "settled" else "settling")
        }
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS - 100)
        rule.onNodeWithText("settling").assertExists()
        rule.mainClock.advanceTimeBy(200)
        rule.onNodeWithText("settled").assertExists()
    }
}
