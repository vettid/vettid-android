package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.nitro.NitroVerifier
import java.security.GeneralSecurityException
import java.security.PublicKey
import java.security.Signature

/**
 * ECDSA P-256 signatures in strict ASN.1 DER (VAULT-MESSAGING §11.10.1 "The release log check"): exactly
 * `SEQUENCE { INTEGER r, INTEGER s }` with definite short-form lengths, each integer positive and minimally encoded,
 * both in [1, n − 1], nothing after the sequence. Any other encoding of the same r and s is refused.
 */
internal object EcdsaDer {
    /** The order n of P-256, big-endian. */
    private val ORDER = hex("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551")

    /** ⌊n / 2⌋: a signature is low s when s ≤ this. */
    private val HALF_ORDER = hex("7FFFFFFF800000007FFFFFFFFFFFFFFFDE737D56D38BCF4279DCE5617E3192A8")

    private const val MIN_LEN = 8
    private const val MAX_LEN = 72
    private const val MAX_INT = 33
    private const val SIZE = 32

    /** r || s, 32 bytes each, of a strict DER signature; null for anything else. */
    fun raw(der: ByteArray): ByteArray? {
        // 2 + 2 × (2 + 33) bytes at most, so the sequence's length is always short form.
        if (der.size < MIN_LEN || der.size > MAX_LEN || u(der, 0) != 0x30 || u(der, 1) != der.size - 2) return null
        val at = intArrayOf(2)
        val r = integer(der, at) ?: return null
        val s = integer(der, at) ?: return null
        return if (at[0] == der.size) r + s else null
    }

    /** One INTEGER at [at], as 32 big-endian bytes, advancing [at] past it. */
    private fun integer(b: ByteArray, at: IntArray): ByteArray? {
        val i = at[0]
        if (i + 2 > b.size || u(b, i) != 0x02) return null
        val len = u(b, i + 1)
        if (len < 1 || len > MAX_INT || i + 2 + len > b.size) return null
        var v = b.copyOfRange(i + 2, i + 2 + len)
        at[0] = i + 2 + len
        if (u(v, 0) and 0x80 != 0) return null // negative
        if (v[0].toInt() == 0) {
            if (v.size < 2 || u(v, 1) and 0x80 == 0) return null // a leading zero only before a high bit
            v = v.copyOfRange(1, v.size)
        }
        if (v.size > SIZE) return null
        val padded = ByteArray(SIZE - v.size) + v
        if (padded.all { it.toInt() == 0 } || !less(padded, ORDER)) return null
        return padded
    }

    /** Whether the s of r || s is at most n / 2. */
    fun isLowS(raw: ByteArray): Boolean = raw.size == 2 * SIZE && !less(HALF_ORDER, raw.copyOfRange(SIZE, 2 * SIZE))

    /** Verifies a strict DER signature over SHA-256 of [message] under the P-256 [key]. */
    fun verify(der: ByteArray, message: ByteArray, key: PublicKey): Boolean {
        val raw = raw(der) ?: return false
        return verifyRaw(raw, message, key)
    }

    /** Verifies r || s over SHA-256 of [message] under the P-256 [key]. */
    fun verifyRaw(raw: ByteArray, message: ByteArray, key: PublicKey): Boolean = try {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(message)
            verify(NitroVerifier.rawToDer(raw))
        }
    } catch (_: GeneralSecurityException) {
        false
    }

    /** a < b, both 32 big-endian bytes. */
    fun less(a: ByteArray, b: ByteArray): Boolean {
        for (k in a.indices) {
            val x = u(a, k)
            val y = u(b, k)
            if (x != y) return x < y
        }
        return false
    }

    private fun u(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}
