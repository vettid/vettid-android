package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.AttestationException
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.StrictJson
import com.vettid.core.crypto.json.asObject
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * The pinned Sigstore TrustedRoot of a channel's release log (VAULT-MESSAGING §11.10.1 "What is pinned"). Only its
 * `tlogs[]` are used; the timestamp authorities and certificate authorities are ignored.
 */
class ReleaseLogRoot private constructor(internal val logs: List<Log>) {
    internal class Log(
        val baseUrl: String,
        /** `logId.keyId`: SHA-256 of the key's SubjectPublicKeyInfo DER. */
        val logId: ByteArray,
        val spki: ByteArray,
        /** The key when it is ECDSA P-256 and its SHA-256 is [logId], the only kind a v1 log signs with here; else null. */
        val key: PublicKey?,
        val validFrom: Instant?,
        val validUntil: Instant?,
    ) {
        /** Whether the root holds this key valid at [t]. */
        fun isValid(t: Instant): Boolean = (validFrom == null || !t.isBefore(validFrom)) && (validUntil == null || !t.isAfter(validUntil))
    }

    companion object {
        const val MEDIA_TYPE = "application/vnd.dev.sigstore.trustedroot+json;version=0.1"
        private const val HASH = 32
        private const val P256_DETAILS = "PKIX_ECDSA_P256_SHA_256"

        /** The order n of P-256: a key on another curve is not usable. */
        private val P256_ORDER = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)

        /**
         * Parses a TrustedRoot. A log whose key is not ECDSA P-256 or whose `logId.keyId` is not SHA-256 of its key is
         * kept without a usable key (an entry naming it gets LOG_KEY_UNSUPPORTED), so one such log elsewhere in the root
         * cannot unpin the others.
         */
        fun parse(json: ByteArray): ReleaseLogRoot = try {
            val o = StrictJson.parseObject(json)
            if (o.string("mediaType") != MEDIA_TYPE) throw AttestationException.Format("release log root")
            ReleaseLogRoot(o.array("tlogs").map { log(it.asObject()) })
        } catch (_: CryptoException) {
            throw AttestationException.Format("release log root")
        }

        private fun log(t: JsonObject): Log {
            val pk = t.obj("publicKey")
            val spki = pk.base64("rawBytes")
            val details = pk.string("keyDetails")
            val logId = t.obj("logId").base64("keyId", HASH)
            val key = if (details == P256_DETAILS && Bytes.sha256(spki).contentEquals(logId)) p256(spki) else null
            val validFor = pk.optObj("validFor")
            return Log(
                baseUrl = t.string("baseUrl"),
                logId = logId,
                spki = spki,
                key = key,
                validFrom = validFor?.optString("start")?.let(::time),
                validUntil = validFor?.optString("end")?.let(::time),
            )
        }

        /** A P-256 public key from its SubjectPublicKeyInfo DER; null for any other key. */
        private fun p256(spki: ByteArray): PublicKey? = try {
            val k = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki)) as? ECPublicKey
            k?.takeIf { it.params.order == P256_ORDER }
        } catch (_: GeneralSecurityException) {
            null
        }

        /** An RFC 3339 time, with or without fractional seconds. */
        private fun time(s: String): Instant = try {
            OffsetDateTime.parse(s).toInstant()
        } catch (_: DateTimeParseException) {
            throw AttestationException.Format("release log root time")
        }
    }
}

/**
 * The values a build pins for its channel's release log (VAULT-MESSAGING §11.10.1 "What is pinned"): built in, never
 * fetched, changed only by an app release.
 */
class ReleaseLogPins(
    val root: ReleaseLogRoot,
    /**
     * The channel's Rekor v1 host: `rekor.sigstore.dev` in production, `rekor.sigstage.dev` in staging. Only the root's
     * `tlogs[]` whose `baseUrl` is exactly `https://` and this host are accepted.
     */
    val host: String,
    /** The channel's cutover serial `C` (production: 1). */
    val fromSerial: Long,
)
