package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.AttestationException
import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.json.JsonNumber
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.JsonString
import com.vettid.core.crypto.json.StrictJson
import com.vettid.core.crypto.json.asObject
import com.vettid.core.crypto.json.asString

/**
 * The Sigstore bundle of a manifest's release log entry (`tlog`, VAULT-MESSAGING §11.10.1 step 2), parsed strictly:
 * bundle v0.3, a DSSE envelope whose payload is empty or absent, exactly one transparency-log entry with its inclusion
 * proof, checkpoint and signed entry timestamp, and no certificates. The RFC 3161 timestamp is not read. Members this
 * profile does not name are ignored, but no member of an object it reads may have a proto field name
 * (`x509_certificate_chain`, `tlog_entries`): protobuf JSON parsers accept those as aliases of the camelCase names, so
 * one could hide a certificate or a second entry list from a reader of the camelCase names only.
 */
internal class LogBundle private constructor(val payloadType: String, val signatures: List<ByteArray>, val entry: Entry) {
    class Entry(
        /** The global index (`logIndex`), the one the signed entry timestamp covers. */
        val logIndex: Long,
        val logId: ByteArray,
        val kind: String,
        val version: String,
        val integratedTime: Long,
        val signedEntryTimestamp: ByteArray,
        /** The leaf's index in its shard's tree, the one the inclusion proof is for. */
        val proofIndex: Long,
        val treeSize: Long,
        val rootHash: ByteArray,
        val hashes: List<ByteArray>,
        val checkpoint: String,
        val body: ByteArray,
    )

    companion object {
        const val MEDIA_TYPE = "application/vnd.dev.sigstore.bundle.v0.3+json"
        const val MAX_BYTES = 16_384
        private const val HASH = 32
        private const val MAX_DECIMAL = 19

        fun parse(b: ByteArray): LogBundle {
            if (b.size > MAX_BYTES) fail(ReleaseLogReason.TLOG_TOO_LARGE)
            return try {
                read(StrictJson.parseObject(b))
            } catch (_: CryptoException) {
                fail(ReleaseLogReason.BUNDLE_MALFORMED)
            }
        }

        private fun read(o: JsonObject): LogBundle {
            noProtoNames(o)
            if (o.string("mediaType") != MEDIA_TYPE) fail(ReleaseLogReason.BUNDLE_MALFORMED)
            val vm = o.obj("verificationMaterial")
            noProtoNames(vm)
            if (vm.has("certificate") || vm.has("x509CertificateChain")) fail(ReleaseLogReason.BUNDLE_HAS_CERTIFICATES)
            val entries = vm.array("tlogEntries")
            if (entries.size != 1) fail(ReleaseLogReason.ENTRY_COUNT)
            if (o.has("messageSignature")) fail(ReleaseLogReason.BUNDLE_MALFORMED)
            val env = o.obj("dsseEnvelope")
            noProtoNames(env)
            if (env.has("payload") && env.string("payload").isNotEmpty()) fail(ReleaseLogReason.PAYLOAD_NOT_EMPTY)
            val sigs = env.array("signatures").map { v ->
                val sig = v.asObject()
                noProtoNames(sig)
                sig.base64("sig")
            }
            return LogBundle(env.string("payloadType"), sigs, entry(entries[0].asObject()))
        }

        private fun entry(e: JsonObject): Entry {
            val kv = e.obj("kindVersion")
            val proof = e.obj("inclusionProof")
            val logId = e.obj("logId")
            val promise = e.obj("inclusionPromise")
            val checkpoint = proof.obj("checkpoint")
            for (x in listOf(e, kv, proof, logId, promise, checkpoint)) noProtoNames(x)
            return Entry(
                logIndex = int64(e, "logIndex"),
                logId = logId.base64("keyId", HASH),
                kind = kv.string("kind"),
                version = kv.string("version"),
                integratedTime = int64(e, "integratedTime"),
                signedEntryTimestamp = promise.base64("signedEntryTimestamp"),
                proofIndex = int64(proof, "logIndex"),
                treeSize = int64(proof, "treeSize"),
                rootHash = proof.base64("rootHash", HASH),
                hashes = proof.array("hashes").map { Base64s.decodeStd(it.asString(), HASH) },
                checkpoint = checkpoint.string("envelope"),
                body = e.base64("canonicalizedBody"),
            )
        }

        /**
         * A protobuf int64 in JSON: a decimal string (how Sigstore writes it) or a number, no sign or leading zero, at most
         * 2^53 - 1 either way (a time or an index past it is no real log's, and the signed entry timestamp's canonical JSON
         * and a time read from it stay exact).
         */
        private fun int64(o: JsonObject, name: String): Long = when (val v = o[name]) {
            is JsonString -> {
                val s = v.value
                if (s.isEmpty() || s.length > MAX_DECIMAL || s.any { it !in '0'..'9' } || (s.length > 1 && s[0] == '0')) {
                    throw CryptoException.Format("json: $name")
                }
                s.toLongOrNull()?.takeIf { it <= StrictJson.MAX_SAFE_INTEGER } ?: throw CryptoException.Format("json: $name")
            }
            is JsonNumber -> o.uint(name, 0, StrictJson.MAX_SAFE_INTEGER)
            else -> throw CryptoException.Format("json: $name")
        }

        /** Refuses a member with a proto field name: every name in a bundle v0.3 is camelCase, with no underscore. */
        private fun noProtoNames(o: JsonObject) {
            if (o.members.keys.any { it.contains('_') }) throw AttestationException.ReleaseLog(ReleaseLogReason.BUNDLE_MALFORMED)
        }
    }
}
