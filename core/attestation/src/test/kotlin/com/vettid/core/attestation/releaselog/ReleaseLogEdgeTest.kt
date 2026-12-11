package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.AttestationException
import com.vettid.core.attestation.manifest.ManifestKey
import com.vettid.core.attestation.manifest.ManifestVerifier
import com.vettid.core.attestation.manifest.ServedManifest
import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.StrictJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger

/**
 * Each step of the release log check, refused alone: the positive vector's bundle (or its entry's body) with one thing
 * changed, and the exact reason it is refused for. Then the strict DER, PEM and Merkle rules on their own.
 */
class ReleaseLogEdgeTest {
    private fun bytes(path: String): ByteArray =
        javaClass.getResourceAsStream("/release-log/$path")?.use { it.readBytes() } ?: error("missing $path (classpath)")

    private val config = StrictJson.parseObject(bytes("synthetic/config.json"))
    private val key = ManifestKey(Base64s.decodeStd((config.array("manifest_keys").single() as JsonObject).string("spki")))
    private val root = ReleaseLogRoot.parse(bytes("synthetic/trusted_root.json"))
    private val positive = StrictJson.parseObject(bytes("mutation/positive.json"))
    private val bundle = String(Base64s.decodeStd(positive.string("tlog")))
    private val bodyB64 = bundle.substringAfter("\"canonicalizedBody\":\"").substringBefore("\"")
    private val body = String(Base64s.decodeStd(bodyB64))
    private val envelopeSig = bundle.substringAfter("\"signatures\":[{\"sig\":\"").substringBefore("\"")

    private fun served(tlog: String) = ServedManifest.parse(
        (
            "{\"manifest\":\"${positive.string("manifest")}\",\"sig\":\"${positive.string("sig")}\"," +
                "\"key_id\":\"${positive.string("key_id")}\",\"tlog\":\"$tlog\"}"
            ).toByteArray(),
    )

    private fun reason(tlog: String, pins: ReleaseLogPins = ReleaseLogPins(root, "rekor.vectors.test", 5)): ReleaseLogReason? = try {
        val s = served(tlog)
        val keys = listOf(key)
        ManifestVerifier(keys, pins).logged(ManifestVerifier(keys, null).verifySignature(s), s)
        null
    } catch (e: AttestationException.ReleaseLog) {
        e.reason
    }

    private fun once(s: String, from: String, to: String): String {
        assertEquals("the edit's anchor $from", 1, s.split(from).size - 1)
        return s.replace(from, to)
    }

    private fun lastByteOff(b: ByteArray) = b.also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

    /** The bundle with [from] replaced by [to], as a served `tlog`. */
    private fun bundleEdit(from: String, to: String) = Base64s.encodeStd(once(bundle, from, to).toByteArray())

    /** The bundle with its entry's body edited ([from] replaced by [to] in the decoded body). */
    private fun bodyEdit(from: String, to: String) =
        bundleEdit(bodyB64, Base64s.encodeStd(once(body, from, to).toByteArray()))

    private fun der(r: BigInteger, s: BigInteger): ByteArray {
        fun int(v: BigInteger) = v.toByteArray().let { byteArrayOf(0x02, it.size.toByte()) + it }
        val seq = int(r) + int(s)
        return byteArrayOf(0x30, seq.size.toByte()) + seq
    }

    private val n = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)

    /** The manifest's own `sig` (r || s, low s) as DER: a valid signature, but over the manifest, not the envelope. */
    private val manifestSigDer: ByteArray = Base64s.decodeStd(positive.string("sig")).let {
        der(BigInteger(1, it.copyOfRange(0, 32)), BigInteger(1, it.copyOfRange(32, 64)))
    }

    @Test
    fun thePositiveBundlePasses() {
        assertNull(reason(positive.string("tlog")))
    }

    @Test
    fun eachStepAlone() {
        val raw = EcdsaDer.raw(Base64s.decodeStd(envelopeSig))!!
        val highS = Base64s.encodeStd(der(BigInteger(1, raw.copyOfRange(0, 32)), n - BigInteger(1, raw.copyOfRange(32, 64))))
        val logPem = Base64s.encodeStd(bytes("synthetic/keys/test-log.pub.pem"))
        val bodySig = body.substringAfter("\"signature\":\"").substringBefore("\"")
        val verifier = body.substringAfter("\"verifier\":\"").substringBefore("\"")
        val sigEntry = body.substringAfter("\"signatures\":[").substringBefore("]")
        val payloadHash = body.substringAfter("\"payloadHash\":{\"algorithm\":\"sha256\",\"value\":\"").substringBefore("\"")
        val logId = bundle.substringAfter("\"keyId\":\"").substringBefore("\"")
        val entry = bundle.substringAfter("\"tlogEntries\":[").substringBeforeLast("]},\"dsseEnvelope\"")
        val cpSig = bundle.substringAfter("\u2014 rekor.vectors.test ").substringBefore("\\n")
        val cases = mapOf(
            "a proto name in the entry" to (bundleEdit("\"logIndex\":\"1000004\"", "\"logIndex\":\"1000004\",\"log_index\":\"1\"") to
                ReleaseLogReason.BUNDLE_MALFORMED),
            "a proto name at the top" to (bundleEdit("\"dsseEnvelope\":{", "\"dsse_envelope\":{},\"dsseEnvelope\":{") to
                ReleaseLogReason.BUNDLE_MALFORMED),
            "a proto name in the verification material" to (bundleEdit("\"tlogEntries\":[", "\"tlog_entries\":[],\"tlogEntries\":[") to
                ReleaseLogReason.BUNDLE_MALFORMED),
            "a proto name in the envelope" to (bundleEdit("\"payloadType\":", "\"payload_type\":\"x\",\"payloadType\":") to
                ReleaseLogReason.BUNDLE_MALFORMED),
            "an integratedTime past 2^53 - 1" to
                (bundleEdit("\"integratedTime\":\"1764547200\"", "\"integratedTime\":\"9007199254740992\"") to
                ReleaseLogReason.BUNDLE_MALFORMED),
            "one certificate" to (bundleEdit("\"tlogEntries\":[", "\"certificate\":{\"rawBytes\":\"AA==\"},\"tlogEntries\":[") to
                ReleaseLogReason.BUNDLE_HAS_CERTIFICATES),
            "a message signature" to (bundleEdit("\"dsseEnvelope\":{", "\"messageSignature\":{},\"dsseEnvelope\":{") to
                ReleaseLogReason.BUNDLE_MALFORMED),
            "the bundle's kindVersion another kind" to
                (bundleEdit("\"kindVersion\":{\"kind\":\"dsse\"", "\"kindVersion\":{\"kind\":\"hashedrekord\"") to
                    ReleaseLogReason.BUNDLE_MALFORMED),
            "the checkpoint signed under another name" to (bundleEdit("\u2014 rekor.vectors.test ", "\u2014 rekor.other.test ") to
                ReleaseLogReason.CHECKPOINT_KEY_ID),
            "a checkpoint signature over other bytes" to (bundleEdit(cpSig, Base64s.encodeStd(lastByteOff(Base64s.decodeStd(cpSig)))) to
                ReleaseLogReason.CHECKPOINT_SIGNATURE),
            "a certificate" to (bundleEdit("\"tlogEntries\":[", "\"x509CertificateChain\":{\"certificates\":[]},\"tlogEntries\":[") to
                ReleaseLogReason.BUNDLE_HAS_CERTIFICATES),
            "two entries" to (bundleEdit("\"tlogEntries\":[$entry]", "\"tlogEntries\":[$entry,$entry]") to ReleaseLogReason.ENTRY_COUNT),
            "another payload type" to (bundleEdit("application/vnd.vettid.pcr-manifest+json", "application/json") to
                ReleaseLogReason.PAYLOAD_TYPE),
            "a high-s envelope signature" to (bundleEdit("\"sig\":\"$envelopeSig\"", "\"sig\":\"$highS\"") to
                ReleaseLogReason.ENVELOPE_SIGNATURE_HIGH_S),
            "an envelope signature over other bytes" to
                (bundleEdit("\"sig\":\"$envelopeSig\"", "\"sig\":\"${Base64s.encodeStd(manifestSigDer)}\"") to
                    ReleaseLogReason.ENVELOPE_SIGNATURE_INVALID),
            "an envelope signature that is no DER" to (bundleEdit("\"sig\":\"$envelopeSig\"", "\"sig\":\"AAAA\"") to
                ReleaseLogReason.ENVELOPE_SIGNATURE_ENCODING),
            "a hashedrekord entry" to (bodyEdit("\"kind\":\"dsse\"", "\"kind\":\"hashedrekord\"") to ReleaseLogReason.ENTRY_KIND),
            "another entry version" to (bodyEdit("\"apiVersion\":\"0.0.1\"", "\"apiVersion\":\"0.0.2\"") to
                ReleaseLogReason.ENTRY_API_VERSION),
            "another payload hash" to (bodyEdit(payloadHash, "0".repeat(64)) to ReleaseLogReason.PAYLOAD_HASH),
            "another hash algorithm" to
                (bodyEdit("\"payloadHash\":{\"algorithm\":\"sha256\"", "\"payloadHash\":{\"algorithm\":\"sha512\"") to
                    ReleaseLogReason.PAYLOAD_HASH),
            "two body signatures" to (bodyEdit("\"signatures\":[$sigEntry]", "\"signatures\":[$sigEntry,$sigEntry]") to
                ReleaseLogReason.BODY_SIGNATURE_COUNT),
            "another verifier" to (bodyEdit(verifier, logPem) to ReleaseLogReason.VERIFIER_KEY),
            "another body signature" to (bodyEdit(bodySig, Base64s.encodeStd(manifestSigDer)) to ReleaseLogReason.BODY_SIGNATURE),
            "an unknown log" to (bundleEdit(logId, Base64s.encodeStd(ByteArray(32) { 9 })) to ReleaseLogReason.LOG_UNKNOWN),
        )
        for ((name, case) in cases) assertEquals(name, case.second, reason(case.first))
    }

    /** The log is chosen by the channel's exact host, with a P-256 key. */
    @Test
    fun theLogsHostAndKey() {
        val tlog = positive.string("tlog")
        fun at(r: ReleaseLogRoot, host: String) = reason(tlog, ReleaseLogPins(r, host, 5))
        assertEquals("a host that only ends the log's", ReleaseLogReason.LOG_NOT_ACCEPTED, at(root, "vectors.test"))
        assertEquals("a host that only starts it", ReleaseLogReason.LOG_NOT_ACCEPTED, at(root, "rekor.vectors"))
        val edText = String(bytes("synthetic/trusted_root.json")).replace("PKIX_ECDSA_P256_SHA_256", "PKIX_ED25519")
        val ed = ReleaseLogRoot.parse(edText.toByteArray())
        assertEquals("a key not declared P-256", ReleaseLogReason.LOG_KEY_UNSUPPORTED, at(ed, "rekor.vectors.test"))
    }

    @Test
    fun strictDer() {
        val r = BigInteger.valueOf(5)
        val s = BigInteger.valueOf(7)
        assertNotNull("the minimal form", EcdsaDer.raw(der(r, s)))
        val minimal = der(r, s)
        val cases = mapOf(
            "a leading zero" to byteArrayOf(0x30, 7, 0x02, 2, 0, 5, 0x02, 1, 7),
            "a negative r" to byteArrayOf(0x30, 6, 0x02, 1, 0x85.toByte(), 0x02, 1, 7),
            "a byte after the sequence" to (byteArrayOf(0x30, 6) + minimal.copyOfRange(2, minimal.size) + 0),
            "r = 0" to der(BigInteger.ZERO, s),
            "r = n" to der(n, s),
            "s past n" to der(r, n + BigInteger.ONE),
            "a long-form length" to (byteArrayOf(0x30, 0x81.toByte(), 6) + minimal.copyOfRange(2, minimal.size)),
            "a wrong sequence length" to (byteArrayOf(0x30, 7) + minimal.copyOfRange(2, minimal.size)),
        )
        for ((name, b) in cases) assertNull(name, EcdsaDer.raw(b))
    }

    @Test
    fun onePublicKeyBlock() {
        val pem = String(bytes("synthetic/keys/test-log.pub.pem"))
        assertNotNull(ReleaseLogCheck.pemPublicKey(pem.toByteArray()))
        val cases = mapOf(
            "a certificate" to pem.replace("PUBLIC KEY", "CERTIFICATE"),
            "two blocks" to pem + pem,
            "an empty line" to pem.replaceFirst("\n", "\n\n"),
            "CRLF" to pem.replace("\n", "\r\n"),
            "text before" to "x\n$pem",
            "a line over 76 characters" to pem.lines().filter { it.isNotEmpty() }.let { l ->
                "${l.first()}\n${l.drop(1).dropLast(1).joinToString("")}\n${l.last()}\n"
            },
        )
        for ((name, p) in cases) assertNull(name, ReleaseLogCheck.pemPublicKey(p.toByteArray()))
    }

    @Test
    fun merkleProofs() {
        val leaves = (0 until 5).map { Merkle.leafHash(byteArrayOf(it.toByte())) }
        val l01 = Merkle.nodeHash(leaves[0], leaves[1])
        val l23 = Merkle.nodeHash(leaves[2], leaves[3])
        val root = Merkle.nodeHash(Merkle.nodeHash(l01, l23), leaves[4])
        assertArrayEquals(root, Merkle.root(leaves[2], 2, 5, listOf(leaves[3], l01, leaves[4])))
        assertArrayEquals(root, Merkle.root(leaves[4], 4, 5, listOf(Merkle.nodeHash(l01, l23))))
        assertNull("an index outside the tree", Merkle.root(leaves[4], 5, 5, listOf(Merkle.nodeHash(l01, l23))))
        assertArrayEquals("one leaf", leaves[0], Merkle.root(leaves[0], 0, 1, emptyList()))
        assertNull("the index equal to the size", Merkle.root(leaves[0], 1, 1, emptyList()))
        assertNull("an extra hash", Merkle.root(leaves[4], 4, 5, listOf(Merkle.nodeHash(l01, l23), leaves[0])))
        assertNull("a hash missing", Merkle.root(leaves[2], 2, 5, listOf(leaves[3], l01)))
        assertNull("a short hash", Merkle.root(leaves[2], 2, 5, listOf(leaves[3].copyOf(31), l01, leaves[4])))
    }
}
