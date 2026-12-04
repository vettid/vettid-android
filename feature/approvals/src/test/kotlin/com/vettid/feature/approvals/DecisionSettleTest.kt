package com.vettid.feature.approvals

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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

    /** The generic request screen (a share decision): Approve and Deny wait too. */
    @Test
    fun theGenericScreenWaitsToo() {
        val share = Approval.ShareDecision(
            "r1", "c1", null, listOf(com.vettid.core.data.social.ShareItem("i1", "i1", "medical", "data")), "tagged", now,
        )
        rule.setContent {
            ApprovalDetailScreen(ApprovalDetailUiState(key = share.key, approval = share, settling = true), DecisionActions())
        }
        rule.onNodeWithText("Share the ticked items").assertIsNotEnabled()
    }

    /** The route draws its state settling until the second has passed, and as it is after. */
    @Test
    fun theRouteDrawsItsStateSettlingFirst() {
        val s = ApprovalDetailUiState(key = session.key, approval = session)
        org.junit.Assert.assertTrue(shownWhile(s, settled = false).settling)
        org.junit.Assert.assertEquals(s, shownWhile(s, settled = true))
    }

    /** The generic screen's Deny and tertiary (end access on a renewal) wait too. */
    @Test
    fun theGenericDenyAndTertiaryWait() {
        val share = Approval.ShareDecision(
            "r1", "c1", null, listOf(com.vettid.core.data.social.ShareItem("i1", "i1", "medical", "data")), "tagged", now,
        )
        rule.setContent {
            ApprovalDetailScreen(
                ApprovalDetailUiState(key = share.key, approval = share, settling = true, renewalUntil = now.plusSeconds(600)),
                DecisionActions(),
            )
        }
        rule.onNodeWithText("Do not share").assertIsNotEnabled()
        rule.onNodeWithTag("tertiary_action").assertIsNotEnabled()
    }

    /** Every decision and every choice the screen passes on takes effect only once settled, the permission prompt included. */
    @Test
    fun theGuardedActionsWaitForTheSecond() {
        val calls = mutableListOf<String>()
        val raw = DecisionActions(
            onApprove = { calls += "approve" }, onDeny = { calls += "deny" }, onToggleShareItem = { calls += "share" },
            onToggleGrant = { calls += "grant" }, onAnswerGrant = { _, _ -> calls += "answer" }, onGrantUses = { calls += "uses" },
            onGrantExpiresIn = { calls += "expires" }, onAskEndAccess = { calls += "askEnd" }, onEndAccess = { calls += "end" },
            onAskMute = { calls += "askMute" }, onMute = { calls += "mute" }, onChooseSeconds = { calls += "seconds" },
            onShareOnce = { calls += "once" }, onPermissionAsked = { calls += "prompt"; true }, onShareWhile = { calls += "while" },
            onNotNow = { calls += "notNow" }, onBack = { calls += "back" },
        )
        var settled = false
        fun all(a: DecisionActions): Boolean {
            a.onApprove(); a.onDeny(); a.onToggleShareItem("i"); a.onToggleGrant(0); a.onAnswerGrant(0, "i"); a.onGrantUses(1)
            a.onGrantExpiresIn(1L); a.onAskEndAccess(); a.onEndAccess(); a.onAskMute(); a.onMute(); a.onChooseSeconds(60)
            a.onShareOnce(); val p = a.onPermissionAsked(); a.onShareWhile(); a.onNotNow(); a.onBack()
            return p
        }
        val g = guarded({ settled }, raw)
        org.junit.Assert.assertFalse("the prompt is not taken while settling", all(g))
        org.junit.Assert.assertEquals("only Back while settling", listOf("back"), calls)
        calls.clear()
        settled = true
        org.junit.Assert.assertTrue(all(g))
        org.junit.Assert.assertEquals(17, calls.size)
    }

    /** The route draws its state through the guard: its actions guarded, its state settling. */
    @Test
    fun theRouteUsesTheGuard() {
        val src = java.io.File("src/main/kotlin/com/vettid/feature/approvals/ApprovalsScreen.kt").readLines().map { it.trim() }
        val lines = listOf(
            "val settled by rememberDecisionSettled(swapped = entry.toRoute<ApprovalDetailRoute>().swapped)",
            "shownWhile(state, settled),",
            "guarded({ settled }, DecisionActions(",
        )
        for (line in lines) {
            org.junit.Assert.assertTrue(line, src.contains(line))
        }
    }

    /** The second counts only while the screen is in front: not under the daily check's cover, and again from the start after it. */
    @Test
    fun itSettlesOnlyInFront() {
        rule.mainClock.autoAdvance = false
        var covered by androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCheckCovered provides covered) {
                val settled by rememberDecisionSettled()
                Text(if (settled) "settled" else "settling")
            }
        }
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 3)
        rule.onNodeWithText("settling").assertExists()
        rule.runOnIdle {
            covered = false
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame() // the composition sees the cover gone, and the second starts
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS - 100)
        rule.onNodeWithText("settling").assertExists()
        rule.mainClock.advanceTimeBy(200)
        rule.onNodeWithText("settled").assertExists()
        rule.runOnIdle {
            covered = true
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithText("settling").assertExists()
    }

    private fun settleUnder(content: @androidx.compose.runtime.Composable (@androidx.compose.runtime.Composable () -> Unit) -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            content {
                val settled by rememberDecisionSettled()
                Text(if (settled) "settled" else "settling")
            }
        }
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 3)
    }

    /** The second does not run while the lifecycle is below RESUMED (the app in the background, the entry not in front). */
    @Test
    fun itNeedsResumed() {
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)
            override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
        }
        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.STARTED
        settleUnder { inner ->
            androidx.compose.runtime.CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) { inner() }
        }
        rule.onNodeWithText("settling").assertExists()
    }

    /** Nor in the frames before the daily check decides (LocalCheckComing). */
    @Test
    fun itWaitsForTheCheckComing() {
        settleUnder { inner ->
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCheckComing provides true) { inner() }
        }
        rule.onNodeWithText("settling").assertExists()
    }

    /** Nor under a call screen drawn over the shell, and it takes the decisions away at once when one comes. */
    @Test
    fun itWaitsUnderACallScreen() {
        var call by androidx.compose.runtime.mutableStateOf(true)
        settleUnder { inner ->
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCallScreenShown provides call) { inner() }
        }
        rule.onNodeWithText("settling").assertExists()
        rule.runOnIdle {
            call = false
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
        rule.runOnIdle {
            call = true
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithText("settling").assertExists()
    }

    /** Try again (an end of access that failed) is shown disabled while settling. */
    @Test
    fun tryAgainWaits() {
        rule.setContent {
            ApprovalDetailScreen(
                ApprovalDetailUiState(
                    key = session.key, approval = session, settling = true, renewalUntil = now.plusSeconds(600),
                    endFailure = EndFailure(com.vettid.core.data.vault.FailureKind.NETWORK, null),
                ),
                DecisionActions(),
            )
        }
        rule.onNodeWithTag("end_retry").assertIsNotEnabled()
    }

    /** (owner decision a, GC #20745) A screen not swapped in by a held tap is live at once, with nothing to wait for. */
    @Test
    fun aScreenNotSwappedInIsLiveAtOnce() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val settled by rememberDecisionSettled(swapped = false)
            Text(if (settled) "settled" else "settling")
        }
        rule.onNodeWithText("settled").assertExists()
    }

    /** Not even behind the check's cover: only a swapped-in screen waits for the front (GC #20745). */
    @Test
    fun aScreenNotSwappedInIsLiveUnderTheCover() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCheckCovered provides true) {
                val settled by rememberDecisionSettled(swapped = false)
                Text(if (settled) "settled" else "settling")
            }
        }
        rule.onNodeWithText("settled").assertExists()
    }

    /** A swapped-in screen settles after the second, as before. */
    @Test
    fun aSwappedInScreenSettles() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val settled by rememberDecisionSettled(swapped = true)
            Text(if (settled) "settled" else "settling")
        }
        rule.onNodeWithText("settling").assertExists()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /** (GC #20745) A route is live unless the shell marks it swapped in, and the list opens its requests live. */
    @Test
    fun aRouteIsLiveByDefaultAndTheListOpensLive() {
        org.junit.Assert.assertFalse(ApprovalDetailRoute("k").swapped)
        val src = java.io.File("src/main/kotlin/com/vettid/feature/approvals/ApprovalsScreen.kt").readLines().map { it.trim() }
        org.junit.Assert.assertTrue(src.any { it.startsWith("onOpen = { navigate(ApprovalDetailRoute(it, swapped = false)) },") })
        org.junit.Assert.assertEquals("the route is made in one place in the list", 1, src.count { "ApprovalDetailRoute(it" in it })
    }

    /**
     * (owner decision GC #21550, 2) A request open when a cover comes up (the app lock, the vault's unlock: the open app's
     * screens leave and come back, their state saved) is not settled on the first frame after it lifts.
     */
    @Test
    fun aRequestRestoredAfterTheLockIsNotSettledOnItsFirstFrame() {
        rule.mainClock.autoAdvance = false
        var locked by androidx.compose.runtime.mutableStateOf(false)
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            val holder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (locked) {
                Text("locked")
            } else {
                holder.SaveableStateProvider("app") {
                    val settled by rememberDecisionSettled(swapped = false)
                    frames += settled
                    Text(if (settled) "settled" else "settling")
                }
            }
        }
        rule.mainClock.advanceTimeBy(16)
        rule.onNodeWithText("settled").assertExists()
        // The lock engages: the app arms the second as it does so, then the open app's screens leave.
        ApprovalsDeciding.coverUp()
        locked = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        rule.onNodeWithText("locked").assertExists()
        frames.clear()
        locked = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertEquals("the first frame after the lock", false, frames.first())
        rule.onNodeWithText("settling").assertExists()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /** (GC #21550, 2) Under the daily check: not settled on the first frame after the check lifts. */
    @Test
    fun aRequestUnderTheDailyCheckIsNotSettledOnTheFirstFrameAfterIt() {
        rule.mainClock.autoAdvance = false
        var covered by androidx.compose.runtime.mutableStateOf(false)
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCheckCovered provides covered) {
                val settled by rememberDecisionSettled(swapped = false)
                frames += settled
                Text(if (settled) "settled" else "settling")
            }
        }
        rule.mainClock.advanceTimeBy(16)
        rule.onNodeWithText("settled").assertExists()
        ApprovalsDeciding.coverUp()
        covered = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 2)
        frames.clear()
        covered = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertEquals("the first frame after the check", false, frames.first())
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /** A screen opened since the last cover, not swapped, is live at once; a rotation keeps it so. */
    @Test
    fun aScreenOpenedSinceTheLastCoverIsLive() {
        ApprovalsDeciding.coverUp()
        rule.setContent {
            val settled by rememberDecisionSettled(swapped = false)
            Text(if (settled) "settled" else "settling")
        }
        rule.onNodeWithText("settled").assertExists()
    }

    /**
     * (GC #21550, 2) A live screen, still in front, settles again when a cover comes up (its epoch changes), then goes live
     * after the second.
     */
    @Test
    fun aLiveScreenSettlesAgainWhenACoverComesUp() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val settled by rememberDecisionSettled(swapped = false)
            Text(if (settled) "settled" else "settling")
        }
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
        ApprovalsDeciding.coverUp()
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(100) // the new epoch, then the effect's reset: a few frames, well under the second
        rule.onNodeWithText("settling").assertExists()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /** A screen that leaves the composition and comes back, under a saveable holder (another screen on top, then gone). */
    private fun hideable(hidden: androidx.compose.runtime.MutableState<Boolean>, frames: MutableList<Boolean>? = null) {
        rule.setContent {
            val holder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (hidden.value) {
                Text("hidden")
            } else {
                holder.SaveableStateProvider("req") {
                    val settled by rememberDecisionSettled(swapped = false)
                    frames?.add(settled)
                    Text(if (settled) "settled" else "settling")
                }
            }
        }
    }

    private fun flip(state: androidx.compose.runtime.MutableState<Boolean>, to: Boolean) {
        state.value = to
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
    }

    /** (owner a, GC #21755, 2) The request screen on top closes itself: the one it reveals settles a second first. */
    @Test
    fun aRequestRevealedBySelfCloseSettles() {
        rule.mainClock.autoAdvance = false
        val hidden = androidx.compose.runtime.mutableStateOf(false)
        val frames = mutableListOf<Boolean>()
        hideable(hidden, frames)
        rule.mainClock.advanceTimeBy(16)
        rule.onNodeWithText("settled").assertExists()
        flip(hidden, true) // another request's screen opened over it
        ApprovalsDeciding.revealing() // that screen's answer landed: it closes itself
        frames.clear()
        flip(hidden, false)
        org.junit.Assert.assertEquals("the first frame after the reveal", false, frames.first())
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /** Its live counterpart: the screen on top left by the member's Back (no self-close), the one under is live. */
    @Test
    fun aRequestRevealedByBackIsLive() {
        rule.mainClock.autoAdvance = false
        val hidden = androidx.compose.runtime.mutableStateOf(false)
        hideable(hidden)
        rule.mainClock.advanceTimeBy(16)
        flip(hidden, true)
        flip(hidden, false)
        rule.onNodeWithText("settled").assertExists()
    }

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
                androidx.navigation.compose.composable("a") { Text("a") }
                androidx.navigation.compose.composable("b") { e -> bEntry = e; Text("b") }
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

    /** (owner a, GC #21755, 1) A call's screen comes up over a live request and closes: the request settles a second first. */
    @Test
    fun aRequestUnderACallThatClosesSettles() {
        rule.mainClock.autoAdvance = false
        var call by androidx.compose.runtime.mutableStateOf(false)
        val frames = mutableListOf<Boolean>()
        rule.setContent {
            CoverChangeEffect(call)
            androidx.compose.runtime.CompositionLocalProvider(com.vettid.core.ui.components.LocalCallScreenShown provides call) {
                val settled by rememberDecisionSettled(swapped = false)
                frames += settled
                Text(if (settled) "settled" else "settling")
            }
        }
        rule.mainClock.advanceTimeBy(16)
        rule.onNodeWithText("settled").assertExists()
        call = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 2)
        frames.clear()
        call = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertEquals("the first frame after the call", false, frames.first())
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /** A cover the shell sees bumps the epoch on each change, never on its first composition (a rotation changes nothing). */
    @Test
    fun aCoverChangeBumpsOnlyOnAChange() {
        rule.mainClock.autoAdvance = false
        var up by androidx.compose.runtime.mutableStateOf(true)
        val before = ApprovalsDeciding.coverEpoch.value
        rule.setContent { CoverChangeEffect(up) }
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertEquals("first composition", before, ApprovalsDeciding.coverEpoch.value)
        up = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        rule.mainClock.advanceTimeBy(16)
        org.junit.Assert.assertNotEquals(before, ApprovalsDeciding.coverEpoch.value)
    }

    /** (#472 recheck 5) Once a cover's second has passed, a later return is live: the epoch is the screen's own now. */
    @Test
    fun aScreenSettledAfterACoverIsLiveOnALaterReturn() {
        rule.mainClock.autoAdvance = false
        val hidden = androidx.compose.runtime.mutableStateOf(false)
        hideable(hidden)
        rule.mainClock.advanceTimeBy(16)
        ApprovalsDeciding.coverUp()
        rule.mainClock.advanceTimeBy(16)
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
        flip(hidden, true)
        flip(hidden, false)
        rule.onNodeWithText("settled").assertExists()
    }

    /** Its counterpart: left before the second passed, the screen still settles on its return. */
    @Test
    fun aScreenLeftBeforeItsSecondStillSettles() {
        rule.mainClock.autoAdvance = false
        val hidden = androidx.compose.runtime.mutableStateOf(false)
        hideable(hidden)
        rule.mainClock.advanceTimeBy(16)
        ApprovalsDeciding.coverUp()
        rule.mainClock.advanceTimeBy(16)
        flip(hidden, true)
        flip(hidden, false)
        rule.onNodeWithText("settling").assertExists()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /** (Opus review M1) A cover in the last frame of the second is not taken as the screen's own: it settles again. */
    @Test
    fun aCoverInTheLastFrameOfTheSecondIsNotLost() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val settled by rememberDecisionSettled(swapped = false)
            Text(if (settled) "settled" else "settling")
        }
        rule.mainClock.advanceTimeBy(16)
        ApprovalsDeciding.coverUp()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS - 1)
        ApprovalsDeciding.coverUp() // lands 1 ms before the second ends, before any frame recomposes it
        rule.mainClock.advanceTimeBy(1)
        rule.mainClock.advanceTimeBy(40)
        rule.onNodeWithText("settling").assertExists()
        rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
        rule.onNodeWithText("settled").assertExists()
    }

    /**
     * (#21958 1, Opus review M2) Under "This phone can't use your vault" a request is not in front: its second does not run
     * unseen, and when the overlay goes it is not settled on its first frame.
     */
    @Test
    fun aRequestUnderTheCredentialOverlaySettlesWhenItGoes() {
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
            ApprovalsDeciding.coverUp()
            rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS * 3)
            rule.onNodeWithText("settling").assertExists()
            frames.clear()
            ApprovalsDeciding.overlay(false)
            ApprovalsDeciding.coverUp()
            rule.mainClock.advanceTimeBy(16)
            org.junit.Assert.assertEquals("the first frame after the overlay", false, frames.first())
            rule.mainClock.advanceTimeBy(DECISION_SETTLE_MS + 100)
            rule.onNodeWithText("settled").assertExists()
        } finally {
            ApprovalsDeciding.overlay(false)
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
