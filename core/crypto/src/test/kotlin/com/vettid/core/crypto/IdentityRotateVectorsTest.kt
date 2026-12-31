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

    private fun link(x: Ed25519PrivateKey, y: Ed25519PrivateKey) = Rotation.create(x, y, KemPrivateKey.generate().publicKey)

    private fun assertLinks(want: List<Rotation>, got: List<Rotation>) = assertEquals(want.map { it.marshal() }, got.map { it.marshal() })

    /** Judging by rule C first never follows more, or less, than [Rotation.toFollow] when no link is seen. */
    @Test
    fun judgeFollowsWhatToFollowDoes() {
        for (c in cases.filterNot { it.has("second_statement") }) {
            val start = Base64s.decodeStd(c.string("start_ik_b64"))
            val known = c.links("known")
            val carried = runCatching { c.carried() }.getOrNull() ?: continue
            val j = Rotation.judge(start, known, emptyList(), carried)
            assertEquals(c.string("name"), c.bool("valid"), j.refusal == null)
            assertLinks(if (c.bool("valid")) Rotation.toFollow(start, known, carried) else emptyList(), j.follow)
        }
    }

    /** §3.4.1 rule C: the first successor stays, followed or only seen; the second is refused and nothing of it is kept. */
    @Test
    fun aSecondSuccessorIsAConflict() {
        val (a, b, c) = List(3) { Ed25519PrivateKey.generate() }
        val d = Ed25519PrivateKey.generate()
        val ab = link(a, b)
        val bc = link(b, c)
        // Of a key followed away from.
        val followed = Rotation.judge(b.publicKey, listOf(ab), emptyList(), listOf(link(a, d)))
        assertTrue(followed.conflict && followed.refusal != null && followed.follow.isEmpty() && followed.seen.isEmpty())
        // What comes after it in the message is not kept as seen.
        assertTrue(Rotation.judge(b.publicKey, listOf(ab), emptyList(), listOf(link(a, d), bc)).seen.isEmpty())
        // Of a link only seen: the message that brought it was refused for another reason.
        val seen = Rotation.judge(b.publicKey, listOf(ab), emptyList(), listOf(bc), follow = false)
        assertLinks(listOf(bc), seen.seen)
        assertTrue(seen.follow.isEmpty() && seen.refusal == null)
        val bd = link(b, d)
        val second = Rotation.judge(b.publicKey, listOf(ab), seen.seen, listOf(bd))
        assertLinks(listOf(bd), second.conflicts)
        assertLinks(listOf(bc), second.seen)
        // The first one is still followed, and leaves the seen list then.
        val first = Rotation.judge(b.publicKey, listOf(ab), second.seen, listOf(ab, bc))
        assertLinks(listOf(bc), first.follow)
        assertTrue(first.seen.isEmpty() && !first.conflict)
        // Within one message, and behind a link that does not verify.
        assertTrue(Rotation.judge(b.publicKey, listOf(ab), emptyList(), listOf(bc, link(b, d))).conflict)
        val o = StrictJson.parseObject(bc.marshal())
        val forged = Rotation(bc.oldIk(), bc.newIk(), bc.newKem, o.base64("sig_new"), o.base64("sig_old"))
        assertTrue(Rotation.judge(b.publicKey, listOf(ab), emptyList(), listOf(forged, link(a, d))).conflict)
        // One that does not verify proves nothing.
        val none = Rotation.judge(b.publicKey, listOf(ab), listOf(link(b, d)), listOf(forged))
        assertTrue(!none.conflict && none.refusal != null)
    }

    /** Rule C within one message, whatever the links' order and however many are kept as seen. */
    @Test
    fun aConflictIsFoundInAnyOrderAndWithAFullList() {
        val k = List(40) { Ed25519PrivateKey.generate() }
        val chain = k.zipWithNext { x, y -> link(x, y) }
        val other = link(k[1], Ed25519PrivateKey.generate())
        for (links in listOf(chain.take(2) + other, listOf(chain[1], other, chain[0]), listOf(other, chain[1], chain[0]))) {
            val j = Rotation.judge(k[0].publicKey, emptyList(), emptyList(), links)
            assertEquals(1, j.conflicts.size)
            assertTrue(j.follow.isEmpty())
        }
        val full = Rotation.judge(k[0].publicKey, emptyList(), emptyList(), chain.take(32), follow = false).seen
        val last = listOf(chain[32], link(k[32], Ed25519PrivateKey.generate()))
        val j = Rotation.judge(k[0].publicKey, emptyList(), full, last, follow = false)
        assertEquals(listOf(last[1].marshal()), j.conflicts.map { it.marshal() })
        assertLinks(full, j.seen)
    }

    /** Only links that start at one of the vault's keys are kept, at most 32 and one per key, so strangers' can't fill the list. */
    @Test
    fun seenLinksAreTheVaultsOwnAndBounded() {
        val keys = List(35) { Ed25519PrivateKey.generate() }
        val chain = keys.zipWithNext { x, y -> link(x, y) }
        val stranger = link(Ed25519PrivateKey.generate(), Ed25519PrivateKey.generate())
        val start = keys[0].publicKey
        assertTrue(Rotation.judge(start, emptyList(), emptyList(), listOf(stranger), follow = false).seen.isEmpty())
        val first = Rotation.judge(start, emptyList(), emptyList(), chain.take(32), follow = false).seen
        assertLinks(chain.take(32), first)
        assertLinks(first, Rotation.judge(start, emptyList(), first, chain.drop(32), follow = false).seen)
        // A stored list in any order is kept as far as it is reached; followed links and what hangs on nothing leave it.
        assertEquals(3, Rotation.judge(start, emptyList(), chain.take(3).reversed(), emptyList()).seen.size)
        assertLinks(chain.subList(2, 3), Rotation.judge(keys[2].publicKey, chain.take(2), chain.take(3), emptyList()).seen)
        assertTrue(Rotation.judge(start, emptyList(), chain.subList(1, 3), emptyList()).seen.isEmpty())
    }
}
