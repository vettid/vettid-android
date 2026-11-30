// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.core.wallet

import com.vettid.core.chain.Network
import com.vettid.core.data.vault.FailureKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * (#17921) A caller cancelled while a request to the vault is on its way (a tap that pops the screen or the flow): what the vault
 * now holds is what the phone shows and keeps, for a lowered and a raised limit, a new wallet and an import.
 */
class WalletCancelledCallerTest {
    private val ops = FakeWalletOps()
    private val chain = FakeChain()
    private val flagsFile = object : WalletFlagsFile {
        var bytes: ByteArray? = null
        var failLoad = false
        var failSave = false
        var saves = 0

        override fun load(): ByteArray? {
            check(!failLoad) { "cannot decrypt" }
            return bytes
        }

        override fun save(bytes: ByteArray) {
            check(!failSave) { "disk full" }
            saves++
            this.bytes = bytes
        }
    }
    private val caps = WalletCaps(500_000, 2_000_000)

    private fun manager() = WalletsManager(
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        { ops },
        { n -> chain.open(n) },
        WalletFlags(flagsFile),
        { it == Network.SIGNET || it == Network.TESTNET4 },
        { Instant.parse("2026-10-31T20:00:00Z") },
    )

    private fun capped(id: String = "01WALLET000000000000000001") =
        WalletFixtures.wallet(id = id).copy(capped = true, perTxSats = 500_000, perPeriodSats = 2_000_000).also { ops.wallets[id] = it }

    /**
     * (#17921) A caller cancelled while its lower or raise is on its way (a leave from Spending limits opened over Send): the vault's
     * answer is still shown, so the phone never shows a limit the vault no longer has.
     */
    @Test
    fun aCancelledCallerStillShowsTheLoweredAndTheRaisedLimits() = runBlocking {
        val w = capped()
        // The limits question is open for the wallet (a reset before), so that the raise's answer has it to clear.
        flagsFile.bytes = "unreadable".encodeToByteArray()
        assertTrue(WalletFlags(flagsFile).reset(listed = setOf(w.id)))
        val m = manager()
        m.open()
        for ((name, change) in listOf<Pair<String, suspend () -> Unit>>(
            "lower" to { m.lowerCaps(w.id, 100_000, null) },
            "raise" to {
                m.raiseCaps(w.id, m.capsSeen(w.id)!!, null, 3_000_000, "123456".toCharArray(), "pw".toCharArray())
            },
        )) {
            val gate = CompletableDeferred<Unit>()
            val reached = CompletableDeferred<Unit>()
            ops.capsGate = gate
            ops.capsReached = reached
            val job = launch(Dispatchers.Default) { change() }
            withTimeout(5_000) { reached.await() }
            job.cancel()
            gate.complete(Unit)
            job.join()
            ops.capsGate = null
            ops.capsReached = null
            val mine = m.wallets.value.single()
            val vault = ops.wallets.getValue(w.id)
            assertEquals(name, vault.version, mine.version)
            assertEquals(name, vault.perTxSats, mine.perTxSats)
            assertEquals(name, vault.perPeriodSats, mine.perPeriodSats)
        }
        assertEquals(3_000_000L, m.wallets.value.single().perPeriodSats)
        // The raise answered the limits question too, although its caller had gone.
        assertEquals(false, WalletFlags(flagsFile).asksCaps(w.id))
    }

    /**
     * (#17921) A caller cancelled while `wallet.create` is on its way (a tap that pops the flow): the vault's wallet is shown and
     * the limit chosen for it kept on this phone, for a new wallet and an import alike; never a wallet left without its limit.
     */
    @Test
    fun aCancelledCreateOrImportStillKeepsTheLimit() = runBlocking {
        val m = manager()
        m.open()
        for ((name, make) in listOf<Pair<String, suspend () -> Unit>>(
            "create" to { m.create("Savings", Network.TESTNET4, "pw".toCharArray(), caps) },
            "import" to { m.import("Old", Network.TESTNET4, "pw".toCharArray(), "a b c".toCharArray(), null, caps) },
        )) {
            val gate = CompletableDeferred<Unit>()
            val reached = CompletableDeferred<Unit>()
            ops.createGate = gate
            ops.createReached = reached
            val before = ops.wallets.keys.toSet()
            val job = launch(Dispatchers.Default) { make() }
            withTimeout(5_000) { reached.await() }
            job.cancel()
            gate.complete(Unit)
            job.join()
            ops.createGate = null
            ops.createReached = null
            val id = (ops.wallets.keys - before).single()
            assertTrue(name, m.wallets.value.any { it.id == id })
            // The limit is either at the vault already (an import sends it at once) or kept on this phone to be sent.
            val vault = ops.wallets.getValue(id)
            val atVault = vault.capped && vault.perTxSats == caps.perTxSats && vault.perPeriodSats == caps.perPeriodSats
            val pending = WalletFlags(flagsFile).pendingCaps(id) == caps && id in m.capsPending.value
            assertTrue("$name: never without its limit", atVault || pending)
        }
    }

    /** (#17921) An import's limits not saved on this phone are said only when they did not reach the vault either. */
    @Test
    fun anImportSaysItsLimitsWereNotSavedOnlyWhenTheyAreNowhere() = runBlocking {
        val m = manager()
        m.open()
        flagsFile.failSave = true
        ops.capsSetFails = "internal"
        assertTrue("nowhere", m.import("Old", Network.TESTNET4, "pw".toCharArray(), "a b c".toCharArray(), null, caps).capsNotSaved)
        ops.capsSetFails = null
        assertFalse("at the vault", m.import("Older", Network.TESTNET4, "pw".toCharArray(), "a b c".toCharArray(), null, caps).capsNotSaved)
        flagsFile.failSave = false
        ops.capsSetFails = "internal"
        assertFalse("kept on this phone", m.import("Oldest", Network.TESTNET4, "pw".toCharArray(), "a b c".toCharArray(), null, caps).capsNotSaved)
        ops.capsSetFails = null
    }

    /** (#17921) An import a lock overtook still says what this phone could not record, from the step the lock did not cut. */
    @Test
    fun anImportOvertakenByALockSaysWhatWasNotRecorded() = runBlocking {
        for (failing in listOf(true, false)) {
            val m = manager()
            m.open()
            flagsFile.failSave = failing
            val gate = CompletableDeferred<Unit>()
            val reached = CompletableDeferred<Unit>()
            ops.createGate = gate
            ops.createReached = reached
            val result = async(Dispatchers.Default) {
                m.import("Old", Network.TESTNET4, "pw".toCharArray(), "a b c".toCharArray(), null, caps)
            }
            withTimeout(5_000) { reached.await() }
            m.clear()
            gate.complete(Unit)
            val r = result.await()
            ops.createGate = null
            ops.createReached = null
            flagsFile.failSave = false
            assertEquals("cleared $failing", FailureKind.OTHER, r.capsFailure?.kind)
            assertEquals("not recorded $failing", failing, r.notRecorded)
            assertEquals("caps not saved $failing", failing, r.capsNotSaved)
        }
    }
}
