package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.manifest.ManifestKey
import com.vettid.core.attestation.manifest.ReleaseManifest
import com.vettid.core.attestation.manifest.ServedManifest
import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.JsonString
import com.vettid.core.crypto.json.JsonValue
import com.vettid.core.crypto.json.StrictJson
import com.vettid.core.crypto.json.asObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.Instant

/**
 * The verified entry, kept with the manifest that verification used for the attestation screen's "Logged publicly"
 * line (VAULT-MESSAGING §11.10.1 "What is kept").
 */
class LoggedEntry(
    val host: String,
    /** The log's ID (`logId.keyId`, SHA-256 of its key's SubjectPublicKeyInfo DER), which with the host names the log. */
    logId: ByteArray,
    /** The entry's global log index. */
    val logIndex: Long,
    val integratedTime: Instant,
) {
    private val id = logId.copyOf()

    fun logId(): ByteArray = id.copyOf()

    override fun equals(other: Any?): Boolean = other is LoggedEntry && other.host == host && other.id.contentEquals(id) &&
        other.logIndex == logIndex && other.integratedTime == integratedTime

    override fun hashCode(): Int = (host.hashCode() * 31 + logIndex.hashCode()) * 31 + integratedTime.hashCode()

    override fun toString(): String = "LoggedEntry($host, $logIndex)"
}

/**
 * The release log check (VAULT-MESSAGING §11.10.1, 0.99.0; VAULT-RELEASES §7.1; ANDROID-PLAN §4 "The release log
 * check"): a manifest is trusted only with a DSSE envelope over its bytes, signed by the manifest key, whose Rekor v1
 * `dsse` 0.0.1 entry is included in a log the pinned root accepts. Checked offline; the phone's clock is not used. Runs
 * after the manifest's signature, format and serial rule, before the serial is stored or the manifest is used. Every
 * failure throws [com.vettid.core.attestation.AttestationException.ReleaseLog] with its reason.
 */
class ReleaseLogCheck(private val pins: ReleaseLogPins, private val manifestKeys: List<ManifestKey>) {
    /**
     * Checks [served], whose manifest [manifest] (parsed from `served`'s own bytes) already verified under its signature
     * and format rule.
     */
    fun check(served: ServedManifest, manifest: ReleaseManifest): LoggedEntry {
        // 1. A low-s `sig` under a pinned key (line 1), then the serial (line 2): line 1 is judged first, so a document
        // with both faults fails line 1.
        if (!EcdsaDer.isLowS(served.sig())) fail(ReleaseLogReason.MANIFEST_SIG_HIGH_S)
        val key = manifestKeys.firstOrNull { Bytes.constantTimeEquals(it.keyId.toByteArray(), served.keyId.toByteArray()) }
            ?: fail(ReleaseLogReason.MANIFEST_KEY_UNKNOWN)
        val bytes = served.manifestBytes()
        if (!manifest.bytes().contentEquals(bytes)) fail(ReleaseLogReason.MANIFEST_MISMATCH)
        if (manifest.serial < pins.fromSerial) fail(ReleaseLogReason.SERIAL_BELOW_CUTOVER)

        // 2. The bundle.
        val bundle = LogBundle.parse(tlogBytes(served.tlog))
        val e = bundle.entry

        // 3. The envelope, with its payload set to the manifest bytes.
        val envelopeSignature = checkEnvelope(bundle, bytes, key)

        // 4. The entry is this envelope.
        checkBody(e, bytes, key, envelopeSignature)

        // 5. The log.
        return checkLog(e)
    }

    /** Step 5: the entry is in a log the pinned root accepts, under its key: inclusion, the checkpoint and the SET. */
    private fun checkLog(e: LogBundle.Entry): LoggedEntry {
        val listed = pins.root.logs.filter { it.logId.contentEquals(e.logId) }
        if (listed.isEmpty()) fail(ReleaseLogReason.LOG_UNKNOWN)
        val log = listed.firstOrNull { it.baseUrl == "https://" + pins.host } ?: fail(ReleaseLogReason.LOG_NOT_ACCEPTED)
        val logKey = log.key ?: fail(ReleaseLogReason.LOG_KEY_UNSUPPORTED)
        val root = Merkle.root(Merkle.leafHash(e.body), e.proofIndex, e.treeSize, e.hashes)
        if (root == null || !root.contentEquals(e.rootHash)) fail(ReleaseLogReason.INCLUSION_PROOF)
        val cp = Checkpoint.parse(e.checkpoint)
        if (cp.size != e.treeSize || !cp.rootHash.contentEquals(e.rootHash)) fail(ReleaseLogReason.CHECKPOINT_MISMATCH)
        cp.verify(pins.host, logKey, log.spki)
        if (!EcdsaDer.verify(e.signedEntryTimestamp, setMessage(e), logKey)) fail(ReleaseLogReason.SIGNED_ENTRY_TIMESTAMP)
        val time = Instant.ofEpochSecond(e.integratedTime)
        if (!log.isValid(time)) fail(ReleaseLogReason.LOG_KEY_NOT_VALID_AT_TIME)
        return LoggedEntry(pins.host, e.logId, e.logIndex, time)
    }

    /** The decoded `tlog`, which must be a base64 string. */
    private fun tlogBytes(v: JsonValue?): ByteArray {
        if (v == null) fail(ReleaseLogReason.TLOG_MISSING)
        val s = (v as? JsonString)?.value ?: fail(ReleaseLogReason.BUNDLE_MALFORMED)
        // A decoded bundle over the limit needs more than 4/3 × 16,384 characters.
        if (s.length > (LogBundle.MAX_BYTES + 2) / 3 * 4) fail(ReleaseLogReason.TLOG_TOO_LARGE)
        return try {
            Base64s.decodeStd(s)
        } catch (_: CryptoException) {
            fail(ReleaseLogReason.BUNDLE_MALFORMED)
        }
    }

    companion object {
        const val PAYLOAD_TYPE = "application/vnd.vettid.pcr-manifest+json"
        private const val DSSE = "dsse"
        private const val API_VERSION = "0.0.1"
        private const val PEM_LINE = 76

        /** Step 3: the envelope's one low-s signature verifies over PAE under the manifest key; returns its DER bytes. */
        private fun checkEnvelope(bundle: LogBundle, manifest: ByteArray, key: ManifestKey): ByteArray {
            if (bundle.payloadType != PAYLOAD_TYPE) fail(ReleaseLogReason.PAYLOAD_TYPE)
            if (bundle.signatures.size != 1) fail(ReleaseLogReason.ENVELOPE_SIGNATURE_COUNT)
            val der = bundle.signatures[0]
            val raw = EcdsaDer.raw(der) ?: fail(ReleaseLogReason.ENVELOPE_SIGNATURE_ENCODING)
            if (!EcdsaDer.isLowS(raw)) fail(ReleaseLogReason.ENVELOPE_SIGNATURE_HIGH_S)
            if (!EcdsaDer.verifyRaw(raw, pae(PAYLOAD_TYPE, manifest), key.publicKey)) fail(ReleaseLogReason.ENVELOPE_SIGNATURE_INVALID)
            return der
        }

        /**
         * Step 4: the canonicalized body is a Rekor v1 `dsse` 0.0.1 entry of this envelope under this key. Each fault is
         * named as the reference check of vettid.org `testdata/release-log/` names it: a body that is not a JSON object of
         * kind `dsse` is the entry's kind; a missing part of `spec` is that part's own failure.
         */
        private fun checkBody(e: LogBundle.Entry, manifest: ByteArray, key: ManifestKey, envelopeSignature: ByteArray) {
            val spec = checkKind(e)
            checkPayloadHash(spec, manifest)
            checkBodySignature(spec, key, envelopeSignature)
        }

        /** The body's kind and version, and the bundle's own; the body's `spec` (null when it is not an object). */
        private fun checkKind(e: LogBundle.Entry): JsonObject? {
            val body = attempt { StrictJson.parseObject(e.body) }
            if (body == null || attempt { body.string("kind") } != DSSE) fail(ReleaseLogReason.ENTRY_KIND)
            if (attempt { body.string("apiVersion") } != API_VERSION) fail(ReleaseLogReason.ENTRY_API_VERSION)
            // The bundle's own `kindVersion` names the body's kind and version (a strict v0.3 bundle, step 2).
            if (e.kind != DSSE || e.version != API_VERSION) fail(ReleaseLogReason.BUNDLE_MALFORMED)
            return attempt { body.obj("spec") }
        }

        private fun checkPayloadHash(spec: JsonObject?, manifest: ByteArray) {
            val ph = spec?.let { attempt { it.obj("payloadHash") } }
            val hashOk = ph != null && attempt { ph.string("algorithm") } == "sha256" &&
                attempt { ph.string("value") } == Bytes.hex(Bytes.sha256(manifest))
            if (!hashOk) fail(ReleaseLogReason.PAYLOAD_HASH)
        }

        /** The body's one signature: by the manifest key, and the envelope's signature byte for byte. */
        private fun checkBodySignature(spec: JsonObject?, key: ManifestKey, envelopeSignature: ByteArray) {
            val sigs = spec?.let { attempt { it.array("signatures") } }
            if (sigs == null || sigs.size != 1) fail(ReleaseLogReason.BODY_SIGNATURE_COUNT)

            val s: JsonObject? = attempt { sigs[0].asObject() }
            val verifier = s?.let { attempt { it.base64("verifier") } } ?: fail(ReleaseLogReason.VERIFIER_KEY)
            val signature = attempt { s.base64("signature") } ?: fail(ReleaseLogReason.BODY_SIGNATURE)
            val spki = pemPublicKey(verifier)
            if (spki == null || !spki.contentEquals(key.spki())) fail(ReleaseLogReason.VERIFIER_KEY)
            if (EcdsaDer.raw(signature) == null || !signature.contentEquals(envelopeSignature)) fail(ReleaseLogReason.BODY_SIGNATURE)
        }

        /** The DER of a PEM document that is exactly one `PUBLIC KEY` block; null for anything else (a certificate, say). */
        internal fun pemPublicKey(pem: ByteArray): ByteArray? {
            val begin = "-----BEGIN PUBLIC KEY-----"
            val end = "-----END PUBLIC KEY-----"
            val s = utf8(pem) ?: return null
            val lines = s.split("\n").toMutableList()
            if (lines.lastOrNull()?.isEmpty() == true) lines.removeAt(lines.size - 1)
            if (lines.size < 3 || lines.first() != begin || lines.last() != end) return null
            val body = lines.subList(1, lines.size - 1)
            if (body.any { it.isEmpty() || it.toByteArray(Charsets.UTF_8).size > PEM_LINE }) return null
            return attempt { Base64s.decodeStd(body.joinToString("")) }
        }

        private fun utf8(b: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

        /** PAE(type, body) = "DSSEv1" SP LEN(type) SP type SP LEN(body) SP body. */
        internal fun pae(type: String, body: ByteArray): ByteArray {
            val t = type.toByteArray(Charsets.UTF_8)
            return "DSSEv1 ${t.size} ".toByteArray(Charsets.US_ASCII) + t + " ${body.size} ".toByteArray(Charsets.US_ASCII) + body
        }

        /**
         * What the signed entry timestamp covers: the RFC 8785 canonical JSON of exactly the body (standard base64 with
         * padding), the integrated time, the log ID (lowercase hex) and the global log index, keys in that order.
         */
        internal fun setMessage(e: LogBundle.Entry): ByteArray =
            (
                "{\"body\":\"${Base64s.encodeStd(e.body)}\",\"integratedTime\":${e.integratedTime}," +
                    "\"logID\":\"${Bytes.hex(e.logId)}\",\"logIndex\":${e.logIndex}}"
                ).toByteArray(Charsets.US_ASCII)

        /** [f]'s value, or null when it throws a format error. */
        private inline fun <T> attempt(f: () -> T): T? = try {
            f()
        } catch (_: CryptoException) {
            null
        }
    }
}
