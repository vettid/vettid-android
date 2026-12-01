package com.vettid.core.calls

import com.vettid.core.vault.CallCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** (C4) The other device's candidates for an ICE restart's description not applied yet are kept until it is. */
class IceUfragsTest {
    private fun c(n: Int, ufrag: String?) =
        CallCandidate("candidate:$n 1 udp 2122260223 192.0.2.$n 50000 typ host generation 0" + (ufrag?.let { " ufrag $it" } ?: ""), "0", 0)

    @Test
    fun ufragsAreReadFromCandidatesAndDescriptions() {
        assertEquals("abCD", IceUfrags.ofCandidate(c(1, "abCD").candidate))
        assertNull(IceUfrags.ofCandidate(c(1, null).candidate))
        assertEquals(setOf("old1"), IceUfrags.ofSdp("v=0\r\nm=audio 9 X 111\r\na=ice-ufrag:old1\r\na=ice-pwd:x\r\n"))
    }

    @Test
    fun aCandidateForADescriptionNotAppliedYetIsKeptUntilItIs() {
        val held = IceUfrags.Held()
        val now = held.take(listOf(c(1, "old"), c(2, "new"), c(3, null)), setOf("old"))
        assertEquals(listOf(c(1, "old"), c(3, null)), now)
        assertEquals(1, held.size)
        assertEquals(emptyList<CallCandidate>(), held.release(setOf("old")))
        assertEquals(listOf(c(2, "new")), held.release(setOf("new")))
        assertEquals(0, held.size)
    }

    @Test
    fun keptCandidatesAreBounded() {
        val held = IceUfrags.Held()
        held.take(List(IceUfrags.MAX_HELD + 5) { c(it, "new") }, setOf("old"))
        assertEquals(IceUfrags.MAX_HELD, held.size)
        assertEquals(c(5, "new"), held.release(setOf("new")).first())
    }
}
