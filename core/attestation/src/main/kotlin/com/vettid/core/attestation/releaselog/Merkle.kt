package com.vettid.core.attestation.releaselog

import com.vettid.core.crypto.Bytes

/** Merkle tree hashing and inclusion proofs (RFC 9162 §2.1), as the Rekor log builds its tree. */
internal object Merkle {
    private const val HASH = 32

    fun leafHash(data: ByteArray): ByteArray = Bytes.sha256(byteArrayOf(0x00), data)

    fun nodeHash(left: ByteArray, right: ByteArray): ByteArray = Bytes.sha256(byteArrayOf(0x01), left, right)

    /**
     * The root hash that [path] proves for [leaf] at [index] in a tree of [size] leaves (RFC 9162 §2.1.3.2), or null
     * when the proof cannot be one: an index outside the tree, a hash that is not 32 bytes, or a path of the wrong length.
     * [index] and [size] are unsigned 63-bit values (at most Long.MAX_VALUE).
     */
    fun root(leaf: ByteArray, index: Long, size: Long, path: List<ByteArray>): ByteArray? {
        if (index < 0 || size < 0 || index >= size || leaf.size != HASH) return null
        var fn = index
        var sn = size - 1
        var r = leaf
        for (p in path) {
            if (p.size != HASH || sn == 0L) return null
            if (fn and 1L == 1L || fn == sn) {
                r = nodeHash(p, r)
                while (fn and 1L == 0L && fn != 0L) {
                    fn = fn shr 1
                    sn = sn shr 1
                }
            } else {
                r = nodeHash(r, p)
            }
            fn = fn shr 1
            sn = sn shr 1
        }
        return if (sn == 0L) r else null
    }
}
