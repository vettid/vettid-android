package com.vettid.core.crypto.session

import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.Ed25519
import com.vettid.core.crypto.Ed25519PrivateKey
import com.vettid.core.crypto.Labels
import com.vettid.core.crypto.Suite
import com.vettid.core.crypto.hpke.KemPublicKey
import com.vettid.core.crypto.json.JsonBuilder
import com.vettid.core.crypto.json.JsonObject

/**
 * An `identity.rotate` statement (§3.4), one link of a rotation chain:
 *
 * ```
 * {"v":1,"suite":2,"old_ik","new_ik","new_kem","sig_old","sig_new"}
 * m       = old_ik (32) || new_ik (32) || new_kem (1216)
 * sig_old = Ed25519(old_ik, "vettid/vms/2/rotate" || m)
 * sig_new = Ed25519(new_ik, "vettid/vms/2/rotate" || m)
 * ```
 */
class Rotation(oldIk: ByteArray, newIk: ByteArray, val newKem: KemPublicKey, sigOld: ByteArray, sigNew: ByteArray) {
    private val oldIk = oldIk.copyOf()
    private val newIk = newIk.copyOf()
    private val sigOld = sigOld.copyOf()
    private val sigNew = sigNew.copyOf()

    fun oldIk(): ByteArray = oldIk.copyOf()

    fun newIk(): ByteArray = newIk.copyOf()

    private fun message(): ByteArray = Bytes.concat(oldIk, newIk, newKem.bytes())

    /** Checks both signatures and that the keys differ. */
    fun verify() {
        if (oldIk.size != Suite.ED25519_PUBLIC_SIZE || newIk.size != Suite.ED25519_PUBLIC_SIZE || Ed25519.equalPublic(oldIk, newIk)) {
            throw CryptoException.Signature("rotation")
        }
        val m = message()
        if (!Ed25519.verify(oldIk, Labels.ROTATE, m, sigOld) || !Ed25519.verify(newIk, Labels.ROTATE, m, sigNew)) {
            throw CryptoException.Signature("rotation")
        }
    }

    fun marshal(): String = JsonBuilder()
        .uint("v", 1)
        .uint("suite", Suite.SUITE_2.toLong())
        .base64("old_ik", oldIk)
        .base64("new_ik", newIk)
        .base64("new_kem", newKem.bytes())
        .base64("sig_old", sigOld)
        .base64("sig_new", sigNew)
        .build()

    companion object {
        /** The most links a chain may carry (§3.4). */
        const val MAX_LINKS: Int = HsLimits.MAX_ROTATIONS

        /** Signs a rotation from [old] to [new], announcing [newKem]. */
        fun create(old: Ed25519PrivateKey, new: Ed25519PrivateKey, newKem: KemPublicKey): Rotation {
            if (Ed25519.equalPublic(old.publicKey, new.publicKey)) throw CryptoException.Signature("rotation")
            val m = Bytes.concat(old.publicKey, new.publicKey, newKem.bytes())
            return Rotation(old.publicKey, new.publicKey, newKem, old.sign(Labels.ROTATE, m), new.sign(Labels.ROTATE, m))
        }

        /** Parses strictly; does not verify. */
        fun parse(o: JsonObject): Rotation {
            o.uint("v", 1, 1)
            Suite.check(o.uint("suite", 0, 255).toInt(), 0)
            return Rotation(
                o.base64("old_ik", Suite.ED25519_PUBLIC_SIZE),
                o.base64("new_ik", Suite.ED25519_PUBLIC_SIZE),
                KemPublicKey.parse(o.base64("new_kem", Suite.EK_SIZE)),
                o.base64("sig_old", Suite.ED25519_SIGNATURE_SIZE),
                o.base64("sig_new", Suite.ED25519_SIGNATURE_SIZE),
            )
        }

        /**
         * Follows a chain from a stored identity key (§3.4, §6.6): each link's
         * old_ik equals the current key and both signatures verify; at most 32
         * links. Returns the final ik and the KEM key of the last link (null for
         * an empty chain, which resolves to [start]).
         */
        fun resolveChain(start: ByteArray, chain: List<Rotation>): Pair<ByteArray, KemPublicKey?> {
            if (start.size != Suite.ED25519_PUBLIC_SIZE || chain.size > HsLimits.MAX_ROTATIONS) {
                throw CryptoException.Signature("rotation chain")
            }
            var cur = start
            var kem: KemPublicKey? = null
            for (r in chain) {
                r.verify()
                if (!Ed25519.equalPublic(r.oldIk, cur)) throw CryptoException.Signature("rotation chain")
                cur = r.newIk
                kem = r.newKem
            }
            return cur.copyOf() to kem
        }

        /**
         * Judges the links of the member's own vault (§3.4.1 "A device or agent and its vault's links", S8, Table B), which
         * run from the signer of the epoch they travel in. [current] is the vault's `ik` here and [followed] every link
         * followed since pairing, in order. Leading links recorded there change nothing; the rest must continue from
         * [current] and lead to no key that was left. Every link verifies and joins the one before, at most 32. Returns the
         * links to follow now (empty: all were followed before, or there are none); throws when one is refused, and then
         * none is followed. A second successor of a key left is refused like any link that does not continue.
         */
        fun toFollow(current: ByteArray, followed: List<Rotation>, links: List<Rotation>): List<Rotation> {
            if (links.isEmpty()) return emptyList()
            resolveChain(links.first().oldIk, links)
            val new = links.dropWhile { l -> followed.any { it.sameLink(l) } }
            resolveChain(current, new)
            val left = followed.mapTo(mutableListOf()) { it.oldIk }
            for (l in new) {
                left += l.oldIk
                if (left.any { Ed25519.equalPublic(it, l.newIk) }) throw CryptoException.Signature("ik_rollback")
            }
            return new
        }

        /** The most seen links kept ([Judged.seen]; §3.4.1 rule C). */
        const val MAX_SEEN: Int = 32

        /**
         * Judges [links] of the member's own vault by rule C first (§3.4.1 "One successor per key"), then as [toFollow] does.
         * [seen] are the links kept as seen so far: valid, not followed, at most one per old key.
         *
         * Rule C looks at every link that verifies, in order, whatever else is wrong with the message. A link from one of the
         * vault's keys (paired with, followed, or the new key of a seen link) that has another followed or seen successor
         * already is a **conflict**: the first stays and the message is refused. One with no successor yet is kept as seen,
         * while there is a place. A link from any other key is neither, so it can't take the place of one that matters.
         *
         * [Judged.seen] is the whole list to store instead of [seen], also when the message is refused. With [follow] false
         * the links are only judged by rule C (a message refused for another reason), and none is to be followed.
         */
        fun judge(
            current: ByteArray,
            followed: List<Rotation>,
            seen: List<Rotation>,
            links: List<Rotation>,
            follow: Boolean = true,
        ): Judged {
            val known = prune(current, followed, seen.filter { it.verifies() }).toMutableList()
            if (links.size > MAX_LINKS) return Judged(emptyList(), known, CryptoException.Format("rotations"))
            val conflicts = secondSuccessors(current, followed, known, links.filter { it.verifies() })
            var refusal: CryptoException? = if (conflicts.isNotEmpty()) CryptoException.Signature("rotation conflict") else null
            var new = emptyList<Rotation>()
            if (follow && conflicts.isEmpty()) {
                try {
                    new = toFollow(current, followed, links)
                } catch (e: CryptoException) {
                    refusal = e
                }
            }
            return Judged(new, prune(new.lastOrNull()?.newIk ?: current, followed + new, known), refusal, conflicts)
        }

        /**
         * Rule C over [links], in whatever order they stand and however many are kept: those that give one of the vault's keys
         * another successor than its first. Adds to [known] the links now seen, up to the first such one.
         */
        private fun secondSuccessors(
            current: ByteArray,
            followed: List<Rotation>,
            known: MutableList<Rotation>,
            links: List<Rotation>,
        ): List<Rotation> {
            val second = mutableListOf<Rotation>()
            val firsts = (followed + known).toMutableList()
            var left = links
            do {
                // Again while anything was added: a link may stand before the one that makes its old key the vault's.
                val before = firsts.size
                left = left.filterNot { l ->
                    val first = firsts.firstOrNull { Ed25519.equalPublic(it.oldIk, l.oldIk) }
                    if (first != null) {
                        if (!Ed25519.equalPublic(first.newIk, l.newIk)) second += l
                    } else if (own(current, firsts).holds(l.oldIk)) {
                        firsts += l
                        if (second.isEmpty()) known += l
                    } else {
                        return@filterNot false
                    }
                    true
                }
            } while (firsts.size > before)
            return second
        }

        /** The vault's keys: [current], and both ends of every one of its [links]. */
        private fun own(current: ByteArray, links: List<Rotation>): List<ByteArray> = links.flatMap { listOf(it.oldIk, it.newIk) } + current

        private fun List<ByteArray>.holds(ik: ByteArray): Boolean = any { Ed25519.equalPublic(it, ik) }

        /**
         * The seen links to keep of [links]: not followed, one per old key, none from a key with a followed successor, each
         * from one of the vault's keys or the new key of a link kept before it, at most [MAX_SEEN].
         */
        private fun prune(current: ByteArray, followed: List<Rotation>, links: List<Rotation>): List<Rotation> {
            val kept = mutableListOf<Rotation>()
            do {
                // Again while anything was added: a link can be reached only through one kept after it.
                val before = kept.size
                for (l in links) {
                    if (kept.size >= MAX_SEEN) return kept
                    val taken = (followed + kept).any { Ed25519.equalPublic(it.oldIk, l.oldIk) }
                    if (!taken && own(current, followed + kept).holds(l.oldIk)) kept += l
                }
            } while (kept.size > before)
            return kept
        }
    }

    /**
     * What [judge] found: the links to follow now, the seen links to store in place of the old list, and why the links are
     * refused, if they are ([conflicts]: the links to a second successor of one of the vault's keys).
     */
    class Judged(
        val follow: List<Rotation>,
        val seen: List<Rotation>,
        val refusal: CryptoException?,
        val conflicts: List<Rotation> = emptyList(),
    ) {
        val conflict: Boolean get() = conflicts.isNotEmpty()
    }

    private fun verifies(): Boolean = try {
        verify()
        true
    } catch (_: CryptoException) {
        false
    }

    /** The same link (§3.4): the same old and new identity key and KEM key. */
    private fun sameLink(o: Rotation): Boolean =
        Ed25519.equalPublic(oldIk, o.oldIk) && Ed25519.equalPublic(newIk, o.newIk) && newKem == o.newKem
}
