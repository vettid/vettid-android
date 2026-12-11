package com.vettid.core.data.vault

import com.vettid.core.attestation.CheckResult
import com.vettid.core.attestation.EnclaveCheck
import com.vettid.core.attestation.EnclaveRecord
import com.vettid.core.attestation.EnclaveRecords
import com.vettid.core.attestation.EnclaveRefusal
import com.vettid.core.attestation.manifest.ReleaseStatus
import com.vettid.core.attestation.releaselog.LoggedEntry
import com.vettid.core.crypto.Bytes
import com.vettid.core.vault.DeviceStateStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant

/**
 * The last enclave verification's record (ANDROID-PLAN 0.1.124 §5 "What the phone keeps"): each check's result, the values the
 * attestation screen shows and when it was made, in an encrypted state file in no-backup storage; replaced by the next
 * verification, erased by the wipe with the directory. Public material only. A file that does not read is no record (the
 * screen then says the phone has not verified the enclave yet), and the next verification replaces it.
 */
class EnclaveRecordStore(private val file: DeviceStateStore) : EnclaveRecords {
    /** Empty until [load] has read the file (off the main thread: it is a Keystore decrypt). */
    private val current = MutableStateFlow<EnclaveRecord?>(null)

    /** Bumped by [forget]: a verification that began before a wipe never writes after it. */
    private var generation = 0L

    /** Set by [load], and by a record or a wipe made before it: after either, what the file held is out of date. */
    private var settled = false

    /** Reads the stored record into [record], once, at start (on an IO thread); a record or wipe already made wins. */
    @Synchronized
    fun load() {
        if (settled) return
        settled = true
        current.value = read()
    }

    /** The last record, or null. */
    val record: StateFlow<EnclaveRecord?> = current.asStateFlow()

    override fun record(r: EnclaveRecord) = recordIn(generation, r)

    /** Where a session's verifications go: the generation it was made in, so that nothing lands after a wipe. */
    fun sink(): EnclaveRecords {
        val g = synchronized(this) { generation }
        return EnclaveRecords { recordIn(g, it) }
    }

    @Synchronized
    private fun recordIn(g: Long, r: EnclaveRecord) {
        if (g != generation) return
        settled = true
        current.value = r
        // Best effort: the screen shows the record in memory either way; a failed write leaves the earlier one on disk.
        runCatching { file.save(json.encodeToString(Stored.serializer(), Stored.of(r)).encodeToByteArray()) }
    }

    /** The wipe: the record goes from memory and from disk, and every sink made before it is closed. */
    @Synchronized
    fun forget() {
        generation++
        settled = true
        current.value = null
        file.clear()
    }

    private fun read(): EnclaveRecord? = try {
        file.load()?.let { json.decodeFromString(Stored.serializer(), it.decodeToString()).record() }
    } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") _: Exception) {
        null
    }

    /** The stored form: names and numbers only. */
    @Serializable
    internal data class Stored(
        @SerialName("at_ms") val atMs: Long,
        /** The result of each check, by [EnclaveCheck] name. */
        val results: Map<String, String>,
        @SerialName("manifest_key_id") val manifestKeyId: String? = null,
        @SerialName("manifest_serial") val manifestSerial: Long? = null,
        val pcr0: String? = null,
        val pcr1: String? = null,
        val pcr2: String? = null,
        @SerialName("attested_at_ms") val attestedAtMs: Long? = null,
        @SerialName("not_after_ms") val notAfterMs: Long? = null,
        @SerialName("release_number") val releaseNumber: Long? = null,
        @SerialName("release_status") val releaseStatus: String? = null,
        @SerialName("release_ends_at_ms") val releaseEndsAtMs: Long? = null,
        val refusal: String? = null,
        /** (ANDROID-PLAN 0.1.151) The verified release log entry: its log's host, ID (hex), index and time. */
        @SerialName("log_host") val logHost: String? = null,
        @SerialName("log_id") val logId: String? = null,
        @SerialName("log_index") val logIndex: Long? = null,
        @SerialName("logged_at_ms") val loggedAtMs: Long? = null,
    ) {
        /**
         * The record again; a stored set of results that does not read as a run (a "Passed" after a check that did not
         * pass, an unknown name) is no record, so the screen never shows a pass that was not recorded in order.
         */
        @Suppress("ReturnCount", "CyclomaticComplexMethod") // each way a stored record fails to read is no record
        fun record(): EnclaveRecord? {
            // A record from before the release log check (ANDROID-PLAN 0.1.151) has no line 2: it was not checked, so it
            // reads "Not checked" (a pass with no entry, [EnclaveRecord.result]) after a manifest that passed.
            val all = if (EnclaveCheck.LOG.name in results) {
                results
            } else {
                val logged = if (results[EnclaveCheck.MANIFEST.name] == CheckResult.PASSED.name) CheckResult.PASSED else CheckResult.NOT_RUN
                results + (EnclaveCheck.LOG.name to logged.name)
            }
            val rs = EnclaveCheck.entries.associateWith { c ->
                all[c.name]?.let { v -> CheckResult.entries.firstOrNull { it.name == v } } ?: return null
            }
            if (all.keys != EnclaveCheck.entries.map { it.name }.toSet()) return null
            val passed = EnclaveCheck.entries.takeWhile { rs[it] == CheckResult.PASSED }.size
            if (rs != EnclaveRecord.results(passed, failed = rs[EnclaveCheck.entries.getOrNull(passed)] == CheckResult.FAILED)) return null
            return EnclaveRecord(
                at = Instant.ofEpochMilli(atMs),
                results = rs,
                manifestKeyId = manifestKeyId,
                manifestSerial = manifestSerial,
                pcr0 = pcr0,
                pcr1 = pcr1,
                pcr2 = pcr2,
                attestedAt = attestedAtMs?.let(Instant::ofEpochMilli),
                notAfter = notAfterMs?.let(Instant::ofEpochMilli),
                releaseNumber = releaseNumber,
                releaseStatus = releaseStatus?.let { s -> ReleaseStatus.entries.firstOrNull { it.name == s } ?: return null },
                releaseEndsAt = releaseEndsAtMs?.let(Instant::ofEpochMilli),
                refusal = refusal?.let { s -> EnclaveRefusal.entries.firstOrNull { it.name == s } ?: return null },
                loggedEntry = if (noLoggedEntry()) null else loggedEntry() ?: return null,
            )
        }

        private fun noLoggedEntry() = listOf(logHost, logId, logIndex, loggedAtMs).all { it == null }

        /** The stored entry: all four parts, an ID of 32 bytes in lower-case hex; else null. */
        private fun loggedEntry(): LoggedEntry? {
            val host = logHost?.takeIf { it.isNotEmpty() }
            val at = loggedAtMs
            if (host == null || at == null) return null
            val id = logId?.takeIf { HEX_ID.matches(it) }
            val index = logIndex?.takeIf { it >= 0 }
            return if (id == null || index == null) null else LoggedEntry(host, Bytes.unhex(id), index, Instant.ofEpochMilli(at))
        }

        override fun toString(): String = "EnclaveRecordStore.Stored"

        companion object {
            fun of(r: EnclaveRecord) = Stored(
                atMs = r.at.toEpochMilli(),
                // As recorded, not as read: a line 2 passed with no entry (no log pinned) reads "Not checked", but a
                // "Not checked" before later passes would be no run in order.
                results = EnclaveCheck.entries.associate { it.name to (r.results[it] ?: CheckResult.NOT_RUN).name },
                manifestKeyId = r.manifestKeyId,
                manifestSerial = r.manifestSerial,
                pcr0 = r.pcr0,
                pcr1 = r.pcr1,
                pcr2 = r.pcr2,
                attestedAtMs = r.attestedAt?.toEpochMilli(),
                notAfterMs = r.notAfter?.toEpochMilli(),
                releaseNumber = r.releaseNumber,
                releaseStatus = r.releaseStatus?.name,
                releaseEndsAtMs = r.releaseEndsAt?.toEpochMilli(),
                refusal = r.refusal?.name,
                logHost = r.loggedEntry?.host,
                logId = r.loggedEntry?.let { Bytes.hex(it.logId()) },
                logIndex = r.loggedEntry?.logIndex,
                loggedAtMs = r.loggedEntry?.integratedTime?.toEpochMilli(),
            )

            private val HEX_ID = Regex("[0-9a-f]{64}")
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
