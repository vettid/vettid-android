package com.vettid.core.calls

import com.vettid.core.crypto.call.CallWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The call-test screen's ICE line: what a call was given, by scheme, and never a host, username or credential. */
class IceSummaryTest {
    private val stun = CallWire.IceServer(listOf("stun:relay.example.test:3478"))
    private val turn = CallWire.IceServer(
        listOf("turn:relay.example.test:3478?transport=udp", "turn:relay.example.test:3478?transport=tcp"),
        "1766500000:user-secret-name",
        "c2VjcmV0LWNyZWRlbnRpYWw=",
    )

    @Test
    fun aStunAndATurnEntry() {
        assertEquals("stun:1 turn:2+cred", iceSummary(listOf(stun, turn)))
    }

    @Test
    fun stunOnlyAndNone() {
        assertEquals("stun:1", iceSummary(listOf(stun)))
        assertEquals("none", iceSummary(emptyList()))
        // A TURN URL without a credential cannot be allocated with: no "+cred".
        assertEquals("turn:1", iceSummary(listOf(CallWire.IceServer(listOf("turn:relay.example.test:3478")))))
    }

    /** Anything but the four ICE schemes is "other", never the text itself. */
    @Test
    fun otherFormsAreNotEchoed() {
        val odd = CallWire.IceServer(listOf("relay.example.test:3478", "relay.example.test", "TURN:relay.example.test"))
        assertEquals("other:3", iceSummary(listOf(odd)))
    }

    @Test
    fun nothingOfTheServerIsShown() {
        val s = iceSummary(listOf(stun, turn))
        for (secret in listOf("relay.example.test", "3478", "transport", "user-secret-name", "1766500000", "c2VjcmV0")) {
            assertFalse("$secret in $s", s.contains(secret))
        }
    }
}
