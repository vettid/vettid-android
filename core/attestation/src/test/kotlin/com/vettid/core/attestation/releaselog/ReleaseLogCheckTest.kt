package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.AttestationException
import com.vettid.core.attestation.manifest.ManifestKey
import com.vettid.core.attestation.manifest.ManifestVerifier
import com.vettid.core.attestation.manifest.ServedManifest
import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.StrictJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The release log check's steps the mutation vectors do not reach yet (their live vectors come with part 2): the
 * positive vector's served document under the synthetic setting, with one thing changed each time.
 */
class ReleaseLogCheckTest {
    private fun bytes(path: String): ByteArray =
        javaClass.getResourceAsStream("/release-log/$path")?.use { it.readBytes() } ?: error("missing $path (classpath)")

    private val config = StrictJson.parseObject(bytes("synthetic/config.json"))
    private val key = ManifestKey(Base64s.decodeStd((config.array("manifest_keys").single() as JsonObject).string("spki")))
    private val root = ReleaseLogRoot.parse(bytes("synthetic/trusted_root.json"))
    private val positive = StrictJson.parseObject(bytes("mutation/positive.json"))
    private val bundle = String(Base64s.decodeStd(positive.string("tlog")))

    private fun pins(host: String = "rekor.vectors.test", from: Long = 5) = ReleaseLogPins(root, host, from)

    private fun served(tlog: String? = Base64s.encodeStd(bundle.toByteArray()), sig: String = positive.string("sig")) =
        ServedManifest.parse(
            (
                "{\"manifest\":\"${positive.string("manifest")}\",\"sig\":\"$sig\",\"key_id\":\"${positive.string("key_id")}\"" +
                    (tlog?.let { ",\"tlog\":\"$it\"" } ?: "") + "}"
                ).toByteArray(),
        )

    /** The positive bundle with [from] replaced by [to] (exactly once). */
    private fun edited(from: String, to: String): String {
        assertEquals("the edit's anchor", 1, bundle.split(from).size - 1)
        return Base64s.encodeStd(bundle.replace(from, to).toByteArray())
    }

    private fun reason(s: ServedManifest, p: ReleaseLogPins = pins(), keys: List<ManifestKey> = listOf(key)): ReleaseLogReason? = try {
        ManifestVerifier(keys, p).logged(ManifestVerifier(keys, null).verifySignature(s), s)
        null
    } catch (e: AttestationException.ReleaseLog) {
        e.reason
    }

    @Test
    fun thePositiveDocumentPasses() {
        assertNull(reason(served()))
    }

    @Test
    fun withoutPinsNothingIsChecked() {
        val m = ManifestVerifier(listOf(key), null).verify(served(tlog = null))
        assertNull(m.loggedEntry)
    }

    @Test
    fun aSerialBelowTheCutover() {
        assertEquals(ReleaseLogReason.SERIAL_BELOW_CUTOVER, reason(served(), pins(from = 8)))
        assertNull("the cutover serial itself", reason(served(), pins(from = 7)))
    }

    @Test
    fun noTlog() {
        assertEquals(ReleaseLogReason.TLOG_MISSING, reason(served(tlog = null)))
    }

    @Test
    fun aTlogOverItsSize() {
        val big = Base64s.encodeStd(ByteArray(16_385) { 'a'.code.toByte() })
        assertEquals(ReleaseLogReason.TLOG_TOO_LARGE, reason(served(tlog = big)))
    }

    @Test
    fun aTlogThatIsNoBundle() {
        assertEquals(ReleaseLogReason.BUNDLE_MALFORMED, reason(served(tlog = "not base64!")))
        assertEquals(ReleaseLogReason.BUNDLE_MALFORMED, reason(served(tlog = Base64s.encodeStd("{}".toByteArray()))))
    }

    @Test
    fun aPayloadThatIsNotEmpty() {
        assertEquals(ReleaseLogReason.PAYLOAD_NOT_EMPTY, reason(served(tlog = edited("\"payload\":\"\"", "\"payload\":\"eA==\""))))
    }

    @Test
    fun twoEnvelopeSignatures() {
        val sigs = bundle.substringAfter("\"signatures\":[").substringBefore("]")
        assertEquals(
            ReleaseLogReason.ENVELOPE_SIGNATURE_COUNT,
            reason(served(tlog = edited("\"signatures\":[$sigs]", "\"signatures\":[$sigs,$sigs]"))),
        )
    }

    @Test
    fun anEnvelopeSignatureOverOtherBytes() {
        // The SET is a valid low-s DER signature, but by the log key over other bytes.
        val envelopeSig = bundle.substringAfter("\"signatures\":[{\"sig\":\"").substringBefore("\"")
        val set = bundle.substringAfter("\"signedEntryTimestamp\":\"").substringBefore("\"")
        val r = reason(served(tlog = edited("\"sig\":\"$envelopeSig\"", "\"sig\":\"$set\"")))
        assertTrue("$r", r == ReleaseLogReason.ENVELOPE_SIGNATURE_INVALID || r == ReleaseLogReason.ENVELOPE_SIGNATURE_HIGH_S)
    }

    @Test
    fun aBrokenInclusionProof() {
        val h = bundle.substringAfter("\"hashes\":[\"").substringBefore("\"")
        val other = Base64s.encodeStd(ByteArray(32) { 7 })
        assertEquals(ReleaseLogReason.INCLUSION_PROOF, reason(served(tlog = edited("\"$h\"", "\"$other\""))))
    }

    @Test
    fun anotherChannelsHost() {
        // The synthetic root lists the entry's log only at rekor.vectors.test.
        val r = reason(served(), pins(host = "rekor.sigstore.dev"))
        assertEquals(ReleaseLogReason.LOG_NOT_ACCEPTED, r)
        assertEquals(ReleaseLogMessage.UPDATE_APP, r!!.message)
    }

    @Test
    fun aHighSSigIsLineOne() {
        val raw = Base64s.decodeStd(positive.string("sig"))
        val r = reason(served(sig = Base64s.encodeStd(highS(raw))))
        // The flipped signature still verifies (ECDSA's malleability); the log check refuses it on line 1.
        if (r == null) fail("a high-s sig passed")
        assertEquals(ReleaseLogReason.MANIFEST_SIG_HIGH_S, r)
        assertEquals(1, r!!.attestationLine)
    }

    @Test
    fun theEntryIsRecorded() {
        val m = ManifestVerifier(listOf(key), pins()).verify(served())
        assertNotNull(m.loggedEntry)
        assertEquals("rekor.vectors.test", m.loggedEntry!!.host)
    }

    /** `sig` is r || s, 32 bytes each: the same signature with s replaced by n - s. */
    private fun highS(sig: ByteArray): ByteArray {
        val n = java.math.BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
        val s = n - java.math.BigInteger(1, sig.copyOfRange(32, 64))
        val b = s.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }
        return sig.copyOfRange(0, 32) + ByteArray(32 - b.size) + b
    }
}
