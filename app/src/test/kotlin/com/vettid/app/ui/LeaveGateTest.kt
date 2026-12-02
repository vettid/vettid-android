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
}
