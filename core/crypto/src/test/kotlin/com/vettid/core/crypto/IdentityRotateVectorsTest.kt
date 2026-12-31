package com.vettid.core.crypto

import com.vettid.core.crypto.hpke.KemPrivateKey
import com.vettid.core.crypto.hpke.KemPublicKey
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.StrictJson
import com.vettid.core.crypto.json.asObject
import com.vettid.core.crypto.session.Rotation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** vettid-vault's `identity_rotate.json` (§3.4, §3.4.1), every case against the device's own rule, [Rotation.toFollow]. */
class IdentityRotateVectorsTest {
    private val cases = VectorDoc.load("identity_rotate.json").o.array("cases").map { it.asObject() }

    private fun JsonObject.links(k: String): List<Rotation> = optArray(k)?.map { Rotation.parse(it.asObject()) }.orEmpty()

    /** The links a case carries: a form case has its one statement as the exact text. */
    private fun JsonObject.carried(): List<Rotation> =
        if (has("rotation_json")) listOf(Rotation.parse(StrictJson.parseObject(string("rotation_json")))) else links("rotations")

    private fun refused(c: JsonObject, block: () -> Unit) =
        assertTrue("${c.string("name")} is refused", runCatching(block).exceptionOrNull() is CryptoException)

    @Test
    fun everyCaseIsJudgedAsTheTextSays() {
        for (c in cases) {
            val start = Base64s.decodeStd(c.string("start_ik_b64"))
            val known = c.links("known")
            if (c.has("second_statement")) {
                // Each alone is right; once the first is followed, the second successor of its key is refused.
                val first = Rotation.toFollow(start, known, c.carried())
                val second = Rotation.parse(c.obj("second_statement"))
                refused(c) { Rotation.toFollow(first.last().newIk(), first, listOf(second)) }
            } else if (c.bool("valid")) {
                val last = Rotation.toFollow(start, known, c.carried()).last()
                assertEquals(c.string("name"), c.string("final_ik_b64"), Base64s.encodeStd(last.newIk()))
                assertEquals(c.string("name"), KemPublicKey.parse(Base64s.decodeStd(c.string("final_kem_b64"))), last.newKem)
            } else {
                refused(c) { Rotation.toFollow(start, known, c.carried()) }
            }
        }
        assertEquals("the cases of the copied file", 20, cases.size)
    }

    /** Links all followed before (a late copy) change nothing, wherever they end; a key once left does not come back. */
    @Test
    fun aLateCopyChangesNothingAndNoKeyComesBack() {
        val all = cases.single { it.string("name") == "chain_32" }
        val links = all.links("rotations")
        val start = Base64s.decodeStd(all.string("start_ik_b64"))
        val held = links[4].newIk()
        for (late in listOf(emptyList(), links.take(1), links.take(5), links.subList(2, 4))) {
            assertEquals(0, Rotation.toFollow(held, links.take(5), late).size)
        }
        assertEquals(27, Rotation.toFollow(held, links.take(5), links).size)
        assertArrayEquals(links[4].newIk(), Rotation.toFollow(start, emptyList(), links.take(5)).last().newIk())
        // Links followed before must still verify and join.
        val l = links[4]
        val o = StrictJson.parseObject(l.marshal())
        val forged = Rotation(l.oldIk(), l.newIk(), l.newKem, o.base64("sig_new"), o.base64("sig_old"))
        refused(all) { Rotation.toFollow(held, links.take(5), listOf(forged, links[5])) }
        refused(all) { Rotation.toFollow(held, links.take(5), listOf(links[2], links[5])) }
        val back = cases.single { it.string("name") == "back_to_earlier_key" }.links("rotations")
        refused(all) { Rotation.toFollow(back[0].newIk(), back.take(1), back.drop(1)) }
    }

    /** The same two identity keys with another KEM key is another link (§3.4): a second successor, refused, not skipped. */
    @Test
    fun aRecordedLinkIsKnownByItsKemKeyToo() {
        val (a, b, c) = List(3) { Ed25519PrivateKey.generate() }
        fun link(x: Ed25519PrivateKey, y: Ed25519PrivateKey) = Rotation.create(x, y, KemPrivateKey.generate().publicKey)
        val followed = listOf(link(a, b))
        val next = link(b, c)
        assertEquals(1, Rotation.toFollow(b.publicKey, followed, followed + next).size)
        for (carried in listOf(listOf(link(a, b)), listOf(link(a, b), next))) {
            assertThrows(CryptoException.Signature::class.java) { Rotation.toFollow(b.publicKey, followed, carried) }
        }
    }
}
