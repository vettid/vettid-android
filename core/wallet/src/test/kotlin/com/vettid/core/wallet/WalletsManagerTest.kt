// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.core.wallet

import com.vettid.core.chain.ChainError
import com.vettid.core.chain.ChainServer
import com.vettid.core.chain.ChainSummary
import com.vettid.core.chain.Network
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.vault.WalletImport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

/** The wallets in memory (ANDROID-PLAN §4 "Wallet", W1c): list, create and back up, receive, and the look-up with its checks. */
class WalletsManagerTest {
    private val ops = FakeWalletOps()
    private var chain = FakeChain()
    private val flagsFile = object : WalletFlagsFile {
        var bytes: ByteArray? = null

        override fun load(): ByteArray? = bytes

        override fun save(bytes: ByteArray) {
            this.bytes = bytes
        }
    }
    private val now = Instant.parse("2026-10-31T20:00:00Z")
    private val offered = setOf(Network.SIGNET, Network.TESTNET4)

    private fun manager() = WalletsManager(
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        { ops },
        { n -> chain.open(n) },
        WalletFlags(flagsFile),
        { it in offered },
        { now },
    )

    private val receive = AddressChain("p2tr", false)

    /** The vector wallet with [issuedReceive] receive addresses issued on its receiving account. */
    private fun withWallet(issuedReceive: Int = 1, network: String = "testnet4"): VaultWallet {
        val w = WalletFixtures.wallet(network = network, nextReceive = issuedReceive)
        ops.wallets[w.id] = w
        ops.issued[w.id to receive] = (0 until issuedReceive).map { WalletFixtures.address(receive, it) }.toMutableList()
        // The privacy note was shown (the look-up itself refuses to send before it).
        runBlocking { WalletFlags(flagsFile).setPrivacyNoteShown(w.id) }
        return w
    }

    private fun funded(chain: AddressChain, index: Int, sats: Long, unconfirmed: Long = 0) {
        this.chain.history[WalletFixtures.address(chain, index).address] = ChainSummary(sats, unconfirmed, 1, 1)
    }

    /**
     * (Owner b, GC #20067) Send's typed, unsigned payment: held while its owner says so, let go only by that owner, and
     * gone at every clear (a lock never asks).
     */
    @Test
    fun aSendDraftIsHeldByItsOwnerAndGoesAtAClear() {
        val m = manager()
        val send = Any()
        val other = Any()
        assertFalse(m.sendDraft.value)
        m.holdSendDraft(send, true)
        assertTrue(m.sendDraft.value)
        m.holdSendDraft(other, false)
        assertTrue("another owner does not let it go", m.sendDraft.value)
        m.holdSendDraft(send, false)
        assertFalse(m.sendDraft.value)
        m.holdSendDraft(send, true)
        m.clear()
        assertFalse("a clear drops it", m.sendDraft.value)
    }

    /** A read that began before another and ends after it does not put its older list back over the newer one. */
    @Test
    fun anOlderReadThatEndsLastDoesNotReplaceANewerList() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        ops.slowRead = gate
        val older = CoroutineScope(Dispatchers.Default).launch { m.refresh() }
        try {
            ops.slowReadStarted.await() // the older read has taken its list
            ops.wallets[w.id] = w.copy(name = "Renamed elsewhere")
            m.refresh()
            assertEquals("Renamed elsewhere", m.wallets.value.single().name)
        } finally {
            gate.complete(Unit)
        }
        older.join()
        assertEquals("the older read's list was dropped", "Renamed elsewhere", m.wallets.value.single().name)
    }

    /** A change this phone made while a list read was in flight is not undone when that read ends with the older list. */
    @Test
    fun aReadInFlightDoesNotUndoAChangeMadeHere() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        val before = m.wallets.value.single().addressType
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        ops.slowRead = gate
        val older = CoroutineScope(Dispatchers.Default).launch { m.refresh() }
        try {
            ops.slowReadStarted.await()
            m.setAddressType(w.id, "p2wpkh")
            assertEquals("p2wpkh", m.wallets.value.single().addressType)
        } finally {
            gate.complete(Unit)
        }
        older.join()
        assertTrue("the setup had another type", before != "p2wpkh")
        assertEquals("the read begun before the change was dropped", "p2wpkh", m.wallets.value.single().addressType)
    }

    @Test
    fun theListMakesTheWalletsAvailable() = runBlocking {
        withWallet()
        val m = manager()
        assertFalse(m.listed.value)
        m.open()
        assertTrue(m.listed.value)
        assertEquals(listOf("Savings"), m.wallets.value.map { it.name })
    }

    /**
     * Rule 3: `unsupported_type` is a failure like any other. It latches nothing: the manager stays open (the drawer entry stays),
     * the wallets are not marked listed, and every later read asks the vault again.
     */
    @Test
    fun unsupportedTypeIsAFailureThatLatchesNothing() = runBlocking {
        withWallet()
        ops.unsupported = true
        val m = manager()
        val e = runCatching { m.open() }.exceptionOrNull() as VaultFailure
        assertEquals(FailureKind.NOT_SUPPORTED, e.kind)
        assertTrue(m.isOpen.value)
        assertFalse(m.listed.value)
        assertEquals("the screens can say it", FailureKind.NOT_SUPPORTED, m.listFailure.value)
        assertTrue(m.wallets.value.isEmpty())
        assertTrue(runCatching { m.refresh() }.exceptionOrNull() is VaultFailure)
        assertEquals(2, ops.calls.count { it == "list" })
        // A transaction's wallet is not "none" for a list that could not be read: the failure is thrown.
        assertTrue(runCatching { m.walletOfTransaction("ab".repeat(32)) }.exceptionOrNull() is VaultFailure)
        assertEquals(3, ops.calls.count { it == "list" })
        // Try again once the vault answers: the wallets are shown.
        ops.unsupported = false
        m.refresh()
        assertTrue(m.listed.value)
        assertNull("a list shown clears the failure", m.listFailure.value)
        assertEquals(listOf("Savings"), m.wallets.value.map { it.name })
        ops.unsupported = true
        assertTrue(runCatching { m.refresh() }.exceptionOrNull() is VaultFailure)
        m.clear()
        assertFalse(m.listed.value)
        assertNull("a clear forgets it", m.listFailure.value)
    }

    /**
     * With no latch, the generation is what keeps an answer from before a lock out of the next session: a read taken before the
     * lock and answered after the next open is dropped, and the new session's own read is what is shown.
     */
    @Test
    fun aListAnsweredAfterALockAndAReopenIsNotShown() = runBlocking {
        withWallet()
        val m = manager()
        val gate = CompletableDeferred<Unit>()
        ops.listGate = gate
        val stale = async(Dispatchers.Default) { runCatching { m.open() } }
        delay(100)
        m.clear()
        ops.listGate = null
        // The vault's wallets changed meanwhile; the new session reads them.
        ops.wallets.clear()
        val now = WalletFixtures.wallet(id = "01WALLET0000000000000000BB").also { ops.wallets[it.id] = it }
        m.open()
        assertEquals(listOf(now.id), m.wallets.value.map { it.id })
        gate.complete(Unit)
        stale.await()
        assertEquals("the read from before the lock is dropped", listOf(now.id), m.wallets.value.map { it.id })
        assertTrue(m.listed.value)
    }

    @Test
    fun aSecondLookupThatMarksNothingNewDoesNotReadTheWalletAgain() = runBlocking {
        val w = withWallet()
        funded(receive, 0, 50_000)
        val m = manager()
        m.open()
        assertTrue(m.lookup(w.id) is LookupResult.Done)
        val gets = ops.gets
        // The same funded address again: the vault marks nothing, so its version did not move and nothing is read.
        assertTrue(m.lookup(w.id) is LookupResult.Done)
        assertEquals(gets, ops.gets)
    }

    @Test
    fun aLookupSumsBothAccountsAndChainsAndReportsTheFundedAddresses() = runBlocking {
        val w = withWallet()
        funded(receive, 0, 50_000)
        // Past the vault's next index and inside the gap: found, and the scan goes 20 past it.
        funded(receive, 15, 20_000, unconfirmed = 1_000)
        funded(AddressChain("p2wpkh", true), 3, 7_000)
        val m = manager()
        m.open()
        val r = m.lookup(w.id) as LookupResult.Done
        assertEquals(77_000L, r.lookup.confirmedSats)
        assertEquals(1_000L, r.lookup.unconfirmedSats)
        assertEquals("mempool.space", r.lookup.host)
        assertEquals(now, r.lookup.at)
        assertEquals(3, r.lookup.funded.size)
        // The receive chain was read to index 15 + 20.
        assertTrue(chain.asked.contains(WalletFixtures.address(receive, 35).address))
        assertFalse(chain.asked.contains(WalletFixtures.address(receive, 36).address))
        // Only the funded address the vault issued (receive 0; it issued none past next_receive 1, and no change) is reported, once.
        assertEquals(listOf(listOf(WalletFixtures.address(receive, 0).address)), ops.marked)
        assertEquals(r.lookup, m.lookups.value[w.id])
    }

    @Test
    fun moreThan256FundedAddressesAreReportedInChunks() = runBlocking {
        // 300 issued and funded receive addresses.
        val w = withWallet(issuedReceive = 300)
        repeat(300) { funded(receive, it, 1) }
        val m = manager()
        m.open()
        assertTrue(m.lookup(w.id) is LookupResult.Done)
        assertEquals(listOf(256, 44), ops.marked.map { it.size })
    }

    @Test
    fun aMismatchStopsTheLookupBeforeTheServerIsAsked() = runBlocking {
        val w = withWallet(issuedReceive = 2)
        // The vault lists, at index 1, an address the app does not derive there.
        ops.lie = { a -> if (a.index == 1 && !a.change && a.type == "p2tr") a.copy(address = WalletFixtures.address(receive, 7).address) else a }
        val m = manager()
        m.open()
        assertEquals(LookupResult.AddressMismatch, m.lookup(w.id))
        assertTrue(chain.asked.isEmpty())
        assertTrue(ops.marked.isEmpty())
        assertNull(m.lookups.value[w.id])
    }

    @Test
    fun theReceivingChainHasAnAddressBeforeTheFirstCheck() = runBlocking {
        val w = withWallet(issuedReceive = 0)
        val m = manager()
        m.open()
        assertTrue(m.lookup(w.id) is LookupResult.Done)
        assertEquals(1, ops.calls.count { it == "new" })
    }

    @Test
    fun theCheckRunsOncePerSession() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        m.lookup(w.id)
        val lists = ops.calls.count { it.startsWith("list:") }
        m.lookup(w.id)
        assertEquals(lists, ops.calls.count { it.startsWith("list:") })
        // A new session (after a lock) checks again.
        m.clear()
        m.open()
        m.lookup(w.id)
        assertTrue(ops.calls.count { it.startsWith("list:") } > lists)
    }

    @Test
    fun eachServerStateIsItsOwnResult() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        chain = FakeChain.noServer(ChainServer.NotSet)
        assertEquals(LookupResult.NoServer(ChainServer.NotSet), m.lookup(w.id))
        chain = FakeChain.noServer(ChainServer.Unreadable)
        assertEquals(LookupResult.NoServer(ChainServer.Unreadable), m.lookup(w.id))
        chain = FakeChain(ChainOpen.WrongNetwork(Network.TESTNET))
        assertEquals(LookupResult.ServerWrongNetwork(Network.TESTNET), m.lookup(w.id))
        chain = FakeChain(ChainOpen.Unchecked(ChainError.Unreachable()))
        assertTrue(m.lookup(w.id) is LookupResult.ServerFailed)
        // A server that fails mid-scan.
        chain = FakeChain(ChainOpen.Ready("node.example") { throw ChainError.Timeout() })
        assertTrue((m.lookup(w.id) as LookupResult.ServerFailed).error is ChainError.Timeout)
        assertTrue(ops.marked.isEmpty())
    }

    @Test
    fun aLegacyTestnetWalletAsksItsChain() = runBlocking {
        val w = withWallet(network = "testnet")
        val m = manager()
        m.open()
        assertEquals(LookupResult.NeedsNetwork, m.lookup(w.id))
        // testnet3: the staging app does not connect to it.
        assertTrue(m.setTestNetwork(w.id, Network.TESTNET))
        assertEquals(LookupResult.NetworkNotOffered, m.lookup(w.id))
        assertTrue(m.setTestNetwork(w.id, Network.TESTNET4))
        assertTrue(m.lookup(w.id) is LookupResult.Done)
    }

    @Test
    fun receiveGivesTheNewestUnusedAddressAndANewOneOnlyWhenItIsUsed() = runBlocking {
        val w = withWallet(issuedReceive = 3)
        val m = manager()
        m.open()
        assertEquals(2, m.receiveAddress(w.id).addressIndex())
        assertEquals(0, ops.calls.count { it == "new" })
        // Funded, as the last look-up saw it: a new one.
        funded(receive, 2, 1_000)
        m.lookup(w.id)
        assertEquals(3, m.receiveAddress(w.id).addressIndex())
        // Marked used by the vault: a new one too.
        ops.issued.getValue(w.id to receive)[3] = WalletFixtures.address(receive, 3, used = true)
        assertEquals(4, m.receiveAddress(w.id).addressIndex())
        // "New address".
        assertEquals(5, m.newReceiveAddress(w.id).addressIndex())
    }

    @Test
    fun aLockWhileTheVaultGivesTheAddressShowsNone() = runBlocking {
        val w = withWallet(issuedReceive = 1)
        val m = manager()
        m.open()
        ops.newGate = CompletableDeferred()
        val r = async { runCatching { m.newReceiveAddress(w.id) } }
        // Waits for the call itself (not by reading the call list, which the call is writing to).
        withTimeout(5_000) { ops.newStarted.await() }
        // The vault locks while it answers.
        m.clear()
        ops.newGate!!.complete(Unit)
        val e = r.await().exceptionOrNull()
        assertTrue(e is VaultFailure && e.code == WalletsManager.CLEARED)
    }

    private fun ReceiveResult.addressIndex(): Int = (this as ReceiveResult.Address).address.index

    @Test
    fun receiveChecksTheDerivationBeforeGivingAnAddressAndShowsNoneOnAMismatch() = runBlocking {
        val w = withWallet(issuedReceive = 2)
        ops.lie = { a -> if (a.index == 1 && !a.change && a.type == "p2tr") a.copy(address = WalletFixtures.address(receive, 7).address) else a }
        val m = manager()
        m.open()
        assertEquals(ReceiveResult.Mismatch, m.receiveAddress(w.id))
        assertEquals(ReceiveResult.Mismatch, m.newReceiveAddress(w.id))
    }

    @Test
    fun anAddressTheVaultIssuesThatTheAppDoesNotDeriveIsNotShown() = runBlocking {
        val w = withWallet(issuedReceive = 1)
        val m = manager()
        m.open()
        // The vault's next address is not the one the app derives at that index (the check passed on the first ones).
        ops.nextLie = WalletFixtures.address(receive, 9).address
        assertEquals(ReceiveResult.Mismatch, m.newReceiveAddress(w.id))
    }

    @Test
    fun receiveAsksNothingOfAnUnofferedNetworkOrAnUnlabelledLegacyWallet() = runBlocking {
        val legacy = withWallet(network = "testnet")
        val m = manager()
        m.open()
        assertEquals(ReceiveResult.NeedsNetwork, m.receiveAddress(legacy.id))
        assertTrue(m.setTestNetwork(legacy.id, Network.TESTNET))
        assertEquals(ReceiveResult.NotOffered, m.receiveAddress(legacy.id))
        assertEquals(ReceiveResult.NotOffered, m.newReceiveAddress(legacy.id))
        assertTrue(ops.calls.none { it == "new" })
    }

    @Test
    fun aLookupBeforeThePrivacyNoteIsAcknowledgedSendsNothing() = runBlocking {
        val w = withWallet()
        val file = object : WalletFlagsFile {
            override fun load(): ByteArray? = null

            override fun save(bytes: ByteArray) = Unit
        }
        val m = WalletsManager(CoroutineScope(SupervisorJob() + Dispatchers.Default), { ops }, { n -> chain.open(n) }, WalletFlags(file), { it in offered }, { now })
        m.open()
        assertEquals(LookupResult.NoteNeeded, m.lookup(w.id))
        assertEquals("NoteNeeded", LookupResult.NoteNeeded.toString())
        assertTrue(chain.asked.isEmpty())
    }

    @Test
    fun aLookupThatEndsAfterADeleteDoesNotBringTheWalletBack() = runBlocking {
        val w = withWallet()
        funded(receive, 0, 1_000)
        val gate = CompletableDeferred<Unit>()
        chain.gate = gate
        val m = manager()
        m.open()
        val running = async(Dispatchers.Default) { m.lookup(w.id) }
        delay(200)
        m.delete(w.id, "pw".toCharArray())
        gate.complete(Unit)
        val r = running.await()
        assertFalse(r is LookupResult.Done)
        assertTrue(m.lookups.value.isEmpty())
        assertTrue(m.wallets.value.isEmpty())
    }

    @Test
    fun aConflictWhereTheTypeIsAlreadyTheOneAskedForIsDone() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        // Another device already set it, and moved the version.
        ops.wallets[w.id] = w.copy(addressType = "p2wpkh", version = w.version + 2)
        m.setAddressType(w.id, "p2wpkh")
        assertEquals(1, ops.calls.count { it.startsWith("update") })
        assertEquals("p2wpkh", m.wallets.value.single().addressType)
    }

    @Test
    fun aConflictWhereAnotherDeviceChoseAnotherTypeIsShownNotOverwritten() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        ops.wallets[w.id] = w.copy(addressType = "p2wpkh", version = w.version + 2)
        val e = runCatching { m.setAddressType(w.id, "p2tr") }.exceptionOrNull() as VaultFailure
        assertEquals(FailureKind.CONFLICT, e.kind)
        assertEquals(1, ops.calls.count { it.startsWith("update") })
        assertEquals("p2wpkh", m.wallets.value.single().addressType)
    }

    @Test
    fun createRevealsWithTheSamePasswordAndLeavesTheWalletNotBackedUp() = runBlocking {
        val m = manager()
        m.open()
        ops.calls.clear()
        val c = m.create("Savings", Network.TESTNET4, "pw".toCharArray())
        assertEquals(listOf("create:testnet4", "reveal"), ops.calls)
        assertEquals(24, c.phrase!!.wordCount)
        assertEquals(listOf(c.wallet), m.wallets.value)
        assertFalse(m.backedUp(c.wallet.id))
        assertTrue(m.confirmBackup(c.wallet.id))
        assertTrue(m.backedUp(c.wallet.id))
        c.phrase.wipe()
        assertTrue(c.phrase.words().isEmpty())
    }

    @Test
    fun aRevealThatFailsKeepsTheWallet() = runBlocking {
        ops.revealFails = true
        val m = manager()
        m.open()
        val c = m.create("Savings", Network.SIGNET, "pw".toCharArray())
        assertNull(c.phrase)
        assertNotNull(c.revealFailure)
        assertEquals(1, m.wallets.value.size)
        assertFalse(m.backedUp(c.wallet.id))
    }

    @Test
    fun walletsAreCreatedOnlyOnTheOfferedTestNetworks() = runBlocking {
        for (n in listOf(Network.MAINNET, Network.TESTNET, Network.REGTEST)) {
            try {
                manager().create("x", n, "pw".toCharArray())
                fail("$n")
            } catch (_: IllegalArgumentException) {
                // refused before anything is sent
            }
        }
        assertTrue(ops.calls.isEmpty())
    }

    @Test
    fun deleteForgetsTheWalletAndItsFlag() = runBlocking {
        val m = manager()
        m.open()
        val c = m.create("Savings", Network.TESTNET4, "pw".toCharArray())
        m.confirmBackup(c.wallet.id)
        m.delete(c.wallet.id, "pw".toCharArray())
        assertTrue(m.wallets.value.isEmpty())
        assertFalse(m.backedUp(c.wallet.id))
    }

    @Test
    fun aWalletDeletedElsewhereGoesFromTheList() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        m.lookup(w.id)
        ops.wallets.clear()
        m.onEvent("sync.event", syncEvent("wallet.deleted", w.id))
        assertTrue(m.wallets.value.isEmpty())
        assertNull(m.lookups.value[w.id])
    }

    @Test
    fun aLookupThatFinishesAfterALockIsDropped() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        chain.gate = CompletableDeferred()
        val running = async(Dispatchers.Default) { m.lookup(w.id) }
        delay(200)
        m.clear()
        chain.gate!!.complete(Unit)
        assertEquals(LookupResult.Cleared, running.await())
        assertTrue(m.lookups.value.isEmpty())
        assertTrue(ops.marked.isEmpty())
    }
    // ---- The clear against work in flight (the #235 review) ----

    @Test
    fun aListReadThatAClearOvertookIsNotPublished() = runBlocking {
        withWallet()
        val m = manager()
        ops.listGate = CompletableDeferred()
        val reading = async(Dispatchers.Default) { m.open() }
        delay(100)
        m.clear()
        ops.listGate!!.complete(Unit)
        reading.await()
        assertTrue(m.wallets.value.isEmpty())
        assertFalse(m.listed.value)
    }

    @Test
    fun anEventJustBeforeAClearReadsNothingAfterIt() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        val reads = ops.calls.count { it == "list" }
        m.onEvent("sync.event", syncEvent("wallet.changed", w.id))
        m.clear()
        delay(WalletsManager.EVENT_DEBOUNCE_MS * 3)
        assertEquals(reads, ops.calls.count { it == "list" })
        assertTrue(m.wallets.value.isEmpty())
        // Closed: a refresh asks nothing either.
        m.refresh()
        assertEquals(reads, ops.calls.count { it == "list" })
    }

    @Test
    fun aCreateThatAClearOvertookKeepsNothingAndRevealsNothing() = runBlocking {
        lateinit var m: WalletsManager
        // The vault is locked while the create is answered.
        val gated = object : WalletOps by ops {
            override suspend fun create(name: String, network: String, password: CharArray, item: WalletImport?): VaultWallet =
                ops.create(name, network, password, item).also { m.clear() }
        }
        m = WalletsManager(CoroutineScope(SupervisorJob() + Dispatchers.Default), { gated }, { n -> chain.open(n) }, WalletFlags(flagsFile), { it in offered }, { now })
        m.open()
        val c = m.create("Savings", Network.TESTNET4, "pw".toCharArray())
        assertNull(c.phrase)
        assertEquals(WalletsManager.CLEARED, c.revealFailure?.code)
        assertTrue(m.wallets.value.isEmpty())
        assertFalse("reveal" in ops.calls)
    }

    @Test
    fun aFundedGapAddressIsNotReported() = runBlocking {
        // The vault issued receive 0..1 (next_receive 2); the app finds funds at 0 and at 10, which the vault never issued.
        val w = withWallet(issuedReceive = 2)
        funded(receive, 0, 1_000)
        funded(receive, 10, 2_000)
        val m = manager()
        m.open()
        val r = m.lookup(w.id) as LookupResult.Done
        // Both count toward the balance and both are funded (Receive sees them) ...
        assertEquals(3_000L, r.lookup.confirmedSats)
        assertEquals(2, r.lookup.funded.size)
        // ... but only the vault's own address is reported.
        assertEquals(listOf(listOf(WalletFixtures.address(receive, 0).address)), ops.marked)
    }

    @Test
    fun aLookupStopsAskingTheServerOnceCleared() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        var asked = 0
        chain = FakeChain(ChainOpen.Ready("node.example") { _ ->
            if (++asked == WalletsManager.BATCH) m.clear()
            ChainSummary(0, 0, 0, 0)
        })
        assertEquals(LookupResult.Cleared, m.lookup(w.id))
        // The batch in flight finished; no batch after it was asked.
        assertEquals(WalletsManager.BATCH, asked)
    }

    @Test
    fun theCheckIsPerWalletAndNetwork() = runBlocking {
        val w = withWallet(network = "testnet")
        // A build that offered both test chains: the label decides which one the wallet is checked and looked up on.
        val m = WalletsManager(CoroutineScope(SupervisorJob() + Dispatchers.Default), { ops }, { n -> chain.open(n) }, WalletFlags(flagsFile), { it == Network.TESTNET4 || it == Network.TESTNET }, { now })
        m.open()
        m.setTestNetwork(w.id, Network.TESTNET4)
        assertTrue(m.lookup(w.id) is LookupResult.Done)
        val lists = ops.calls.count { it.startsWith("list:") }
        // The member says the wallet is on the other test chain: the addresses are checked again for that one.
        m.setTestNetwork(w.id, Network.TESTNET)
        assertTrue(m.lookup(w.id) is LookupResult.Done)
        assertTrue(ops.calls.count { it.startsWith("list:") } > lists)
    }

    @Test
    fun aRevealThatAClearOvertookWipesThePhraseAndFails() = runBlocking {
        lateinit var m: WalletsManager
        var revealed: RevealedPhrase? = null
        val gated = object : WalletOps by ops {
            override suspend fun revealPhrase(walletId: String, password: CharArray, pin: CharArray?): RevealedPhrase =
                ops.revealPhrase(walletId, password, pin).also {
                    revealed = it
                    m.clear()
                }
        }
        m = WalletsManager(CoroutineScope(SupervisorJob() + Dispatchers.Default), { gated }, { n -> chain.open(n) }, WalletFlags(flagsFile), { it in offered }, { now })
        m.open()
        val e = runCatching { m.revealPhrase("01WALLET0000000000000000AA", "pw".toCharArray()) }.exceptionOrNull() as VaultFailure
        assertEquals(WalletsManager.CLEARED, e.code)
        assertTrue(revealed!!.words().isEmpty())
    }

    @Test
    fun aCloseAlwaysFinishesItsHook() = runBlocking {
        val m = manager()
        var done = false
        val job = CoroutineScope(Dispatchers.Default).launch {
            m.close {
                delay(200)
                done = true
            }
        }
        delay(50)
        job.cancel()
        job.join()
        assertTrue(done)
    }

    @Test
    fun theReceivingAddressTypeIsSetAtTheCurrentVersionAndPublished() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        m.setAddressType(w.id, "p2wpkh")
        assertEquals("update:${w.version}:p2wpkh", ops.calls.last())
        val now = m.wallets.value.single()
        assertEquals("p2wpkh", now.addressType)
        assertEquals(w.version + 1, now.version)
    }

    @Test
    fun aConflictOnTheAddressTypeReadsTheListAgainAndThrows() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        ops.conflict = true
        // Changed on another device meanwhile.
        ops.wallets[w.id] = w.copy(version = w.version + 5, name = "Renamed")
        val e = runCatching { m.setAddressType(w.id, "p2wpkh") }.exceptionOrNull() as VaultFailure
        assertEquals(FailureKind.CONFLICT, e.kind)
        // The retry with the fresh version conflicts again (the flag): refreshed once, asked twice, then thrown.
        assertEquals(2, ops.calls.count { it == "list" })
        assertEquals(2, ops.calls.count { it.startsWith("update") })
        assertEquals("Renamed", m.wallets.value.single().name)
        assertEquals("p2tr", m.wallets.value.single().addressType)
    }

    @Test
    fun aStaleVersionIsRefreshedAndTheChoiceAskedOnceMore() = runBlocking {
        val w = withWallet()
        val m = manager()
        m.open()
        // Changed elsewhere (an address used on another device): the app's version is stale.
        ops.wallets[w.id] = w.copy(version = w.version + 3)
        m.setAddressType(w.id, "p2wpkh")
        assertEquals(listOf("update:${w.version}:p2wpkh", "update:${w.version + 3}:p2wpkh"), ops.calls.filter { it.startsWith("update") })
        assertEquals("p2wpkh", m.wallets.value.single().addressType)
        assertEquals(w.version + 4, m.wallets.value.single().version)
    }

    @Test
    fun aLookupAndANewAddressLeaveTheVersionCurrentForTheAddressType() = runBlocking {
        val w = withWallet(issuedReceive = 0)
        funded(receive, 0, 50_000)
        val m = manager()
        m.open()
        // The first look-up issues the first address (the check) and reports the funded one used.
        assertTrue(m.lookup(w.id) is LookupResult.Done)
        assertTrue(ops.marked.isNotEmpty())
        m.newAddress(w.id)
        m.setAddressType(w.id, "p2wpkh")
        // No conflict: the version was taken in after each of this phone's own changes.
        assertEquals(1, ops.calls.count { it.startsWith("update") })
        assertEquals("p2wpkh", m.wallets.value.single().addressType)
    }

    @Test
    fun anAddressJustIssuedIsReportedByTheSameLookup() = runBlocking {
        // The vault knows no address yet: the check issues index 0, which the server shows funded.
        val w = withWallet(issuedReceive = 0)
        funded(receive, 0, 70_000)
        val m = manager()
        m.open()
        assertTrue(m.lookup(w.id) is LookupResult.Done)
        assertEquals(listOf(WalletFixtures.address(receive, 0).address), ops.marked.flatten())
    }

    @Test
    fun aDeleteCancelledAfterTheVaultAnsweredStillForgetsTheWallet() = runBlocking {
        val w = withWallet()
        val file = flagsFile
        WalletFlags(file).setBackedUp(w.id)
        lateinit var job: kotlinx.coroutines.Job
        val gated = object : WalletOps by ops {
            override suspend fun delete(walletId: String, password: CharArray) {
                ops.delete(walletId, password)
                job.cancel()
            }
        }
        val m = WalletsManager(CoroutineScope(SupervisorJob() + Dispatchers.Default), { gated }, { n -> chain.open(n) }, WalletFlags(file), { it in offered }, { now })
        m.open()
        job = CoroutineScope(Dispatchers.Default).launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { m.delete(w.id, "pw".toCharArray()) }
        job.start()
        job.join()
        assertTrue(m.wallets.value.isEmpty())
        assertFalse(WalletFlags(file).backedUp(w.id))
    }

    @Test
    fun theAddressTypeIsNotPublishedAfterAClear() = runBlocking {
        val w = withWallet()
        lateinit var m: WalletsManager
        val gated = object : WalletOps by ops {
            override suspend fun setAddressType(walletId: String, version: Long, type: String): Long =
                ops.setAddressType(walletId, version, type).also { m.clear() }
        }
        m = WalletsManager(CoroutineScope(SupervisorJob() + Dispatchers.Default), { gated }, { n -> chain.open(n) }, WalletFlags(flagsFile), { it in offered }, { now })
        m.open()
        m.setAddressType(w.id, "p2wpkh")
        assertTrue(m.wallets.value.isEmpty())
    }

    @Test
    fun thePrivacyNoteIsKeptAndBumpsTheFlagsSignal() = runBlocking {
        withWallet()
        val other = "01OTHER"
        val m = manager()
        assertFalse(m.privacyNoteShown(other))
        val before = m.flagsChanged.value
        assertTrue(m.setPrivacyNoteShown(other))
        assertTrue(m.privacyNoteShown(other))
        assertEquals(before + 1, m.flagsChanged.value)
    }
}
