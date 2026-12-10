package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.AttestationException
import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.CryptoException
import java.security.PublicKey

/**
 * A Rekor v1 checkpoint: a signed note (VAULT-MESSAGING §11.10.1 "The release log check", step 5). Its text is the
 * origin, the tree size in decimal and the root hash in base64, each on its own line, optionally followed by more
 * non-empty lines; then a blank line; then signature lines `— <name> <base64(4-byte key ID || signature)>`. Every
 * comparison is of UTF-8 bytes.
 */
internal class Checkpoint private constructor(
    private val origin: ByteArray,
    val size: Long,
    val rootHash: ByteArray,
    /** The signed text: every line above the blank line, each ending in a newline. */
    private val text: ByteArray,
    private val signatures: List<SignatureLine>,
) {
    private class SignatureLine(val name: ByteArray, val keyId: ByteArray, val signature: ByteArray)

    /**
     * Verifies this checkpoint under the log key of [host] (ECDSA P-256, [spki] its SubjectPublicKeyInfo DER): the
     * origin is `<host> - <tree ID>`, and exactly one signature line is named by the bare host with the key's ID, and
     * verifies.
     */
    fun verify(host: String, key: PublicKey, spki: ByteArray) {
        val prefix = "$host - ".toByteArray(Charsets.UTF_8)
        if (origin.size <= prefix.size || !origin.copyOfRange(0, prefix.size).contentEquals(prefix)) {
            fail(ReleaseLogReason.CHECKPOINT_ORIGIN)
        }
        if (!origin.copyOfRange(prefix.size, origin.size).all { it in DIGITS }) fail(ReleaseLogReason.CHECKPOINT_ORIGIN)
        val keyId = Bytes.sha256(spki).copyOf(KEY_ID)
        val name = host.toByteArray(Charsets.UTF_8)
        val matching = signatures.filter { it.name.contentEquals(name) && it.keyId.contentEquals(keyId) }
        if (matching.isEmpty()) fail(ReleaseLogReason.CHECKPOINT_KEY_ID)
        if (matching.size != 1) fail(ReleaseLogReason.CHECKPOINT_TWO_SIGNATURES)
        if (!EcdsaDer.verify(matching[0].signature, text, key)) fail(ReleaseLogReason.CHECKPOINT_SIGNATURE)
    }

    companion object {
        private const val KEY_ID = 4
        private const val NL: Byte = 0x0A
        private const val SP: Byte = 0x20
        private const val MIN_TEXT_LINES = 3
        private const val MAX_DECIMAL = 19
        private const val HASH = 32
        private val DIGITS = (0x30..0x39).map { it.toByte() }.toSet()

        /** U+2014 EM DASH and a space. */
        private val DASH = "— ".toByteArray(Charsets.UTF_8)

        fun parse(note: String): Checkpoint {
            val b = note.toByteArray(Charsets.UTF_8)
            val blank = firstBlankLine(b) ?: fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            val text = b.copyOfRange(0, blank + 1) // up to and including the newline that ends the last text line
            val lines = split(text, NL).dropLast(1)
            if (lines.size < MIN_TEXT_LINES || lines.any { it.isEmpty() }) fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            val size = decimal(lines[1]) ?: fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            val root = try {
                Base64s.decodeStd(String(lines[2], Charsets.UTF_8), HASH)
            } catch (_: CryptoException) {
                fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            }
            val rest = b.copyOfRange(blank + 2, b.size)
            if (rest.isEmpty() || rest.last() != NL) fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            val sigs = split(rest, NL).dropLast(1).map { signatureLine(it) }
            return Checkpoint(lines[0], size, root, text, sigs)
        }

        /** The index of the first newline that is followed by another one. */
        private fun firstBlankLine(b: ByteArray): Int? {
            for (i in 0 until b.size - 1) if (b[i] == NL && b[i + 1] == NL) return i
            return null
        }

        private fun signatureLine(l: ByteArray): SignatureLine {
            if (l.size < DASH.size || !l.copyOfRange(0, DASH.size).contentEquals(DASH)) fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            val fields = split(l.copyOfRange(DASH.size, l.size), SP)
            if (fields.size != 2 || fields[0].isEmpty()) fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            val blob = try {
                Base64s.decodeStd(String(fields[1], Charsets.UTF_8))
            } catch (_: CryptoException) {
                fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            }
            if (blob.size <= KEY_ID) fail(ReleaseLogReason.CHECKPOINT_MALFORMED)
            return SignatureLine(fields[0], blob.copyOf(KEY_ID), blob.copyOfRange(KEY_ID, blob.size))
        }

        /** A decimal number with no sign or leading zero, at most Long.MAX_VALUE. */
        private fun decimal(b: ByteArray): Long? {
            if (b.isEmpty() || b.size > MAX_DECIMAL || b.any { it !in DIGITS } || (b.size > 1 && b[0] == DIGITS_ZERO)) return null
            return String(b, Charsets.US_ASCII).toLongOrNull()
        }

        private const val DIGITS_ZERO: Byte = 0x30

        /** Splits at every [sep], keeping empty pieces (as Swift's `omittingEmptySubsequences: false`). */
        private fun split(b: ByteArray, sep: Byte): List<ByteArray> {
            val out = ArrayList<ByteArray>()
            var start = 0
            for (i in b.indices) {
                if (b[i] == sep) {
                    out.add(b.copyOfRange(start, i))
                    start = i + 1
                }
            }
            out.add(b.copyOfRange(start, b.size))
            return out
        }
    }
}

/** Throws the release log check's failure for [reason]. */
internal fun fail(reason: ReleaseLogReason): Nothing = throw AttestationException.ReleaseLog(reason)
