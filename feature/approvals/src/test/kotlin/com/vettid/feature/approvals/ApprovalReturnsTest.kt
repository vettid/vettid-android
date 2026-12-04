package com.vettid.feature.approvals

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.vettid.core.data.social.Approval
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vettid.core.ui.components.LocalCheckComing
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
        assertFalse(criticalLeavesByItself(CRITICAL_NO_STATUS))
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

    private fun staysOnScreen(o: DeviceOutcome) {
        var left = 0
        show(o) { left++ }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS * 5)
        assertEquals(0, left)
        rule.onNodeWithTag("device_outcome").assertExists()
    }

    @Test
    fun aReferralStaysOnScreen() = staysOnScreen(DeviceOutcome.Referred)

    @Test
    fun aNoLongerWaitingStaysOnScreen() = staysOnScreen(DeviceOutcome.NoLongerWaiting)

    // --- a critical use's result ---

    private fun showCritical(status: String?, onFinish: () -> Unit) {
        val critical = Approval.CriticalUse("u1", "c1", "Key", "Seed", "sign", "", "00", null, now, null)
        rule.mainClock.autoAdvance = false
        rule.setContent { CriticalResult(status ?: CRITICAL_NO_STATUS, critical, onFinish, androidx.compose.ui.Modifier) }
    }

    @Test
    fun aCriticalUseThatRanLeavesAfterTheConfirmation() {
        var left = 0
        showCritical("ok") { left++ }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS - 100)
        assertEquals(0, left)
        rule.mainClock.advanceTimeBy(200)
        assertEquals(1, left)
    }

    private fun criticalStays(status: String?) {
        var left = 0
        showCritical(status) { left++ }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS * 5)
        assertEquals(0, left)
        rule.onNodeWithTag("critical_result").assertExists()
    }

    @Test
    fun aCriticalUseThatWasUnavailableStays() = criticalStays("unavailable")

    @Test
    fun aCriticalUseThatWasUnsuitableStays() = criticalStays("unsuitable")

    @Test
    fun aCriticalUseWithNoStatusStays() = criticalStays(null)

    // --- only while in front, and the accessibility timeout ---

    private fun showIn(owner: LifecycleOwner, check: Boolean, manager: AccessibilityManager?, onFinish: () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides owner,
                LocalCheckComing provides check,
                LocalAccessibilityManager provides manager,
            ) {
                ApprovalDetailScreen(
                    ApprovalDetailUiState(ask.key, ask, outcome = DeviceOutcome.Approved("ok")),
                    DecisionActions(onFinish = onFinish),
                )
            }
        }
    }

    private class Owner(initial: Lifecycle.State) : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).also { it.currentState = initial }
    }

    @Test
    fun nothingLeavesWhileTheAppIsNotResumedAndItLeavesOnceBackInFront() {
        val owner = Owner(Lifecycle.State.STARTED)
        var left = 0
        showIn(owner, false, null) { left++ }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS * 5)
        assertEquals(0, left)
        rule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS - 100)
        assertEquals(0, left)
        rule.mainClock.advanceTimeBy(300)
        assertEquals(1, left)
    }

    @Test
    fun nothingLeavesWhileTheDailyCheckIsComing() {
        var left = 0
        showIn(Owner(Lifecycle.State.RESUMED), true, null) { left++ }
        rule.mainClock.advanceTimeBy(CONFIRMATION_MS * 5)
        assertEquals(0, left)
    }

    private fun manager(timeout: Long) = object : AccessibilityManager {
        override fun calculateRecommendedTimeoutMillis(
            originalTimeoutMillis: Long,
            containsIcons: Boolean,
            containsText: Boolean,
            containsControls: Boolean,
        ) = timeout
    }

    @Test
    fun theAccessibilityTimeoutIsHonoredAndTouchExplorationKeepsTheScreen() {
        var left = 0
        showIn(Owner(Lifecycle.State.RESUMED), false, manager(3_000)) { left++ }
        rule.mainClock.advanceTimeBy(2_500)
        assertEquals(0, left)
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals(1, left)
    }

    @Test
    fun withTouchExplorationItStaysUntilOk() {
        var left = 0
        showIn(Owner(Lifecycle.State.RESUMED), false, manager(Long.MAX_VALUE)) { left++ }
        rule.mainClock.advanceTimeBy(60_000)
        assertEquals(0, left)
    }
}
