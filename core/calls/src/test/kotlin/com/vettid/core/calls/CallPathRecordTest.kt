package com.vettid.core.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** (C5) A call's path record: why it went that way, its line, and its stored form. */
class CallPathRecordTest {
    private val relay = CandidateInfo("relay", "udp", "cellular")
    private val host = CandidateInfo("host", "udp", "wifi")
    private val srflx = CandidateInfo("srflx", "udp", "wifi")
    private val prflx = CandidateInfo("prflx", "udp", "")

    @Test
    fun theReasonSaysWhoseEndIsTheRelayOrWhatKindOfDirectPair() {
        assertEquals("forced", CallPathRecord(true, relay, host, relayOnly = true).reason)
        assertEquals("this side", CallPathRecord(true, relay, host).reason)
        assertEquals("other side", CallPathRecord(true, host, relay).reason)
        assertEquals("both sides", CallPathRecord(true, relay, relay).reason)
        assertEquals("-", CallPathRecord(true, null, null).reason)
        // A relayed record whose ends are no relay (only a stored one can be): not guessed.
        assertEquals("-", CallPathRecord(true, host, host).reason)
        assertEquals("host", CallPathRecord(false, host, host).reason)
        assertEquals("srflx", CallPathRecord(false, host, srflx).reason)
        assertEquals("prflx", CallPathRecord(false, srflx, prflx).reason)
        assertEquals("-", CallPathRecord(false, null, null).reason)
        assertEquals("-", CallPathRecord(null, host, host).reason)
        // The switch says nothing of a call that went direct anyway (it cannot, but the record does not guess).
        assertEquals("host", CallPathRecord(false, host, host, relayOnly = true).reason)
    }

    @Test
    fun theLineNamesThePathTheReasonAndThePair() {
        assertEquals("out relayed (this side; relay / udp / cellular | host / udp / wifi)", CallPathRecord(true, relay, host).toString())
        assertEquals("out direct (prflx; - | prflx / udp; changed)", CallPathRecord(false, null, prflx, changed = true).toString())
        assertEquals("out unknown (-)", CallPathRecord(null).toString())
        assertEquals(
            "out relayed (other side; host / udp / wifi | relay / udp / cellular)",
            CallPathRecord(true, host, relay, outgoing = true).toString(),
        )
        assertEquals("in unknown (-)", CallPathRecord(null, outgoing = false).toString())
    }

    @Test
    fun theStoredFormReadsBack() {
        val records = listOf(
            CallPathRecord(true, relay, host, relayOnly = true),
            CallPathRecord(false, srflx, prflx, changed = true),
            CallPathRecord(null),
            CallPathRecord(true, null, relay, outgoing = true),
            CallPathRecord(false, host, host, outgoing = false),
        )
        assertEquals("relayed|relay,udp,cellular|host,udp,wifi|forced||out", records[0].encode())
        assertEquals("unknown|||||out", records[2].encode())
        assertEquals("relayed||relay,udp,cellular|||out", records[3].encode())
        assertEquals("direct|host,udp,wifi|host,udp,wifi|||in", records[4].encode())
        assertEquals(records, CallPathLog.decode(CallPathLog.encode(records)))
        assertEquals(emptyList<CallPathRecord>(), CallPathLog.decode(null))
        assertEquals(emptyList<CallPathRecord>(), CallPathLog.decode(""))
    }

    /** Only lowercase letters, digits and `-` of a candidate's fields are stored, 16 at most: nothing else can get in. */
    @Test
    fun aFieldKeepsOnlyTheStacksWordsShape() {
        val odd = CandidateInfo("Relay|x,1.2.3.4", "UDP", "wifi-but-a-very-long-network-name")
        val stored = CallPathRecord(true, odd, null).encode()
        assertEquals("relayed|relayx1234,udp,wifi-but-a-very-||||out", stored)
        assertEquals(CandidateInfo("relayx1234", "udp", "wifi-but-a-very-"), CallPathRecord.decode(stored)?.local)
    }

    @Test
    fun aLineOfAnotherShapeIsDroppedNotGuessed() {
        assertNull(CallPathRecord.decode("relayed||||"))
        assertNull(CallPathRecord.decode("relayed|||||||"))
        assertNull(CallPathRecord.decode("sideways|||||"))
        assertNull(CallPathRecord.decode("relayed|relay,udp||||out")?.local)
        // Placed or answered is always said: a line without it is not a record.
        assertNull(CallPathRecord.decode("relayed|||||sideways"))
        assertNull(CallPathRecord.decode("relayed|||||"))
        val text = "direct|||||in\ngarbage\n\nrelayed||||forced|out\ndirect|||||"
        assertEquals(listOf(CallPathRecord(false, outgoing = false), CallPathRecord(true)), CallPathLog.decode(text))
    }
}
