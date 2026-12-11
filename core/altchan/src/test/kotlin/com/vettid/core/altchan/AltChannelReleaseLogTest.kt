package com.vettid.core.altchan

import com.vettid.core.attestation.AttestationException
import com.vettid.core.attestation.CheckResult
import com.vettid.core.attestation.EnclaveCheck
import com.vettid.core.attestation.EnclaveRecord
import com.vettid.core.attestation.manifest.ManifestVerifier
import com.vettid.core.attestation.manifest.ServedManifest
import com.vettid.core.attestation.releaselog.ReleaseLogPins
import com.vettid.core.attestation.releaselog.ReleaseLogReason
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * The release log check in the alternate channel's manifest step (VAULT-MESSAGING §11.10.1, as vettid-ios's
 * `AltChannelReleaseLogTests`): every manifest a build that pins the values would use, served or canary, is checked
 * after its signature, format and serial rule; a failure is handled as a failed signature (fetched once more, then
 * refused, line 2 failed), a canary never masks it, and only a published manifest that passed it retires the canary.
 */
class AltChannelReleaseLogTest {
    private val log = TestReleaseLog()
    private lateinit var server: MockWebServer
    private val fetches = AtomicInteger()

    /** The published serial. */
    @Volatile private var serial = 7L

    /** Whether the published document carries its `tlog`. */
    @Volatile private var tlogServed = true

    /** How many fetches, from the next, are served without `tlog`. */
    private val tlogMissingFetches = AtomicInteger()

    /** Each fetch's status, in order (null: 200); past the list, 200. */
    @Volatile private var statuses: List<Int?> = emptyList()

    private val records = mutableListOf<EnclaveRecord>()

    private fun served(serial: Long, tlog: Boolean = true) =
        log.logged(TestSupport.served(TestSupport.manifestBytes(serial)), tlog = tlog)

    private class Canary(var doc: ByteArray?) : CanaryManifestSource {
        var retired = 0

        override fun served(): ByteArray? = doc

        override fun retire(served: ByteArray) {
            retired++
            if (doc?.contentEquals(served) == true) doc = null
        }
    }

    @Before
    fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = fetches.getAndIncrement()
                statuses.getOrNull(n)?.let { return MockResponse.Builder().code(it).body("not found").build() }
                val missing = tlogMissingFetches.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
                return MockResponse.Builder().code(200).body(String(served(serial, tlogServed && !missing))).build()
            }
        }
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun flow(pins: ReleaseLogPins? = log.pins(), canary: Canary? = null, clock: Clock = Clock.systemUTC()): AltChannelFlow {
        val manifestUrl = server.url(MemberApiClient.MANIFEST_PATH).toString()
        val api = MemberApiClient(server.url("/").toString(), manifestUrl, OkHttpClient(), MemberAuth.Bearer("g"))
        val trust = AltTrust(emptyList(), listOf(TestSupport.manifestKey), releaseLog = pins)
        return AltChannelFlow(
            api, trust, clock, canary,
            verifyEnclave = { _, _, _, _, _ -> error("not used") },
            records = { records += it },
        )
    }

    private fun refused(f: suspend () -> Unit): ReleaseLogReason =
        assertThrows(AttestationException.ReleaseLog::class.java) { runBlocking { f() } }.reason

    @Test
    fun aLoggedManifestIsUsedWithItsEntry() = runBlocking<Unit> {
        val m = flow().manifest(0)
        val e = m.loggedEntry ?: error("no entry")
        assertEquals(log.host, e.host)
        assertEquals(log.logIndex, e.logIndex)
        assertArrayEquals(log.logId, e.logId())
        assertEquals(1, fetches.get())
    }

    @Test
    fun aManifestWithoutAValidEntryIsFetchedOnceMoreThenRefused() {
        tlogServed = false
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { flow().manifest(0, record = true) })
        assertEquals(2, fetches.get())
        val r = records.last()
        assertEquals(EnclaveCheck.LOG, r.failed)
        assertEquals(CheckResult.PASSED, r.result(EnclaveCheck.MANIFEST))
        assertEquals(7L, r.manifestSerial)
        // A serial below the cutover is refused the same way.
        tlogServed = true
        assertEquals(ReleaseLogReason.SERIAL_BELOW_CUTOVER, refused { flow(log.pins(fromSerial = 8)).manifest(0) })
    }

    @Test
    fun theRefetchCanSucceed() = runBlocking<Unit> {
        tlogMissingFetches.set(1)
        val m = flow().manifest(0)
        assertNotNull(m.loggedEntry)
        assertEquals(2, fetches.get())
    }

    @Test
    fun aRefetchThatFindsNothingPublishedKeepsTheLogRefusal() {
        tlogServed = false
        statuses = listOf(null, 404)
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { flow().manifest(0) })
        assertEquals(2, fetches.get())
    }

    @Test
    fun aCanaryWithoutAValidEntryIsRetired() = runBlocking<Unit> {
        // Published 7 with its entry, canary 8 without: the canary is retired, 7 used.
        val canary = Canary(served(8, tlog = false))
        val m = flow(canary = canary).manifest(0)
        assertEquals(7L, m.serial)
        assertNotNull(m.loggedEntry)
        assertEquals(1, canary.retired)
        // Nothing published: a canary without an entry is retired and the refusal is its release log failure, also
        // after the fetch once more finds nothing.
        statuses = List(10) { 404 }
        fetches.set(0)
        val again = Canary(served(8, tlog = false))
        val f = flow(canary = again)
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { f.manifest(0) })
        assertEquals(1, again.retired)
        assertNull(again.doc)
        // With the canary gone, nothing published is "manifest unavailable" again.
        val e = assertThrows(MemberApiException::class.java) { runBlocking { f.manifest(0) } }
        assertEquals(MemberApiException.MANIFEST_UNAVAILABLE, e.code)
        // With its entry, the canary is used while nothing is published.
        val good = Canary(served(8))
        val c = flow(canary = good).manifest(0)
        assertEquals(8L, c.serial)
        assertNotNull(c.loggedEntry)
        assertEquals(0, good.retired)
    }

    /** Nothing published and the installed canary refused by the log check: its line 1 passed and line 2 failed. */
    @Test
    fun aRefusedCanaryWithNothingPublishedIsRecorded() {
        statuses = List(10) { 404 }
        val canary = Canary(served(8, tlog = false))
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { flow(canary = canary).manifest(0, record = true) })
        val r = records.last()
        assertEquals(EnclaveCheck.LOG, r.failed)
        assertEquals(CheckResult.PASSED, r.result(EnclaveCheck.MANIFEST))
        assertEquals(8L, r.manifestSerial)
        assertEquals(TestSupport.manifestKey.keyId, r.manifestKeyId)
    }

    /** At the serial floor (the serial already seen) the serial rule holds, so it is line 2 that failed. */
    @Test
    fun aRefusedCanaryAtTheFloorWithNothingPublishedFailsLineTwo() {
        statuses = List(10) { 404 }
        val canary = Canary(served(8, tlog = false))
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { flow(canary = canary).manifest(8, record = true) })
        assertEquals(EnclaveCheck.LOG, records.last().failed)
    }

    /** The same canary below the serial floor: the serial rule comes first, so line 1 failed, not line 2. */
    @Test
    fun aRefusedOlderCanaryWithNothingPublishedFailsLineOne() {
        statuses = List(10) { 404 }
        val canary = Canary(served(8, tlog = false))
        val e = assertThrows(AltRefusedException::class.java) { runBlocking { flow(canary = canary).manifest(9, record = true) } }
        assertEquals(AltRefusedException.Reason.MANIFEST_OLDER, e.reason)
        assertEquals(EnclaveCheck.MANIFEST, records.last().failed)
        assertEquals(1, canary.retired)
    }

    @Test
    fun aLoggedCanaryNeverMasksAPublishedManifestThatFailsTheLog() = runBlocking<Unit> {
        val canary = Canary(served(8))
        tlogServed = false
        val f = flow(canary = canary)
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { f.manifest(0, record = true) })
        assertEquals(2, fetches.get())
        assertEquals(0, canary.retired)
        val r = records.last()
        assertEquals(EnclaveCheck.LOG, r.failed)
        assertEquals(7L, r.manifestSerial)
        // The published manifest logged: the canary, newer, is used with its own entry.
        tlogServed = true
        val m = f.manifest(0)
        assertEquals(8L, m.serial)
        assertNotNull(m.loggedEntry)
        assertEquals(0, canary.retired)
    }

    @Test
    fun aRefetchAfterALogRefusalThatFindsNothingSkipsTheCanary() = runBlocking<Unit> {
        val canary = Canary(served(8))
        tlogServed = false
        statuses = listOf(null, 404)
        val f = flow(canary = canary)
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { f.manifest(0) })
        assertEquals(2, fetches.get())
        assertEquals(0, canary.retired)
        assertNotNull(canary.doc)
        // A first fetch's 404 still uses the canary.
        statuses = listOf(null, null, 404)
        val m = f.manifest(0)
        assertEquals(8L, m.serial)
        assertNotNull(m.loggedEntry)
        assertEquals(3, fetches.get())
    }

    @Test
    fun theCanaryIsRetiredOnlyByAPublishedManifestThatPassedTheLog() = runBlocking<Unit> {
        serial = 8
        val canary = Canary(served(8))
        tlogServed = false
        val f = flow(canary = canary)
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { f.manifest(0) })
        assertEquals(0, canary.retired)
        assertNotNull(canary.doc)
        tlogServed = true
        val m = f.manifest(0)
        assertEquals(8L, m.serial)
        assertNotNull(m.loggedEntry)
        assertEquals(1, canary.retired)
    }

    @Test
    fun aManifestOlderThanSeenAndWithABadTlogIsRefusedAsOlder() = runBlocking<Unit> {
        tlogServed = false
        val f = flow()
        val e = assertThrows(AltRefusedException::class.java) { runBlocking { f.manifest(8, record = true) } }
        assertEquals(AltRefusedException.Reason.MANIFEST_OLDER, e.reason)
        assertEquals(1, fetches.get())
        assertEquals(EnclaveCheck.MANIFEST, records.last().failed)
        // Not older: the same document is refused by the log check, fetched once more.
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { f.manifest(7) })
        assertEquals(3, fetches.get())
    }

    @Test
    fun aPublishedManifestBelowSeenLeavesTheCanary() = runBlocking<Unit> {
        for ((published, canarySerial) in listOf(8L to 8L, 8L to 7L)) {
            val canary = Canary(served(canarySerial))
            serial = published
            val f = flow(canary = canary)
            assertThrows(AltRefusedException::class.java) { runBlocking { f.manifest(9) } }
            assertEquals("published $published, canary $canarySerial", 0, canary.retired)
            // Once seen allows it, the published manifest retires the canary.
            val m = f.manifest(published)
            assertEquals(published, m.serial)
            assertEquals(1, canary.retired)
        }
    }

    @Test
    fun thePhoneClockAYearAheadOrBehindChangesNothing() = runBlocking<Unit> {
        val year = Duration.ofDays(365)
        val entries = listOf(Duration.ZERO, year, year.negated()).map { offset ->
            val f = flow(clock = Clock.offset(Clock.systemUTC(), offset))
            tlogServed = true
            val e = f.manifest(0).loggedEntry
            tlogServed = false
            assertEquals(ReleaseLogReason.TLOG_MISSING, refused { f.manifest(0) })
            e
        }
        assertTrue(entries.all { it != null && it == entries[0] })
    }

    @Test
    fun anEnclaveIsUsedOnlyWithALoggedManifestWhenTheLogIsChecked() {
        val doc = served(7)
        val unlogged = ManifestVerifier(listOf(TestSupport.manifestKey), null).verify(doc)
        assertNull(unlogged.loggedEntry)
        val e = assertThrows(AttestationException.ReleaseLog::class.java) { AltChannelFlow.requireLogged(unlogged, checksLog = true) }
        assertEquals(ReleaseLogReason.TLOG_MISSING, e.reason)
        AltChannelFlow.requireLogged(unlogged, checksLog = false)
        val v = ManifestVerifier(listOf(TestSupport.manifestKey), log.pins())
        val s = ServedManifest.parse(doc)
        AltChannelFlow.requireLogged(v.logged(v.verifySignature(s), s), checksLog = true)
    }

    /** Installing a canary checks its release log entry last, after the serial rules. */
    @Test
    fun aCanaryIsInstalledOnlyWithItsEntry() {
        val v = ManifestVerifier(listOf(TestSupport.manifestKey), log.pins())
        assertNotNull(CanaryManifests.check(v, served(8), seen = 7, published = 7).loggedEntry)
        assertEquals(ReleaseLogReason.TLOG_MISSING, refused { CanaryManifests.check(v, served(8, tlog = false), seen = 7, published = 7) })
        // The serial rules come first.
        assertThrows(CanaryManifestException::class.java) { CanaryManifests.check(v, served(6, tlog = false), seen = 7, published = null) }
    }

    @Test
    fun withoutPinsTlogIsIgnoredAndNoEntryIsKept() = runBlocking<Unit> {
        assertNull(AltTrust.production().releaseLog)
        for (t in listOf(true, false)) {
            tlogServed = t
            assertNull(flow(pins = null).manifest(0).loggedEntry)
        }
        assertEquals(2, fetches.get())
    }
}
