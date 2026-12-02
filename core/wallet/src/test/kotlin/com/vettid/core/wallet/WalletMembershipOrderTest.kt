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

    /** Another device lowered [id]'s limit: a newer version the vault holds. */
    private fun lowerElsewhere(id: String) {
        ops.wallets[id] = ops.wallets.getValue(id).let { it.copy(version = it.version + 1, capped = true, perTxSats = 50_000) }
    }

    /** Waits (real time) for [what]. */
    private suspend fun eventually(what: () -> Boolean) = withTimeout(WAIT_MS) {
        while (!what()) kotlinx.coroutines.delay(20)
    }

    /**
     * (GC #22530) A create or delete here drops the list in flight, which may hold another device's newer lower that nothing else
     * re-reads (its `wallet.changed` does not come back to this phone): the list is read again, and the lower shows.
     */
    @Test
    fun aListDroppedByAMembershipChangeIsReadAgain() = runBlocking {
        for (change in listOf("create", "delete")) {
            ops.wallets.clear()
            wallet(A)
            wallet(B)
            val m = manager()
            m.open()
            lowerElsewhere(A)
            val list = heldList(m)
            if (change == "create") m.create("New", Network.TESTNET4, "pw".toCharArray(), null) else m.delete(B, "pw".toCharArray())
            ops.listGate = null
            ending(list)
            eventually { m.wallets.value.single { it.id == A }.perTxSats == 50_000L }
        }
    }

    /** (GC #22530) Two lists crossing this phone's delete: the one begun before it never puts the wallet back, in either order. */
    @Test
    fun twoListsCrossingADelete() = runBlocking {
        for (olderLast in listOf(true, false)) {
            ops.wallets.clear()
            wallet(A)
            wallet(B)
            val m = manager()
            m.open()
            val older = heldList(m) // holds B
            m.delete(B, "pw".toCharArray())
            val newer = heldList(m) // B gone at the vault
            if (olderLast) {
                ending(newer)
                ending(older)
            } else {
                ending(older)
                ending(newer)
            }
            assertFalse("olderLast=$olderLast", B in shownIds(m))
        }
    }

    /** (GC #22530) Two lists crossing this phone's create: the one begun before it never takes the new wallet away. */
    @Test
    fun twoListsCrossingACreate() = runBlocking {
        for (olderLast in listOf(true, false)) {
            ops.wallets.clear()
            wallet(A)
            val m = manager()
            m.open()
            val older = heldList(m) // without the new wallet
            val made = m.create("New", Network.TESTNET4, "pw".toCharArray(), null).wallet.id
            val newer = heldList(m)
            if (olderLast) {
                ending(newer)
                ending(older)
            } else {
                ending(older)
                ending(newer)
            }
            assertTrue("olderLast=$olderLast", made in shownIds(m))
        }
    }

    /** (GC #22530) A `wallet.deleted` while the first list is being read: the deleted wallet is not shown. */
    @Test
    fun aDeleteEventDuringTheFirstListIsKept() = runBlocking {
        wallet(A)
        wallet(B)
        val m = manager()
        val gate = CompletableDeferred<Unit>()
        val begun = CompletableDeferred<Unit>()
        ops.listGate = gate
        ops.listBegun = begun
        val opening = CoroutineScope(Dispatchers.Default).launch { m.open() }
        withTimeout(WAIT_MS) { begun.await() }
        ops.wallets.remove(B)
        m.onEvent("sync.event", syncEvent("wallet.deleted", B))
        ops.listGate = null
        gate.complete(Unit)
        opening.join()
        assertFalse(B in shownIds(m))
        assertTrue(A in shownIds(m))
    }

    /**
     * (GC #22530) A change of one wallet (a raise, a pending limit settled, the address type) drops no list: a list holding another
     * wallet's newer lower shows it.
     */
    @Test
    fun aPatchDropsNoList() = runBlocking {
        for (patch in listOf("raise", "settle", "address type")) {
            ops.wallets.clear()
            wallet(B)
            val m = manager()
            m.open()
            val a = if (patch == "settle") {
                m.create("New", Network.TESTNET4, "pw".toCharArray(), WalletCaps(500_000, 2_000_000)).wallet.id
                    .also { m.confirmBackup(it) }
            } else {
                wallet(A).id.also { m.refresh() }
            }
            if (patch == "raise") m.lowerCaps(a, 100_000, 1_000_000)
            lowerElsewhere(B)
            val list = heldList(m)
            when (patch) {
                "raise" -> m.raiseCaps(a, requireNotNull(m.capsSeen(a)), 200_000, 2_000_000, "123456".toCharArray(), "pw".toCharArray())
                "settle" -> m.settleCaps(a)
                else -> m.setAddressType(a, if (ops.wallets.getValue(a).addressType == "p2tr") "p2wpkh" else "p2tr")
            }
            ending(list)
            assertEquals(patch, 50_000L, m.wallets.value.single { it.id == B }.perTxSats)
        }
    }

    private companion object {
        const val A = "01WALLETHELD00000000000001"
        const val B = "01WALLETHELD00000000000002"
        const val WAIT_MS = 10_000L
    }
}
