package com.vettid.core.calls

import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.ReceivedUpdate
import com.vettid.core.vault.UpdateWindow
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

/**
 * (C4, VAULT-MESSAGING 0.98.0 §10.10 "Changing a call") The call machine's updates: the ICE restart after a change of
 * network, one open offer at a time, the caller winning a glare, `busy` and a stale `seq`, the offerer's rollback at
 * its window's end, and the answerer setting its answer only after its vault's `{}`.
 */
@Suppress("LargeClass") // One class: every test shares the fakes and the helpers below.
@OptIn(ExperimentalCoroutinesApi::class)
class CallMachineUpdateTest {
    private val signalling = FakeSignalling()
    private val engines = FakeEngines()

    private fun TestScope.machine(timings: CallTimings = CallTimings()) = CallMachine(
        signalling, engines, backgroundScope, { T0.plusMillis(testScheduler.currentTime) }, { testScheduler.currentTime },
        timings,
    ).also { it.start() }

    private fun keys() = fourKeys(MediaSuite.AES_128_GCM, 5, 6)

    /** An outgoing form 2 call, active. */
    private fun TestScope.callerActive(m: CallMachine, formTwo: Boolean = true): FakeEngine {
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), formTwo) }
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.Answer(CALL_ID, "v=0\r\ns=answer\r\n", keys(), formTwo = formTwo))
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        assertEquals(CallPhase.ACTIVE, (m.state.value as CallState.Live).phase)
        return engine
    }

    /** An incoming form 2 call, answered here and active. */
    private fun TestScope.calleeActive(m: CallMachine): FakeEngine {
        signalling.deliver(
            SignalEvent.Offer(
                CALL_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true,
            ),
        )
        runCurrent()
        m.answer()
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        // The first frame decrypted: the answering device's hold ends (else its 20 s would end the call).
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        assertEquals(CallPhase.ACTIVE, (m.state.value as CallState.Live).phase)
        return engine
    }

    private fun update(role: String, seq: Int, media: String = CallWire.MEDIA_AUDIO, lasts: Long = 30) = SignalEvent.Update(
        ReceivedUpdate(
            CALL_ID, seq, role, media, "v=0\r\ns=peer\r\n",
            if (role == ReceivedUpdate.ROLE_OFFER) UpdateWindow(T0.plusSeconds(lasts), T0) else null,
        ),
    )

    private fun gate() = kotlinx.coroutines.channels.Channel<Unit>(1)

    private fun updatesSent() = signalling.sent.filter { it.startsWith("update") }

    @Test
    fun aChangeOfNetworkRestartsIceTwoSecondsAfterTheLastChange() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.networkChanged()
        runCurrent()
        advanceTimeBy(1_500)
        m.networkChanged() // a second change starts the 2 s again
        advanceTimeBy(1_999)
        assertEquals(emptyList<String>(), updatesSent())
        advanceTimeBy(2)
        assertEquals(listOf("updateOffer(1, audio)"), updatesSent())
        assertTrue("an ICE restart", "updateOffer(restart=true)" in engine.calls)

        // Answered: applied, and the next change goes with seq 2.
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        assertTrue(engine.calls.contains("updateAnswer"))
        assertFalse(engine.calls.contains("rollbackUpdate"))
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals("updateOffer(2, audio)", updatesSent().last())
    }

    @Test
    fun aFormOneCallOrNoCallIsNotUpdated() = runTest {
        val m = machine()
        m.networkChanged()
        advanceTimeBy(3_000)
        callerActive(m, formTwo = false)
        m.networkChanged()
        advanceTimeBy(3_000)
        assertEquals(emptyList<String>(), updatesSent())
    }

    @Test
    fun anUnansweredOfferIsRolledBackFiveSecondsAfterItsWindowAndALateAnswerAsksForARestoringOffer() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        // The window is 30 s by the vault's clock (exp - now), whatever this phone's clock says: 35 s here.
        advanceTimeBy(34_998)
        assertFalse(engine.calls.contains("rollbackUpdate"))
        advanceTimeBy(2)
        assertTrue(engine.calls.contains("rollbackUpdate"))
        // The answer to the offer rolled back arrives after all: a fresh offer restores the call's current state.
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        assertFalse("not applied", engine.calls.contains("updateAnswer"))
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun busyIsTriedAgainAfterThirtySecondsAndAStaleSeqCatchesUp() = runTest {
        val m = machine()
        val engine = callerActive(m)
        signalling.updateOfferResult = { seq ->
            if (seq == 1) throw VaultOpException("call.update", "busy") else UpdateWindow(T0.plusSeconds(30), T0)
        }
        m.networkChanged()
        advanceTimeBy(2_001)
        assertTrue("the refused offer is rolled back", engine.calls.contains("rollbackUpdate"))
        assertEquals(listOf("updateOffer(1, audio)"), updatesSent())
        signalling.updateOfferResult = { seq ->
            if (seq < 8) {
                throw VaultOpException("call.update", "bad_request", "", buildJsonObject { put("highest", 7) })
            }
            UpdateWindow(T0.plusSeconds(30), T0)
        }
        advanceTimeBy(29_999)
        assertEquals(1, updatesSent().size)
        advanceTimeBy(2)
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(1, audio)", "updateOffer(8, audio)"), updatesSent())
    }

    @Test
    fun theAnswererSetsItsAnswerOnlyAfterItsVaultAcceptedIt() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
        val i = engine.calls.indexOf("prepareUpdateAnswer")
        assertTrue(i >= 0 && engine.calls.indexOf("commitUpdateAnswer") > i)

        // Refused by its vault: rolled back, never set.
        signalling.updateAnswerResult = { throw VaultOpException("call.update", "not_found") }
        engine.calls.clear()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2))
        runCurrent()
        assertEquals(listOf("prepareUpdateAnswer", "rollbackUpdate"), engine.calls)

        // An offer not above the other side's highest is not answered again.
        engine.calls.clear()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2))
        runCurrent()
        assertEquals(emptyList<String>(), engine.calls)
    }

    @Test
    fun anAnswerUnansweredByItsWindowIsRolledBackAndOnlyALateAcceptanceAsksForARestoringOffer() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val gate = kotlinx.coroutines.channels.Channel<Unit>(1)
        signalling.updateAnswerGate = gate
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        assertEquals("the offer's own window", Duration.ofSeconds(30), signalling.answerWindows.single())
        advanceTimeBy(29_999)
        assertFalse(engine.calls.contains("rollbackUpdate"))
        advanceTimeBy(2)
        assertTrue("rolled back at the window's end", engine.calls.contains("rollbackUpdate"))
        // The resend gets the vault's {} after all: never set, and a fresh offer restores the call.
        gate.trySend(Unit)
        runCurrent()
        assertFalse(engine.calls.contains("commitUpdateAnswer"))
        assertEquals(listOf("updateAnswer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun anAnswerWithNoResponseAtAllIsRolledBackAndNothingMoreIsSent() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        signalling.updateAnswerResult = { throw java.io.IOException("no response") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        assertTrue(engine.calls.contains("rollbackUpdate"))
        assertFalse(engine.calls.contains("commitUpdateAnswer"))
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
    }

    @Test
    fun anOfferThatCannotBeAnsweredHereIsRolledBackAndOneNotEncryptedEndsTheCall() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        engine.onPrepareUpdateAnswer = { throw IllegalStateException("createAnswer") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        assertEquals(listOf("prepareUpdateAnswer", "rollbackUpdate"), engine.calls.takeLast(2))
        assertEquals("nothing sent", emptyList<String>(), updatesSent())

        engine.onPrepareUpdateAnswer = { throw MediaNotEncryptedException("a section outside the frame encryption") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2))
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, (m.state.value as CallState.Ended).reason)
    }

    @Test
    fun anAnswerOutsideTheFrameEncryptionEndsTheCall() = runTest {
        val m = machine()
        val engine = callerActive(m)
        engine.onUpdateAnswer = { throw MediaNotEncryptedException("a section outside the frame encryption") }
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, (m.state.value as CallState.Ended).reason)
    }

    @Test
    fun theRestartsCandidatesWaitUntilItsOfferIsAcceptedAndGoWithARefusal() = runTest {
        val m = machine()
        val engine = callerActive(m)
        val gate = kotlinx.coroutines.channels.Channel<Unit>(1)
        signalling.updateGate = gate
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.ice.clear()
        engine.emit(MediaEvent.LocalCandidate(candidate(7)))
        advanceTimeBy(1_000)
        assertTrue("held while the offer is not accepted", signalling.ice.isEmpty())
        gate.trySend(Unit)
        advanceTimeBy(1_000)
        assertEquals(listOf(listOf(candidate(7))), signalling.ice)

        // A refused offer's candidates are never sent.
        signalling.ice.clear()
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        m.networkChanged()
        advanceTimeBy(2_001)
        engine.emit(MediaEvent.LocalCandidate(candidate(8)))
        advanceTimeBy(500)
        gate.trySend(Unit)
        advanceTimeBy(1_000)
        assertTrue(signalling.ice.isEmpty())
    }

    @Test
    fun anAnswerBeforeItsOffersAcceptanceCountsTheOffersSeq() = runTest {
        val m = machine()
        callerActive(m)
        val gate = kotlinx.coroutines.channels.Channel<Unit>(1)
        signalling.updateGate = gate
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        gate.trySend(Unit)
        runCurrent()
        signalling.updateGate = null
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun anAcceptanceJustBeforeTheWindowsEndIsStillSetOrRestored() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val answerGate = kotlinx.coroutines.channels.Channel<Unit>(1)
        val commitGate = kotlinx.coroutines.channels.Channel<Unit>(1)
        signalling.updateAnswerGate = answerGate
        engine.commitGate = commitGate
        engine.onCommitUpdateAnswer = { throw IllegalStateException("setLocalDescription") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        advanceTimeBy(29_000)
        answerGate.trySend(Unit) // the vault's {} just before the window's end
        runCurrent()
        advanceTimeBy(2_000) // the window passes while the answer is being set
        commitGate.trySend(Unit) // and setting it fails
        runCurrent()
        // The other side applied an answer this device could not set: a fresh offer restores the call.
        assertEquals(listOf("updateAnswer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun anAnswerBeforeTheVaultsResponseKeepsTheOfferWhateverTheVaultSaysAfter() = runTest {
        val m = machine()
        val engine = callerActive(m)
        val gate = kotlinx.coroutines.channels.Channel<Unit>(1)
        signalling.updateGate = gate
        signalling.updateOfferResult = { throw java.io.IOException("no response") }
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.ice.clear()
        val accept = kotlinx.coroutines.channels.Channel<Unit>(1)
        engine.acceptGate = accept // the answer is being applied when the vault's error comes
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        gate.trySend(Unit) // this device's vault never answered it
        runCurrent()
        accept.trySend(Unit)
        runCurrent()
        engine.emit(MediaEvent.LocalCandidate(candidate(9)))
        advanceTimeBy(1_000)
        assertFalse("not rolled back", engine.calls.contains("rollbackUpdate"))
        assertEquals(listOf(listOf(candidate(9))), signalling.ice)
        signalling.updateGate = null
        signalling.updateOfferResult = { UpdateWindow(T0.plusSeconds(30), T0) }
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals("updateOffer(2, audio)", updatesSent().last())
    }

    @Test
    fun afterBusyAChangeWaitsTheThirtySeconds() = runTest {
        val m = machine()
        callerActive(m)
        val gate = kotlinx.coroutines.channels.Channel<Unit>(1)
        signalling.updateGate = gate
        signalling.updateOfferResult = { throw VaultOpException("call.update", "busy") }
        m.networkChanged()
        advanceTimeBy(2_001)
        m.networkChanged() // owed while the first is out
        advanceTimeBy(2_001)
        gate.trySend(Unit)
        runCurrent()
        signalling.updateGate = null
        signalling.updateOfferResult = { UpdateWindow(T0.plusSeconds(30), T0) }
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals("nothing before the 30 s", listOf("updateOffer(1, audio)"), updatesSent())
        advanceTimeBy(30_000)
        assertEquals("one change after them", listOf("updateOffer(1, audio)", "updateOffer(1, audio)"), updatesSent())
    }

    @Test
    fun aHighestThatRaisesNothingIsNotTriedAgain() = runTest {
        val m = machine()
        callerActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        // seq 2 refused with a `highest` this device has reached already: not tried again (no loop).
        signalling.updateOfferResult = {
            throw VaultOpException("call.update", "bad_request", "", buildJsonObject { put("highest", 1) })
        }
        m.networkChanged()
        advanceTimeBy(60_000)
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun inAGlareTheCalleeYieldsAndSendsItsOwnChangeAfter() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(listOf("updateOffer(1, audio)"), updatesSent())
        // The caller's offer: the callee rolls its own back, answers the caller's, then offers again above both.
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        assertTrue(engine.calls.contains("rollbackUpdate"))
        assertEquals(listOf("updateOffer(1, audio)", "updateAnswer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun inAGlareTheCallerKeepsItsOfferAndAnswersTheCalleesOnlyIfItsOwnIsBusy() = runTest {
        val m = machine()
        val engine = callerActive(m)
        val gate = kotlinx.coroutines.channels.Channel<Unit>(1)
        signalling.updateGate = gate
        signalling.updateOfferResult = { seq ->
            if (seq == 1) throw VaultOpException("call.update", "busy")
            UpdateWindow(T0.plusSeconds(30), T0)
        }
        m.networkChanged()
        advanceTimeBy(2_001)
        // The callee's offer comes while the caller's own is out: set aside.
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        assertFalse(engine.calls.contains("prepareUpdateAnswer"))
        // A second change of network while the own offer is out: owed.
        m.networkChanged()
        advanceTimeBy(2_001)
        // The caller's own is refused busy (the callee's was first at the vault): the callee's is answered before
        // anything new is offered, and the rollback runs before the answer is made.
        gate.trySend(Unit)
        signalling.updateGate = null
        runCurrent()
        assertEquals("updateAnswer(1, audio)", updatesSent()[1])
        val rollback = engine.calls.indexOf("rollbackUpdate")
        assertTrue(rollback >= 0 && engine.calls.indexOf("prepareUpdateAnswer") > rollback)
        assertTrue(engine.calls.contains("commitUpdateAnswer"))
        // Then the owed change, above both: at once, since the other side's offer has been handled (GC #21468), not at the
        // end of the 30 s.
        assertEquals(listOf("updateOffer(1, audio)", "updateAnswer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun aGlareLostToAVideoOfferStillSendsTheOwedRestart() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(engine.calls.contains("rollbackUpdate"))
        // (C4) An engine without video answers the video offer audio (its section rejected), then its owed change goes.
        assertEquals(listOf("updateOffer(1, audio)", "updateAnswer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun anEngineWithoutVideoAnswersVideoAudio() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        // ("Media in an update") No video here: answered audio, its section rejected; nothing is asked of the member.
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
        assertTrue(engine.calls.contains("prepareUpdateAnswer"))

        // A video answer to this device's audio offer is not used.
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 2, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertFalse(engine.calls.contains("updateAnswer"))
        assertTrue(engine.calls.contains("rollbackUpdate"))
    }

    // --- the other side's offer is never dropped while its window is open ---

    @Test
    fun theCallerInItsOwnOffersGraceRollsBackThenAnswers() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        advanceTimeBy(31_000) // past its window (30 s), inside the 5 s grace
        assertFalse(engine.calls.contains("rollbackUpdate"))
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2))
        runCurrent()
        val rollback = engine.calls.indexOf("rollbackUpdate")
        assertTrue(rollback >= 0 && engine.calls.indexOf("prepareUpdateAnswer") > rollback)
        // Then its own change again, above both (GC #21354).
        assertEquals(listOf("updateOffer(1, audio)", "updateAnswer(2, audio)", "updateOffer(3, audio)"), updatesSent())
    }

    @Test
    fun theCallerApplyingTheCalleesAnswerAnswersTheCalleesOfferAfter() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        val accept = gate()
        engine.acceptGate = accept
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2))
        runCurrent()
        assertFalse("not while the answer is being applied", engine.calls.contains("prepareUpdateAnswer"))
        accept.trySend(Unit)
        runCurrent()
        assertFalse(engine.calls.contains("rollbackUpdate"))
        assertEquals(listOf("updateOffer(1, audio)", "updateAnswer(2, audio)"), updatesSent())
    }

    @Test
    fun theAnswererSettingItsAnswerAnswersTheNextOfferAfter() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val commit = gate()
        engine.commitGate = commit
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2))
        runCurrent()
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
        engine.commitGate = null
        commit.trySend(Unit)
        runCurrent()
        assertEquals(listOf("updateAnswer(1, audio)", "updateAnswer(2, audio)"), updatesSent())
    }

    @Test
    fun aSetAsideOfferIsAnsweredWhateverTheCallersOwnOfferComesTo() = runTest {
        for (outcome in listOf<() -> Nothing>(
            { throw java.io.IOException("no response") },
            { throw VaultOpException("call.update", "limit") },
            { throw VaultOpException("call.update", "not_found") },
        )) {
            val signalling = FakeSignalling()
            val engines = FakeEngines()
            val m = CallMachine(
                signalling, engines, backgroundScope, { T0.plusMillis(testScheduler.currentTime) }, { testScheduler.currentTime },
            ).also { it.start() }
            signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
            m.call("conn-1")
            runCurrent()
            signalling.deliver(SignalEvent.Answer(CALL_ID, "v=0\r\ns=answer\r\n", keys(), formTwo = true))
            runCurrent()
            engines.last.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
            runCurrent()
            val g = gate()
            signalling.updateGate = g
            signalling.updateOfferResult = { outcome() }
            m.networkChanged()
            advanceTimeBy(2_001)
            signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1)) // set aside: the caller's own is not accepted yet
            runCurrent()
            g.trySend(Unit)
            runCurrent()
            assertTrue(signalling.sent.toString(), "updateAnswer(1, audio)" in signalling.sent)
            m.hangUp()
            runCurrent()
        }
    }

    @Test
    fun anEqualSeqIsCaughtUpAfterTheOtherSidesOfferIsAnswered() = runTest {
        val m = machine()
        callerActive(m)
        val g = gate()
        signalling.updateGate = g
        signalling.updateOfferResult = { seq ->
            if (seq == 1) throw VaultOpException("call.update", "bad_request", "", buildJsonObject { put("highest", 1) })
            UpdateWindow(T0.plusSeconds(30), T0)
        }
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1)) // the callee's, the same seq, first at the vault
        runCurrent()
        signalling.updateGate = null
        g.trySend(Unit)
        runCurrent()
        assertEquals(listOf("updateOffer(1, audio)", "updateAnswer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    @Test
    fun anOfferWaitingPastItsWindowIsNotAnswered() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val commit = gate()
        engine.commitGate = commit
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        // The next one, with 10 s to answer, waits for the first's answer to be set.
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2, lasts = 10))
        runCurrent()
        advanceTimeBy(4_000)
        engine.commitGate = null
        commit.trySend(Unit)
        runCurrent()
        assertEquals("its window counted from receipt", Duration.ofSeconds(6), signalling.answerWindows.last())

        // One that waits past its window is let go, unanswered.
        val commit2 = gate()
        engine.commitGate = commit2
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 3))
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 4, lasts = 5))
        runCurrent()
        advanceTimeBy(6_000)
        engine.commitGate = null
        commit2.trySend(Unit)
        runCurrent()
        assertFalse("updateAnswer(4, audio)" in signalling.sent)
    }

    // --- the offerer restores what the other side applied ---

    @Test
    fun anAnswerTheOtherSideAppliedButThisDeviceCannotIsFollowedByARestoringOffer() = runTest {
        val m = machine()
        val engine = callerActive(m)
        engine.onUpdateAnswer = { throw IllegalStateException("setRemoteDescription") }
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        assertTrue(engine.calls.contains("rollbackUpdate"))
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(2, audio)"), updatesSent())

        // A video answer to the audio offer, likewise.
        engine.onUpdateAnswer = {}
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 2, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(2, audio)", "updateOffer(3, audio)"), updatesSent())
    }

    // --- what is not taken up ---

    @Test
    fun anAnswerAtAnotherSeqOrAnUpdateWhileRingingIsNotUsed() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 2))
        runCurrent()
        assertFalse(engine.calls.contains("updateAnswer"))
        m.hangUp()
        runCurrent()

        // Ringing: no update is taken up.
        m.dismiss()
        runCurrent()
        signalling.deliver(
            SignalEvent.Offer(
                OTHER_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true,
            ),
        )
        runCurrent()
        val before = signalling.sent.size
        val ringingUpdate = ReceivedUpdate(OTHER_ID, 1, ReceivedUpdate.ROLE_OFFER, "audio", "v=0\r\n", UpdateWindow(T0.plusSeconds(30), T0))
        signalling.deliver(SignalEvent.Update(ringingUpdate))
        runCurrent()
        assertEquals(CallPhase.INCOMING, (m.state.value as CallState.Live).phase)
        assertEquals(before, signalling.sent.size)
    }

    @Test
    fun anAcceptedOfferStartsTheCandidateCountAgain() = runTest {
        val m = machine(CallTimings(maxIceMessages = 2))
        val engine = callerActive(m)
        signalling.ice.clear()
        repeat(3) {
            engine.emit(MediaEvent.LocalCandidate(candidate(20 + it)))
            advanceTimeBy(2_000)
        }
        assertEquals("the cap reached", 2, signalling.ice.size)
        m.networkChanged()
        advanceTimeBy(2_001)
        engine.emit(MediaEvent.LocalCandidate(candidate(30)))
        advanceTimeBy(2_000)
        assertEquals("counted again from the accepted offer", 3, signalling.ice.size)
    }

    @Test
    fun aLateResendThatFailsAsksForNothing() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val g = gate()
        signalling.updateAnswerGate = g
        signalling.updateAnswerResult = { throw java.io.IOException("no response") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        advanceTimeBy(30_001)
        assertTrue(engine.calls.contains("rollbackUpdate"))
        g.trySend(Unit)
        runCurrent()
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
    }

    /** (C4, the lead's note GC #21537) The engine gets all four keys in the one hand-over, four distinct keys, then wiped. */
    @Test
    fun theEngineGetsFourDistinctKeysAtOnce() = runTest {
        val m = machine()
        val handed = MediaKeys(MediaSuite.AES_128_GCM, ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(32) { 3 }, ByteArray(32) { 4 })
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.Answer(CALL_ID, "v=0\r\ns=answer\r\n", handed))
        runCurrent()
        val e = engines.last
        val four = listOf(e.sendKey!!, e.receiveKey!!, e.sendVideoKey!!, e.receiveVideoKey!!)
        assertEquals(4, four.map { it.toList() }.toSet().size)
        assertEquals("one hand-over", 1, e.calls.count { it == "setKeys" })
        val wiped = listOf(handed.send, handed.receive, handed.sendVideo!!, handed.receiveVideo!!).all { k -> k.all { it == 0.toByte() } }
        assertTrue("wiped after", wiped)
    }

    /** (GC #21468) The machine's form 2 is the answer's: a call placed in form 2 and answered in form 1 is not updated. */
    @Test
    fun theFormIsTheAnswers() = runTest {
        val m = machine()
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.Answer(CALL_ID, "v=0\r\ns=answer\r\n", keys(), formTwo = false))
        runCurrent()
        engines.last.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        m.networkChanged()
        advanceTimeBy(3_000)
        assertEquals(emptyList<String>(), updatesSent())
    }

    /** (GC #21468) An offer that comes while the call first connects is held and answered once it is active. */
    @Test
    fun anOfferWhileTheCallFirstConnectsIsAnsweredOnceActive() = runTest {
        val m = machine()
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.Answer(CALL_ID, "v=0\r\ns=answer\r\n", keys(), formTwo = true))
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        assertEquals("not while connecting", emptyList<String>(), updatesSent())
        advanceTimeBy(5_000)
        engines.last.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
        assertEquals("its window counted from receipt", Duration.ofSeconds(25), signalling.answerWindows.single())
    }

    /** (GC #21468) One whose window ended before the call was active is not answered. */
    @Test
    fun anEarlyOfferPastItsWindowIsNotAnswered() = runTest {
        val m = machine()
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.Answer(CALL_ID, "v=0\r\ns=answer\r\n", keys(), formTwo = true))
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, lasts = 5))
        runCurrent()
        advanceTimeBy(6_000)
        engines.last.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        assertEquals(emptyList<String>(), updatesSent())
    }

    // --- (GC #21354) the rules the pair found untested, and the mutants that survived ---

    /** A refused offer's held candidates are dropped: a later candidate goes alone. */
    @Test
    fun aRefusedOffersCandidatesAreDroppedNotSentLater() = runTest {
        val m = machine()
        val engine = callerActive(m)
        val g = gate()
        signalling.updateGate = g
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.ice.clear()
        engine.emit(MediaEvent.LocalCandidate(candidate(8)))
        advanceTimeBy(500)
        g.trySend(Unit)
        runCurrent()
        engine.emit(MediaEvent.LocalCandidate(candidate(9)))
        advanceTimeBy(1_000)
        assertEquals(listOf(listOf(candidate(9))), signalling.ice)
    }

    /** A call that still rings is not updated on a change of network. */
    @Test
    fun aRingingCallIsNotUpdated() = runTest {
        val m = machine()
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
        m.call("conn-1")
        runCurrent()
        m.networkChanged()
        advanceTimeBy(3_000)
        assertEquals(emptyList<String>(), updatesSent())
    }

    /** The answerer's accepted answer starts the 256 count again too. */
    @Test
    fun theAnswerersAcceptedAnswerStartsTheCountAgain() = runTest {
        val m = machine(CallTimings(maxIceMessages = 2))
        val engine = calleeActive(m)
        signalling.ice.clear()
        repeat(3) {
            engine.emit(MediaEvent.LocalCandidate(candidate(40 + it)))
            advanceTimeBy(2_000)
        }
        assertEquals(2, signalling.ice.size)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        engine.emit(MediaEvent.LocalCandidate(candidate(50)))
        advanceTimeBy(2_000)
        assertEquals(3, signalling.ice.size)
    }

    /** No offer of this device's own while it answers the other side's: it goes after. */
    @Test
    fun noOwnOfferWhileAnswering() = runTest {
        val m = machine()
        calleeActive(m)
        val g = gate()
        signalling.updateAnswerGate = g
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
        g.trySend(Unit)
        runCurrent()
        assertEquals(listOf("updateAnswer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    /** No offer while the other side's offer waits (set aside by the caller): it is owed. */
    @Test
    fun noOwnOfferWhileThePeersOfferWaits() = runTest {
        val m = machine()
        callerActive(m)
        val g = gate()
        signalling.updateGate = g
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1)) // set aside
        runCurrent()
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(listOf("updateOffer(1, audio)"), updatesSent())
    }

    /** The callee's own offer not yet accepted by its vault is rolled back for the caller's, never set aside. */
    @Test
    fun theCalleesUnacceptedOfferIsRolledBackNotSetAside() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val g = gate()
        signalling.updateGate = g
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        assertTrue(engine.calls.contains("rollbackUpdate"))
        assertTrue("updateAnswer(1, audio)" in signalling.sent)
    }

    /** (GC #21354) The caller that rolls back its open offer for the other side's (in its grace) owes its own change. */
    @Test
    fun theCallerRolledBackInItsGraceSendsItsChangeAgain() = runTest {
        val m = machine()
        callerActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        advanceTimeBy(31_000)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2))
        runCurrent()
        assertEquals(listOf("updateOffer(1, audio)", "updateAnswer(2, audio)", "updateOffer(3, audio)"), updatesSent())
    }

    /** (GC #21354) The answer's window timer queued just before the vault's {}: stale, it clears nothing. */
    @Test
    fun aStaleAnswerWindowDoesNotUndoTheAnswer() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val g = gate()
        signalling.updateAnswerGate = g
        val commit = gate()
        engine.commitGate = commit
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, lasts = 2))
        runCurrent()
        // The {} and the window's end at the same instant: the {} is handled first, the window's message is stale.
        g.trySend(Unit)
        advanceTimeBy(2_001)
        engine.onCommitUpdateAnswer = { throw IllegalStateException("setLocalDescription") }
        commit.trySend(Unit)
        runCurrent()
        // The commit failed after the {}: a restoring offer follows (the answer was not undone by the stale window).
        assertEquals("updateOffer(2, audio)", updatesSent().last())
    }

    /** (GC #21795 item 2) A restart refused busy, then on a stale seq, is resent as a restart each time, until one applies. */
    @Test
    fun aResentRestartIsARestart() = runTest {
        val m = machine()
        val engine = callerActive(m)
        var attempt = 0
        signalling.updateOfferResult = {
            when (attempt++) {
                0 -> throw VaultOpException("call.update", "busy")
                1 -> throw VaultOpException("call.update", "bad_request", "", buildJsonObject { put("highest", 3) })
                else -> UpdateWindow(T0.plusSeconds(30), T0)
            }
        }
        m.networkChanged()
        advanceTimeBy(2_001)
        advanceTimeBy(30_001)
        advanceTimeBy(30_001)
        runCurrent()
        val offers = engine.calls.filter { it.startsWith("updateOffer(restart=") }
        assertEquals("sent ${updatesSent()}", 3, offers.size)
        assertTrue("every resend a restart: $offers", offers.all { it == "updateOffer(restart=true)" })
        // Answered and applied: the restart is done, and a later change is no restart.
        val seq = updatesSent().last().substringAfter("(").substringBefore(",").toInt()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, seq))
        runCurrent()
        engine.videoCapable = true // a change of the member's: an offer that is no restart
        m.setVideo(true)
        runCurrent()
        assertEquals("updateOffer(restart=false)", engine.calls.last { it.startsWith("updateOffer(restart=") })
    }

    /**
     * (GC #21795 item 5, T03) The window's message queued just behind the vault's {} that cancelled it (the order a real
     * dispatcher can make): stale, it does not undo the committed answer.
     */
    @Test
    fun aWindowMessageQueuedAfterItsCancelIsStale() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val g = gate()
        signalling.updateAnswerGate = g
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        val gen = checkNotNull(m.timerGenForTest("UPDATE_ANSWER_WINDOW")) { "no window while the answer is out" }
        g.trySend(Unit) // the vault's {}
        runCurrent()
        assertEquals("the {} cancelled the window", null, m.timerGenForTest("UPDATE_ANSWER_WINDOW"))
        m.queueTimerForTest("UPDATE_ANSWER_WINDOW", gen)
        runCurrent()
        assertFalse("the committed answer was undone", engine.calls.contains("rollbackUpdate"))
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
    }

    /** (GC #21795 item 5, Opus F6) An earlier window's message cannot expire a newer answer under way. */
    @Test
    fun anEarlierWindowCannotExpireANewerAnswer() = runTest {
        val m = machine()
        val engine = calleeActive(m)
        val g1 = gate()
        signalling.updateAnswerGate = g1
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1))
        runCurrent()
        val first = checkNotNull(m.timerGenForTest("UPDATE_ANSWER_WINDOW"))
        g1.trySend(Unit)
        runCurrent()
        val g = gate()
        signalling.updateAnswerGate = g
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2))
        runCurrent()
        val second = checkNotNull(m.timerGenForTest("UPDATE_ANSWER_WINDOW")) { "the newer answer's window" }
        assertTrue(second != first)
        m.queueTimerForTest("UPDATE_ANSWER_WINDOW", first)
        runCurrent()
        assertFalse("a newer answer expired by an earlier window", engine.calls.contains("rollbackUpdate"))
        g.trySend(Unit)
        runCurrent()
        assertEquals("updateAnswer(2, audio)", updatesSent().last())
        assertFalse(engine.calls.contains("rollbackUpdate"))
    }

    // --- (GC #21848 items 4 and 5) ---

    /** A second change of network while the first restart's offer is open: that offer's answer does not end the restart. */
    @Test
    fun aSecondNetworkChangeDuringARestartStillRestarts() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        m.networkChanged() // the restart's offer (seq 1) is still open
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1))
        runCurrent()
        val offers = engine.calls.filter { it.startsWith("updateOffer(restart=") }
        assertEquals(listOf("updateOffer(restart=true)", "updateOffer(restart=true)"), offers)
    }

    /** An own offer that was no restart, answered and applied, leaves a restart owed meanwhile owed. */
    @Test
    fun anAppliedNonRestartOfferLeavesTheRestartOwed() = runTest {
        val m = machine()
        val engine = callerActive(m)
        engine.videoCapable = true
        m.setVideo(true) // the member's change: no restart
        runCurrent()
        m.networkChanged()
        advanceTimeBy(2_001) // owed, waiting for the open offer
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        val offers = engine.calls.filter { it.startsWith("updateOffer(restart=") }
        assertEquals(listOf("updateOffer(restart=false)", "updateOffer(restart=true)"), offers)
    }

    /** This device's own offer breaking the SSRC or Sections rule ends the call as not encrypted, never retried. */
    @Test
    fun anOwnOfferBreakingTheRulesEndsTheCall() = runTest {
        val m = machine()
        val engine = callerActive(m)
        engine.onCreateUpdateOffer = { throw MediaNotEncryptedException("a video sender reuses an SSRC") }
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(CallEnd.NOT_ENCRYPTED, (m.state.value as CallState.Ended).reason)
        assertEquals(emptyList<String>(), updatesSent())
    }

    /** The signalling refusing this device's own offer as not secure (its SDP against its media) ends the call too. */
    @Test
    fun anOwnOfferRefusedAsNotSecureEndsTheCall() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw CallSecurityException("call: sdp") }
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(CallEnd.NOT_ENCRYPTED, (m.state.value as CallState.Ended).reason)
        // (VAULT-MESSAGING 0.100.26) The other side is told why.
        assertEquals("end($CALL_ID, not_encrypted)", signalling.sent.last { it.startsWith("end") })
    }
}

