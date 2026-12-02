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
 * (GC #20070, #22421) The order of a wallet's `wallet.get` reloads against the changes made here and the list reads: the vault's
 * version decides, so an answer, a list entry or a patch at an older version than the one shown never puts its older state (a
 * higher limit) back; at an equal version a reload's number breaks the tie. A reload drops no list read.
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
    fun aListReadBeforeAReloadKeepsTheReloadsNewerVersion() = runBlocking {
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

    /**
     * (GC #22421) A reload numbered after a lower was sent but read before the vault applied it: its answer is older than the
     * lower's version and is dropped, whatever the numbers.
     */
    @Test
    fun aReloadReadBeforeALowerAppliedIsDropped() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val hold = CompletableDeferred<Unit>()
        ops.capsHold = hold
        val lower = CoroutineScope(Dispatchers.Default).async { m.lowerCaps(w.id, 100_000, null) }
        withTimeout(WAIT_MS) { ops.capsEntered.await() }
        // Numbered now, after the lower was sent: it waits before reading, then reads the wallet before the vault applies
        // the lower (the address it follows moved nothing here: as a reload that moved nothing, prepareSend's).
        val before = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        ops.getHold = before
        ops.slowGet = answer
        val job = CoroutineScope(Dispatchers.Default).async { m.newAddress(w.id) }
        withTimeout(WAIT_MS) { ops.getEntered.await() }
        ops.wallets[w.id] = ops.wallets.getValue(w.id).copy(version = shown(m, w.id).version)
        before.complete(Unit)
        withTimeout(WAIT_MS) { ops.slowGetStarted.await() }
        hold.complete(Unit)
        lower.await()
        answer.complete(Unit)
        job.await()
        assertEquals(100_000L, shown(m, w.id).perTxSats)
    }

    /**
     * (GC #22421) A reload numbered before a lower but read after it, and after another change: it read a newer version than
     * the lower's, so it lands (its next indexes are the vault's, as prepareSend needs).
     */
    @Test
    fun aReloadThatReadANewerVersionLands() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val hold = CompletableDeferred<Unit>()
        ops.getHold = hold
        val job = CoroutineScope(Dispatchers.Default).async { m.newAddress(w.id) }
        withTimeout(WAIT_MS) { ops.getEntered.await() }
        // The vault's version moved with the address; the shown one did not. The lower goes at the vault's version.
        val issued = ops.wallets.getValue(w.id)
        ops.wallets[w.id] = ops.wallets.getValue(w.id).copy(version = shown(m, w.id).version)
        m.lowerCaps(w.id, 100_000, null)
        // Then another change on the vault (an address issued elsewhere) before the reload reads.
        ops.wallets[w.id] = ops.wallets.getValue(w.id).let { it.copy(version = it.version + 5, accounts = issued.accounts) }
        hold.complete(Unit)
        job.await()
        val read = ops.wallets.getValue(w.id)
        assertEquals(read.version, shown(m, w.id).version)
        assertEquals(read.accounts, shown(m, w.id).accounts)
        assertEquals(100_000L, shown(m, w.id).perTxSats)
    }

    /** (GC #22421) A list read before a newer reload, answered after it, keeps the newer wallet shown. */
    @Test
    fun aListReadBeforeANewerReloadKeepsIt() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val hold = CompletableDeferred<Unit>()
        ops.getHold = hold
        val reload = CoroutineScope(Dispatchers.Default).async { m.newAddress(w.id) }
        withTimeout(WAIT_MS) { ops.getEntered.await() }
        // A list begun after the reload reads the vault as it is now, and is held.
        val (list, listGate) = heldList(m)
        lowerElsewhere(w.id, 50_000)
        hold.complete(Unit)
        reload.await()
        listGate.complete(Unit)
        list.join()
        assertEquals(50_000L, shown(m, w.id).perTxSats)
        assertEquals(ops.wallets.getValue(w.id).version, shown(m, w.id).version)
    }

    /** (GC #22421) A limit raised here shows the raised limits at the vault's version. */
    @Test
    fun aRaiseShowsTheRaisedLimits() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        m.lowerCaps(w.id, 100_000, 1_000_000)
        val seen = requireNotNull(m.capsSeen(w.id))
        m.raiseCaps(w.id, seen, 200_000, 2_000_000, "123456".toCharArray(), "pw".toCharArray())
        assertEquals(200_000L, shown(m, w.id).perTxSats)
        assertEquals(2_000_000L, shown(m, w.id).perPeriodSats)
        assertEquals(ops.wallets.getValue(w.id).version, shown(m, w.id).version)
    }

    private fun hold(): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> =
        (CompletableDeferred<Unit>() to CompletableDeferred<Unit>()).also { synchronized(ops.getHolds) { ops.getHolds.addLast(it) } }

    /**
     * (GC #22464) A list read after another device lowered further is not dropped by this phone's own lower landing after it:
     * the vault's newer version shows.
     */
    @Test
    fun aListWithANewerLowerIsNotDroppedByALocalPatch() = runBlocking {
        val w = wallet()
        val m = manager()
        m.open()
        val reached = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        ops.capsReached = reached
        ops.capsGate = gate
        val lower = CoroutineScope(Dispatchers.Default).async { m.lowerCaps(w.id, 100_000, null) }
        withTimeout(WAIT_MS) { reached.await() }
        lowerElsewhere(w.id, 50_000)
        val (list, listGate) = heldList(m)
        gate.complete(Unit)
        lower.await()
        listGate.complete(Unit)
        list.join()
        assertEquals(50_000L, shown(m, w.id).perTxSats)
        assertEquals(ops.wallets.getValue(w.id).version, shown(m, w.id).version)
    }

    /** (GC #22464) A change of one wallet leaves another wallet's reload, at the same version, to land. */
    @Test
    fun anotherWalletsReloadAtTheSameVersionLands() = runBlocking {
        val a = wallet("01WALLETHELD00000000000001")
        val b = wallet("01WALLETHELD00000000000002")
        val m = manager()
        m.open()
        ops.addressKeepsVersion = true
        val (entered, release) = hold()
        val reload = CoroutineScope(Dispatchers.Default).async { m.newAddress(b.id) }
        withTimeout(WAIT_MS) { entered.await() }
        m.lowerCaps(a.id, 100_000, null)
        ops.wallets[b.id] = ops.wallets.getValue(b.id).copy(tags = listOf("read later"))
        release.complete(Unit)
        reload.await()
        assertEquals(listOf("read later"), shown(m, b.id).tags)
    }

    /**
     * (GC #22464) A pending limit sent again after a conflict takes its number at the resend: a reload numbered between the
     * conflict's own reload and the resend, read after it at the same version, does not replace what the resend showed.
     */
    @Test
    fun aPendingLimitsResendIsNumberedWhenSent() = runBlocking {
        val m = manager()
        m.open()
        val id = m.create("Savings", Network.TESTNET4, "pw".toCharArray(), WalletCaps(100_000, 1_000_000)).wallet.id
        // Another device moved the version: the first send is a conflict, read again, then sent again.
        ops.wallets[id] = ops.wallets.getValue(id).copy(version = 9)
        ops.addressKeepsVersion = true
        val (conflictRead, conflictRelease) = hold()
        val (laterRead, laterRelease) = hold()
        val settle = CoroutineScope(Dispatchers.Default).async { m.settleCaps(id) }
        withTimeout(WAIT_MS) { conflictRead.await() }
        // Numbered after the conflict's reload, before the resend.
        val reload = CoroutineScope(Dispatchers.Default).async { m.newAddress(id) }
        withTimeout(WAIT_MS) { laterRead.await() }
        conflictRelease.complete(Unit)
        settle.await()
        val afterResend = shown(m, id)
        ops.wallets[id] = ops.wallets.getValue(id).copy(tags = listOf("not versioned"))
        laterRelease.complete(Unit)
        reload.await()
        assertEquals(afterResend.tags, shown(m, id).tags)
        assertEquals(100_000L, shown(m, id).perTxSats)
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
