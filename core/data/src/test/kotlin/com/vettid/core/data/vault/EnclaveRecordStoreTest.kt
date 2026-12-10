package com.vettid.core.data.vault

import com.vettid.core.attestation.CheckResult
import com.vettid.core.attestation.EnclaveCheck
import com.vettid.core.attestation.EnclaveRecord
import com.vettid.core.attestation.EnclaveRefusal
import com.vettid.core.attestation.manifest.ReleaseStatus
import com.vettid.core.attestation.releaselog.LoggedEntry
import com.vettid.core.crypto.Bytes
import com.vettid.core.vault.InMemoryDeviceStateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/**
 * ANDROID-PLAN 0.1.124 §5 "What the phone keeps": the last verification's record survives a restart, is replaced by the next
 * one, goes with a wipe, and a stored record that does not read as a run of the checks in order is no record.
 */
class EnclaveRecordStoreTest {
    private val at = Instant.parse("2026-11-11T12:00:00Z")
    private val full = EnclaveRecord(
        at, EnclaveRecord.results(10, failed = false), "0123456789abcdef", 7, "ab".repeat(48), "11".repeat(48), "22".repeat(48),
        at.minusSeconds(60), at.plusSeconds(86_000), 4, ReleaseStatus.DEPRECATED, Instant.parse("2026-12-01T00:00:00Z"),
        EnclaveRefusal.OLDER_RELEASE,
    )

    /** A store as the app makes it at start: the file read off the main thread. */
    private fun opened(file: InMemoryDeviceStateStore) = EnclaveRecordStore(file).also { it.load() }

    @Test
    fun aRecordIsKeptAcrossARestartReplacedAndForgotten() {
        val file = InMemoryDeviceStateStore()
        val s = opened(file)
        assertNull(s.record.value)
        s.record(full)
        assertEquals(full, opened(file).record.value)
        val failed = EnclaveRecord(at, EnclaveRecord.results(4, failed = true), "0123456789abcdef", 7, pcr0 = "ab".repeat(48))
        s.record(failed)
        assertEquals(failed, opened(file).record.value)
        s.forget()
        assertNull(s.record.value)
        assertNull(opened(file).record.value)
    }

    /** (ANDROID-PLAN 0.1.151) The release log entry is kept with the record, all four parts or none. */
    @Test
    fun theLoggedEntryIsKeptWhole() {
        val file = InMemoryDeviceStateStore()
        val entry = LoggedEntry("rekor.sigstage.dev", ByteArray(32) { it.toByte() }, 987_654_321, Instant.parse("2026-11-29T09:00:00Z"))
        val logged = EnclaveRecord(at, EnclaveRecord.results(10, failed = false), "0123456789abcdef", 7, loggedEntry = entry)
        EnclaveRecordStore(file).record(logged)
        val read = opened(file).record.value!!
        assertEquals(entry, read.loggedEntry)
        assertEquals(logged, read)
        val good = String(file.load()!!)
        fun with(json: String): EnclaveRecord? {
            file.save(json.toByteArray())
            return opened(file).record.value
        }
        // A part missing, an ID that is not 32 bytes of lower-case hex, a negative index, an empty host: no record.
        assertNull(with(good.replaceFirst(Regex(",?\"log_index\":987654321"), "")))
        assertNull(with(good.replaceFirst("\"log_id\":\"00", "\"log_id\":\"0")))
        assertNull(with(good.replace(Bytes.hex(ByteArray(32) { it.toByte() }), Bytes.hex(ByteArray(32) { it.toByte() }).uppercase())))
        assertNull(with(good.replaceFirst("987654321", "-1")))
        assertNull(with(good.replaceFirst("\"rekor.sigstage.dev\"", "\"\"")))
    }

    /** A record stored before the release log check has no line 2: after a passed manifest it reads as not checked. */
    @Test
    fun aRecordFromBeforeTheLogCheckReadsAsNotChecked() {
        val file = InMemoryDeviceStateStore()
        EnclaveRecordStore(file).record(full)
        val good = String(file.load()!!)
        file.save(good.replaceFirst(Regex(",?\"LOG\":\"PASSED\""), "").toByteArray())
        val read = opened(file).record.value!!
        assertEquals(CheckResult.PASSED, read.results[EnclaveCheck.LOG])
        assertNull(read.loggedEntry)
        assertEquals(full.results, read.results)
        // A manifest that failed: the checks after it, line 2 included, were not run.
        val failed = EnclaveRecord(at, EnclaveRecord.results(0, failed = true), null, null)
        EnclaveRecordStore(file).record(failed)
        file.save(String(file.load()!!).replaceFirst(Regex(",?\"LOG\":\"NOT_RUN\""), "").toByteArray())
        assertEquals(CheckResult.NOT_RUN, opened(file).record.value!!.results[EnclaveCheck.LOG])
    }

    @Test
    fun aStoredRecordThatIsNotARunInOrderIsNoRecord() {
        val file = InMemoryDeviceStateStore()
        EnclaveRecordStore(file).record(full)
        val good = String(file.load()!!)
        fun with(json: String): EnclaveRecord? {
            file.save(json.toByteArray())
            return opened(file).record.value
        }
        // A "Passed" after a check that did not pass.
        assertNull(with(good.replaceFirst("\"CHAIN\":\"PASSED\"", "\"CHAIN\":\"NOT_RUN\"")))
        assertNull(with(good.replaceFirst("\"CHAIN\":\"PASSED\"", "\"CHAIN\":\"FAILED\"")))
        // An unknown result, a missing check, an unknown refusal.
        assertNull(with(good.replaceFirst("\"MATCH\":\"PASSED\"", "\"MATCH\":\"OK\"")))
        assertNull(with(good.replaceFirst(",\"MATCH\":\"PASSED\"", "")))
        assertNull(with(good.replaceFirst("OLDER_RELEASE", "SOMETHING")))
        assertNull(with(good.replaceFirst("\"DEPRECATED\"", "\"SOMETHING\"")))
        // Not JSON at all.
        assertNull(with("not json"))
        assertEquals(CheckResult.PASSED, with(good)!!.result(EnclaveCheck.MATCH))
    }

    /** A verification that ends after the wipe does not write: its sink was made before it. */
    @Test
    fun aSinkMadeBeforeTheWipeWritesNothingAfterIt() {
        val file = InMemoryDeviceStateStore()
        val s = EnclaveRecordStore(file)
        val before = s.sink()
        s.forget()
        before.record(full)
        assertNull(s.record.value)
        assertNull(file.load())
        s.sink().record(full)
        assertEquals(full, s.record.value)
    }

    /** The file is read only by [EnclaveRecordStore.load]; a record or a wipe made before it is not undone by it. */
    @Test
    fun theLoadNeverUndoesARecordOrAWipeMadeBeforeIt() {
        val file = InMemoryDeviceStateStore()
        opened(file).record(full)
        val s = EnclaveRecordStore(file)
        assertNull(s.record.value)
        val failed = EnclaveRecord(at, EnclaveRecord.results(0, failed = true))
        s.record(failed)
        s.load()
        assertEquals(failed, s.record.value)
        val w = EnclaveRecordStore(file)
        w.forget()
        w.load()
        assertNull(w.record.value)
    }
}
