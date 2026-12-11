package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.AttestationException
import com.vettid.core.attestation.manifest.ManifestKey
import com.vettid.core.attestation.manifest.ManifestVerifier
import com.vettid.core.attestation.manifest.ServedManifest
import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.JsonString
import com.vettid.core.crypto.json.StrictJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

/**
 * vettid.org `testdata/release-log/` (copied in `src/test/resources/release-log`, see its `SOURCE.md`): every vector's
 * result under the synthetic setting, the check's own reason among the vector's acceptable ones, the member-facing
 * message and the attestation line. A vector that stops matching is a stop-and-report item, never a skip.
 */
class ReleaseLogVectorsTest {
    private fun bytes(path: String): ByteArray =
        javaClass.getResourceAsStream("/release-log/$path")?.use { it.readBytes() } ?: error("missing $path (classpath)")

    private fun json(path: String): JsonObject = StrictJson.parseObject(bytes(path))

    private val config = json("synthetic/config.json")
    private val keys = config.array("manifest_keys").map {
        val o = it as JsonObject
        val k = ManifestKey(Base64s.decodeStd(o.string("spki")))
        assertEquals(o.string("key_id"), k.keyId)
        k
    }
    private val pins = ReleaseLogPins(
        ReleaseLogRoot.parse(bytes("synthetic/" + config.string("trusted_root"))),
        config.string("log_base_url").removePrefix("https://"),
        config.uint("from_serial", 0, Long.MAX_VALUE),
    )
    private val verifier = ManifestVerifier(keys, pins)

    /** Each of the vectors' reason names to this check's reasons that are that step's failure. */
    private val reasons = mapOf(
        "serial_below_cutover" to setOf(ReleaseLogReason.SERIAL_BELOW_CUTOVER),
        "tlog_missing" to setOf(ReleaseLogReason.TLOG_MISSING),
        "tlog_too_large" to setOf(ReleaseLogReason.TLOG_TOO_LARGE),
        "bundle_malformed" to setOf(
            ReleaseLogReason.BUNDLE_MALFORMED, ReleaseLogReason.BUNDLE_HAS_CERTIFICATES, ReleaseLogReason.ENTRY_COUNT,
        ),
        "payload_not_empty" to setOf(ReleaseLogReason.PAYLOAD_NOT_EMPTY),
        "envelope_payload_type" to setOf(ReleaseLogReason.PAYLOAD_TYPE),
        "envelope_signature_count" to setOf(ReleaseLogReason.ENVELOPE_SIGNATURE_COUNT),
        "envelope_signature_encoding" to setOf(
            ReleaseLogReason.ENVELOPE_SIGNATURE_ENCODING, ReleaseLogReason.ENVELOPE_SIGNATURE_HIGH_S,
        ),
        "envelope_signature_invalid" to setOf(ReleaseLogReason.ENVELOPE_SIGNATURE_INVALID),
        "entry_kind" to setOf(ReleaseLogReason.ENTRY_KIND),
        "entry_api_version" to setOf(ReleaseLogReason.ENTRY_API_VERSION),
        "body_payload_hash" to setOf(ReleaseLogReason.PAYLOAD_HASH),
        "body_signature" to setOf(ReleaseLogReason.BODY_SIGNATURE_COUNT, ReleaseLogReason.BODY_SIGNATURE),
        "body_verifier" to setOf(ReleaseLogReason.VERIFIER_KEY),
        "log_unknown" to setOf(ReleaseLogReason.LOG_UNKNOWN),
        "log_not_accepted" to setOf(ReleaseLogReason.LOG_NOT_ACCEPTED, ReleaseLogReason.LOG_KEY_UNSUPPORTED),
        "inclusion_proof" to setOf(ReleaseLogReason.INCLUSION_PROOF),
        "proof_checkpoint_mismatch" to setOf(ReleaseLogReason.CHECKPOINT_MISMATCH),
        "checkpoint_malformed" to setOf(ReleaseLogReason.CHECKPOINT_MALFORMED),
        "checkpoint_no_signature" to setOf(ReleaseLogReason.CHECKPOINT_KEY_ID, ReleaseLogReason.CHECKPOINT_SIGNATURE),
        "checkpoint_duplicate_signature" to setOf(ReleaseLogReason.CHECKPOINT_TWO_SIGNATURES),
        "checkpoint_origin" to setOf(ReleaseLogReason.CHECKPOINT_ORIGIN),
        "set_invalid" to setOf(ReleaseLogReason.SIGNED_ENTRY_TIMESTAMP),
        "log_key_not_valid" to setOf(ReleaseLogReason.LOG_KEY_NOT_VALID_AT_TIME),
    )

    private val messages = mapOf(
        "release_log_update_app" to ReleaseLogMessage.UPDATE_APP,
        "release_log_failed" to ReleaseLogMessage.COULD_NOT_CHECK,
    )

    @Test
    fun everyVector() {
        val expected = json("mutation/expected.json").array("vectors").map { it as JsonObject }
        assertEquals("the vectors of SOURCE.md", 21, expected.size)
        var passes = 0
        for (v in expected) {
            val file = v.string("file")
            val served = ServedManifest.parse(bytes(file))
            val result = try {
                verifier.verify(served)
                null
            } catch (e: AttestationException.ReleaseLog) {
                e.reason
            }
            if (v.string("result") == "pass") {
                assertEquals("$file passes", null, result)
                passes++
                continue
            }
            assertNotNull("$file fails", result)
            val names = v.array("acceptable_reasons").map { (it as JsonString).value }
            assertEquals("$file: the reason first", v.string("reason"), names.first())
            val acceptable = names.flatMap { reasons[it] ?: error("$file: an unknown reason $it") }
            assertTrue("$file: $result is not among $names", result in acceptable)
            assertEquals(file, messages.getValue(v.string("message")), result!!.message)
            assertEquals(file, v.uint("attestation_line", 1, 2).toInt(), result.attestationLine)
        }
        assertEquals(4, passes)
    }

    /** A passing vector's entry: the channel's host, the log's id, the index and time SOURCE.md gives. */
    @Test
    fun thePassingEntry() {
        val m = verifier.verify(ServedManifest.parse(bytes("mutation/positive.json")))
        val e = m.loggedEntry ?: return fail("no entry")
        assertEquals("rekor.vectors.test", e.host)
        assertEquals(1_000_004L, e.logIndex)
        assertEquals(Instant.ofEpochSecond(1_764_547_200), e.integratedTime)
        assertEquals("RCnYfhSkiKQQ4Wp7GR0pOLj3OrbHZmRXGecuZ2GSdTA=", Base64s.encodeStd(e.logId()))
    }

    /** The copied files are SOURCE.md's, byte for byte. */
    @Test
    fun theFilesAreTheSources() {
        val listed = Regex("""^\| `([^`]+)` \|.*\| `([0-9a-f]{64})` \|$""", RegexOption.MULTILINE)
            .findAll(String(bytes("SOURCE.md"))).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertTrue(listed.size >= 25)
        for ((file, sum) in listed) assertEquals(file, sum, Bytes.hex(Bytes.sha256(bytes(file))))
    }
}
