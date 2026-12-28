// Test data: the wire bodies are clearer on one line.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.social

import com.vettid.core.vault.AttachmentView
import com.vettid.core.vault.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** VAULT-MESSAGING 0.101.4 §8.3 "Each message's outcome": as parsed, and as the vault's copies meet the ones held here. */
class MessageOutcomeTest {
    private fun wire(outcome: String?, direction: String = "out", delivered: Boolean = false, att: AttachmentView? = null) =
        Message("c1", "m1", direction, "hi", "2026-12-27T12:00:00Z", delivered, false, att, outcome)

    private fun m(outcome: MessageOutcome? = null, delivered: Boolean = false, read: Boolean = false, id: String = "m1") =
        ApprovalParser.message(wire(null)).copy(messageId = id, delivered = delivered, read = read, outcome = outcome)

    private fun newest(page: MessageInfo, held: MessageInfo) =
        MessagePages.newest(listOf(page), null, listOf(held), MessagePaging(), setOf(held.messageId)).messages.single()

    @Test
    fun refusedIsNotDeliveredFromTheParserOn() {
        assertEquals(MessageOutcome.NOT_DELIVERED, ApprovalParser.message(wire("not_delivered")).outcome)
        assertEquals(MessageOutcome.NOT_CONFIRMED, ApprovalParser.message(wire("not_confirmed")).outcome)
        val refused = ApprovalParser.message(wire("refused"))
        assertEquals(ApprovalParser.message(wire("not_delivered")), refused)
        assertFalse("the reason is nowhere", refused.toString().contains("refused", ignoreCase = true))
    }

    @Test
    fun anUnknownValueIsNone() {
        for (v in listOf(null, "", "later", "REFUSED")) assertNull(v, ApprovalParser.message(wire(v)).outcome)
    }

    @Test
    fun onlyATextOfTheMembersWithoutAReceiptHasOne() {
        assertNull(ApprovalParser.message(wire("not_delivered", direction = "in")).outcome)
        assertNull(ApprovalParser.message(wire("not_delivered", delivered = true)).outcome)
        assertNull(ApprovalParser.message(wire("not_delivered", att = AttachmentView("a1", state = "sending"))).outcome)
    }

    @Test
    fun aMessageNotDeliveredIsNotOneThatMayHaveArrived() {
        assertTrue(m().awaitsReceipt)
        assertTrue(m(MessageOutcome.NOT_CONFIRMED).awaitsReceipt)
        assertFalse(m(MessageOutcome.NOT_DELIVERED).awaitsReceipt)
    }

    @Test
    fun aFreshListTakesTheVaultsOutcomeUnlessAReceiptCame() {
        val lost = m(MessageOutcome.NOT_DELIVERED)
        assertEquals("a new outcome", lost, newest(lost, m()))
        assertEquals("another one", lost, newest(lost, m(MessageOutcome.NOT_CONFIRMED)))
        assertEquals("sent again: the vault has none any more", m(), newest(m(), m(MessageOutcome.NOT_CONFIRMED)))
        // A receipt that came while the list was on its way is kept, and ends the list's outcome.
        assertEquals(m(delivered = true), newest(lost, m(delivered = true)))
        assertEquals(m(delivered = true, read = true), newest(m(MessageOutcome.NOT_CONFIRMED), m(delivered = true, read = true)))
        // And the list's receipt ends the one held.
        assertEquals(m(delivered = true), newest(m(delivered = true), lost))
    }

    @Test
    fun aMessageHeldBeforeThePageAndNotInItIsGoneAndALaterOneStays() {
        val a = m(id = "a")
        val b = m(id = "b")
        val late = m(id = "late")
        val held = listOf(a, b, late)
        fun page(vararg p: MessageInfo) = MessagePages.newest(p.toList(), null, held, MessagePaging(), setOf("a", "b")).messages.map { it.messageId }
        assertEquals("b was deleted on another device", listOf("a", "late"), page(a))
        assertEquals("all of it was", listOf("late"), page())
    }
}
