@file:Suppress("MaxLineLength")

package com.vettid.core.altchan

import com.vettid.core.attestation.manifest.ServedManifest
import com.vettid.core.attestation.releaselog.ReleaseLogPins
import com.vettid.core.attestation.releaselog.ReleaseLogRoot
import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.json.JsonBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * TEST ONLY: a synthetic Rekor v1 log of one entry for the flow's tests (VAULT-MESSAGING §11.10.1), as vettid-ios's
 * `TestReleaseLogServing`: its TrustedRoot, pinned as a channel's values are, and the `tlog` bundle of a manifest: a
 * DSSE envelope over the manifest bytes, its `dsse` 0.0.1 entry as the only leaf of the tree, the checkpoint and the
 * signed entry timestamp. Its keys are made by the test; nothing here is a Sigstore or VettID key. `:core:attestation`'s
 * tests cover each failure.
 */
class TestReleaseLog {
    private val logPair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val host = "rekor.sigstage.dev"
    val logIndex = 987_654_321L
    val integratedTime = 1_796_000_000L
    val logId: ByteArray = Bytes.sha256(logPair.public.encoded)

    fun pins(fromSerial: Long = 1): ReleaseLogPins {
        val root = """{"mediaType":"${ReleaseLogRoot.MEDIA_TYPE}","tlogs":[{"baseUrl":"https://$host","hashAlgorithm":"SHA2_256","publicKey":{"rawBytes":"${Base64s.encodeStd(logPair.public.encoded)}","keyDetails":"PKIX_ECDSA_P256_SHA_256","validFor":{"start":"2021-01-01T00:00:00Z"}},"logId":{"keyId":"${Base64s.encodeStd(logId)}"}}],"ctlogs":[],"certificateAuthorities":[],"timestampAuthorities":[]}"""
        return ReleaseLogPins(ReleaseLogRoot.parse(root.toByteArray()), host, fromSerial)
    }

    /** The `tlog` bundle of [manifest] signed by [manifestPair]. */
    fun bundle(manifest: ByteArray, manifestPair: KeyPair): ByteArray {
        val pae = "DSSEv1 ${PAYLOAD_TYPE.length} $PAYLOAD_TYPE ${manifest.size} ".toByteArray() + manifest
        val envSig = der(lowS(sign(manifestPair.private, pae)))
        val pem = pem(manifestPair.public.encoded)
        val body = """{"apiVersion":"0.0.1","kind":"dsse","spec":{"envelopeHash":{"algorithm":"sha256","value":"${"0".repeat(64)}"},"payloadHash":{"algorithm":"sha256","value":"${Bytes.hex(Bytes.sha256(manifest))}"},"signatures":[{"signature":"${Base64s.encodeStd(envSig)}","verifier":"${Base64s.encodeStd(pem)}"}]}}""".toByteArray()
        // One leaf: the root is the leaf hash, the proof empty.
        val root = Bytes.sha256(byteArrayOf(0), body)
        val note = "$host - 2605736670972794746\n1\n${Base64s.encodeStd(root)}\n"
        val cpSig = logId.copyOf(4) + der(lowS(sign(logPair.private, note.toByteArray())))
        val checkpoint = "$note\n— $host ${Base64s.encodeStd(cpSig)}\n"
        val setMessage = """{"body":"${Base64s.encodeStd(body)}","integratedTime":$integratedTime,"logID":"${Bytes.hex(logId)}","logIndex":$logIndex}"""
        val set = der(lowS(sign(logPair.private, setMessage.toByteArray())))
        val cpJson = "\"" + checkpoint.replace("\n", "\\n") + "\""
        val entry = """{"logIndex":"$logIndex","logId":{"keyId":"${Base64s.encodeStd(logId)}"},"kindVersion":{"kind":"dsse","version":"0.0.1"},"integratedTime":"$integratedTime","inclusionPromise":{"signedEntryTimestamp":"${Base64s.encodeStd(set)}"},"inclusionProof":{"logIndex":"0","rootHash":"${Base64s.encodeStd(root)}","treeSize":"1","hashes":[],"checkpoint":{"envelope":$cpJson}},"canonicalizedBody":"${Base64s.encodeStd(body)}"}"""
        return """{"mediaType":"application/vnd.dev.sigstore.bundle.v0.3+json","verificationMaterial":{"publicKey":{"hint":""},"tlogEntries":[$entry]},"dsseEnvelope":{"payloadType":"$PAYLOAD_TYPE","signatures":[{"sig":"${Base64s.encodeStd(envSig)}","keyid":""}]}}""".toByteArray()
    }

    /**
     * [served] (`manifest`, `sig`, `key_id`, signed by [manifestPair]) as served with this log's `tlog` ([tlog] false:
     * without one), its signature made low-s.
     */
    fun logged(served: ByteArray, manifestPair: KeyPair = TestSupport.manifestPair, tlog: Boolean = true): ByteArray {
        val s = ServedManifest.parse(served)
        val b = JsonBuilder().base64("manifest", s.manifestBytes()).base64("sig", lowS(s.sig())).string("key_id", s.keyId)
        if (tlog) b.base64("tlog", bundle(s.manifestBytes(), manifestPair))
        return b.bytes()
    }

    companion object {
        const val PAYLOAD_TYPE = "application/vnd.vettid.pcr-manifest+json"
        private val N = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)

        /** r || s of an ECDSA P-256 signature over SHA-256 of [message]. */
        private fun sign(key: PrivateKey, message: ByteArray): ByteArray {
            val d = Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(message)
                sign()
            }
            var i = 2
            fun int(): ByteArray {
                val n = d[i + 1].toInt()
                val v = d.copyOfRange(i + 2, i + 2 + n).dropWhile { it == 0.toByte() }.toByteArray()
                i += 2 + n
                return ByteArray(32 - v.size) + v
            }
            return int() + int()
        }

        private fun fixed(v: BigInteger): ByteArray = v.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }

        /** r || s with s at most n / 2 (n - s otherwise). */
        fun lowS(raw: ByteArray): ByteArray {
            val s = BigInteger(1, raw.copyOfRange(32, 64))
            return if (s <= N.shiftRight(1)) raw else raw.copyOfRange(0, 32) + fixed(N - s)
        }

        /** Strict DER of r || s. */
        fun der(raw: ByteArray): ByteArray {
            fun int(v: ByteArray): ByteArray {
                val b = BigInteger(1, v).toByteArray() // minimal, with a leading zero only before a high bit
                return byteArrayOf(0x02, b.size.toByte()) + b
            }
            val body = int(raw.copyOfRange(0, 32)) + int(raw.copyOfRange(32, 64))
            return byteArrayOf(0x30, body.size.toByte()) + body
        }

        private fun pem(der: ByteArray): ByteArray =
            "-----BEGIN PUBLIC KEY-----\n${Base64s.encodeStd(der).chunked(64).joinToString("\n")}\n-----END PUBLIC KEY-----\n".toByteArray()
    }
}
