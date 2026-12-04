package com.vettid.feature.approvals

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.compose.composable
import com.vettid.core.data.social.Approval
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/**
 * (owner a, GC #21755, and the #488 pair) What a request screen reveals and what arms it: a self-close and the in-place primary
 * reveal from the entry in front only; a call's screen or the credential overlay arms the request while up; the release gate's
 * lifting arms it.
 */
@RunWith(RobolectricTestRunner::class)
class DecisionRevealTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = Instant.now()
    private val session = Approval.DeviceRequest(
        "device.session.pending", "s1", "Build bot", "agent", null, now, now.plusSeconds(600), deviceId = "A", seconds = 3_600,
    )

    /** The screen closing itself closes through the revealing close (the destination's, which reveals while in front). */
    @Test
    fun aDoneScreenClosesRevealing() {
        var back = 0
        var revealing = 0
        rule.setContent {
            ApprovalDetailScreen(
                ApprovalDetailUiState(key = session.key, approval = session, done = true),
                DecisionActions(onBack = { back++ }, onCloseRevealing = { revealing++ }),
            )
        }
        rule.waitForIdle()
        org.junit.Assert.assertEquals(1, revealing)
        org.junit.Assert.assertEquals(0, back)
    }

    /** The revealing close arms what it reveals only from the entry in front; behind another it only leaves. */
    @Test
    fun theRevealingCloseRevealsOnlyFromTheFront() {
        var left = 0
        val before = ApprovalsDeciding.coverEpoch.value
        closeRevealing(inFront = false) { left++ }
        org.junit.Assert.assertEquals(before, ApprovalsDeciding.coverEpoch.value)
        closeRevealing(inFront = true) { left++ }
        org.junit.Assert.assertNotEquals(before, ApprovalsDeciding.coverEpoch.value)
        org.junit.Assert.assertEquals(2, left)
    }

    /**
     * (#488 pair, item 1) During a transition's fade the entry coming in is the one in front at once, while its lifecycle is only
     * STARTED: the front is the navigation's, so a request that closes itself then reveals the one under it settling.
     */
    @Test
    fun theEntryComingInIsInFrontDuringTheFade() {
        rule.mainClock.autoAdvance = false
        lateinit var nav: androidx.navigation.NavHostController
        var bEntry: androidx.navigation.NavBackStackEntry? = null
        rule.setContent {
            nav = androidx.navigation.compose.rememberNavController()
            androidx.navigation.compose.NavHost(nav, startDestination = "a") {
                composable("a") { Text("a") }
                composable("b") { e -> bEntry = e; Text("b") }
            }
        }
        rule.mainClock.advanceTimeBy(16)
        rule.runOnIdle { nav.navigate("b") }
        rule.mainClock.advanceTimeBy(48) // well inside the 700 ms fade
        val b = bEntry!!
        org.junit.Assert.assertFalse(
            "the entry coming in is not RESUMED yet",
            b.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED),
        )
        org.junit.Assert.assertTrue(nav.isFrontEntry(b.id))
        val a = nav.previousBackStackEntry!!
        org.junit.Assert.assertFalse(nav.isFrontEntry(a.id))
    }

    /** (#488 pair, item 3) The withdrawn and gone screens' primary, where Approve was, closes revealing; their Back stays plain. */
    @Test
    fun theInPlacePrimaryClosesRevealing() {
        val auth = Approval.Authentication(
            "a1", "c1", "Sign in", java.time.Instant.parse("2099-01-01T00:00:00Z"), null, "Sam Lee",
            com.vettid.core.data.social.AuthPurpose.SIGNIN, "42",
        )
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val cases = listOf(
            Triple("withdrawn", ApprovalDetailUiState(auth.key, auth, withdrawn = true), ctx.getString(R.string.approvals_withdrawn_close)),
            Triple("gone", ApprovalDetailUiState(auth.key, auth, gone = true), ctx.getString(R.string.approvals_back)),
        )
        var which by androidx.compose.runtime.mutableIntStateOf(0)
        var back = 0
        var revealing = 0
        rule.setContent {
            ApprovalDetailScreen(cases[which].second, DecisionActions(onBack = { back++ }, onCloseRevealing = { revealing++ }))
        }
        for ((n, case) in cases.withIndex()) {
            back = 0
            revealing = 0
            which = n
            rule.waitForIdle()
            rule.onNode(androidx.compose.ui.test.hasClickAction() and androidx.compose.ui.test.hasText(case.third)).performClick()
            rule.waitForIdle()
            org.junit.Assert.assertEquals(case.first, 1, revealing)
            org.junit.Assert.assertEquals(case.first, 0, back)
        }
    }

    /**
     * (#488 pair, item 2) A call's screen over an open request arms it by itself, with no epoch bump yet (the bump comes a frame
     * after the screen goes): the first frame after it goes is not settled.
     */
    @Test
    fun aCallScreenArmsTheRequestWithoutTheBump() {
        rule.mainClock.autoAdvance = false
        var call by androidx.compose.runtime.mutableStateOf(false)
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCallScreenShown provides call) {
                val settled by rememberDecisionSettled(swapped = false)
                frames += settled
                Text(if (settled) "settled" else "settling")
            }
        }
        rule.mainClock.advanceTimeBy(16)
        rule.onNodeWithText("settled").assertExists() // opened before the cover came up
        call = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 2)
        frames.clear()
        call = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertTrue("no frame after the call settled", frames.isNotEmpty() && frames.none { it })
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /** The same for "This phone can't use your vault", with no epoch bump. */
    @Test
    fun theCredentialOverlayArmsTheRequestWithoutTheBump() {
        rule.mainClock.autoAdvance = false
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            val settled by rememberDecisionSettled(swapped = false)
            frames += settled
            Text(if (settled) "settled" else "settling")
        }
        rule.mainClock.advanceTimeBy(16)
        rule.onNodeWithText("settled").assertExists()
        try {
            ApprovalsDeciding.overlay(true)
            rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 2)
            frames.clear()
            ApprovalsDeciding.overlay(false)
            rule.mainClock.advanceTimeBy(16)
            org.junit.Assert.assertTrue("no frame after the overlay settled", frames.isNotEmpty() && frames.none { it })
            rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
            rule.onNodeWithText("settled").assertExists()
        } finally {
            ApprovalsDeciding.overlay(false)
        }
    }

    /** (#488 pair, item 4) A request open across the release gate settles a second when the gate lifts (the shell's cover). */
    @Test
    fun aRequestOpenAcrossTheReleaseGateSettlesWhenItLifts() {
        rule.mainClock.autoAdvance = false
        var gated by androidx.compose.runtime.mutableStateOf(false)
        rule.setContent {
            CoverChangeEffect(gated)
            if (!gated) {
                val settled by rememberDecisionSettled(swapped = false)
                Text(if (settled) "settled" else "settling")
            }
        }
        rule.mainClock.advanceTimeBy(16)
        rule.onNodeWithText("settled").assertExists()
        gated = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 2)
        gated = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(32)
        rule.onNodeWithText("settling").assertExists()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }
}
