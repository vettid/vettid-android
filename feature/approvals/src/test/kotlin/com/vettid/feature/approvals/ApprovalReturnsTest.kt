package com.vettid.feature.approvals

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.vettid.core.data.social.Approval
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** (owner, 2026-12-04) A plain success is said for a second and the screen leaves by itself; a failure stays. */
@RunWith(RobolectricTestRunner::class)
class ApprovalReturnsTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = Instant.now()
    private val ask = Approval.DeviceRequest(
        "approval.pending", "h1", "Build bot", "agent", "agent.request", now, now.plusSeconds(300), deviceId = "A",
    )

    @Test
    fun onlyAPlainSuccessLeavesByItself() {
        assertTrue(DeviceOutcome.Approved("ok").leavesByItself)
        assertTrue(DeviceOutcome.Approved("ok", AgentWay.RUN).leavesByItself)
        assertTrue(DeviceOutcome.Denied.leavesByItself)
        assertTrue(DeviceOutcome.Allowed(null).leavesByItself)
        assertFalse(DeviceOutcome.Approved("ok", AgentWay.RUN, pinRecorded = true, item = "Key").leavesByItself)
        assertFalse(DeviceOutcome.Approved("forbidden").leavesByItself)
        assertFalse(DeviceOutcome.Approved(null).leavesByItself)
        assertFalse(DeviceOutcome.Referred.leavesByItself)
        assertFalse(DeviceOutcome.NoLongerWaiting.leavesByItself)
        assertTrue(criticalLeavesByItself("ok"))
        assertFalse(criticalLeavesByItself("unavailable"))
    }

    private fun show(outcome: DeviceOutcome, onFinish: () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ApprovalDetailScreen(ApprovalDetailUiState(ask.key, ask, outcome = outcome), DecisionActions(onFinish = onFinish))
        }
    }

    @Test
    fun anApprovalIsShownThenLeavesAfterTheConfirmation() {
        var left = 0
        show(DeviceOutcome.Approved("ok")) { left++ }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS - 100)
        rule.onNodeWithTag("device_outcome").assertExists()
        assertEquals(0, left)
        rule.mainClock.advanceTimeBy(200)
        assertEquals(1, left)
    }

    @Test
    fun aFailedAnswerStaysUntilTheMemberTapsOk() {
        var left = 0
        show(DeviceOutcome.Approved("forbidden")) { left++ }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS * 5)
        assertEquals(0, left)
        rule.onNodeWithTag("device_outcome").assertExists()
    }

    @Test
    fun aDenialLeavesToo() {
        var left = 0
        show(DeviceOutcome.Denied) { left++ }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS + 100)
        assertEquals(1, left)
    }
}
