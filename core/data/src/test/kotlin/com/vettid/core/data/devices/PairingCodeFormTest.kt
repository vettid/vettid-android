// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.devices

import com.vettid.core.crypto.invite.InviteKind
import com.vettid.core.crypto.invite.InviteQr
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The short pairing code (ANDROID-PLAN 0.1.143, 0.1.144, 0.1.147 AA2; VAULT-MESSAGING 0.94.0/0.94.1 §6.7.2): the code first,
 * the relay line, Show a link instead, the vault's fallbacks to the link, the re-ask of a code-less answer, and the form kept.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [36])
class PairingCodeFormTest {
    private var clock = Instant.parse("2026-12-02T12:00:00Z")
    private val builtIn = "https://relay.vettid.test"

    private fun obj(s: String): JsonObject = Json.parseToJsonElement(s) as JsonObject

    private fun link(exp: Instant = clock.plusSeconds(600)) =
        InviteQr(InviteKind.AGENT, builtIn, "abcdefghijklmnopqrstuvwxyz", ByteArray(32) { 1 }, ByteArray(32) { 2 }, exp.epochSecond).link()

    private fun coded(id: String, code: String = "7K3QM9P2", r: String = builtIn, exp: Instant = clock.plusSeconds(600)) =
        obj("""{"pairing_id":"$id","code":"$code","exp":"$exp","r":"$r"}""")

    private fun linked(id: String) = obj("""{"pairing_id":"$id","link":"${link()}","exp":"${clock.plusSeconds(600)}"}""")

    private fun codeless(id: String) = obj("""{"pairing_id":"$id","exp":"${clock.plusSeconds(600)}","r":"$builtIn"}""")

    /** Answers in order: a body, or an error code thrown as the vault's. Every create is recorded with its form. */
    private class Ops(vararg answers: Any) : PairingOps {
        val queue = ArrayDeque(answers.toList())
        val calls: MutableList<String> = CopyOnWriteArrayList()

        /** Runs before the answer of each create returns (its number, from 1). */
        var beforeAnswer: (Int) -> Unit = {}
        private var creates = 0

        override suspend fun create(role: PairRole, code: Boolean): JsonObject {
            calls += if (code) "create:code" else "create:link"
            beforeAnswer(++creates)
            return when (val a = queue.removeFirst()) {
                is JsonObject -> a
                else -> throw VaultOpException("device.pair.create", a as String)
            }
        }

        override suspend fun approve(pairingId: String, sessionSeconds: Int?) = Unit

        /** When set, the next reject waits for it (once); [rejectEntered] says it got there. */
        @Volatile var holdReject: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val rejectEntered = kotlinx.coroutines.CompletableDeferred<Unit>()

        override suspend fun reject(pairingId: String) {
            calls += "reject:$pairingId"
            holdReject?.let {
                holdReject = null
                rejectEntered.complete(Unit)
                it.await()
            }
        }
    }

    private fun TestScope.manager(ops: Ops) =
        PairingManager(this, ops = { ops }, now = { clock }, knownDeviceIds = { setOf("me") }, readDevices = { emptyList() }, builtInRelay = { builtIn })

    private fun PairingManager.code(): PairingCode = (state.value.stage as PairingStage.Code).code

    /** The rejects go out on the request thread: waits (in real time, 10 s at most) until [until] holds. */
    private fun TestScope.pump(until: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!until()) {
            check(System.nanoTime() < end) { "timed out waiting" }
            runCurrent()
            Thread.sleep(5)
        }
    }

    /** The code held expires, as "New code" needs. */
    private fun TestScope.expire() {
        clock = clock.plusSeconds(601)
        advanceTimeBy(601_000)
    }

    @Test
    fun theCodeComesFirstAndIsShownAsTwoHalves() = runTest {
        val ops = Ops(coded("p1"))
        val m = manager(ops)
        m.start(PairRole.AGENT, Any())
        val c = m.code()
        assertEquals(listOf("create:code"), ops.calls)
        assertEquals("7K3QM9P2", c.short)
        assertEquals("7K3Q-M9P2", c.shown)
        assertNull(c.link)
        // The built-in relay is not shown.
        assertNull(c.relay)
        // Never in a text form.
        assertFalse(c.toString().contains("7K3Q"))
    }

    @Test
    fun anotherRelayIsShownAsTheDeviceTakesIt() = runTest {
        for ((r, shown) in listOf(
            "https://relay.example.org:8443" to "relay.example.org:8443",
            "https://relay.example.org" to "relay.example.org",
            "https://xn--bcher-kva.example:65535" to "xn--bcher-kva.example:65535",
            "https://relay:1" to "relay:1",
            // A host of 253 characters, DNS's longest.
            "https://" + ("a".repeat(63) + ".").repeat(3) + "b".repeat(61) to ("a".repeat(63) + ".").repeat(3) + "b".repeat(61),
        )) {
            val ops = Ops(coded("p1", r = r))
            val m = manager(ops)
            m.start(PairRole.DESKTOP, Any())
            assertEquals(r, shown, m.code().relay)
            m.clear()
        }
    }

    @Test
    fun aCodeOrRelayThatDoesNotReadIsNeverShownAndTheLinkIsMade() = runTest {
        val badCodes = listOf("7K3QM9P", "7K3QM9P22", "7k3qm9p2", "7K3QM9P0", "7K3QM9P1", "7K3QM9PO", "7K3QM9PI", "7K3QM9PL", "7K3Q-M9P")
        val badRelays = listOf(
            "http://relay.example.org", "https://relay.example.org/", "https://Relay.example.org", "https://relay.example.org:443",
            "https://10.0.0.1", "https://[::1]", "https://relay.example.org:0", "https://relay.example.org:x", "https://user@relay.example.org",
            "https://relay.example.org/path", "https://-relay.example.org", "https://relay.example.org:08443", "https://relay.example.org:65536",
            "https://relay.123", "https://relay.example.org?x", "https://relay.example.org#x", "https://relay-.example.org", " https://relay.example.org",
            // A host of 254 characters: over DNS's 253.
            "https://" + ("a".repeat(63) + ".").repeat(3) + "b".repeat(62),
        )
        val cases = badCodes.map { coded("p1", code = it) } + badRelays.map { coded("p1", r = it) }
        for (answer in cases) {
            // Never shown, its pairing rejected; the link is made, so the member is not left without a way to pair.
            val ops = Ops(answer, linked("p2"))
            val m = manager(ops)
            m.start(PairRole.AGENT, Any())
            runCurrent()
            assertEquals("$answer ${m.state.value} ${ops.calls}", "p2", m.code().pairingId)
            assertTrue(m.code().link != null)
            pump { "reject:p1" in ops.calls }
            m.clear()
        }
    }

    @Test
    fun theCodeExpiresWithTheVaultOrWithinElevenMinutes() = runTest {
        val m = manager(Ops(coded("p1", exp = clock.plusSeconds(3_600))))
        m.start(PairRole.AGENT, Any())
        assertEquals(clock.plusSeconds(660), m.code().exp)
        val n = manager(Ops(coded("p2", exp = clock.plusSeconds(300))))
        n.start(PairRole.AGENT, Any())
        assertEquals(clock.plusSeconds(300), n.code().exp)
    }

    @Test
    fun aVaultBeforeTheCodeAnswersWithALinkAndTheLinkIsKept() = runTest {
        val ops = Ops(linked("p1"), linked("p2"))
        val m = manager(ops)
        val screen = Any()
        m.start(PairRole.AGENT, screen)
        assertTrue(m.code().link != null)
        expire()
        // New code asks for the form shown: the link.
        m.start(PairRole.AGENT, screen)
        assertEquals("p2", m.code().pairingId)
        runCurrent()
        assertEquals(listOf("create:code", "create:link"), ops.calls.filter { it.startsWith("create") })
        pump { "reject:p1" in ops.calls }
    }

    @Test
    fun claimUnavailableGoesToTheLinkAtOnce() = runTest {
        val ops = Ops("claim_unavailable", linked("p1"))
        val m = manager(ops)
        m.start(PairRole.AGENT, Any())
        assertEquals("p1", m.code().pairingId)
        assertTrue(m.code().link != null)
        assertNull(m.state.value.error)
        assertEquals(listOf("create:code", "create:link"), ops.calls)
    }

    @Test
    fun busyAndLimitAreTheError() = runTest {
        for (code in listOf("busy", "limit", "internal")) {
            val ops = Ops(code)
            val m = manager(ops)
            m.start(PairRole.AGENT, Any())
            assertTrue(m.state.value.stage is PairingStage.Idle)
            assertTrue(code, m.state.value.error != null)
            assertEquals(listOf("create:code"), ops.calls)
            m.clear()
        }
    }

    @Test
    fun aCodelessAnswerIsAskedAgainOnce() = runTest {
        val ops = Ops(codeless("p1"), coded("p2"))
        val m = manager(ops)
        m.start(PairRole.AGENT, Any())
        runCurrent()
        assertEquals("p2", m.code().pairingId)
        assertEquals("7K3QM9P2", m.code().short)
        // The re-ask's pairing replaced the code-less one: nothing is rejected (given time to arrive, on the request thread).
        val end = System.nanoTime() + 500_000_000
        while (System.nanoTime() < end) {
            runCurrent()
            Thread.sleep(5)
        }
        assertEquals(listOf("create:code", "create:code"), ops.calls)
    }

    @Test
    fun codelessTwiceRejectsBothAndShowsTheLink() = runTest {
        val ops = Ops(codeless("p1"), codeless("p2"), linked("p3"))
        val m = manager(ops)
        val screen = Any()
        m.start(PairRole.AGENT, screen)
        runCurrent()
        assertEquals("p3", m.code().pairingId)
        assertTrue(m.code().link != null)
        assertEquals(listOf("create:code", "create:code", "create:link"), ops.calls.filter { it.startsWith("create") })
        pump { ops.calls.containsAll(listOf("reject:p1", "reject:p2")) }
    }

    @Test
    fun aLimitOnTheReAskShowsTheLink() = runTest {
        val ops = Ops(codeless("p1"), "limit", linked("p2"))
        val m = manager(ops)
        m.start(PairRole.AGENT, Any())
        runCurrent()
        assertEquals("p2", m.code().pairingId)
        assertNull(m.state.value.error)
        pump { "reject:p1" in ops.calls }
        assertEquals(listOf("create:code", "create:code", "create:link"), ops.calls.filter { it.startsWith("create") })
    }

    @Test
    fun anotherErrorOnTheReAskIsTheError() = runTest {
        val ops = Ops(codeless("p1"), "busy")
        val m = manager(ops)
        m.start(PairRole.AGENT, Any())
        runCurrent()
        assertTrue(m.state.value.stage is PairingStage.Idle)
        assertTrue(m.state.value.error != null)
        assertEquals(listOf("create:code", "create:code"), ops.calls.filter { it.startsWith("create") })
        // The code-less pairing is rejected however the re-ask ends.
        pump { "reject:p1" in ops.calls }
    }

    /**
     * A start superseded while its code-less answer comes back (here a lock) asks nothing more: a second code request would
     * cancel the code another start shows. Its code-less pairing is rejected.
     */
    @Test
    fun aSupersededStartAsksNoMore() = runTest {
        val ops = Ops(codeless("p1"), coded("p2"), linked("p3"))
        val m = manager(ops)
        ops.beforeAnswer = { n -> if (n == 1) m.clear() }
        m.start(PairRole.AGENT, Any())
        runCurrent()
        pump { "reject:p1" in ops.calls }
        assertEquals(listOf("create:code"), ops.calls.filter { it.startsWith("create") })
        assertTrue(m.state.value.stage is PairingStage.Idle)
    }

    /** The same when the re-ask is refused `limit`: superseded meanwhile, no link is asked for. */
    @Test
    fun aSupersededStartMakesNoLink() = runTest {
        val ops = Ops(codeless("p1"), "limit", linked("p3"))
        val m = manager(ops)
        ops.beforeAnswer = { n -> if (n == 2) m.clear() }
        m.start(PairRole.AGENT, Any())
        runCurrent()
        pump { "reject:p1" in ops.calls }
        assertEquals(listOf("create:code", "create:code"), ops.calls.filter { it.startsWith("create") })
    }

    @Test
    fun showALinkInsteadRejectsTheCodeAndTheFormStaysTheLinkUntilTheScreenIsLeft() = runTest {
        val ops = Ops(coded("p1"), linked("p2"), linked("p3"), coded("p4"))
        val m = manager(ops)
        val screen = Any()
        m.start(PairRole.AGENT, screen)
        m.showLink(screen)
        runCurrent()
        assertEquals("p2", m.code().pairingId)
        assertTrue(m.code().link != null)
        // The code is rejected first, then the link is asked for.
        assertTrue(ops.calls.indexOf("reject:p1") in 0 until ops.calls.indexOf("create:link"))
        // New code on the link screen: a link (no form).
        expire()
        m.start(PairRole.AGENT, screen)
        assertEquals("p3", m.code().pairingId)
        assertEquals(listOf("create:code", "create:link", "create:link"), ops.calls.filter { it.startsWith("create") })
        // Leaving and opening the screen again: the code.
        m.leave(screen)
        runCurrent()
        m.start(PairRole.AGENT, Any())
        assertEquals("p4", m.code().pairingId)
        assertEquals("create:code", ops.calls.last { it.startsWith("create") })
    }

    @Test
    fun newCodeOnTheCodeScreenAsksForACode() = runTest {
        val ops = Ops(coded("p1"), coded("p2", code = "ABCDEFGH"))
        val m = manager(ops)
        val screen = Any()
        m.start(PairRole.AGENT, screen)
        expire()
        m.start(PairRole.AGENT, screen)
        assertEquals("ABCDEFGH", m.code().short)
        assertEquals(listOf("create:code", "create:code"), ops.calls.filter { it.startsWith("create") })
    }

    @Test
    fun tryAgainKeepsTheLinkForm() = runTest {
        val ops = Ops(coded("p1"), "internal", linked("p2"))
        val m = manager(ops)
        val screen = Any()
        m.start(PairRole.AGENT, screen)
        m.showLink(screen)
        runCurrent()
        assertTrue(m.state.value.error != null)
        m.acknowledge(screen)
        m.start(PairRole.AGENT, screen)
        assertEquals("p2", m.code().pairingId)
        assertEquals(listOf("create:code", "create:link", "create:link"), ops.calls.filter { it.startsWith("create") })
    }

    @Test
    fun showALinkIsOnlyForTheScreenThatHoldsACode() = runTest {
        val ops = Ops(coded("p1"), linked("p2"))
        val m = manager(ops)
        val screen = Any()
        m.start(PairRole.AGENT, screen)
        // Another screen's tap does nothing.
        m.showLink(Any())
        runCurrent()
        assertEquals("p1", m.code().pairingId)
        assertEquals(listOf("create:code"), ops.calls)
        // Over a link it does nothing either.
        m.showLink(screen)
        runCurrent()
        m.showLink(screen)
        runCurrent()
        assertEquals("p2", m.code().pairingId)
        assertEquals(listOf("create:code", "create:link"), ops.calls.filter { it.startsWith("create") })
    }

    /** A screen opened from a feed item (claim) starts with the code, after another screen left on the link or while it is still held. */
    /**
     * (GC #22582) Show a link instead superseded while its reject is out (the screen left and another opened, the screen left,
     * a lock): it asks for nothing after the reject, neither a link nor a code that would cancel the new screen's.
     */
    @Test
    fun aSupersededShowALinkAsksForNothing() = runTest {
        for (way in listOf("leave and a new screen", "leave", "lock")) {
            val ops = Ops(coded("p1"), coded("p2"), linked("p9"))
            val m = manager(ops)
            val screen = Any()
            m.start(PairRole.AGENT, screen)
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            ops.holdReject = gate
            val showing = backgroundScope.launch { m.showLink(screen) }
            pump { ops.rejectEntered.isCompleted }
            when (way) {
                "leave and a new screen" -> {
                    m.leave(screen)
                    runCurrent()
                    m.start(PairRole.AGENT, Any())
                }
                "leave" -> {
                    m.leave(screen)
                    runCurrent()
                }
                else -> m.clear()
            }
            gate.complete(Unit)
            pump { showing.isCompleted }
            val creates = ops.calls.filter { it.startsWith("create") }
            val expected = if (way == "leave and a new screen") listOf("create:code", "create:code") else listOf("create:code")
            assertEquals(way, expected, creates)
            m.clear()
        }
    }

    @Test
    fun aLinkAnswerToTheReAskStillRejectsTheCodelessPairing() = runTest {
        val ops = Ops(codeless("p1"), linked("p2"))
        val m = manager(ops)
        m.start(PairRole.AGENT, Any())
        runCurrent()
        assertEquals("p2", m.code().pairingId)
        pump { "reject:p1" in ops.calls }
    }

    /** `claim_unavailable` to the re-ask goes to the link, the code-less pairing rejected before the link is asked for. */
    @Test
    fun claimUnavailableOnTheReAskGoesToTheLink() = runTest {
        val ops = Ops(codeless("p1"), "claim_unavailable", linked("p3"))
        val m = manager(ops)
        m.start(PairRole.AGENT, Any())
        runCurrent()
        assertEquals("p3", m.code().pairingId)
        assertTrue(ops.calls.toString(), ops.calls.indexOf("reject:p1") in 0 until ops.calls.indexOf("create:link"))
    }

    /** (§6.7.2 step 6 b) Every code-less pairing is rejected before the link is asked for. */
    @Test
    fun codelessPairingsAreRejectedBeforeTheLinkIsAskedFor() = runTest {
        val ops = Ops(codeless("p1"), codeless("p2"), linked("p3"))
        val m = manager(ops)
        m.start(PairRole.AGENT, Any())
        runCurrent()
        val link = ops.calls.indexOf("create:link")
        assertTrue(ops.calls.toString(), ops.calls.indexOf("reject:p1") in 0 until link && ops.calls.indexOf("reject:p2") in 0 until link)
    }

    /** A code answer with no readable `exp` is never shown: rejected, and the link is made. */
    @Test
    fun aCodeWithoutAReadableExpGoesToTheLink() = runTest {
        for (exp in listOf(null, "soon")) {
            val body = if (exp == null) obj("""{"pairing_id":"p1","code":"7K3QM9P2","r":"$builtIn"}""") else obj("""{"pairing_id":"p1","code":"7K3QM9P2","exp":"$exp","r":"$builtIn"}""")
            val ops = Ops(body, linked("p2"))
            val m = manager(ops)
            m.start(PairRole.AGENT, Any())
            runCurrent()
            assertEquals("p2", m.code().pairingId)
            assertTrue(ops.calls.indexOf("reject:p1") in 0 until ops.calls.indexOf("create:link"))
            m.clear()
        }
    }

    /** After each of the vault's fallbacks the form held is the link: New code on that screen makes a link. */
    @Test
    fun theFormAfterEachFallbackIsTheLink() = runTest {
        // Each case's answers are made at its own start (the clock moves on between cases).
        for ((name, first) in listOf<Pair<String, () -> List<Any>>>(
            "claim_unavailable" to { listOf("claim_unavailable", linked("p1")) },
            "code-less twice" to { listOf(codeless("p0"), codeless("p00"), linked("p1")) },
            "an unreadable code" to { listOf(coded("p0", code = "0000OOOO"), linked("p1")) },
            "a link answer" to { listOf(linked("p1")) },
        )) {
            val ops = Ops(*first().toTypedArray())
            val m = manager(ops)
            val screen = Any()
            m.start(PairRole.AGENT, screen)
            runCurrent()
            assertEquals(name, "p1", m.code().pairingId)
            expire()
            ops.queue.addLast(linked("p2")) // made now: not expired
            m.start(PairRole.AGENT, screen)
            assertEquals(name, "p2", m.code().pairingId)
            assertEquals(name, "create:link", ops.calls.last { it.startsWith("create") })
            m.clear()
        }
    }

    /** A new screen starts with the code even when the one before it never left (its leave not called). */
    @Test
    fun aNewScreenStartsWithTheCodeWithoutALeaveBeforeIt() = runTest {
        val ops = Ops(coded("p1"), linked("p2"), coded("p3"))
        val m = manager(ops)
        val first = Any()
        m.start(PairRole.AGENT, first)
        m.showLink(first)
        runCurrent()
        expire()
        m.start(PairRole.AGENT, Any())
        assertEquals("p3", m.code().pairingId)
        assertEquals("create:code", ops.calls.last { it.startsWith("create") })
    }

    @Test
    fun aClaimingScreenStartsWithTheCode() = runTest {
        for (left in listOf(true, false)) {
            val ops = Ops(coded("p1"), linked("p2"), coded("p3"))
            val m = manager(ops)
            val first = Any()
            m.start(PairRole.AGENT, first)
            m.showLink(first)
            runCurrent()
            if (left) {
                m.leave(first)
                runCurrent()
            } else {
                expire()
            }
            val held = Any()
            m.claim(held)
            m.acknowledge(held)
            m.start(PairRole.AGENT, held)
            assertEquals("left=$left", "create:code", ops.calls.last { it.startsWith("create") })
            m.clear()
        }
    }

    @Test
    fun aLockStartsTheNextScreenWithTheCode() = runTest {
        val ops = Ops(coded("p1"), linked("p2"), coded("p3"))
        val m = manager(ops)
        val screen = Any()
        m.start(PairRole.AGENT, screen)
        m.showLink(screen)
        runCurrent()
        m.clear()
        m.start(PairRole.AGENT, screen)
        assertEquals("p3", m.code().pairingId)
        assertEquals("create:code", ops.calls.last { it.startsWith("create") })
    }
}
