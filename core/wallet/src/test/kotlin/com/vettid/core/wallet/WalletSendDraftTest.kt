package com.vettid.core.wallet

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** (Owner b, GC #20067) The send draft the shell asks about before a way out of Send drops it. */
class WalletSendDraftTest {
    private val flagsFile = object : WalletFlagsFile {
        var bytes: ByteArray? = null

        override fun load(): ByteArray? = bytes

        override fun save(bytes: ByteArray) {
            this.bytes = bytes
        }
    }

    private fun manager() = WalletsManager(
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        { FakeWalletOps() },
        { n -> FakeChain().open(n) },
        WalletFlags(flagsFile),
        { true },
        { Instant.parse("2026-10-31T20:00:00Z") },
    )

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
}
