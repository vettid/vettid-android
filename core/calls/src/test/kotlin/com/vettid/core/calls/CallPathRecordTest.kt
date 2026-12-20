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
        assertEquals("relayed (this side; relay / udp / cellular | host / udp / wifi)", CallPathRecord(true, relay, host).toString())
        assertEquals("direct (prflx; - | prflx / udp; changed)", CallPathRecord(false, null, prflx, changed = true).toString())
        assertEquals("unknown (-)", CallPathRecord(null).toString())
    }

    @Test
    fun theStoredFormReadsBack() {
        val records = listOf(
            CallPathRecord(true, relay, host, relayOnly = true),
            CallPathRecord(false, srflx, prflx, changed = true),
            CallPathRecord(null),
            CallPathRecord(true, null, relay),
        )
        assertEquals("relayed|relay,udp,cellular|host,udp,wifi|forced|", records[0].encode())
        assertEquals("unknown||||", records[2].encode())
        assertEquals(records, CallPathLog.decode(CallPathLog.encode(records)))
        assertEquals(emptyList<CallPathRecord>(), CallPathLog.decode(null))
        assertEquals(emptyList<CallPathRecord>(), CallPathLog.decode(""))
    }

    /** Only lowercase letters, digits and `-` of a candidate's fields are stored, 16 at most: nothing else can get in. */
    @Test
    fun aFieldKeepsOnlyTheStacksWordsShape() {
        val odd = CandidateInfo("Relay|x,1.2.3.4", "UDP", "wifi-but-a-very-long-network-name")
        val stored = CallPathRecord(true, odd, null).encode()
        assertEquals("relayed|relayx1234,udp,wifi-but-a-very-|||", stored)
        assertEquals(CandidateInfo("relayx1234", "udp", "wifi-but-a-very-"), CallPathRecord.decode(stored)?.local)
    }

    @Test
    fun aLineOfAnotherShapeIsDroppedNotGuessed() {
        assertNull(CallPathRecord.decode("relayed|||"))
        assertNull(CallPathRecord.decode("relayed||||||"))
        assertNull(CallPathRecord.decode("sideways||||"))
        assertNull(CallPathRecord.decode("relayed|relay,udp|||")?.local)
        val text = "direct||||\ngarbage\n\nrelayed||||forced"
        assertEquals(listOf(CallPathRecord(false), CallPathRecord(true)), CallPathLog.decode(text))
    }
}
