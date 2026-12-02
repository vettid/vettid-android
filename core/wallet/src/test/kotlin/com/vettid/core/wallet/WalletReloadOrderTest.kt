package com.vettid.core.wallet

import com.vettid.core.chain.Network
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    private suspend fun heldReload(m: WalletsManager, id: String): Pair<kotlinx.coroutines.Deferred<WalletAddress>, CompletableDeferred<Unit>> {
        val gate = CompletableDeferred<Unit>()
        ops.slowGet = gate
        val job = CoroutineScope(Dispatchers.Default).async { m.newAddress(id) }
        ops.slowGetStarted.await()
        return job to gate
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
        ops.wallets[w.id] = ops.wallets.getValue(w.id).let { it.copy(version = it.version + 1, capped = true, perTxSats = 50_000) }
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
        ops.wallets[w.id] = ops.wallets.getValue(w.id).let { it.copy(version = it.version + 1, capped = true, perTxSats = 50_000) }
        val listGate = CompletableDeferred<Unit>()
        ops.listGate = listGate
        val list = CoroutineScope(Dispatchers.Default).launch { m.refresh() }
        // The list read has begun (its answer is the vault's state now), then the older reload lands first.
        while (ops.calls.count { it == "list" } < 2) kotlinx.coroutines.delay(5)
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
        val listGate = CompletableDeferred<Unit>()
        ops.listGate = listGate
        val list = CoroutineScope(Dispatchers.Default).launch { m.refresh() }
        while (ops.calls.count { it == "list" } < 2) kotlinx.coroutines.delay(5)
        // Lowered on another device after that read began; then a reload reads the lower.
        ops.wallets[w.id] = ops.wallets.getValue(w.id).let { it.copy(version = it.version + 1, capped = true, perTxSats = 50_000) }
        m.newAddress(w.id)
        listGate.complete(Unit)
        list.join()
        assertEquals(50_000L, shown(m, w.id).perTxSats)
    }
}
