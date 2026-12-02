package com.vettid.core.wallet

import com.vettid.core.chain.Network
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * (GC #22508) Which wallets there are: a wallet created, imported or deleted here, or deleted by the `wallet.deleted` event, drops
 * every list read begun before it, whether or not the wallet was shown; a change of one wallet or a reload drops none.
 */
class WalletMembershipOrderTest {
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

    private fun wallet(id: String) = WalletFixtures.wallet(id = id).also { ops.wallets[id] = it }

    private fun shownIds(m: WalletsManager) = m.wallets.value.map { it.id }.toSet()

    /** A list read held after it took the vault's state; its job and the gate. */
    private suspend fun heldList(m: WalletsManager): Pair<Job, CompletableDeferred<Unit>> {
        val gate = CompletableDeferred<Unit>()
        val begun = CompletableDeferred<Unit>()
        ops.listGate = gate
        ops.listBegun = begun
        val job = CoroutineScope(Dispatchers.Default).launch { runCatching { m.refresh() } }
        withTimeout(WAIT_MS) { begun.await() }
        return job to gate
    }

    private suspend fun ending(list: Pair<Job, CompletableDeferred<Unit>>) {
        list.second.complete(Unit)
        list.first.join()
    }

    @Test
    fun aWalletDeletedBeforeItWasShownDoesNotComeBack() = runBlocking {
        wallet(A)
        val m = manager()
        m.open()
        wallet(B) // made on another device; this phone has not listed it yet
        val list = heldList(m)
        ops.wallets.remove(B)
        m.onEvent("sync.event", syncEvent("wallet.deleted", B))
        ending(list)
        assertFalse(B in shownIds(m))
    }

    @Test
    fun aShownWalletDeletedByTheEventStaysGone() = runBlocking {
        wallet(A)
        wallet(B)
        val m = manager()
        m.open()
        val list = heldList(m)
        ops.wallets.remove(B)
        m.onEvent("sync.event", syncEvent("wallet.deleted", B))
        ending(list)
        assertFalse(B in shownIds(m))
    }

    @Test
    fun aWalletDeletedHereStaysGoneAcrossAList() = runBlocking {
        wallet(A)
        wallet(B)
        val m = manager()
        m.open()
        val list = heldList(m)
        m.delete(B, "pw".toCharArray())
        ending(list)
        assertFalse(B in shownIds(m))
    }

    @Test
    fun aWalletCreatedHereStaysAcrossAList() = runBlocking {
        wallet(A)
        val m = manager()
        m.open()
        val list = heldList(m)
        val made = m.create("New", Network.TESTNET4, "pw".toCharArray(), null).wallet.id
        ending(list)
        assertTrue(made in shownIds(m))
    }

    @Test
    fun aWalletImportedHereStaysAcrossAList() = runBlocking {
        wallet(A)
        val m = manager()
        m.open()
        val list = heldList(m)
        val made = m.import("Old", Network.TESTNET4, "pw".toCharArray(), "a b c".toCharArray(), null, null).wallet.id
        ending(list)
        assertTrue(made in shownIds(m))
    }

    /** A reload of one wallet does not drop a list read begun before it, which holds another wallet's newer lower. */
    @Test
    fun aReloadDoesNotDropAListWithAnotherWalletsNewerLower() = runBlocking {
        wallet(A)
        wallet(B)
        val m = manager()
        m.open()
        ops.wallets[B] = ops.wallets.getValue(B).let { it.copy(version = it.version + 1, capped = true, perTxSats = 50_000) }
        val list = heldList(m)
        m.newAddress(A)
        ending(list)
        assertEquals(50_000L, m.wallets.value.single { it.id == B }.perTxSats)
    }

    private companion object {
        const val A = "01WALLETHELD00000000000001"
        const val B = "01WALLETHELD00000000000002"
        const val WAIT_MS = 10_000L
    }
}
