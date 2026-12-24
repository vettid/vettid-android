// Event bodies stay on one line each.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.social

import com.vettid.core.crypto.envelope.Inner
import com.vettid.core.crypto.envelope.Ulid
import com.vettid.core.data.vault.CredentialRepository
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeSocial
import com.vettid.core.vault.VaultMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.coroutines.EmptyCoroutineContext

/**
 * (GC #7478; VAULT-MESSAGING 0.88.7 §3.4.1 "Stale is not final") The peer's rekey or reconnect makes a `stale` connection
 * active again: its `connection.event` (`rekeyed` or `reconnected`) shows it active at once, and the `connection.list`
 * re-read that follows confirms it, or corrects it if the vault still says `stale`; a re-read alone does the same.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ActiveAgainTest {
    private val credential = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CredentialRepository::class.java)) { _, m, _ ->
        error("unexpected credential call ${m.name}")
    } as CredentialRepository

    private val now = Instant.parse("2026-11-10T12:00:00Z")

    /** What `connection.list` answers next; [gate], when set, holds the read (a read in flight). */
    private var listed = listOf(FakeSocial.connection("c1", "Sam", state = ConnectionState.STALE), FakeSocial.connection("c2", "Kim", state = ConnectionState.STALE))
    private var gate: CompletableDeferred<Unit>? = null

    private fun TestScope.manager() = SocialManager(
        backgroundScope,
        api = { throw VaultFailure(FailureKind.OTHER) },
        credential = credential,
        readConnections = {
            gate?.await()
            SocialManager.ConnectionRead(listed, emptyList())
        },
        clock = Clock.fixed(now, ZoneOffset.UTC),
        readContext = EmptyCoroutineContext,
    )

    private fun event(conn: String, what: String) =
        VaultMessage(Inner(id = Ulid.new(), type = "connection.event", ts = now, body = """{"connection_id":"$conn","event":"$what"}""".toByteArray()))

    private fun SocialManager.stateOf(id: String) = connections.value.single { it.id == id }.state

    private fun stale(id: String) = FakeSocial.connection(id, id, state = ConnectionState.STALE)

    private fun active(id: String) = FakeSocial.connection(id, id)

    @Test
    fun aReconnectOrARekeyShowsAStaleConnectionActiveAtOnceAndTheReReadConfirmsIt() = runTest {
        for (what in listOf("reconnected", "rekeyed")) {
            listed = listOf(stale("c1"), stale("c2"))
            val m = manager()
            m.refresh()
            assertEquals(ConnectionState.STALE, m.stateOf("c1"))
            val read = CompletableDeferred<Unit>()
            gate = read
            listed = listOf(active("c1"), stale("c2")) // what the vault says now
            val job = launch { m.onEvent(event("c1", what)) }
            runCurrent()
            assertEquals("$what: active at once, before the re-read", ConnectionState.ACTIVE, m.stateOf("c1"))
            assertEquals("$what: only that connection", ConnectionState.STALE, m.stateOf("c2"))
            read.complete(Unit)
            job.join()
            assertEquals("$what: confirmed", ConnectionState.ACTIVE, m.stateOf("c1"))
            gate = null
        }
    }

    @Test
    fun theReReadCorrectsItWhileTheVaultStillSaysStale() = runTest {
        val m = manager()
        m.refresh()
        val read = CompletableDeferred<Unit>()
        gate = read
        val job = launch { m.onEvent(event("c1", "rekeyed")) }
        runCurrent()
        assertEquals(ConnectionState.ACTIVE, m.stateOf("c1"))
        read.complete(Unit) // the list still says stale
        job.join()
        assertEquals("corrected", ConnectionState.STALE, m.stateOf("c1"))
    }

    @Test
    fun aListReReadAloneClearsIt() = runTest {
        val m = manager()
        m.refresh()
        assertEquals(ConnectionState.STALE, m.stateOf("c1"))
        listed = listOf(active("c1"), stale("c2"))
        m.refresh()
        assertEquals(ConnectionState.ACTIVE, m.stateOf("c1"))
    }

    /** As vettid-ios's `aPendingOrOtherConnectionIsLeftAloneAtARekeyOrReconnect`: only a `stale` connection is revived. */
    @Test
    fun aPendingOrOtherConnectionIsLeftAloneAtARekeyOrReconnect() = runTest {
        val states = mapOf("p" to ConnectionState.PENDING, "b" to ConnectionState.BLOCKED, "o" to ConnectionState.OTHER)
        listed = states.map { (id, st) -> FakeSocial.connection(id, id, state = st) }
        val m = manager()
        m.refresh()
        for ((id, st) in states) {
            for (what in listOf("rekeyed", "reconnected")) {
                val read = CompletableDeferred<Unit>()
                gate = read
                val job = launch { m.onEvent(event(id, what)) }
                runCurrent()
                assertEquals("$id $what: left alone before the read lands", st, m.stateOf(id))
                read.complete(Unit)
                job.join()
                gate = null
            }
        }
    }

    /** (VAULT-MESSAGING 0.100.30 §10.4) Out of reach at once: a failed re-read may not leave messages showing "Sent". */
    @Test
    fun aStaleEventShowsTheConnectionOutOfReachEvenWhenTheReReadFails() = runTest {
        listed = listOf(active("c1"), active("c2"), FakeSocial.connection("b", "b", state = ConnectionState.BLOCKED))
        val m = manager()
        m.refresh()
        gate = CompletableDeferred<Unit>().apply { completeExceptionally(VaultFailure(FailureKind.OTHER)) }
        m.onEvent(event("c1", "stale"))
        assertEquals(ConnectionState.STALE, m.stateOf("c1"))
        assertEquals("only that connection", ConnectionState.ACTIVE, m.stateOf("c2"))
        m.onEvent(event("b", "stale"))
        assertEquals("another state is left alone", ConnectionState.BLOCKED, m.stateOf("b"))
        // A read that works corrects it, if the vault says otherwise.
        gate = null
        m.refresh()
        assertEquals(ConnectionState.ACTIVE, m.stateOf("c1"))
    }

    /** A manager whose first [quick] list reads answer at once, the next is held until [slow], and every later one fails until [ok]. */
    private inner class LateList(scope: TestScope, quick: Int) {
        val slow = CompletableDeferred<Unit>()
        val asking = CompletableDeferred<Unit>()
        var ok = false
        private val reads = java.util.concurrent.atomic.AtomicInteger()
        val m = SocialManager(
            scope.backgroundScope,
            api = { throw VaultFailure(FailureKind.OTHER) },
            credential = credential,
            readConnections = {
                val answer = SocialManager.ConnectionRead(listed, emptyList())
                val n = reads.getAndIncrement()
                if (n > quick && !ok) throw VaultFailure(FailureKind.OTHER)
                if (n == quick) {
                    asking.complete(Unit)
                    slow.await()
                }
                answer
            },
            clock = Clock.fixed(now, ZoneOffset.UTC),
            readContext = EmptyCoroutineContext,
        )
    }

    /** A list asked for before the event and answered after it does not bring the old state back; the next one counts. */
    @Test
    fun aListAskedBeforeAnEventDoesNotUndoIt() = runTest {
        for ((what, before, after) in listOf(
            Triple("stale", active("c1"), stale("c1")), Triple("reconnected", stale("c1"), active("c1")), Triple("rekeyed", stale("c1"), active("c1")),
        )) {
            listed = listOf(before)
            val late = LateList(this, quick = 1)
            late.m.refresh()
            val old = launch { late.m.refresh() }
            late.asking.await()
            late.m.onEvent(event("c1", what)) // its own re-read fails
            assertEquals(what, after.state, late.m.stateOf("c1"))
            late.slow.complete(Unit)
            old.join()
            assertEquals("$what: the older list does not undo it", after.state, late.m.stateOf("c1"))
            late.ok = true
            late.m.refresh()
            assertEquals("$what: a later list counts", before.state, late.m.stateOf("c1"))
        }
    }

    /** The same when the held list is the first one after an unlock: no connection is known yet when the event comes. */
    @Test
    fun theFirstListTakesAnEventThatCameMeanwhile() = runTest {
        listed = listOf(active("c1"), active("c2"))
        val late = LateList(this, quick = 0)
        val first = launch { late.m.refresh() }
        late.asking.await()
        late.m.onEvent(event("c1", "stale"))
        late.slow.complete(Unit)
        first.join()
        assertEquals(ConnectionState.STALE, late.m.stateOf("c1"))
        assertEquals(ConnectionState.ACTIVE, late.m.stateOf("c2"))
    }

    /** The event's own re-read corrected it: the older list, landing last, brings back neither its own state nor the event's. */
    @Test
    fun anOlderListDoesNotUndoTheReReadThatCorrectedAnEvent() = runTest {
        for ((what, vault) in listOf("rekeyed" to stale("c1"), "stale" to active("c1"))) {
            listed = listOf(vault)
            val late = LateList(this, quick = 1)
            late.m.refresh()
            val old = launch { late.m.refresh() }
            late.asking.await()
            late.ok = true
            late.m.onEvent(event("c1", what)) // its re-read says what the vault said all along
            assertEquals(what, vault.state, late.m.stateOf("c1"))
            late.slow.complete(Unit)
            old.join()
            assertEquals("$what: the older list lands last", vault.state, late.m.stateOf("c1"))
        }
    }

    /** An event speaks only of active and stale: a list that says blocked is taken as it is. */
    @Test
    fun aLateListThatSaysBlockedCounts() = runTest {
        listed = listOf(FakeSocial.connection("c1", "Sam", state = ConnectionState.BLOCKED))
        val late = LateList(this, quick = 0)
        val first = launch { late.m.refresh() }
        late.asking.await()
        late.m.onEvent(event("c1", "stale"))
        late.slow.complete(Unit)
        first.join()
        assertEquals(ConnectionState.BLOCKED, late.m.stateOf("c1"))
    }

    /** The re-read of a `connection.authenticate.key` event is such a list too. */
    @Test
    fun aKeyEventsReReadDoesNotUndoALaterEvent() = runTest {
        listed = listOf(active("c1"))
        val m = manager()
        m.refresh()
        m.keyEventHook = {
            m.keyEventHook = null
            listed = emptyList()
            runBlocking { m.onEvent(event("c1", "stale")) }
            m.seedConnections(listOf(stale("c1")))
        }
        val key = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        m.onEvent(VaultMessage(Inner(id = Ulid.new(), type = "connection.authenticate.key", ts = now, body = """{"connection_id":"c1","key":"$key"}""".toByteArray())))
        runCurrent()
        assertEquals("the hook ran", null, m.keyEventHook)
        assertEquals(ConnectionState.STALE, m.stateOf("c1"))
    }

    /** The other `connection.event`s change no state before the re-read. */
    @Test
    fun anotherEventChangesNoState() = runTest {
        val m = manager()
        m.refresh()
        for (what in listOf("profile", "added", "stale", "failed", "removed")) {
            val read = CompletableDeferred<Unit>()
            gate = read
            val job = launch { m.onEvent(event("c1", what)) }
            runCurrent()
            assertEquals(what, ConnectionState.STALE, m.stateOf("c1"))
            read.complete(Unit)
            job.join()
            gate = null
        }
    }
}
