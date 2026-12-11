package com.vettid.core.attestation.releaselog

import com.vettid.core.attestation.AttestationException
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.JsonString
import com.vettid.core.crypto.json.StrictJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The log half of the release log check against real bytes: one public Rekor v1 `dsse` entry and Sigstore's public
 * TrustedRoot (`release-log/SOURCE.md`, as vettid-ios's `ReleaseLogRealEntryTests`). The entry is another publisher's
 * (its verifier is a certificate), so the envelope and body steps are the vectors'; this pins the leaf hash, the
 * inclusion proof, the checkpoint's note and signature, the signed entry timestamp's canonical JSON and the root's
 * parsing to what Rekor really serves.
 */
class ReleaseLogRealEntryTest {
    private val host = "rekor.sigstore.dev"

    private fun bytes(path: String): ByteArray =
        javaClass.getResourceAsStream("/release-log/$path")?.use { it.readBytes() } ?: error("missing $path (classpath)")

    private val root = ReleaseLogRoot.parse(bytes("real/sigstore-trusted-root.json"))

    private val entry: LogBundle.Entry = run {
        val api = StrictJson.parseObject(bytes("real/rekor-entry-4287527259.json"))
        val v = api.members.values.single() as JsonObject
        val proof = v.obj("verification").obj("inclusionProof")
        val max = StrictJson.MAX_SAFE_INTEGER
        LogBundle.Entry(
            logIndex = v.uint("logIndex", 0, max),
            logId = Bytes.unhex(v.string("logID")),
            kind = "dsse",
            version = "0.0.1",
            integratedTime = v.uint("integratedTime", 0, max),
            signedEntryTimestamp = v.obj("verification").base64("signedEntryTimestamp"),
            proofIndex = proof.uint("logIndex", 0, max),
            treeSize = proof.uint("treeSize", 0, max),
            rootHash = Bytes.unhex(proof.string("rootHash")),
            hashes = proof.array("hashes").map { Bytes.unhex((it as JsonString).value) },
            checkpoint = proof.string("checkpoint"),
            body = v.base64("body"),
        )
    }

    private val log = root.logs.single { it.logId.contentEquals(entry.logId) && it.baseUrl == "https://$host" }

    @Test
    fun sigstoresRootListsTheV1LogWithItsP256Key() {
        assertNotNull(log.key)
        assertTrue(log.isValid(Instant.ofEpochSecond(entry.integratedTime)))
        // The v2 log's shard is listed with an Ed25519 key, which a v1 check never accepts.
        assertTrue(root.logs.any { it.key == null })
    }

    @Test
    fun theBodyIsADsseEntryWhoseVerifierIsACertificate() {
        val body = StrictJson.parseObject(entry.body)
        assertEquals("dsse", body.string("kind"))
        assertEquals("0.0.1", body.string("apiVersion"))
        val verifier = (body.obj("spec").array("signatures")[0] as JsonObject).base64("verifier")
        assertNull(ReleaseLogCheck.pemPublicKey(verifier))
    }

    @Test
    fun theInclusionProofReachesTheRootHash() {
        val leaf = Merkle.leafHash(entry.body)
        assertArrayEquals(entry.rootHash, Merkle.root(leaf, entry.proofIndex, entry.treeSize, entry.hashes))
        val broken = entry.hashes.map { it.copyOf() }.also { it[3][0] = (it[3][0].toInt() xor 1).toByte() }
        assertFalse(entry.rootHash.contentEquals(Merkle.root(leaf, entry.proofIndex, entry.treeSize, broken)))
        assertFalse(entry.rootHash.contentEquals(Merkle.root(leaf, entry.proofIndex + 1, entry.treeSize, entry.hashes)))
    }

    @Test
    fun theCheckpointIsTheProofsAndVerifies() {
        val cp = Checkpoint.parse(entry.checkpoint)
        assertEquals(entry.treeSize, cp.size)
        assertArrayEquals(entry.rootHash, cp.rootHash)
        cp.verify(host, log.key!!, log.spki)
        val e = runCatching { cp.verify("rekor.sigstage.dev", log.key!!, log.spki) }.exceptionOrNull()
        assertEquals(ReleaseLogReason.CHECKPOINT_ORIGIN, (e as AttestationException.ReleaseLog).reason)
    }

    @Test
    fun theSignedEntryTimestampVerifiesOverItsCanonicalJson() {
        assertTrue(EcdsaDer.verify(entry.signedEntryTimestamp, ReleaseLogCheck.setMessage(entry), log.key!!))
        val moved = LogBundle.Entry(
            entry.logIndex + 1, entry.logId, entry.kind, entry.version, entry.integratedTime, entry.signedEntryTimestamp,
            entry.proofIndex, entry.treeSize, entry.rootHash, entry.hashes, entry.checkpoint, entry.body,
        )
        assertFalse(EcdsaDer.verify(entry.signedEntryTimestamp, ReleaseLogCheck.setMessage(moved), log.key!!))
    }

    @Test
    fun theFilesAreTheFetchedOnes() {
        // Unchanged since they were fetched (SOURCE.md): a changed file is a stop-and-report item.
        fun sum(f: String) = Bytes.hex(Bytes.sha256(bytes(f)))
        assertEquals("d289d00b1ebda9183dfcdebd7490fc921cb01234fd1ce52a24a2d451ba03258f", sum("real/rekor-entry-4287527259.json"))
        assertEquals("6494e21ea73fa7ee769f85f57d5a3e6a08725eae1e38c755fc3517c9e6bc0b66", sum("real/sigstore-trusted-root.json"))
        assertEquals(32, entry.logId.size)
    }
}
