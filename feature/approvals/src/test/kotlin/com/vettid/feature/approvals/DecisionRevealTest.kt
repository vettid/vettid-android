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

    /**
     * (#488 recheck, Low 1) The release gate rose while the activity was recreated: the value seen last is saved, so the restored
     * effect still sees a change and arms the request.
     */
    @Test
    fun aGateRisenDuringARecreationStillCounts() {
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(rule)
        var gated = false // a plain value: changing it recomposes nothing until the restore
        restoration.setContent { CoverChangeEffect(gated) }
        rule.waitForIdle()
        val before = ApprovalsDeciding.coverEpoch.value
        gated = true
        restoration.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        org.junit.Assert.assertNotEquals("the gate that rose meanwhile is a change", before, ApprovalsDeciding.coverEpoch.value)
    }

    /**
     * (#488 recheck, Low 3) A request that closes itself while the transition fades, through the destination's revealing close
     * and the navigation's own front: the request on top that is coming in reveals what is under it settling; the one going out
     * behind it reveals nothing.
     */
    @Test
    fun aRequestClosingItselfMidFadeRevealsFromTheFrontOnly() {
        rule.mainClock.autoAdvance = false
        lateinit var nav: androidx.navigation.NavHostController
        rule.setContent {
            nav = androidx.navigation.compose.rememberNavController()
            androidx.navigation.compose.NavHost(nav, startDestination = "a") {
                composable("a") { Text("a") }
                composable("b") { Text("b") }
            }
        }
        rule.mainClock.advanceTimeBy(16)
        rule.runOnIdle { nav.navigate("b") }
        rule.mainClock.advanceTimeBy(48) // well inside the 700 ms fade
        val b = nav.currentBackStackEntry!!
        val a = nav.previousBackStackEntry!!
        org.junit.Assert.assertFalse(b.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
        var left = 0
        val before = ApprovalsDeciding.coverEpoch.value
        revealingClose(a.id, nav::isFrontEntry) { left++ }()
        org.junit.Assert.assertEquals("the one going out reveals nothing", before, ApprovalsDeciding.coverEpoch.value)
        revealingClose(b.id, nav::isFrontEntry) { left++ }()
        org.junit.Assert.assertNotEquals("the one coming in reveals settling", before, ApprovalsDeciding.coverEpoch.value)
        org.junit.Assert.assertEquals(2, left)
    }

    /**
     * (#488 recheck, Nit 1) A request screen composed for the first time in the frame a call's screen goes (the shell's
     * CoverChangeEffect before it, as in AppShell): its first frame is not settled, though neither the call nor the bump is seen.
     */
    @Test
    fun aRequestComposedAsACallEndsIsNotLiveOnItsFirstFrame() {
        rule.mainClock.autoAdvance = false
        var call by androidx.compose.runtime.mutableStateOf(true)
        var shown by androidx.compose.runtime.mutableStateOf(false)
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            CoverChangeEffect(call)
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCallScreenShown provides call) {
                if (shown) {
                    val settled by rememberDecisionSettled(swapped = false)
                    frames += settled
                    Text(if (settled) "settled" else "settling")
                }
            }
        }
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 2)
        call = false
        shown = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertEquals("its first frame", false, frames.first())
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /**
     * A mark whose change never bumps does not stay: the effect's run with no change clears it (a flip undone before the bump),
     * and so does the effect leaving. Left, it would make a request opened later from the list settle (GC #20745: live).
     */
    @Test
    fun aMarkWithNoChangeDoesNotStay() {
        rule.mainClock.autoAdvance = false
        var present by androidx.compose.runtime.mutableStateOf(false)
        val before = ApprovalsDeciding.coverEpoch.value
        rule.setContent { if (present) CoverChangeEffect(false) }
        rule.mainClock.advanceTimeBy(16)
        ApprovalsDeciding.markCoverChanging()
        present = true // its effect runs with no change
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertFalse("cleared by the run with no change", ApprovalsDeciding.coverChanging)
        org.junit.Assert.assertEquals("and nothing bumped", before, ApprovalsDeciding.coverEpoch.value)
        ApprovalsDeciding.markCoverChanging()
        present = false // the effect goes
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertFalse("cleared when the effect goes", ApprovalsDeciding.coverChanging)
    }

    /** The bump clears the mark: a request opened next from the list is live on its first frame (GC #20745). */
    @Test
    fun theBumpClearsTheMark() {
        rule.mainClock.autoAdvance = false
        var up by androidx.compose.runtime.mutableStateOf(true)
        var shown by androidx.compose.runtime.mutableStateOf(false)
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            CoverChangeEffect(up)
            if (shown) {
                val settled by rememberDecisionSettled(swapped = false)
                frames += settled
                Text(if (settled) "settled" else "settling")
            }
        }
        rule.mainClock.advanceTimeBy(16)
        up = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(32) // the pass that marks, then the bump
        org.junit.Assert.assertFalse("the bump cleared the mark", ApprovalsDeciding.coverChanging)
        shown = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertEquals("its first frame", true, frames.first())
    }

    /**
     * The gate lifting with the shell's own layout: the effect, then a NavHost composed only while not gated. Every request
     * screen is composed afresh in the pass the gate goes, and its first frames are settling.
     */
    @Test
    fun aRequestUnderANavHostComposedAsTheGateLiftsSettles() {
        rule.mainClock.autoAdvance = false
        var gated by androidx.compose.runtime.mutableStateOf(true)
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            CoverChangeEffect(gated)
            if (!gated) {
                val nav = androidx.navigation.compose.rememberNavController()
                androidx.navigation.compose.NavHost(nav, startDestination = "request") {
                    composable("request") {
                        val settled by rememberDecisionSettled(swapped = false)
                        frames += settled
                        Text(if (settled) "settled" else "settling")
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 2)
        gated = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(48)
        org.junit.Assert.assertTrue("composed", frames.isNotEmpty())
        org.junit.Assert.assertTrue("no frame live after the gate: $frames", frames.none { it })
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /**
     * The shell's own covers ([ShellCovers], as AppShell composes them around its NavHost): each change of either bumps the
     * epoch, and a request screen composed for the first time in the pass the gate lifts or a call's screen goes starts armed.
     * Wrapping an effect in `key(…)` (a new effect each change, which then sees no change) or composing it after the host fails.
     */
    @Test
    fun theShellsCoversArmARequestComposedInThePassEitherGoes() {
        rule.mainClock.autoAdvance = false
        var gated by androidx.compose.runtime.mutableStateOf(true)
        var call by androidx.compose.runtime.mutableStateOf(false)
        var shown by androidx.compose.runtime.mutableStateOf(true)
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            ShellCovers(gated = gated, call = call) {
                androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCallScreenShown provides call) {
                    if (!gated && shown) {
                        val nav = androidx.navigation.compose.rememberNavController()
                        androidx.navigation.compose.NavHost(nav, startDestination = "request") {
                            composable("request") {
                                val settled by rememberDecisionSettled(swapped = false)
                                frames += settled
                                Text(if (settled) "settled" else "settling")
                            }
                        }
                    }
                }
            }
        }
        fun pass(ms: Long) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            rule.mainClock.advanceTimeBy(ms)
        }
        pass(DECISION_SETTLE_MS * 2)
        org.junit.Assert.assertTrue("nothing under the gate", frames.isEmpty())

        // The gate lifts: the NavHost and its request are composed afresh in that pass.
        var epoch = ApprovalsDeciding.coverEpoch.value
        gated = false
        pass(48)
        org.junit.Assert.assertNotEquals("the gate's change bumps", epoch, ApprovalsDeciding.coverEpoch.value)
        org.junit.Assert.assertTrue("composed", frames.isNotEmpty())
        org.junit.Assert.assertTrue("no frame live after the gate: $frames", frames.none { it })
        pass(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()

        // A call's screen comes up and the request goes; the call ends in the pass the request is composed again.
        epoch = ApprovalsDeciding.coverEpoch.value
        call = true
        shown = false
        pass(DECISION_SETTLE_MS * 2)
        org.junit.Assert.assertNotEquals("the call's coming bumps", epoch, ApprovalsDeciding.coverEpoch.value)
        epoch = ApprovalsDeciding.coverEpoch.value
        frames.clear()
        call = false
        shown = true
        pass(16)
        org.junit.Assert.assertEquals("its first frame as the call goes", false, frames.first())
        pass(32)
        org.junit.Assert.assertNotEquals("the call's going bumps", epoch, ApprovalsDeciding.coverEpoch.value)
        pass(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /**
     * System Back on a critical use's result over request A is the NavHost's own pop, and A is live at once (the chosen
     * behaviour: only the screen's own close and its in-place primary reveal settling). Pinned so a change is deliberate.
     */
    @Test
    fun systemBackOnACriticalResultRevealsTheRequestUnderItLive() {
        rule.mainClock.autoAdvance = false
        lateinit var nav: androidx.navigation.NavHostController
        lateinit var back: androidx.activity.OnBackPressedDispatcher
        val frames = mutableListOf<Boolean>()
        val use = Approval.CriticalUse("u1", "c1", "Key", "Seed", "sign", "", "00", null, now, null)
        rule.setContent {
            back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            nav = androidx.navigation.compose.rememberNavController()
            androidx.navigation.compose.NavHost(nav, startDestination = "a") {
                composable("a") {
                    val settled by rememberDecisionSettled(swapped = false)
                    frames += settled
                    Text(if (settled) "settled" else "settling")
                }
                composable("result") { CriticalResult("ok", use, onFinish = {}, modifier = androidx.compose.ui.Modifier) }
            }
        }
        rule.mainClock.advanceTimeBy(16)
        rule.runOnIdle { nav.navigate("result") }
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 2)
        frames.clear()
        rule.runOnIdle { back.onBackPressed() }
        rule.mainClock.advanceTimeBy(64) // the pop's first frames, well inside its fade
        org.junit.Assert.assertEquals(listOf("a"), nav.currentBackStack.value.mapNotNull { it.destination.route })
        org.junit.Assert.assertTrue("A is composed again", frames.isNotEmpty())
        org.junit.Assert.assertEquals("A's first frame after the pop", true, frames.first())
    }

    /**
     * A request already composed and live when a call's screen comes up is armed in that same pass (not only after its
     * SideEffect), so no frame under the call counts as settled.
     */
    @Test
    fun aRequestIsArmedInThePassACallScreenComesUp() {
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
        org.junit.Assert.assertEquals(true, frames.last())
        frames.clear()
        call = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertEquals("the pass the call comes up", false, frames.first())
    }
}
