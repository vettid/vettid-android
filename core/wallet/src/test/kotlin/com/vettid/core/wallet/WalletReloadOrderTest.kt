package com.vettid.core.wallet

import com.vettid.core.chain.Network
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/**
 * (GC #20070) The order of a wallet's `wallet.get` reloads against the changes made here and the list reads: a reload answered
 * after something newer of that wallet is shown never puts its older state (a higher limit) back, and drops only the list
 * reads begun before it.
 */
class WalletReloadOrderTest {
    private val ops = FakeWalletOps()
    private val chain = FakeChain()
    private val flagsFile = object : WalletFlagsFile {
        var bytes: ByteArray? = null

        override fun load(): ByteArray? = bytes

        override fun save(bytes: ByteArray) {
            this.bytes = bytes
        }
    }

    private fun manager() = WalletsManager(
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        { ops },
        { n -> chain.open(n) },
        WalletFlags(flagsFile),
        { it == Network.SIGNET || it == Network.TESTNET4 },
        { Instant.parse("2026-10-31T20:00:00Z") },
    )

    private fun wallet(id: String = "01WALLETHELD00000000000001") = WalletFixtures.wallet(id = id).also { ops.wallets[id] = it }

    private fun shown(m: WalletsManager, id: String) = m.wallets.value.single { it.id == id }

    /** Starts an address (its reload follows) whose `wallet.get` is held after it began; returns its job and the gate. */
    private suspend fun heldReload(m: WalletsManager, id: String): Pair<Deferred<WalletAddress>, CompletableDeferred<Unit>> {
        val gate = CompletableDeferred<Unit>()
        ops.slowGet = gate
        val job = CoroutineScope(Dispatchers.Default).async { m.newAddress(id) }
        withTimeout(WAIT_MS) { ops.slowGetStarted.await() }
        return job to gate
    }

    /** Starts a list read held after it took the vault's state; returns its job and the gate. */
    private suspend fun heldList(m: WalletsManager): Pair<Job, CompletableDeferred<Unit>> {
        val gate = CompletableDeferred<Unit>()
        val begun = CompletableDeferred<Unit>()
        ops.listGate = gate
        ops.listBegun = begun
        val job = CoroutineScope(Dispatchers.Default).launch { m.refresh() }
        withTimeout(WAIT_MS) { begun.await() }
        return job to gate
    }

    private fun lowerElsewhere(id: String, perTx: Long) {
        ops.wallets[id] = ops.wallets.getValue(id).let { it.copy(version = it.version + 1, capped = true, perTxSats = perTx) }
    }

    @Test
    fun aReloadAnsweredAfterALimitLoweredHereShowsTheLower() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val (job, gate) = heldReload(m, w.id)
        // As a reload that moved nothing (prepareSend's): the vault is at the version shown, so the lower goes through.
        ops.wallets[w.id] = ops.wallets.getValue(w.id).copy(version = shown(m, w.id).version)
        m.lowerCaps(w.id, 100_000, null)
        gate.complete(Unit)
        job.await()
        assertEquals(100_000L, shown(m, w.id).perTxSats)
    }

    @Test
    fun aReloadBegunAfterALowerStillLands() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        m.lowerCaps(w.id, 100_000, null)
        m.newAddress(w.id)
        val now = ops.wallets.getValue(w.id)
        assertEquals(now.version, shown(m, w.id).version)
        assertEquals(now.accounts, shown(m, w.id).accounts)
        assertEquals(100_000L, shown(m, w.id).perTxSats)
    }

    @Test
    fun aReloadBegunBeforeAListThatWasShownIsDropped() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val (job, gate) = heldReload(m, w.id)
        // Lowered on another device; the list read after it is shown.
        lowerElsewhere(w.id, 50_000)
        m.refresh()
        gate.complete(Unit)
        job.await()
        assertEquals(50_000L, shown(m, w.id).perTxSats)
    }

    @Test
    fun aListBegunAfterAReloadIsShownWhenItEnds() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val (job, gate) = heldReload(m, w.id)
        lowerElsewhere(w.id, 50_000)
        // The list read has begun (its answer is the vault's state now), then the older reload lands first.
        val (list, listGate) = heldList(m)
        gate.complete(Unit)
        job.await()
        listGate.complete(Unit)
        list.join()
        assertEquals(50_000L, shown(m, w.id).perTxSats)
    }

    @Test
    fun aListBegunBeforeAReloadIsDroppedWhenItEnds() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val (list, listGate) = heldList(m)
        // Lowered on another device after that read began; then a reload reads the lower.
        lowerElsewhere(w.id, 50_000)
        m.newAddress(w.id)
        listGate.complete(Unit)
        list.join()
        assertEquals(50_000L, shown(m, w.id).perTxSats)
    }

    /**
     * A limit lowered here whose answer comes after a reload sent later: that reload read the vault after the lower, so what it
     * read stays (its version, its next indexes) with the lower in it; the lower's patch does not put its older version back.
     */
    @Test
    fun aReloadSentAfterALowerKeepsWhatItRead() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val reached = CompletableDeferred<Unit>()
        val capsGate = CompletableDeferred<Unit>()
        ops.capsReached = reached
        ops.capsGate = capsGate
        val lower = CoroutineScope(Dispatchers.Default).async { m.lowerCaps(w.id, 100_000, null) }
        withTimeout(WAIT_MS) { reached.await() }
        // The vault holds the lower; then an address is issued here and the wallet read again, before the lower's answer.
        m.newAddress(w.id)
        val read = ops.wallets.getValue(w.id)
        capsGate.complete(Unit)
        lower.await()
        assertEquals(read.version, shown(m, w.id).version)
        assertEquals(read.accounts, shown(m, w.id).accounts)
        assertEquals(100_000L, shown(m, w.id).perTxSats)
    }

    /**
     * A list read numbered after a lower was sent but answered before the vault applied it does not hide the lower: the vault's
     * version decides, not the numbers.
     */
    @Test
    fun aLaterReadAnsweredBeforeTheChangeDoesNotHideIt() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val hold = CompletableDeferred<Unit>()
        ops.capsHold = hold
        val lower = CoroutineScope(Dispatchers.Default).async { m.lowerCaps(w.id, 100_000, null) }
        withTimeout(WAIT_MS) { ops.capsEntered.await() }
        m.refresh()
        hold.complete(Unit)
        lower.await()
        assertEquals(100_000L, shown(m, w.id).perTxSats)
        assertEquals(ops.wallets.getValue(w.id).version, shown(m, w.id).version)
    }

    /** One wallet's change does not drop another wallet's reload. */
    @Test
    fun aChangeToAnotherWalletLetsAReloadLand() = runBlocking {
        val a = wallet("01WALLETHELD00000000000001")
        val b = wallet("01WALLETHELD00000000000002")
        val m = manager()
        m.open()
        val (job, gate) = heldReload(m, a.id)
        m.lowerCaps(b.id, 100_000, null)
        gate.complete(Unit)
        job.await()
        assertEquals(ops.wallets.getValue(a.id).accounts, shown(m, a.id).accounts)
    }

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
