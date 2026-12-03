package com.vettid.app.ui

import com.vettid.core.data.feed.FeedTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** (Owner b, GC #20067) The shell's ways out of Send ask first while it holds a typed, unsigned payment. */
class LeaveGateTest {
    private var draft = false
    private val gate = LeaveGate { draft }
    private var went = 0
    private val go = { went++; Unit }

    @Test
    fun withoutADraftAWayOutGoesAtOnce() {
        gate.leave(go)
        assertEquals(1, went)
        assertNull(gate.pending)
    }

    @Test
    fun withADraftItWaitsForTheAnswer() {
        draft = true
        gate.leave(go)
        assertEquals("not gone yet", 0, went)
        gate.discard()
        assertEquals("Discard goes", 1, went)
        assertNull(gate.pending)
        gate.discard()
        assertEquals("once", 1, went)
        gate.leave(go)
        gate.cancel()
        assertNull(gate.pending)
        assertEquals("Cancel stays", 1, went)
    }

    /** Only the targets that take a top-level route pop Send; one pushed over Send keeps the payment and does not ask. */
    @Test
    fun onlyTopLevelTargetsPopSend() {
        for (t in listOf(
            FeedTarget.Connections, FeedTarget.History, FeedTarget.Security, FeedTarget.Approvals, FeedTarget.VoteList,
            FeedTarget.AdvancedSecurity(com.vettid.core.data.feed.AdvancedSecurityRow.HOLD),
        )) {
            assertTrue("$t", t.popsSend())
        }
        for (t in listOf(
            FeedTarget.ApprovalEntry("a1"), FeedTarget.Connection("c1"), FeedTarget.Item("i1"), FeedTarget.DeviceList,
            FeedTarget.Sheet, FeedTarget.Credential,
        )) {
            assertFalse("$t", t.popsSend())
        }
    }

    /**
     * The shell's ways out that pop Send go through the gate (the drawer, the indicator's list, the launch's route, a
     * notification or the feed opening a top-level target), and the question is shown while one waits and Send holds a draft.
     */
    @Test
    fun theShellsWaysOutGoThroughTheGate() {
        val shell = java.io.File("src/main/kotlin/com/vettid/app/ui/AppShell.kt").readLines().map { it.trim() }
        for (line in listOf(
            "val leaveGate = remember(shell) { LeaveGate { shell.sendDraft.value } }",
            "LaunchedEffect(sendDraft, gated, leaveGate.pending) { if (!sendDraft || gated) leaveGate.cancel() }",
            "val openApprovalsList = remember(navController) { { leaveGate.leave { navController.navigateTopLevel(ApprovalsRoute) } } }",
            "if (route != null) leaveGate.leave { navController.navigateTopLevel(route) }",
            "if (launchRoute != null && !gated) leaveGate.leave { navController.navigateTopLevel(launchRoute) }",
            "if (t.popsSend()) leaveGate.leave(open) else open()",
            "leave { nav.navigateTopLevel(ApprovalsRoute) }", // the opener's list (a request gone meanwhile)
            "if (target.popsSend()) leaveGate.leave(open) else open()",
            "if (leaveGate.pending != null && sendDraft && !callShown) {",
            "WalletLeaveQuestion(onDiscard = leaveGate::discard, onCancel = leaveGate::cancel)",
        )) {
            assertTrue(line, shell.contains(line))
        }
        // Every top-level navigation of the shell is one of those.
        val direct = shell.filter {
            "navigateTopLevel(" in it && "leaveGate.leave" !in it && "leave { nav." !in it && !it.startsWith("internal fun") &&
                !it.startsWith("*")
        }
        // Every caller of openFeedTarget guards it by popsSend (a new caller that does not fails here).
        val feedCalls = shell.filter { "openFeedTarget(" in it && !it.startsWith("internal fun") && !it.startsWith("*") }
        assertTrue("openFeedTarget's callers: $feedCalls", feedCalls.isNotEmpty() && feedCalls.all { it.startsWith("val open = {") })
        // The rest are openFeedTarget's own top-level branches, which popsSend lists (a new one fails this list).
        assertEquals("unguarded: $direct", listOf(
            "FeedTarget.Connections -> navigateTopLevel(ConnectionsRoute)",
            "FeedTarget.History -> navigateTopLevel(HistoryRoute)",
            "FeedTarget.Security -> navigateTopLevel(SettingsRoute)",
            "navigateTopLevel(SettingsRoute)",
            "FeedTarget.Approvals -> navigateTopLevel(ApprovalsRoute)",
            "FeedTarget.VoteList -> navigateTopLevel(VotesRoute)",
        ), direct)
    }
}
