package com.vettid.core.data.vault

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one-step release update (owner decision 2026-10-09): lock → unlock with the approval → moved → unlock again. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReleaseUpdateManagerTest {
    private fun rel(n: Long, status: String = "active") =
        ReleaseView(n, "%02d".format(n).repeat(48), status, null, "https://vettid.org/r/$n")

    private val offer = ReleaseUpdateOffer(rel(4, "deprecated"), rel(5))

    /** One unlock as the ops saw it. */
    private data class Call(val pin: String, val approve: Long?, val abandon: Boolean)

    private class Ops : ReleaseUpdateOps {
        val log = mutableListOf<String>()
        var guid = true

        val unlocks = mutableListOf<Call>()
        val results = ArrayDeque<UpdateStepResult>()
        var offer: ReleaseUpdateOffer? = null
        var due = false
        var lockFails: VaultFailure? = null
        var abandonable = true

        /** Unlocks that report `release_starting` through the API client's callback before answering. */
        var startingCallbacks = 0

        /** Runs right after such a report, while the unlock still waits. */
        var whileStarting: () -> Unit = {}

        override suspend fun offer() = offer

        /** The release the vault is on now (Rule 3: an offer counts only for it). */
        var release: Long? = 4

        override fun releaseNumber() = release

        override fun ownerCheckDue() = due

        var changeUnresolved = false

        override fun changeUnresolved() = changeUnresolved

        override suspend fun lock() {
            log += "lock"
            lockFails?.let { throw it }
        }

        /** What [pinGeneration] reads; [taken] records the reading each unlock's PIN came with. */
        var generation = 0
        val taken = mutableListOf<Int>()

        override fun pinGeneration() = generation

        override suspend fun unlock(pin: TakenPin, approve: ReleaseView?, abandon: Boolean, onStarting: (Long) -> Unit): UpdateStepResult {
            // As the vault manager: nothing is sent with a PIN taken before which PIN the vault expects moved.
            taken += pin.generation
            if (pin.generation != generation) {
                log += "refused"
                return UpdateStepResult.Failed(FailureKind.CREDENTIAL_UNSETTLED, ReleaseUpdateManager.CODE_PIN_TAKEN_BEFORE)
            }
            log += "unlock"
            unlocks += Call(pin.pin, approve?.number, abandon)
            if (startingCallbacks > 0) {
                startingCallbacks--
                onStarting(5)
                whileStarting()
            }
            return results.removeFirstOrNull() ?: UpdateStepResult.Opened
        }

        override fun canAbandon() = abandonable

        /** The stored marker of an unconfirmed move (ANDROID-PLAN 0.1.54). */
        var marker: MoveUnconfirmed? = null

        override fun moveMarker() = marker
    }

    private fun TestScope.manager(ops: Ops, realtimeMs: () -> Long = { REALTIME_MS }) =
        ReleaseUpdateManager(backgroundScope, ops, userGuidUsable = { ops.guid }, realtimeMs = realtimeMs)

    @Test
    fun lockThenApproveThenMovedThenReopenWithTheSamePin() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        assertTrue(m.start("246813", offer))
        runCurrent()
        assertEquals(listOf("lock", "unlock", "unlock"), ops.log)
        assertEquals(listOf(Call("246813", 5, false), Call("246813", null, false)), ops.unlocks)
        val p = m.progress.value!!
        assertEquals(UpdateStep.DONE, p.step)
        assertTrue(p.vaultOpen)
        assertNull(m.offer.value)
        m.finish()
        assertNull(m.progress.value)
    }

    @Test
    fun withoutAUsableUserGuidNothingIsLockedOrSent() = runTest {
        val ops = Ops()
        ops.guid = false
        ops.results += UpdateStepResult.Moved
        val m = manager(ops)
        assertTrue(m.start("246813", offer))
        runCurrent()
        assertEquals(emptyList<String>(), ops.log)
        val p = m.progress.value!!
        assertEquals(UpdateStep.FAILED, p.step)
        assertEquals(FailureKind.NOT_SUPPORTED, p.failure)
        assertEquals(UnlockAttempt.CODE_NO_USER_GUID, p.failureCode)
        assertTrue("the vault is still open", p.vaultOpen)
        // Try again with the vault open: still nothing locked or sent.
        m.retry("246813", null)
        runCurrent()
        assertEquals(emptyList<String>(), ops.log)
        assertEquals(UnlockAttempt.CODE_NO_USER_GUID, m.progress.value!!.failureCode)
    }

    @Test
    fun aRetryWithTheVaultOpenChecksTheUserGuidBeforeItsLock() = runTest {
        val ops = Ops()
        ops.lockFails = VaultFailure(FailureKind.NETWORK)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals(UpdateStep.FAILED, m.progress.value!!.step)
        ops.log.clear()
        ops.lockFails = null
        ops.guid = false
        m.retry("246813", null)
        runCurrent()
        assertEquals(emptyList<String>(), ops.log)
        assertEquals(UnlockAttempt.CODE_NO_USER_GUID, m.progress.value!!.failureCode)
    }

    @Test
    fun theApprovalIsSentOnlyOnceAndOnlyForTheOfferedRelease() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Moved // routed to the old release again: it reports the move once more
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals(1, ops.unlocks.count { it.approve != null })
        assertEquals(5L, ops.unlocks.first().approve)
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
    }

    @Test
    fun nothingTouchesTheVaultWithoutStart() = runTest {
        val ops = Ops()
        ops.offer = offer
        val m = manager(ops)
        m.refreshOffer()
        m.retry("246813")
        m.abandon("246813")
        m.finish()
        runCurrent()
        assertEquals(offer, m.offer.value)
        assertTrue(ops.log.isEmpty())
    }

    /** A PIN the vault would refuse (§11.3: 6 to 32 digits) starts nothing: the open vault is not locked for it. */
    @Test
    fun aMalformedPinNeitherLocksNorUnlocks() = runTest {
        val ops = Ops()
        val m = manager(ops)
        for (pin in listOf("", "24681", "2468a1", "1".repeat(33))) {
            assertFalse(pin, m.start(pin, offer))
        }
        runCurrent()
        assertNull(m.progress.value)
        assertTrue("nothing locked or sent: ${ops.log}", ops.log.isEmpty() && ops.unlocks.isEmpty())
        assertTrue(m.start("246813", offer))
    }

    @Test
    fun theOwnerCheckComesFirst() = runTest {
        val ops = Ops()
        ops.due = true
        val m = manager(ops)
        assertFalse(m.start("246813", offer))
        runCurrent()
        assertNull(m.progress.value)
        assertTrue(ops.log.isEmpty())
    }

    @Test
    fun releaseStartingIsWaitedForAndTriedAgain() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.VAULT_UNAVAILABLE, ReleaseUpdateManager.CODE_RELEASE_STARTING, 30)
        ops.results += UpdateStepResult.Failed(FailureKind.VAULT_UNAVAILABLE, ReleaseUpdateManager.CODE_RELEASE_STARTING, 30)
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals(UpdateStep.REOPENING, m.progress.value!!.step)
        assertTrue(m.progress.value!!.starting)
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(UpdateStep.REOPENING, m.progress.value!!.step)
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
        assertFalse(m.progress.value!!.starting)
        assertEquals(4, ops.unlocks.size)
    }

    @Test
    fun startingReportedByTheApiClientShowsWhileItWaits() = runTest {
        val ops = Ops()
        ops.startingCallbacks = 1
        ops.results += UpdateStepResult.Moved
        val m = manager(ops)
        var seen: UpdateProgress? = null
        ops.whileStarting = { seen = m.progress.value }
        m.start("246813", offer)
        runCurrent()
        assertTrue(seen!!.starting)
        assertEquals(UpdateStep.APPROVING, seen!!.step)
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
        assertFalse(m.progress.value!!.starting)
    }

    @Test
    fun aReleaseThatNeverStartsIsAFailureNotAnEndlessWait() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        repeat(ReleaseUpdateManager.MAX_START_RETRIES + 1) {
            ops.results += UpdateStepResult.Failed(FailureKind.VAULT_UNAVAILABLE, ReleaseUpdateManager.CODE_RELEASE_STARTING, 10)
        }
        val m = manager(ops)
        m.start("246813", offer)
        // backgroundScope work does not count for advanceUntilIdle: move the clock past every wait.
        advanceTimeBy(10 * 60_000L)
        runCurrent()
        val p = m.progress.value!!
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, p.step)
        assertEquals(ReleaseUpdateManager.CODE_RELEASE_STARTING, p.failureCode)
        assertTrue(p.canAbandon)
    }

    @Test
    fun eachRefusalLeavesTheVaultOpenOnItsRelease() = runTest {
        for (code in listOf("target", "downgrade", "approval", "seal_key", "pending", "write")) {
            val ops = Ops()
            ops.results += UpdateStepResult.Refused(code)
            val m = manager(ops)
            m.start("246813", offer)
            runCurrent()
            val p = m.progress.value!!
            assertEquals(code, UpdateStep.REFUSED, p.step)
            assertEquals(code, p.refusal)
            assertTrue(p.vaultOpen)
            // The refusing unlock opened the vault; nothing more is sent.
            assertEquals(listOf("lock", "unlock"), ops.log)
            assertEquals(offer, ReleaseUpdateOffer(p.from, p.to))
        }
    }

    @Test
    fun aWrongPinLeavesTheVaultLockedAndTheNextPinApprovesAgain() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.BadPin(0)
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        m.start("111111", offer)
        runCurrent()
        assertEquals(UpdateStep.BAD_PIN, m.progress.value!!.step)
        assertEquals(FailureKind.BAD_PIN, m.progress.value!!.failure)
        assertFalse(m.progress.value!!.vaultOpen)
        m.retry("246813")
        runCurrent()
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
        assertEquals(listOf(Call("111111", 5, false), Call("246813", 5, false), Call("246813", null, false)), ops.unlocks)
        // Locked once only: the wrong PIN left it locked.
        assertEquals(1, ops.log.count { it == "lock" })
    }

    @Test
    fun theEnclaveBackoffIsReported() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Backoff(90)
        val m = manager(ops)
        m.start("111111", offer)
        runCurrent()
        val p = m.progress.value!!
        assertEquals(UpdateStep.BAD_PIN, p.step)
        assertEquals(FailureKind.BACKOFF, p.failure)
        assertEquals(90L, p.waitSeconds)
    }

    @Test
    fun aLockThatFailsChangesNothing() = runTest {
        val ops = Ops()
        ops.lockFails = VaultFailure(FailureKind.NETWORK)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        val p = m.progress.value!!
        assertEquals(UpdateStep.FAILED, p.step)
        assertTrue(p.vaultOpen)
        assertTrue(ops.unlocks.isEmpty())
        m.finish()
        assertEquals(offer, ReleaseUpdateOffer(p.from, p.to))
    }

    @Test
    fun aFailureBeforeTheMoveIsTriedAgainWithTheApproval() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Failed(FailureKind.NETWORK, null)
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals(UpdateStep.FAILED, m.progress.value!!.step)
        assertFalse(m.progress.value!!.vaultOpen)
        m.retry("246813")
        runCurrent()
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
        assertEquals(listOf(5L, 5L, null), ops.unlocks.map { it.approve })
    }

    /**
     * (Owner a, #28178, as the unlock screen) A `retry` keeps its relay's wait, as advice: never the backoff's hold
     * ([UpdateProgress.waitSeconds]); a new attempt drops it, and no other failure carries one.
     */
    @Test
    fun aRetryBeforeTheMoveKeepsItsWaitAsAdvice() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 90)
        ops.results += UpdateStepResult.Failed(FailureKind.NETWORK, null, 90)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        var p = m.progress.value!!
        assertEquals(UpdateStep.FAILED, p.step)
        assertEquals(FailureKind.RETRY, p.failure)
        assertEquals("the wait's end, from the refusal", REALTIME_MS + 90_000, p.retryUntilMs)
        assertEquals("the advice became a hold", 0L, p.waitSeconds)
        m.retry("246813")
        runCurrent()
        p = m.progress.value!!
        assertEquals(FailureKind.NETWORK, p.failure)
        assertEquals("another failure carried a wait", 0L, p.retryUntilMs)
    }

    /**
     * Each `retry` refusal gets its own end, read on the clock when it comes: never one kept from the refusal before, and
     * never the later of the two (the second wait is shorter, so its end comes first).
     */
    @Test
    fun eachRetryRefusalGetsAFreshEnd() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 90)
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 30)
        var now = REALTIME_MS
        val m = manager(ops) { now }
        m.start("246813", offer)
        runCurrent()
        val first = m.progress.value!!.retryUntilMs
        assertEquals(REALTIME_MS + 90_000, first)
        now += 40_000
        m.retry("246813")
        runCurrent()
        val p = m.progress.value!!
        assertEquals(UpdateStep.FAILED, p.step)
        assertEquals(FailureKind.RETRY, p.failure)
        assertEquals("the second refusal kept the first one's end", REALTIME_MS + 40_000 + 30_000, p.retryUntilMs)
    }

    /**
     * On the new release, a wrong PIN's and a backoff's seconds are the PIN step's hold (waitSeconds), never advice: each
     * ends with retryUntilMs at 0 (a `retry` refusal's advice comes first, as context).
     */
    @Test
    fun aWrongPinOrABackoffOnTheNewReleaseCarriesNoAdvice() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 90)
        ops.results += UpdateStepResult.BadPin(30)
        ops.results += UpdateStepResult.Backoff(60)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals("setup: the refusal's advice", REALTIME_MS + 90_000, m.progress.value!!.retryUntilMs)
        for ((kind, hold) in listOf(FailureKind.BAD_PIN to 30L, FailureKind.BACKOFF to 60L)) {
            m.retry("246813")
            runCurrent()
            val p = m.progress.value!!
            assertEquals(kind.name, UpdateStep.NEW_RELEASE_FAILED, p.step)
            assertEquals(kind.name, kind, p.failure)
            assertEquals(kind.name, hold, p.waitSeconds)
            assertEquals("${kind.name} carried a wait as advice", 0L, p.retryUntilMs)
        }
    }

    @Test
    fun aRetryOnTheNewReleaseKeepsItsWaitAtMostAnHour() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.RETRY, "retry", 7200)
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        val p = m.progress.value!!
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, p.step)
        assertEquals(REALTIME_MS + 3_600_000, p.retryUntilMs)
        assertEquals(0L, p.waitSeconds)
        m.retry("246813")
        runCurrent()
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
        assertEquals(0L, m.progress.value!!.retryUntilMs)
    }

    @Test
    fun aNewReleaseThatDoesNotOpenOffersTheWayBack() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.NO_RESPONSE, null)
        ops.results += UpdateStepResult.Abandoned
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        val p = m.progress.value!!
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, p.step)
        assertTrue(p.canAbandon)
        m.abandon("246813")
        runCurrent()
        assertEquals(UpdateStep.ABANDONED, m.progress.value!!.step)
        assertTrue(m.progress.value!!.vaultOpen)
        assertEquals(Call("246813", null, true), ops.unlocks.last())
    }

    /** The way back takes the same 6 to 32 digits (§11.3): five send nothing; six go back. */
    @Test
    fun theWayBackSendsNoMalformedPin() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.NO_RESPONSE, null)
        ops.results += UpdateStepResult.Abandoned
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, m.progress.value!!.step)
        val sent = ops.unlocks.size
        val logged = ops.log.size
        m.abandon("24681")
        runCurrent()
        assertEquals("nothing sent", sent, ops.unlocks.size)
        assertEquals("nothing locked", logged, ops.log.size)
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, m.progress.value!!.step)
        m.abandon("246813")
        runCurrent()
        assertEquals(UpdateStep.ABANDONED, m.progress.value!!.step)
    }

    /** A retry takes the same 6 to 32 digits (§11.3): five neither lock nor send; six lock again. */
    @Test
    fun aRetrySendsNoMalformedPin() = runTest {
        val ops = Ops()
        ops.lockFails = VaultFailure(FailureKind.NETWORK)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals(UpdateStep.FAILED, m.progress.value!!.step)
        ops.log.clear()
        ops.lockFails = null
        m.retry("24681", null)
        runCurrent()
        assertEquals("nothing locked or sent", emptyList<String>(), ops.log)
        m.retry("246813", null)
        runCurrent()
        assertTrue("locked again: ${ops.log}", ops.log.isNotEmpty())
    }

    @Test
    fun noWayBackOnceTheMoveCannotBeAbandoned() = runTest {
        val ops = Ops()
        ops.abandonable = false
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.NO_RESPONSE, null)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertFalse(m.progress.value!!.canAbandon)
        m.abandon("246813")
        runCurrent()
        assertEquals(2, ops.unlocks.size)
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, m.progress.value!!.step)
    }

    @Test
    fun theNewReleaseIsTriedAgainWithoutAnApproval() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.NO_RESPONSE, null)
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        m.retry("246813")
        runCurrent()
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
        assertEquals(listOf(5L, null, null), ops.unlocks.map { it.approve })
    }

    @Test
    fun aSecondStartWhileOneRunsIsRefused() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        val m = manager(ops)
        assertTrue(m.start("246813", offer))
        assertFalse(m.start("246813", offer))
        runCurrent()
        assertEquals(1, ops.log.count { it == "lock" })
    }

    @Test
    fun anOpenWithoutUpdateMemberIsNotTakenForAMove() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Opened
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        assertEquals(UpdateStep.REFUSED, m.progress.value!!.step)
        assertEquals(ReleaseUpdateManager.CODE_NOT_MOVED, m.progress.value!!.refusal)
    }

    @Test
    fun aFailedRefreshKeepsTheLastOffer() = runTest {
        val ops = object : ReleaseUpdateOps by Ops() {
            var calls = 0

            override suspend fun offer(): ReleaseUpdateOffer? = if (calls++ == 0) offer else throw VaultFailure(FailureKind.NETWORK)
        }
        val m = ReleaseUpdateManager(backgroundScope, ops, userGuidUsable = { true })
        m.refreshOffer()
        m.refreshOffer()
        assertEquals(offer, m.offer.value)
    }

    /**
     * VAULT-MESSAGING 0.44.0 §11.14.9 (H1): while a PIN or password change is undecided the update sends nothing: it
     * does not start, and a retry or a return to the previous release is held with "still checking". Its lock and
     * unlock would send a PIN that may be the wrong one of two.
     */
    @Test
    fun noUpdateStepIsSentWhileAChangeIsUnresolved() = runTest {
        val ops = Ops()
        ops.changeUnresolved = true
        val m = manager(ops)
        assertTrue(m.changeUnresolved())
        assertFalse(m.start("246813", offer))
        runCurrent()
        assertTrue(ops.log.isEmpty())
        // A failed update (the PIN step) and a new release that did not open: held too.
        ops.changeUnresolved = false
        ops.results += UpdateStepResult.BadPin(0)
        assertTrue(m.start("246813", offer))
        runCurrent()
        assertEquals(UpdateStep.BAD_PIN, m.progress.value!!.step)
        val sent = ops.log.size
        ops.changeUnresolved = true
        m.retry("135791")
        runCurrent()
        assertEquals("nothing sent", sent, ops.log.size)
        assertEquals(FailureKind.CHANGE_UNRESOLVED, m.progress.value!!.failure)
        assertEquals(UpdateStep.BAD_PIN, m.progress.value!!.step)
        ops.changeUnresolved = false
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.NETWORK, null)
        m.retry("135791")
        runCurrent()
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, m.progress.value!!.step)
        val sent2 = ops.log.size
        ops.changeUnresolved = true
        m.abandon("135791")
        m.retry("135791")
        runCurrent()
        assertEquals(sent2, ops.log.size)
        assertEquals(FailureKind.CHANGE_UNRESOLVED, m.progress.value!!.failure)
    }

    // --- (VAULT-MESSAGING §11.14.9 step 2; chosen) a PIN taken before which PIN the vault expects moved ---

    /**
     * A PIN change (or anything that moves which PIN the vault expects) while the member typed: the approval's unlock
     * sends nothing, the step fails with the "earlier request" text and `pin_taken_before_change`, and the PIN typed again
     * with a fresh reading goes as usual.
     */
    @Test
    fun aPinTakenBeforeAChangeSendsNothingAndIsAskedAgain() = runTest {
        val ops = Ops()
        val m = manager(ops)
        val reading = m.pinGeneration
        ops.generation++ // a PIN change began while the PIN was typed
        assertTrue(m.start("246813", offer, reading))
        runCurrent()
        assertTrue("refused before the lock: nothing locked, nothing sent", ops.log.isEmpty())
        assertTrue(ops.taken.isEmpty())
        val p = m.progress.value!!
        assertEquals(UpdateStep.FAILED, p.step)
        assertEquals(FailureKind.CREDENTIAL_UNSETTLED, p.failure)
        assertEquals(ReleaseUpdateManager.CODE_PIN_TAKEN_BEFORE, p.failureCode)
        assertTrue("the vault is as it was", p.vaultOpen)
        assertTrue(p.waiting)
        // "Try again" with the same old reading: refused again before the lock.
        m.retry("246813", reading)
        runCurrent()
        assertTrue(ops.log.isEmpty())
        m.retry("135791", m.pinGeneration)
        runCurrent()
        assertEquals(listOf("lock", "unlock"), ops.log)
        assertEquals(listOf(Call("135791", 5, false)), ops.unlocks)
        assertEquals(listOf(1), ops.taken)
    }

    /** The reopen after `moved` goes with the approval's reading: a change decided in between stops it too. */
    @Test
    fun theReopenAfterAMoveChecksTheSameReading() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        val m = manager(ops)
        ops.whileStarting = { ops.generation++ }
        ops.startingCallbacks = 1 // the approval's unlock: a change decided while it is on its way
        assertTrue(m.start("246813", offer, m.pinGeneration))
        runCurrent()
        assertEquals(listOf("lock", "unlock", "refused"), ops.log)
        val p = m.progress.value!!
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, p.step)
        assertEquals(ReleaseUpdateManager.CODE_PIN_TAKEN_BEFORE, p.failureCode)
        // Typed again: the reopen goes, and so does the way back.
        ops.results += UpdateStepResult.Opened
        m.retry("246813", m.pinGeneration)
        runCurrent()
        assertEquals(UpdateStep.DONE, m.progress.value!!.step)
    }

    /** Without a reading from the keypad, the PIN's generation is read as it is handed over. */
    @Test
    fun withoutAReadingThePinIsTakenAtHandover() = runTest {
        val ops = Ops()
        ops.generation = 7
        val m = manager(ops)
        assertTrue(m.start("246813", offer))
        runCurrent()
        assertEquals(listOf(7), ops.taken)
        assertEquals(UpdateStep.REFUSED, m.progress.value!!.step)
    }

    /** "Return to release N" with a PIN taken before a change sends nothing either. */
    @Test
    fun anAbandonWithAPinTakenBeforeAChangeSendsNothing() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.NETWORK, null)
        val m = manager(ops)
        assertTrue(m.start("246813", offer, m.pinGeneration))
        runCurrent()
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, m.progress.value!!.step)
        val reading = m.pinGeneration
        ops.generation++
        m.abandon("246813", reading)
        runCurrent()
        assertEquals("refused", ops.log.last())
        assertTrue(ops.unlocks.none { it.abandon })
        assertEquals(ReleaseUpdateManager.CODE_PIN_TAKEN_BEFORE, m.progress.value!!.failureCode)
    }

    // --- ANDROID-PLAN 0.1.54 "The way back to release N after leaving or a restart" ---

    private val failedMarker = MoveUnconfirmed(4, rel(4).pcr0, 5, rel(5).pcr0, failed = true)

    @Test
    fun theUnlockScreensReturnRunsTheWayBackFromTheMarkerAndRecordsN() = runTest {
        val ops = Ops()
        ops.marker = failedMarker
        ops.results += UpdateStepResult.Abandoned
        val m = manager(ops)
        assertTrue(m.returnToPrevious("246813"))
        runCurrent()
        assertEquals(listOf(Call("246813", null, true)), ops.unlocks)
        val p = m.progress.value!!
        assertEquals(UpdateStep.ABANDONED, p.step)
        assertEquals(4L, p.from.number)
        assertEquals(5L, p.to.number)
        assertTrue(p.vaultOpen)
        assertFalse(p.canAbandon)
    }

    @Test
    fun noWayBackWithoutAFailedMarkerOrWhileAnUpdateIsShown() = runTest {
        val ops = Ops()
        val m = manager(ops)
        assertFalse(m.returnToPrevious("246813")) // no marker
        ops.marker = failedMarker.copy(failed = false)
        assertFalse(m.returnToPrevious("246813")) // before `failed`: the unlock screen unlocks as usual
        ops.marker = failedMarker
        assertFalse(m.returnToPrevious("")) // no PIN
        assertFalse(m.returnToPrevious("24681")) // not a vault PIN (§11.3: 6 to 32 digits)
        assertNull("a malformed PIN shows no way back", m.progress.value)
        ops.abandonable = false
        assertFalse(m.returnToPrevious("246813"))
        ops.abandonable = true
        ops.results += UpdateStepResult.Failed(FailureKind.NO_RESPONSE, null)
        assertTrue(m.returnToPrevious("246813"))
        runCurrent()
        assertFalse(m.returnToPrevious("246813")) // its outcome is shown
        assertEquals(1, ops.unlocks.size)
        runCurrent()
        assertTrue(ops.unlocks.all { it.abandon && it.approve == null })
    }

    @Test
    fun theWayBackRefusedAsADowngradeIsBackOnN() = runTest {
        val ops = Ops()
        ops.marker = failedMarker
        ops.results += UpdateStepResult.Refused("downgrade")
        val m = manager(ops)
        m.returnToPrevious("246813")
        runCurrent()
        assertEquals(UpdateStep.ABANDONED, m.progress.value!!.step)
        assertTrue(m.progress.value!!.vaultOpen)
    }

    @Test
    fun theWayBackAnsweredWrongReleaseOr410EndsTheOfferWithItsText() = runTest {
        for ((r, code) in listOf(
            UpdateStepResult.Failed(FailureKind.OTHER, "wrong_release") to ReleaseUpdateManager.CODE_RETURN_CONFIRMED,
            UpdateStepResult.Failed(FailureKind.RELEASE_ENDED, "release_unavailable") to ReleaseUpdateManager.CODE_RETURN_UNAVAILABLE,
        )) {
            val ops = Ops()
            ops.marker = failedMarker
            ops.results += r
            val m = manager(ops)
            m.returnToPrevious("246813")
            ops.abandonable = false // the vault manager cleared the marker with that answer
            runCurrent()
            val p = m.progress.value!!
            assertEquals(UpdateStep.NEW_RELEASE_FAILED, p.step)
            assertEquals(code, p.failureCode)
            assertFalse(p.canAbandon)
            assertFalse(p.vaultOpen)
        }
    }

    @Test
    fun theUpdateScreensWayBackAlsoTakesADowngradeAsBackOnN() = runTest {
        val ops = Ops()
        ops.results += UpdateStepResult.Moved
        ops.results += UpdateStepResult.Failed(FailureKind.ROUTE_PENDING, "route_pending")
        ops.results += UpdateStepResult.Refused("downgrade")
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        // Still routed to N after the retries (point 6): the neutral failure, with "Try again" and "Return to release N".
        val p = m.progress.value!!
        assertEquals(UpdateStep.NEW_RELEASE_FAILED, p.step)
        assertEquals(FailureKind.ROUTE_PENDING, p.failure)
        assertTrue(p.canAbandon)
        m.abandon("246813")
        runCurrent()
        assertEquals(UpdateStep.ABANDONED, m.progress.value!!.step)
    }

    @Test
    fun closeStopsTheStepAndShowsNothing() = runTest {
        val ops = Ops()
        ops.startingCallbacks = 1
        ops.results += UpdateStepResult.Failed(FailureKind.VAULT_UNAVAILABLE, ReleaseUpdateManager.CODE_RELEASE_STARTING, 30)
        val m = manager(ops)
        m.start("246813", offer)
        runCurrent()
        m.close()
        assertNull(m.progress.value)
        advanceTimeBy(120_000)
        runCurrent()
        assertNull(m.progress.value)
        assertEquals(1, ops.unlocks.size) // the wait for the starting release was stopped: nothing more sent
    }

    private companion object {
        /** The `elapsedRealtime` reading the manager's wait ends are taken from. */
        const val REALTIME_MS = 5_000_000L
    }
}
