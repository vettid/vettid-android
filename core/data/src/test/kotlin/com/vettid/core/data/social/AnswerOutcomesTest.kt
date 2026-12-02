// Event bodies stay on one line each.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.social

import com.vettid.core.crypto.envelope.Inner
import com.vettid.core.crypto.envelope.Ulid
import com.vettid.core.data.feed.WithdrawnBatch
import com.vettid.core.data.vault.CredentialRepository
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.vault.VaultMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * (ANDROID-PLAN §4 "The approvals indicator" 9, GC #20099) What a request's last answer came to, for its row: kept while the
 * request is listed, gone when it leaves, at a lock, at the hold and at a sign-out; "asked again" for a referred request.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnswerOutcomesTest {
    private val base = Instant.parse("2026-10-30T12:00:00Z")
    private fun at(sec: Long): Instant = base.plusSeconds(sec)

    private val credential = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CredentialRepository::class.java)) { _, m, _ ->
        error("unexpected credential call ${m.name}")
    } as CredentialRepository

    private val told = mutableListOf<WithdrawnBatch>()

    /** A clock the test moves: an ask's arrival time is the app's clock at the event. */
    private class MovingClock(var now: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant(): Instant = now
    }

    private val clock = MovingClock(base)

    private fun TestScope.manager(failure: FailureKind = FailureKind.OTHER) = SocialManager(
        backgroundScope,
        api = { throw VaultFailure(failure) },
        credential = credential,
        clock = clock,
        feedWithdrawn = { told += it },
    )

    private fun event(type: String, body: String, ts: Instant): VaultMessage {
        clock.now = maxOf(base, ts)
        return msg(type, body, ts)
    }

    private fun msg(type: String, body: String, ts: Instant) = VaultMessage(Inner(id = Ulid.new(), type = type, ts = ts, body = body.toByteArray()))

    private fun decided(fields: String, ts: Instant) = event("sync.event", """{"kind":"connection.authenticate.decided",$fields}""", ts)

    private fun ask(id: String, conn: String = "c1", exp: String = "2026-10-30T13:00:00.000Z") =
        """{"connection_id":"$conn","request_id":"$id","purpose":"signin","exp":"$exp"}"""

    private fun SocialManager.keys() = approvals.value.map { it.key }.sorted()

    @Test
    fun aNotedOutcomeIsKeptWhileTheRequestIsListedAndGoesWhenItLeaves() = runTest {
        val m = manager()
        m.onEvent(event("connection.authenticate.pending", ask("r1"), at(1)))
        runCurrent()
        m.noteAnswer("auth:r1", AnswerOutcome.NOT_SENT)
        runCurrent()
        assertEquals(mapOf("auth:r1" to AnswerOutcome.NOT_SENT), m.answerOutcomes.value)
        m.noteAnswer("auth:r1", AnswerOutcome.NOT_ACCEPTED)
        runCurrent()
        assertEquals(mapOf("auth:r1" to AnswerOutcome.NOT_ACCEPTED), m.answerOutcomes.value)
        // The request leaves the list (decided elsewhere): its outcome goes, and does not come back with it.
        m.onEvent(decided(""""request_id":"r1","approved":true""", at(5)))
        runCurrent()
        assertEquals(emptyMap<String, AnswerOutcome>(), m.answerOutcomes.value)
        m.onEvent(event("connection.authenticate.pending", ask("r1"), at(6)))
        runCurrent()
        assertEquals(listOf("auth:r1"), m.keys())
        assertEquals(emptyMap<String, AnswerOutcome>(), m.answerOutcomes.value)
    }

    @Test
    fun aPlainSuccessClearsItAndAnUnlistedRequestKeepsNothing() = runTest {
        val m = manager()
        m.onEvent(event("connection.authenticate.pending", ask("r1"), at(1)))
        runCurrent()
        m.noteAnswer("auth:r1", AnswerOutcome.NOT_SENT)
        m.noteAnswer("auth:r1", null)
        m.noteAnswer("auth:r2", AnswerOutcome.NOT_SENT)
        runCurrent()
        assertEquals(emptyMap<String, AnswerOutcome>(), m.answerOutcomes.value)
        // A note for a request not listed then is not kept: it does not show when that request arrives.
        m.onEvent(event("connection.authenticate.pending", ask("r2"), at(2)))
        runCurrent()
        assertEquals(listOf("auth:r1", "auth:r2"), m.keys())
        assertEquals(emptyMap<String, AnswerOutcome>(), m.answerOutcomes.value)
    }

    @Test
    fun aLockTheHoldAndASignOutDropEveryOutcome() = runTest {
        for (clear in listOf<(SocialManager) -> Unit>({ it.forgetOpenVault() }, { it.forgetPending() }, { it.clear() })) {
            val m = manager()
            m.onEvent(event("connection.authenticate.pending", ask("r1"), at(1)))
            runCurrent()
            m.noteAnswer("auth:r1", AnswerOutcome.NOT_ACCEPTED)
            runCurrent()
            assertEquals(1, m.answerOutcomes.value.size)
            clear(m)
            // The request comes back (read again after the unlock or the check): nothing of before is said.
            m.onEvent(event("connection.authenticate.pending", ask("r1"), at(2)))
            runCurrent()
            assertEquals(emptyMap<String, AnswerOutcome>(), m.answerOutcomes.value)
        }
    }

    private fun device(id: String, replaces: String? = null) = Approval.DeviceRequest(
        "approval.pending", id, "Agent", "agent", "item.run", base, base.plusSeconds(300), deviceId = "a1", replaces = replaces,
    )

    @Test
    fun aReferredRequestSaysAskedAgainUntilAnAnswerHereIsNoted() {
        val referred = device("h2", replaces = "h1")
        val plain = device("h3")
        val self = device("h4", replaces = "h4")
        val list = listOf(referred, plain, self)
        assertEquals(mapOf(referred.key to AnswerOutcome.ASKED_AGAIN), AnswerOutcomes.shown(emptyMap(), list))
        assertEquals(
            mapOf(referred.key to AnswerOutcome.NOT_SENT, plain.key to AnswerOutcome.NOT_ACCEPTED),
            AnswerOutcomes.shown(mapOf(referred.key to AnswerOutcome.NOT_SENT, plain.key to AnswerOutcome.NOT_ACCEPTED, "x" to AnswerOutcome.NOT_SENT), list),
        )
    }

    @Test
    fun theFailuresWhereTheAnswerMayNotHaveReachedTheVaultSayNotSent() {
        val unsent = setOf(
            FailureKind.NETWORK, FailureKind.NO_RESPONSE, FailureKind.VAULT_UNAVAILABLE, FailureKind.SERVICE_PAUSED,
            FailureKind.ROUTE_PENDING, FailureKind.UNAUTHORIZED, FailureKind.MANIFEST_UNAVAILABLE,
        )
        for (k in FailureKind.entries) {
            assertEquals(k.name, if (k in unsent) AnswerOutcome.NOT_SENT else AnswerOutcome.NOT_ACCEPTED, AnswerOutcome.of(k))
        }
        // A lock on its way held the answer back.
        assertEquals(AnswerOutcome.NOT_SENT, AnswerOutcome.of(FailureKind.OTHER, "lock_pending"))
        assertEquals(AnswerOutcome.NOT_ACCEPTED, AnswerOutcome.of(FailureKind.OTHER, "document_not_shown"))
    }

    /** (GC #20099) A connection request approved since (it waits for the other side) says nothing more on its row. */
    @Test
    fun aRequestThatNoLongerWaitsForADecisionSaysNothing() {
        val pending = Approval.ConnectionRequest("p1", "i1", "042817", false, "Morgan", null, base, null)
        val approved = pending.copy(state = RequestState.APPROVED)
        val noted = mapOf(pending.key to AnswerOutcome.NOT_SENT)
        assertEquals(noted, AnswerOutcomes.shown(noted, listOf(pending)))
        assertEquals(emptyMap<String, AnswerOutcome>(), AnswerOutcomes.shown(noted, listOf(approved)))
    }
}
