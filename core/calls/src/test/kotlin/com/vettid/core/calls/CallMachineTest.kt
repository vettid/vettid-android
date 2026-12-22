package com.vettid.core.calls

import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.CallReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

@Suppress("LargeClass") // One class: every test shares the fakes and the helpers below.
@OptIn(ExperimentalCoroutinesApi::class)
class CallMachineTest {
    private val signalling = FakeSignalling()
    private val engines = FakeEngines()

    /** The vault's phase as the machine reads it live: false from a lock until the vault is open again. */
    private var open = true

    /** A machine as a fresh start makes one, with the vault open. */
    private fun TestScope.machine(
        s: CallSignalling = signalling,
        e: MediaEngineFactory = engines,
        config: MediaConfig = MediaConfig(),
        keepTapToRing: Boolean = false,
    ): CallMachine {
        open = true
        return CallMachine(
            s, e, backgroundScope, { T0.plusMillis(testScheduler.currentTime) }, { testScheduler.currentTime },
            config = { config }, vaultOpen = { open }, keepTapToRing = keepTapToRing,
        ).also { it.start() }
    }

    /** A lock as the app makes one: the phase first, then the machine is told. */
    private fun CallMachine.locking() {
        open = false
        vaultLocking()
    }

    private fun CallMachine.live() = state.value as CallState.Live

    private fun CallMachine.ended() = state.value as CallState.Ended

    private fun offer(callId: String = CALL_ID, connectionId: String = "conn-1", formTwo: Boolean = false) =
        SignalEvent.Offer(
            callId,
            connectionId,
            "v=0\r\ns=offer\r\n",
            T0.plusSeconds(45),
            Duration.ofSeconds(45),
            emptyList(),
            MediaSuite.AES_128_GCM,
            formTwo,
        )

    private fun answer() =
        SignalEvent.Answer(
            CALL_ID, "v=0\r\ns=answer\r\n",
            fourKeys(MediaSuite.AES_128_GCM, 5, 6),
        )

    /** An outgoing call up to the vault's answer to `call.start`. */
    private fun TestScope.placed(m: CallMachine) {
        m.call("conn-1")
        runCurrent()
        assertEquals(CallPhase.CALLING, m.live().phase)
    }

    /**
     * The last 20 outgoing calls' tap-to-ring times: each counted once, at its first ringing, or at its answer when no
     * ringing reached this phone first; the oldest dropped past 20.
     */
    @Test
    fun theLastOutgoingCallsTapToRingTimesAreKept() = runTest {
        val m = machine(keepTapToRing = true)
        // Answered with no ringing first: counted at the answer.
        placed(m)
        advanceTimeBy(500)
        signalling.deliver(answer())
        runCurrent()
        assertEquals(listOf(500L), m.tapToRing.value)
        m.hangUp()
        runCurrent()
        // Rung, then answered: counted once, at the ringing.
        for (i in 1..21) {
            placed(m)
            advanceTimeBy(i * 10L)
            signalling.deliver(SignalEvent.Ringing(CALL_ID))
            runCurrent()
            advanceTimeBy(1_000)
            signalling.deliver(answer())
            runCurrent()
            m.hangUp()
            runCurrent()
        }
        assertEquals("the last 20, oldest first", (2..21).map { it * 10L }, m.tapToRing.value)

        // An incoming call, rung and answered here, is not counted.
        signalling.deliver(offer("01JB2Z6V9K3M4N5P6Q7R8S9T70"))
        runCurrent()
        m.answer()
        runCurrent()
        assertEquals(CallDirection.INCOMING, m.live().direction)
        m.hangUp()
        runCurrent()
        assertEquals((2..21).map { it * 10L }, m.tapToRing.value)
    }

    /** Any other build than a call-test one records no tap-to-ring time (owner b, #18855). */
    @Test
    fun aMemberBuildKeepsNoTapToRingTimes() = runTest {
        val m = machine()
        placed(m)
        advanceTimeBy(300)
        signalling.deliver(SignalEvent.Ringing(CALL_ID))
        runCurrent()
        signalling.deliver(answer())
        runCurrent()
        assertEquals(emptyList<Long>(), m.tapToRing.value)
    }

    /** The call-test screen's ICE line: the servers the placed call was given, by scheme, with a TURN entry's credential flagged. */
    @Test
    fun aPlacedCallsServersAreSummarised() = runTest {
        val servers = listOf(
            CallWire.IceServer(listOf("stun:relay.example.test:3478")),
            CallWire.IceServer(listOf("turn:relay.example.test:3478"), "user", "credential"),
        )
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), servers) }
        val m = machine()
        assertNull("nothing before the call has servers", m.diagnostics.value.ice)
        m.call("conn-1")
        runCurrent()
        assertEquals("stun:1 turn:1+cred", m.diagnostics.value.ice)
    }

    /** An incoming call's servers show only once it is answered (the callee gathers nothing before); each call starts empty. */
    @Test
    fun anIncomingCallsServersShowOnceAnsweredAndEachCallStartsEmpty() = runTest {
        val m = machine()
        signalling.startResult = {
            PlacedCall(CALL_ID, T0.plusSeconds(45), listOf(CallWire.IceServer(listOf("turn:relay.example.test:3478"), "u", "c")))
        }
        m.call("conn-1")
        runCurrent()
        assertEquals("turn:1+cred", m.diagnostics.value.ice)
        m.hangUp()
        runCurrent()

        signalling.deliver(offer("01JB2Z6V9K3M4N5P6Q7R8S9T70"))
        runCurrent()
        assertEquals(CallPhase.INCOMING, m.live().phase)
        assertNull("a new call starts with nothing, and a ringing one has no servers yet", m.diagnostics.value.ice)
        m.answer()
        runCurrent()
        assertEquals("the offer's servers (none here)", "none", m.diagnostics.value.ice)
    }

    @Test
    fun anOutgoingCallFromTheTapToTheHangUp() = runTest {
        val m = machine()
        assertEquals(CallState.Idle, m.state.value)
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        assertEquals(CallState.Live("conn-1", CallDirection.OUTGOING, CallPhase.STARTING), m.state.value)
        assertEquals(listOf("start(conn-1, [1])"), signalling.sent)
        advanceTimeBy(120)
        signalling.startGate!!.send(Unit)
        runCurrent()
        val engine = engines.last
        assertEquals(CallState.Live("conn-1", CallDirection.OUTGOING, CallPhase.CALLING, CALL_ID), m.state.value)
        assertEquals(listOf("createOffer", "startGathering(0)"), engine.calls)
        assertEquals(120L, m.diagnostics.value.tapToPlacedMs)

        // The other phone rings.
        engine.emit(MediaEvent.LocalCandidate(candidate(1)))
        advanceTimeBy(300)
        signalling.deliver(SignalEvent.Ringing(CALL_ID))
        runCurrent()
        assertEquals(CallPhase.RINGING, m.live().phase)
        assertEquals(420L, m.diagnostics.value.tapToRingingMs)

        // Its candidates may come before its answer: kept, and given to the engine only after the answer's SDP.
        signalling.deliver(SignalEvent.Ice(CALL_ID, listOf(candidate(7))))
        runCurrent()
        assertTrue(engine.remote.isEmpty())
        val a = answer()
        signalling.deliver(a)
        runCurrent()
        assertEquals(CallPhase.CONNECTING, m.live().phase)
        // The keys before the answer's SDP: no frame is sent or played without them.
        assertEquals(listOf("createOffer", "startGathering(0)", "setKeys", "acceptAnswer", "addRemoteCandidates(1)"), engine.calls)
        assertTrue("the engine has the keys", engine.sendKey!!.all { it == 5.toByte() } && engine.receiveKey!!.all { it == 6.toByte() })
        val wiped = a.keys.send.all { it == 0.toByte() } && a.keys.receive.all { it == 0.toByte() }
        assertTrue("and nobody else: the arrays were wiped", wiped)
        signalling.deliver(SignalEvent.Ice(CALL_ID, listOf(candidate(8), candidate(9))))
        runCurrent()
        assertEquals(3, engine.remote.size)

        advanceTimeBy(700)
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        engine.emit(MediaEvent.Cryptor(MediaDirection.SEND, CryptorState.OK))
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        assertEquals(CallPhase.ACTIVE, m.live().phase)
        assertEquals(T0.plusMillis(1120), m.live().activeSince)
        assertEquals(700L, m.diagnostics.value.answerToMediaMs)

        m.setMuted(true)
        runCurrent()
        assertTrue(engine.micOff && m.live().muted)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(1L, m.diagnostics.value.media?.packetsSent)

        // A long call: neither the ring time nor the connect time ends it.
        advanceTimeBy(120_000)
        assertEquals(CallPhase.ACTIVE, m.live().phase)
        m.hangUp()
        runCurrent()
        assertEquals(CallState.Ended("conn-1", CallDirection.OUTGOING, CallEnd.HUNG_UP, CALL_ID, Duration.ofMillis(121_000)), m.state.value)
        assertEquals("end($CALL_ID, hangup)", signalling.sent.last())
        assertTrue(engine.closed)
        m.dismiss()
        runCurrent()
        assertEquals(CallState.Idle, m.state.value)
    }

    @Test
    fun localCandidatesAreSentInBatchesAndNeverFasterThanTheRelayTakesThem() = runTest {
        val m = machine()
        placed(m)
        val engine = engines.last
        repeat(20) { engine.emit(MediaEvent.LocalCandidate(candidate(it + 1))) }
        runCurrent()
        assertTrue("nothing yet: they wait to be sent together", signalling.ice.isEmpty())
        advanceTimeBy(201)
        assertEquals(listOf(16), signalling.ice.map { it.size })
        advanceTimeBy(299)
        assertEquals(1, signalling.ice.size)
        advanceTimeBy(2)
        assertEquals(listOf(16, 4), signalling.ice.map { it.size })
        assertEquals((1..20).map { candidate(it) }, signalling.ice.flatten())
        // Having an address, the gathering timeout does nothing.
        advanceTimeBy(10_000)
        assertEquals(CallPhase.CALLING, m.live().phase)
    }

    @Test
    fun aCallThatSendsTooManyCandidateMessagesStopsSendingThem() = runTest {
        val m = CallMachine(signalling, engines, backgroundScope, { T0 }, { 0L }, CallTimings(maxIceMessages = 2)).also { it.start() }
        m.call("conn-1")
        runCurrent()
        repeat(60) { engines.last.emit(MediaEvent.LocalCandidate(candidate(it % 200 + 1))) }
        advanceTimeBy(5_000)
        assertEquals(listOf(16, 16), signalling.ice.map { it.size })
    }

    @Test
    fun nobodyAnswersTheCallerSendsTheTimeout() = runTest {
        val m = machine()
        placed(m)
        engines.last.emit(MediaEvent.LocalCandidate(candidate(1)))
        signalling.deliver(SignalEvent.Ringing(CALL_ID))
        advanceTimeBy(44_999)
        assertEquals(CallPhase.RINGING, m.live().phase)
        advanceTimeBy(2)
        assertEquals(CallEnd.NO_ANSWER, m.ended().reason)
        assertEquals("end($CALL_ID, timeout)", signalling.sent.last())
        assertTrue(engines.last.closed)
        assertNull(m.ended().duration)
    }

    @Test
    fun theRingTimeStaysWithinBoundsWhateverTheClocksSay() = runTest {
        // The vault's clock is far behind this phone's: the offer looks expired already. Ring ten seconds anyway.
        signalling.startResult = { PlacedCall(CALL_ID, T0.minusSeconds(600), emptyList()) }
        val m = machine()
        placed(m)
        engines.last.emit(MediaEvent.LocalCandidate(candidate(1)))
        advanceTimeBy(9_999)
        assertEquals(CallPhase.CALLING, m.live().phase)
        advanceTimeBy(2)
        assertEquals(CallEnd.NO_ANSWER, m.ended().reason)
        m.dismiss()

        // And far ahead: never longer than a minute.
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(6_000), emptyList()) }
        m.call("conn-1")
        runCurrent()
        engines.last.emit(MediaEvent.LocalCandidate(candidate(1)))
        advanceTimeBy(59_999)
        assertEquals(CallPhase.CALLING, m.live().phase)
        advanceTimeBy(2)
        assertEquals(CallEnd.NO_ANSWER, m.ended().reason)
    }

    @Test
    fun theOtherSidesEndingsOfAnOutgoingCall() = runTest {
        val expected = mapOf(
            "decline" to CallEnd.DECLINED, "busy" to CallEnd.BUSY, "unavailable" to CallEnd.UNAVAILABLE,
            "failed" to CallEnd.FAILED, "hangup" to CallEnd.PEER_HUNG_UP, "timeout" to CallEnd.NO_ANSWER,
            // (VAULT-MESSAGING 0.100.26) Only the other side's not_encrypted says the call couldn't be encrypted.
            "not_encrypted" to CallEnd.NOT_ENCRYPTED,
        )
        val m = machine()
        for ((reason, end) in expected) {
            placed(m)
            signalling.sent.clear()
            signalling.deliver(SignalEvent.End(CALL_ID, reason))
            runCurrent()
            assertEquals(reason, end, m.ended().reason)
            assertTrue("nothing is sent back", signalling.sent.none { it.startsWith("end") })
            assertTrue(engines.last.closed)
        }
        // Another call's ending is not this call's.
        placed(m)
        signalling.deliver(SignalEvent.End("01JB2Z6V9K3M4N5P6Q7R8S9T51", "hangup"))
        runCurrent()
        assertEquals(CallPhase.CALLING, m.live().phase)
    }

    @Test
    fun theVaultsRefusalsOfCallStart() = runTest {
        val expected = mapOf(
            "busy" to CallEnd.OWN_VAULT_BUSY, "not_found" to CallEnd.UNAVAILABLE, "connection_unavailable" to CallEnd.UNAVAILABLE,
            "owner_check_required" to CallEnd.OWNER_CHECK_REQUIRED, "unsupported_type" to CallEnd.FAILED,
            "bad_request" to CallEnd.FAILED,
        )
        val m = machine()
        for ((code, end) in expected) {
            signalling.startResult = { throw CallRefusedException(code) }
            m.call("conn-1")
            runCurrent()
            assertEquals(code, end, m.ended().reason)
            assertNull(m.ended().callId)
            assertTrue(signalling.sent.none { it.startsWith("end") })
        }
        // The relay could not be reached, or the vault's answer did not verify.
        signalling.startResult = { throw java.io.IOException("relay") }
        m.call("conn-1")
        runCurrent()
        assertEquals(CallEnd.FAILED, m.ended().reason)
        signalling.startResult = { throw CallSecurityException("ice configuration") }
        m.call("conn-1")
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
    }

    @Test
    fun aCallHungUpBeforeTheVaultAnsweredIsEndedWhenItDoes() = runTest {
        val m = machine()
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        m.hangUp()
        runCurrent()
        assertEquals(CallEnd.HUNG_UP, m.ended().reason)
        assertTrue(engines.last.closed)
        assertTrue(signalling.sent.none { it.startsWith("end") })
        // The vault had taken the call: it is rung off there, or the other member's phone would ring for nobody.
        signalling.startGate!!.send(Unit)
        runCurrent()
        assertEquals("end($CALL_ID, hangup)", signalling.sent.last())
        assertEquals(CallEnd.HUNG_UP, m.ended().reason)
    }

    /** A start's call is wanted while it is the current call and the vault is open: not after a hang-up or a lock. */
    @Test
    fun aStartsCallIsWantedOnlyWhileCurrentAndOpen() = runTest {
        val m = machine()
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        val wanted = signalling.wanted!!
        assertTrue(wanted())
        m.hangUp()
        runCurrent()
        assertFalse("hung up", wanted())
        signalling.startGate!!.send(Unit)
        runCurrent()

        m.call("conn-1")
        runCurrent()
        val again = signalling.wanted!!
        assertTrue(again())
        assertFalse("the first call's is not the second's", wanted())
        // The vault is closing before the lock's hang-up is handled: already not wanted then.
        m.locking()
        assertFalse("locking, before the hang-up", again())
        runCurrent()
        assertFalse("locked", again())
        signalling.startGate!!.send(Unit)
        runCurrent()
    }

    /** A `call.start` out is counted from the step that sends it until its answer was handled (and its hang-up counted). */
    @Test
    fun aStartOutIsCountedUntilItsAnswerIsHandled() = runTest {
        val m = machine()
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        assertEquals(1, m.startsOut.value)
        m.locking()
        runCurrent()
        assertEquals(CallEnd.LOCKED, m.ended().reason)
        assertEquals("still out", 1, m.startsOut.value)
        signalling.startGate!!.send(Unit)
        runCurrent()
        assertEquals("end($CALL_ID, hangup)", signalling.sent.last())
        assertEquals(0, m.startsOut.value)
        assertEquals(0, m.pendingEnds.value)
    }

    /** What the machine's flows did, in order, seen in the very step each changed. */
    private fun TestScope.flowLog(m: CallMachine): MutableList<String> {
        val log = mutableListOf<String>()
        backgroundScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { m.startsOut.collect { log += "starts=$it" } }
        backgroundScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { m.pendingEnds.collect { log += "ends=$it" } }
        backgroundScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) {
            m.state.collect { if (it is CallState.Ended) log += "ended" }
        }
        return log
    }

    /**
     * The start is counted in the loop step that lets it go: a lock queued right behind the offer finds it counted when
     * it ends the call, never a moment with the call ended and nothing counted.
     */
    @Test
    fun aStartIsCountedBeforeALockQueuedBehindItEndsTheCall() = runTest {
        val m = machine()
        val log = flowLog(m)
        val gate = Channel<Unit>(1)
        engines.onCreate = { (it as FakeEngine).offerGate = gate }
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        // The offer is made first; the lock's hang-up is posted by a task that runs after it, before the loop takes the
        // offer, so the loop finds it right behind the offer and handles both in one go (the start's own coroutine runs
        // later). The phase is still open when the loop takes the offer (a lock it reads only after this step): the start
        // goes, and is counted in that same step. With the phase already closed, no start would go at all.
        gate.trySend(Unit)
        launch { m.vaultLocking() }
        runCurrent()
        assertEquals(listOf("starts=0", "ends=0", "starts=1", "ended"), log)
        assertTrue(signalling.sent.any { it.startsWith("start") })
    }

    /** The hang-up the start's answer needs is counted before the start is done with: the lock never sees both at 0. */
    @Test
    fun theHangUpIsCountedBeforeTheStartIsDone() = runTest {
        val m = machine()
        val log = flowLog(m)
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        m.locking()
        runCurrent()
        log.clear()
        signalling.startGate!!.send(Unit)
        runCurrent()
        assertEquals(listOf("ends=1", "starts=0", "ends=0"), log)
    }

    /**
     * A call ended while its offer was being made sends no `call.start` at all. With the lock queued first, the lock
     * cancels the offer's making (the lane goes with the call) and the gate is never reached; with the offer made and
     * the lock queued right behind it (`lockFirst = false`), the loop's own check drops the offer.
     */
    @Test
    fun noStartForACallEndedWhileItsOfferWasMade() = runTest {
        for (lockFirst in listOf(true, false)) {
            val s = FakeSignalling()
            val e = FakeEngines()
            val m = machine(s, e)
            val gate = Channel<Unit>(1)
            e.onCreate = { (it as FakeEngine).offerGate = gate }
            m.call("conn-1")
            runCurrent()
            if (lockFirst) {
                // The lock is queued before the offer is: the loop takes it first, then drops the offer.
                m.locking()
                gate.trySend(Unit)
            } else {
                gate.trySend(Unit)
                m.locking()
            }
            runCurrent()
            assertEquals(CallEnd.LOCKED, m.ended().reason)
            assertTrue("lockFirst=$lockFirst", s.sent.none { it.startsWith("start") })
            assertEquals(0, m.startsOut.value)
        }
    }

    /** A start that fails or is refused is done with too: the count goes back to 0 and the call ends as before. */
    @Test
    fun aFailedOrRefusedStartIsDoneWith() = runTest {
        val cases = listOf(java.io.IOException("relay") to CallEnd.FAILED, CallRefusedException("busy") to CallEnd.OWN_VAULT_BUSY)
        for ((thrown, reason) in cases) {
            val s = FakeSignalling().apply { startResult = { throw thrown } }
            val m = machine(s)
            m.call("conn-1")
            runCurrent()
            assertEquals(reason, m.ended().reason)
            assertEquals(0, m.startsOut.value)
        }
    }

    @Test
    fun anIncomingCallRingsAndCanBeDeclined() = runTest {
        val m = machine()
        signalling.deliver(offer())
        runCurrent()
        assertEquals(CallState.Live("conn-1", CallDirection.INCOMING, CallPhase.INCOMING, CALL_ID), m.state.value)
        assertEquals(listOf("ringing($CALL_ID)"), signalling.sent)
        assertTrue("no media engine, so no address gathered, before the member answers", engines.created.isEmpty())
        // A second offer while one rings is not shown (the vault answers it busy by itself).
        signalling.deliver(offer("01JB2Z6V9K3M4N5P6Q7R8S9T51", "conn-2"))
        runCurrent()
        assertEquals("conn-1", m.live().connectionId)
        m.decline()
        runCurrent()
        assertEquals(CallEnd.DECLINED_HERE, m.ended().reason)
        assertEquals("end($CALL_ID, decline)", signalling.sent.last())
        assertTrue(engines.created.isEmpty())
    }

    @Test
    fun aRingingCallWhoseCallerHasGoneStopsByItselfAndSendsNothing() = runTest {
        val m = machine()
        signalling.deliver(offer())
        runCurrent()
        advanceTimeBy(47_999)
        assertEquals(CallPhase.INCOMING, m.live().phase)
        advanceTimeBy(2)
        assertEquals(CallEnd.MISSED, m.ended().reason)
        // Not `call.end{timeout}`: sent by the callee it would end the call in its own vault before the caller's
        // timeout arrives, and the vault would never record the missed call.
        assertEquals(listOf("ringing($CALL_ID)"), signalling.sent)
    }

    @Test
    fun theEndingsOfARingingIncomingCall() = runTest {
        val expected = mapOf(
            "timeout" to CallEnd.MISSED, "hangup" to CallEnd.MISSED, "unavailable" to CallEnd.MISSED,
            "answered_elsewhere" to CallEnd.ANSWERED_ELSEWHERE, "decline" to CallEnd.DECLINED_HERE,
        )
        val m = machine()
        for ((i, entry) in expected.entries.withIndex()) {
            val (reason, end) = entry
            // A call of its own each time: an incoming call that rang and ended does not ring again.
            val id = "01JB2Z6V9K3M4N5P6Q7R8S9T6" + ('A' + i)
            signalling.deliver(offer(id))
            runCurrent()
            signalling.sent.clear()
            signalling.deliver(SignalEvent.End(id, reason))
            runCurrent()
            assertEquals(reason, end, m.ended().reason)
            assertTrue(signalling.sent.isEmpty())
        }
    }

    @Test
    fun answeringAnIncomingCall() = runTest {
        val m = machine()
        signalling.deliver(offer())
        runCurrent()
        // The caller's candidates arrive while it rings.
        signalling.deliver(SignalEvent.Ice(CALL_ID, listOf(candidate(1), candidate(2))))
        runCurrent()
        m.answer()
        runCurrent()
        val engine = engines.last
        assertEquals(CallPhase.CONNECTING, m.live().phase)
        assertEquals(listOf("acceptOffer", "setKeys", "addRemoteCandidates(2)"), engine.calls)
        assertEquals(listOf("ringing($CALL_ID)", "answer($CALL_ID)"), signalling.sent)
        assertTrue(engine.sendKey!!.all { it == 1.toByte() } && engine.receiveKey!!.all { it == 2.toByte() })

        engine.emit(MediaEvent.LocalCandidate(candidate(3)))
        advanceTimeBy(250)
        assertEquals(listOf(listOf(candidate(3))), signalling.ice)
        signalling.deliver(SignalEvent.Ice(CALL_ID, listOf(candidate(4))))
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        assertEquals(CallPhase.ACTIVE, m.live().phase)
        assertEquals(3, engine.remote.size)
        // The ring time is over long before this: it no longer applies.
        advanceTimeBy(60_000)
        assertEquals(CallPhase.ACTIVE, m.live().phase)

        signalling.deliver(SignalEvent.End(CALL_ID, "hangup"))
        runCurrent()
        assertEquals(CallEnd.PEER_HUNG_UP, m.ended().reason)
        assertEquals(Duration.ofMillis(60_000), m.ended().duration)
        assertTrue(engine.closed)
    }

    @Test
    fun aCalleesCandidatesWaitUntilItsAnswerHasGone() = runTest {
        val gate = Channel<Unit>(1)
        val slow = object : FakeSignalling() {
            override suspend fun answer(callId: String, sdp: String, suites: List<MediaSuite>): MediaKeys {
                gate.receive()
                return super.answer(callId, sdp, suites)
            }
        }
        val m = machine(slow)
        slow.deliver(offer())
        runCurrent()
        m.answer()
        runCurrent()
        engines.last.emit(MediaEvent.LocalCandidate(candidate(1)))
        advanceTimeBy(2_000)
        // Only the call's device may send candidates, and this device is that only once its answer is with the vault.
        assertTrue(slow.ice.isEmpty())
        gate.send(Unit)
        advanceTimeBy(250)
        assertEquals(1, slow.ice.size)
    }

    @Test
    fun anAnswerThatCameTooLateEndsUnavailable() = runTest {
        val m = machine()
        signalling.deliver(offer())
        runCurrent()
        m.answer()
        runCurrent()
        signalling.deliver(SignalEvent.End(CALL_ID, "unavailable"))
        runCurrent()
        assertEquals(CallEnd.UNAVAILABLE, m.ended().reason)
        assertTrue(engines.last.closed)
    }

    @Test
    fun noAddressToBeReachedAtEndsTheCallWithItsOwnReason() = runTest {
        // The caller: gathering never produces anything (a blocked network permission): not "Gathering" for ever.
        val m = machine()
        placed(m)
        advanceTimeBy(7_999)
        assertEquals(CallPhase.CALLING, m.live().phase)
        advanceTimeBy(2)
        assertEquals(CallEnd.NO_ADDRESS, m.ended().reason)
        assertEquals("end($CALL_ID, failed)", signalling.sent.last())
        assertTrue(engines.last.closed)
        m.dismiss()

        // Gathering that ends with nothing is not the end: the timer decides.
        placed(m)
        engines.last.emit(MediaEvent.GatheringDone(0))
        advanceTimeBy(7_999)
        assertEquals(CallPhase.CALLING, m.live().phase)
        advanceTimeBy(2)
        assertEquals(CallEnd.NO_ADDRESS, m.ended().reason)
        m.dismiss()

        // The callee, after answering.
        signalling.sent.clear()
        signalling.deliver(offer())
        runCurrent()
        m.answer()
        runCurrent()
        advanceTimeBy(8_001)
        assertEquals(CallEnd.NO_ADDRESS, m.ended().reason)
        assertEquals("end($CALL_ID, failed)", signalling.sent.last())
    }

    @Test
    fun aCandidateAfterEmptyGatheringKeepsTheCallGoing() = runTest {
        // The stack finished a round before the network had reported its addresses; a candidate follows.
        val m = machine()
        placed(m)
        engines.last.emit(MediaEvent.GatheringDone(0))
        runCurrent()
        assertEquals(CallPhase.CALLING, m.live().phase)
        engines.last.emit(MediaEvent.LocalCandidate(candidate(1)))
        runCurrent()
        advanceTimeBy(9_000)
        assertEquals(CallPhase.CALLING, m.live().phase)
    }

    /**
     * (C2, VAULT-MESSAGING "Key confirmation") Against a C2 vault the answering device holds its microphone back until
     * its receiver first decrypts a frame; the member's own mute still applies after. No frame 20 s after the
     * connection is up: the call ends as not encrypted. Against an S10 vault nothing is held.
     */
    @Test
    fun theAnsweringDeviceSendsNothingBeforeAFrameDecrypts() = runTest {
        // Keyed on the offer's form: here the vault probe has not found the vault C2 (yet), and the hold still applies.
        signalling.c2 = false
        val m = machine()
        // The engine's answer takes a while: the wait is on the screen from the tap on Answer, not only once it is made.
        engines.onCreate = { (it as FakeEngine).acceptOfferMs = 500 }
        signalling.deliver(offer(formTwo = true))
        runCurrent()
        m.answer()
        runCurrent()
        assertTrue("the screen shows the wait at once", m.live().microphoneHeld)
        advanceTimeBy(600)
        engines.onCreate = {}
        val engine = engines.last
        assertTrue("held from the answer on", engine.holding)
        assertTrue("the screen shows the wait", m.live().microphoneHeld)
        // A mute tapped while held takes effect at once (shown, and kept by the engine), wait or not.
        m.setMuted(true)
        runCurrent()
        assertTrue(m.live().muted && m.live().microphoneHeld)
        m.setMuted(false)
        runCurrent()
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        assertTrue("connected is not enough", engine.holding)
        assertTrue(m.live().microphoneHeld)
        engine.emit(MediaEvent.Cryptor(MediaDirection.SEND, CryptorState.OK))
        runCurrent()
        assertTrue("its own sender working is not enough", engine.holding)
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        assertFalse(engine.holding)
        assertFalse("the wait is over on the screen", m.live().microphoneHeld)
        advanceTimeBy(60_000)
        assertEquals(CallPhase.ACTIVE, m.live().phase)
        m.hangUp()
        runCurrent()
        m.dismiss()

        // No frame decrypts: 20 s after the connection, not encrypted.
        signalling.deliver(offer("01JB2Z6V9K3M4N5P6Q7R8S9T70", formTwo = true))
        runCurrent()
        m.answer()
        runCurrent()
        engines.last.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        advanceTimeBy(19_999)
        assertEquals(CallPhase.ACTIVE, m.live().phase)
        advanceTimeBy(2)
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
        assertTrue(engines.last.holding)
        // (0.100.26) The caller is told why: not_encrypted, so it shows the same.
        assertTrue(signalling.sent.toString(), "end(01JB2Z6V9K3M4N5P6Q7R8S9T70, not_encrypted)" in signalling.sent)

        // The caller's call.end{not_encrypted} while this device is held (its wrong confirm): the same text.
        m.dismiss()
        signalling.deliver(offer("01JB2Z6V9K3M4N5P6Q7R8S9T72", formTwo = true))
        runCurrent()
        m.answer()
        runCurrent()
        assertTrue("a form 2 call says so", m.live().formTwo)
        signalling.deliver(SignalEvent.End("01JB2Z6V9K3M4N5P6Q7R8S9T72", CallReason.NOT_ENCRYPTED))
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)

        // (0.100.26) The caller's call.end{failed} while held is a failure (no address, say), never "not encrypted".
        m.dismiss()
        signalling.deliver(offer("01JB2Z6V9K3M4N5P6Q7R8S9T73", formTwo = true))
        runCurrent()
        m.answer()
        runCurrent()
        assertTrue(engines.last.holding)
        signalling.deliver(SignalEvent.End("01JB2Z6V9K3M4N5P6Q7R8S9T73", CallReason.FAILED))
        runCurrent()
        assertEquals(CallEnd.FAILED, m.ended().reason)

        // A form 1 offer (an S10 peer), even on a C2 vault: nothing held.
        m.dismiss()
        signalling.c2 = true
        signalling.deliver(offer("01JB2Z6V9K3M4N5P6Q7R8S9T71"))
        runCurrent()
        m.answer()
        runCurrent()
        assertFalse(engines.last.holding)
        assertFalse(m.live().formTwo)
        // Not held, the caller's call.end{failed} keeps its usual meaning.
        signalling.deliver(SignalEvent.End("01JB2Z6V9K3M4N5P6Q7R8S9T71", CallReason.FAILED))
        runCurrent()
        assertNotEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
    }

    @Test
    fun noPathBetweenTheTwoDevices() = runTest {
        val m = machine()
        placed(m)
        engines.last.emit(MediaEvent.LocalCandidate(candidate(1)))
        signalling.deliver(answer())
        runCurrent()
        advanceTimeBy(59_999)
        assertEquals(CallPhase.CONNECTING, m.live().phase)
        advanceTimeBy(2)
        assertEquals(CallEnd.COULD_NOT_CONNECT, m.ended().reason)
        assertEquals("end($CALL_ID, failed)", signalling.sent.last())
        m.dismiss()

        // The media stack gives up first.
        placed(m)
        signalling.deliver(answer())
        runCurrent()
        engines.last.emit(MediaEvent.Connection(MediaConnection.FAILED))
        runCurrent()
        assertEquals(CallEnd.COULD_NOT_CONNECT, m.ended().reason)
    }

    @Test
    fun aPathLostDuringTheCall() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(answer())
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        engine.emit(MediaEvent.Connection(MediaConnection.DISCONNECTED))
        runCurrent()
        assertTrue(m.live().reconnecting)
        assertEquals(CallPhase.ACTIVE, m.live().phase)
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        assertFalse(m.live().reconnecting)
        advanceTimeBy(5_000)
        engine.emit(MediaEvent.Connection(MediaConnection.DISCONNECTED))
        engine.emit(MediaEvent.Connection(MediaConnection.FAILED))
        runCurrent()
        assertEquals(CallEnd.CONNECTION_LOST, m.ended().reason)
        assertEquals(Duration.ofMillis(5_000), m.ended().duration)
        assertEquals("end($CALL_ID, failed)", signalling.sent.last())
    }

    @Test
    fun framesThatDoNotDecryptEndTheCall() = runTest {
        for (state in listOf(CryptorState.DECRYPTION_FAILED, CryptorState.INTERNAL_ERROR, CryptorState.UNKNOWN, CryptorState.MISSING_KEY)) {
            val signalling = FakeSignalling()
            val m = machine(signalling)
            placed(m)
            val engine = engines.last
            // Before the answer the caller has no key: its sender says so and sends nothing. Not a failure.
            engine.emit(MediaEvent.Cryptor(MediaDirection.SEND, CryptorState.MISSING_KEY))
            runCurrent()
            assertEquals(CallPhase.CALLING, m.live().phase)
            signalling.deliver(answer())
            runCurrent()
            engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
            engine.emit(MediaEvent.Cryptor(MediaDirection.SEND, CryptorState.OK))
            runCurrent()
            assertEquals(CallPhase.ACTIVE, m.live().phase)
            signalling.sent.clear()
            engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, state))
            runCurrent()
            assertEquals(state.name, CallEnd.NOT_ENCRYPTED, m.ended().reason)
            // Ended, not repaired: the key is not set a second time. (0.100.26) The other side is told not_encrypted.
            assertEquals(listOf("end($CALL_ID, not_encrypted)"), signalling.sent)
            assertEquals(1, engine.calls.count { it == "setKeys" })
            assertTrue(engine.closed)
        }
    }

    /**
     * Review F1: an SDP with a media section the frame cryptors do not cover. The signalling refuses such SDP
     * before it gets here; an engine that still finds one says so, and the call ends: on the caller with the
     * answer, on the callee with the offer, before any answer is sent.
     */
    @Test
    fun mediaOutsideTheFrameEncryptionEndsTheCall() = runTest {
        val strict = FakeEngines(make = { FakeEngine().apply { onRemoteSdp = { throw MediaNotEncryptedException("2 media sections") } } })
        val m = machine(e = strict)
        placed(m)
        signalling.deliver(answer())
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
        assertEquals("end($CALL_ID, not_encrypted)", signalling.sent.last())
        assertTrue(strict.last.closed)

        val other = FakeSignalling()
        val callee = machine(other, strict)
        other.deliver(offer())
        runCurrent()
        callee.answer()
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, callee.ended().reason)
        assertEquals(listOf("ringing($CALL_ID)", "end($CALL_ID, not_encrypted)"), other.sent)
        assertTrue("no key was ever set", strict.last.calls.none { it == "setKeys" })
    }

    /**
     * Review N1, the second lock: audio on an SSRC nobody announced shows as a second received stream. Its frames
     * go through the same decryption and are not played; the call ends all the same.
     */
    @Test
    fun aSecondReceivedAudioStreamEndsTheCall() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(answer())
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        advanceTimeBy(3_000)
        assertEquals(CallPhase.ACTIVE, m.live().phase)
        engine.streams = 2
        advanceTimeBy(1_001)
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
        assertEquals("end($CALL_ID, not_encrypted)", signalling.sent.last())
        assertTrue(engine.closed)
    }

    /**
     * Review N2: whatever ends the listening to the vault's events, it starts again. (The signalling refuses and
     * counts what goes wrong, so this is the second lock.) Before the fix the phone never rang again until restart.
     */
    @Test
    fun theListeningToTheVaultStartsAgainAfterAFailure() = runTest {
        var collections = 0
        val flaky = object : FakeSignalling() {
            override val events = kotlinx.coroutines.flow.flow {
                if (collections++ == 0) error("no session with the vault")
                channel.receiveAsFlow().collect { emit(it) }
            }
        }
        val m = machine(flaky)
        runCurrent()
        assertEquals(1, m.listenRestarts.value)
        advanceTimeBy(1_001)
        flaky.deliver(offer())
        runCurrent()
        assertEquals(CallPhase.INCOMING, m.live().phase)
    }

    /**
     * Review F4: the vault's answer to `call.start` and the events it passes on reach the machine through two
     * queues, so an event of the call can be handled before the call has its id. It is held, not dropped.
     */
    @Test
    fun whatArrivesBeforeTheVaultsAnswerToCallStartIsNotLost() = runTest {
        // Busy: before the fix the call stayed "calling" and ended "no answer" 45 s later.
        val m = machine()
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.End(CALL_ID, "busy"))
        runCurrent()
        assertEquals(CallPhase.STARTING, m.live().phase)
        signalling.startGate!!.send(Unit)
        runCurrent()
        assertEquals(CallEnd.BUSY, m.ended().reason)
        assertEquals(CALL_ID, m.ended().callId)
        assertTrue(signalling.sent.none { it.startsWith("end") })

        // Ringing, candidates and the answer, all early, in order: before the fix the keys were wiped and the call
        // could never connect.
        val s2 = FakeSignalling().apply { startGate = Channel(1) }
        val m2 = machine(s2)
        m2.call("conn-1")
        runCurrent()
        val a = answer()
        s2.deliver(SignalEvent.Ringing(CALL_ID))
        s2.deliver(SignalEvent.Ice(CALL_ID, listOf(candidate(7))))
        s2.deliver(a)
        runCurrent()
        s2.startGate!!.send(Unit)
        runCurrent()
        val engine = engines.last
        assertEquals(CallPhase.CONNECTING, m2.live().phase)
        assertEquals(listOf("createOffer", "startGathering(0)", "setKeys", "acceptAnswer", "addRemoteCandidates(1)"), engine.calls)
        assertTrue(engine.sendKey!!.all { it == 5.toByte() })
        assertTrue(m2.diagnostics.value.tapToRingingMs != null)

        // An early event of another call is not this call's; an early answer's keys do not outlive a hang-up or a
        // refused start.
        val s3 = FakeSignalling().apply { startGate = Channel(1) }
        val m3 = machine(s3)
        m3.call("conn-1")
        runCurrent()
        val stray = answer()
        s3.deliver(SignalEvent.End("01JB2Z6V9K3M4N5P6Q7R8S9T51", "busy"))
        s3.deliver(stray)
        runCurrent()
        m3.hangUp()
        runCurrent()
        assertEquals(CallEnd.HUNG_UP, m3.ended().reason)
        assertTrue(stray.keys.send.all { it == 0.toByte() } && stray.keys.receive.all { it == 0.toByte() })
    }

    /**
     * (VAULT-MESSAGING 0.97.0 §10.10 "Order") The vault's `call.end` for the call being placed, before the answer to its
     * `call.start`: the call ends at once, shown as any ended call; the answer when it comes is let go and nothing is sent
     * for it. A glare's end (`busy` naming a winner) is still held until the answer, as before; an end for another call is
     * held as before too.
     */
    @Test
    fun anEndBeforeTheAnswerToCallStartEndsThePendingCallAtOnce() = runTest {
        val s = FakeSignalling().apply { startGate = Channel(1); tellIds = true }
        val m = machine(s)
        m.call("conn-1")
        runCurrent()
        s.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE))
        runCurrent()
        assertEquals("ended before the answer", CallEnd.DECLINED, m.ended().reason)
        s.startGate!!.send(Unit)
        runCurrent()
        assertEquals(CallEnd.DECLINED, m.ended().reason)
        assertTrue("nothing sent for it", s.sent.none { it.startsWith("end") })
        assertEquals(listOf(CALL_ID), s.dropped)

        // A glare's end, and another call's end, are held until the answer as before.
        val held = listOf(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID), SignalEvent.End(GLARE_ID, CallReason.HANGUP))
        for (e in held) {
            val s2 = FakeSignalling().apply { startGate = Channel(1); tellIds = true }
            val m2 = machine(s2)
            m2.call("conn-1")
            runCurrent()
            s2.deliver(e)
            runCurrent()
            assertEquals("$e", CallPhase.STARTING, m2.live().phase)
            m2.hangUp()
            s2.startGate!!.send(Unit)
            runCurrent()
        }
    }

    /**
     * (0.97.0, the review of #454) A hang-up, or a lock, while `call.start` waits for its answer: its hang-up goes at once
     * (the callee stops ringing now, not when the start gives up), and the answer when it comes sends no second one.
     */
    @Test
    fun aHangUpWhileTheStartIsPendingEndsTheCallAtOnce() = runTest {
        for (lock in listOf(false, true)) {
            val s = FakeSignalling().apply { startGate = Channel(1); tellIds = true }
            val m = machine(s)
            m.call("conn-1")
            runCurrent()
            if (lock) m.vaultLocking() else m.hangUp()
            runCurrent()
            assertEquals("lock $lock", listOf("end($CALL_ID, hangup)"), s.sent.filter { it.startsWith("end") })
            s.startGate!!.send(Unit)
            runCurrent()
            assertEquals("lock $lock: one hang-up", 1, s.sent.count { it.startsWith("end") })
        }
        // Without the id told (an older gateway), nothing changes: the hang-up goes when the answer comes.
        val s = FakeSignalling().apply { startGate = Channel(1) }
        val m = machine(s)
        m.call("conn-1")
        runCurrent()
        m.hangUp()
        runCurrent()
        assertTrue(s.sent.none { it.startsWith("end") })
        s.startGate!!.send(Unit)
        runCurrent()
        assertEquals(listOf("end($CALL_ID, hangup)"), s.sent.filter { it.startsWith("end") })
    }

    /**
     * (0.97.0, the recheck of #455) Any end of a call while its `call.start` waits sends the hang-up for its id at once,
     * not only the member's: a media failure, a start that fails; and an id told only after the call ended sends one too.
     */
    @Test
    fun everyEndWhileTheStartIsPendingSendsItsHangUp() = runTest {
        // A media failure while the start waits.
        val s1 = FakeSignalling().apply { startGate = Channel(1); tellIds = true }
        val m1 = machine(s1)
        m1.call("conn-1")
        runCurrent()
        engines.last.emit(MediaEvent.Failed("test"))
        runCurrent()
        assertEquals(listOf("end($CALL_ID, hangup)"), s1.sent.filter { it.startsWith("end") })
        s1.startGate!!.send(Unit)
        runCurrent()
        assertEquals("one hang-up", 1, s1.sent.count { it.startsWith("end") })

        // A start that fails after the id was told.
        val s2 = FakeSignalling().apply { startGate = Channel(1); tellIds = true; startFailure = java.io.IOException("relay") }
        val m2 = machine(s2)
        m2.call("conn-1")
        runCurrent()
        s2.startGate!!.send(Unit)
        runCurrent()
        assertEquals(CallEnd.FAILED, m2.ended().reason)
        assertEquals(listOf("end($CALL_ID, hangup)"), s2.sent.filter { it.startsWith("end") })

        // The id told only after the member hung up.
        val s3 = FakeSignalling().apply { startGate = Channel(1); tellIds = true; tellLate = true }
        val m3 = machine(s3)
        m3.call("conn-1")
        runCurrent()
        m3.hangUp()
        runCurrent()
        assertTrue(s3.sent.none { it.startsWith("end") })
        s3.startGate!!.send(Unit) // the id is told, the answer not yet here
        runCurrent()
        assertEquals("at the id", listOf("end($CALL_ID, hangup)"), s3.sent.filter { it.startsWith("end") })
        s3.startGate!!.send(Unit)
        runCurrent()
        assertEquals("one hang-up", listOf("end($CALL_ID, hangup)"), s3.sent.filter { it.startsWith("end") })
    }

    /**
     * (0.97.0) A `call.start` the vault refused, or one of which nothing was sent, is no call: told so by the gateway, the
     * call ends with no hang-up for its id. One that failed otherwise (the relay) still sends it.
     */
    @Test
    fun aStartThatIsNoCallSendsNoHangUp() = runTest {
        for (notPlaced in listOf(true, false)) {
            val s = FakeSignalling().apply {
                startGate = Channel(1)
                tellIds = true
                startFailure = CallRefusedException("busy")
                failureNotPlaced = notPlaced
            }
            val m = machine(s)
            m.call("conn-1")
            runCurrent()
            s.startGate!!.send(Unit)
            runCurrent()
            assertEquals(CallEnd.OWN_VAULT_BUSY, m.ended().reason)
            val ends = s.sent.filter { it.startsWith("end") }
            assertEquals("told no call: $notPlaced", if (notPlaced) emptyList() else listOf("end($CALL_ID, hangup)"), ends)
        }
    }

    /**
     * (C2, VAULT-MESSAGING §10.10 "Glare", decision D21 a) This device's outgoing call lost a glare: the vault ends it
     * `busy` with `superseded_by` and rings the connection's own call, which this device answers without asking,
     * whichever of the two arrives first. Nothing is sent for the lost call, and "busy" is never shown.
     */
    @Test
    fun aLostGlareAnswersTheWinningCall() = runTest {
        for (offerFirst in listOf(false, true)) {
            val s = FakeSignalling()
            val m = machine(s)
            m.call("conn-1")
            runCurrent()
            val lost = engines.last
            if (offerFirst) s.deliver(offer(GLARE_ID))
            s.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
            if (!offerFirst) {
                runCurrent()
                // Waiting for the winner: the outgoing screen stays, and its media is let go.
                assertEquals(CallDirection.OUTGOING, m.live().direction)
                assertTrue("the lost call's engine is closed", lost.closed)
                s.deliver(offer(GLARE_ID))
            }
            runCurrent()
            val live = m.live()
            assertEquals("offer first: $offerFirst", CallDirection.INCOMING, live.direction)
            assertEquals(GLARE_ID, live.callId)
            assertEquals(CallPhase.CONNECTING, live.phase)
            assertTrue(s.sent.contains("answer($GLARE_ID)"))
            assertTrue("nothing sent for the lost call", s.sent.none { it.startsWith("end(") })
            assertTrue("no ringing for a call answered at once", s.sent.none { it.startsWith("ringing(") })
        }
    }

    /** A lost glare whose winner never comes ends as busy at the ring timer, with nothing sent; a hang-up sends nothing. */
    @Test
    fun aLostGlareWithoutTheWinningOfferShowsBusy() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        assertEquals(CallDirection.OUTGOING, m.live().direction)
        advanceTimeBy(46_000)
        runCurrent()
        assertEquals(CallEnd.BUSY, m.ended().reason)
        assertTrue(signalling.sent.none { it.startsWith("end(") })

        val s2 = FakeSignalling()
        val m2 = machine(s2)
        m2.call("conn-1")
        runCurrent()
        s2.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        m2.hangUp()
        runCurrent()
        assertEquals(CallEnd.HUNG_UP, m2.ended().reason)
        assertTrue(s2.sent.none { it.startsWith("end(") })
        // The winner then rings as any call: the member hung up on the wait, not on the call.
        s2.deliver(offer(GLARE_ID))
        runCurrent()
        assertEquals(CallPhase.INCOMING, m2.live().phase)
    }

    /**
     * Not a glare: an offer from another connection does not interrupt the call; a plain `busy` (no `superseded_by`)
     * shows busy; a `superseded_by` naming another call than the offer held does not answer that offer.
     */
    @Test
    fun onlyTheNamedOfferOfTheSameConnectionIsAnsweredForAGlare() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(offer(GLARE_ID, connectionId = "conn-2"))
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY))
        runCurrent()
        assertEquals(CallEnd.BUSY, m.ended().reason)
        assertTrue(signalling.sent.none { it.startsWith("answer(") })

        val s2 = FakeSignalling()
        val m2 = machine(s2)
        m2.call("conn-1")
        runCurrent()
        s2.deliver(offer(OTHER_ID))
        s2.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        assertEquals(CallDirection.OUTGOING, m2.live().direction)
        assertTrue(s2.sent.none { it.startsWith("answer(") })
        s2.deliver(offer(GLARE_ID))
        runCurrent()
        assertEquals(GLARE_ID, m2.live().callId)
        assertEquals(CallPhase.CONNECTING, m2.live().phase)
    }

    /**
     * The connection's own offer held while this device's call rang to it is not lost when that call ends another way
     * (declined there): it rings.
     */
    @Test
    fun aHeldOfferRingsWhenTheOutgoingCallEndsOtherwise() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(offer(GLARE_ID))
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE))
        runCurrent()
        assertEquals(CallDirection.INCOMING, m.live().direction)
        assertEquals(CallPhase.INCOMING, m.live().phase)
        assertEquals(GLARE_ID, m.live().callId)
    }

    /**
     * A lock never rings the connection's held offer (a call rings only while the vault is open here), and so
     * never declines it unseen; nor does the member's own hang-up.
     */
    @Test
    fun aLockNeverRingsTheHeldOffer() = runTest {
        for (lock in listOf(true, false)) {
            val s = FakeSignalling()
            val m = machine(s)
            m.call("conn-1")
            runCurrent()
            s.deliver(offer(GLARE_ID))
            runCurrent()
            if (lock) m.locking() else m.hangUp()
            runCurrent()
            assertTrue("lock $lock: ${m.state.value}", m.state.value is CallState.Ended)
            assertTrue(s.sent.none { it.startsWith("ringing(") || it.startsWith("end($GLARE_ID") })
            if (lock) {
                assertTrue("the held offer is let go in the signalling", GLARE_ID in s.dropped)
                m.locking()
                runCurrent()
                assertTrue(s.sent.none { it.startsWith("end($GLARE_ID") })
            }
        }
    }

    /** A held offer whose caller hung up, or one held while the call was answered, is not rung afterwards. */
    @Test
    fun aHeldOfferThatEndedOrAnAnsweredCallRingsNothingAfter() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(offer(GLARE_ID))
        signalling.deliver(SignalEvent.End(GLARE_ID, CallReason.HANGUP))
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE))
        runCurrent()
        assertEquals(CallEnd.DECLINED, m.ended().reason)

        val s2 = FakeSignalling()
        val m2 = machine(s2)
        m2.call("conn-1")
        runCurrent()
        s2.deliver(offer(GLARE_ID))
        s2.deliver(answer())
        runCurrent()
        assertEquals(CallPhase.CONNECTING, m2.live().phase)
        s2.deliver(SignalEvent.End(CALL_ID, CallReason.HANGUP))
        runCurrent()
        assertEquals(CallEnd.PEER_HUNG_UP, m2.ended().reason)
    }

    /** A held offer whose caller hung up is not held again when its offer is delivered once more: it never rings. */
    @Test
    fun aHeldOfferThatEndedIsNotHeldAgain() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(offer(GLARE_ID))
        signalling.deliver(SignalEvent.End(GLARE_ID, CallReason.HANGUP))
        signalling.deliver(offer(GLARE_ID))
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE))
        runCurrent()
        assertEquals(CallEnd.DECLINED, m.ended().reason)
        assertTrue(signalling.sent.none { it.startsWith("ringing($GLARE_ID") })
    }

    /**
     * An offer that arrives while `call.start` is out, and turns out to carry the call's own id, is not held as
     * another call: the call's own end still ends it.
     */
    @Test
    fun anOfferWithTheCallsOwnIdIsNotHeldOnceTheCallHasIt() = runTest {
        signalling.startGate = Channel(1)
        val m = machine()
        m.call("conn-1")
        runCurrent()
        assertEquals(CallPhase.STARTING, m.live().phase)
        signalling.deliver(offer(CALL_ID))
        runCurrent()
        signalling.startGate!!.send(Unit)
        runCurrent()
        assertEquals(CALL_ID, m.live().callId)
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE))
        runCurrent()
        assertEquals(CallEnd.DECLINED, m.ended().reason)
    }

    /** X's end delivered twice while the lost glare waits changes nothing; the winner is still answered. */
    @Test
    fun aSecondEndOfTheLostCallChangesNothing() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        assertEquals(CallDirection.OUTGOING, m.live().direction)
        signalling.deliver(offer(GLARE_ID))
        runCurrent()
        assertEquals(GLARE_ID, m.live().callId)
        assertEquals(CallPhase.CONNECTING, m.live().phase)
    }

    /** An offer of the connection with an exp of its own (the default helper's is 45 s). */
    private fun offerUntil(callId: String, exp: java.time.Instant) =
        SignalEvent.Offer(callId, "conn-1", "v=0\r\ns=offer\r\n", exp, Duration.between(T0, exp), emptyList(), MediaSuite.AES_128_GCM)

    /**
     * The vault refused `call.start` (`busy`: it rang the connection's call first): the call held meanwhile rings here,
     * it is not answered by itself. The member's own hang-up or a lock in STARTING rings nothing.
     */
    @Test
    fun aRefusedStartRingsTheHeldOfferButTheMembersOwnEndDoesNot() = runTest {
        val s = FakeSignalling().apply {
            startGate = Channel(1)
            startResult = { throw CallRefusedException("busy") }
        }
        val m = machine(s)
        m.call("conn-1")
        runCurrent()
        s.deliver(offer(GLARE_ID))
        runCurrent()
        s.startGate!!.send(Unit)
        runCurrent()
        assertEquals(CallDirection.INCOMING, m.live().direction)
        assertEquals(CallPhase.INCOMING, m.live().phase)
        assertEquals(GLARE_ID, m.live().callId)
        assertTrue(s.sent.none { it.startsWith("answer(") })

        for (lock in listOf(false, true)) {
            val s2 = FakeSignalling().apply { startGate = Channel(1) }
            val m2 = machine(s2)
            m2.call("conn-1")
            runCurrent()
            s2.deliver(offer(GLARE_ID))
            runCurrent()
            if (lock) m2.locking() else m2.hangUp()
            runCurrent()
            assertTrue("lock $lock", m2.state.value is CallState.Ended)
            assertTrue(s2.sent.none { it.startsWith("ringing(") })
        }
    }

    /** A held offer past its exp is neither rung when the call ends otherwise nor answered for a glare. */
    @Test
    fun anExpiredHeldOfferIsNeitherRungNorAnswered() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(offerUntil(GLARE_ID, T0.plusSeconds(5)))
        runCurrent()
        advanceTimeBy(6_000)
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE))
        runCurrent()
        assertEquals(CallEnd.DECLINED, m.ended().reason)

        val s2 = FakeSignalling()
        val m2 = machine(s2)
        m2.call("conn-1")
        runCurrent()
        s2.deliver(offerUntil(GLARE_ID, T0.plusSeconds(5)))
        runCurrent()
        advanceTimeBy(6_000)
        s2.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        assertTrue(s2.sent.none { it.startsWith("answer(") })
        assertEquals("waits for the winner as when it is not here", CallDirection.OUTGOING, m2.live().direction)
    }

    /**
     * Not a glare: `superseded_by` with another reason than `busy`, or naming a call that is not lower; an offer with the
     * outgoing call's own id. None of them is answered by itself, and the call's own end still ends it.
     */
    @Test
    fun whatIsNotAGlareIsNotAnswered() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE, supersededBy = GLARE_ID))
        runCurrent()
        assertEquals(CallEnd.DECLINED, m.ended().reason)
        signalling.deliver(offer(GLARE_ID))
        runCurrent()
        assertEquals(CallPhase.INCOMING, m.live().phase)
        assertTrue(signalling.sent.none { it.startsWith("answer(") })

        val s2 = FakeSignalling()
        val m2 = machine(s2)
        m2.call("conn-1")
        runCurrent()
        s2.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = "01JB2Z6V9K3M4N5P6Q7R8S9T5Z"))
        runCurrent()
        assertEquals("a higher id is no glare's winner", CallEnd.BUSY, m2.ended().reason)

        val s3 = FakeSignalling()
        val m3 = machine(s3)
        m3.call("conn-1")
        runCurrent()
        s3.deliver(offer(CALL_ID))
        s3.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE))
        runCurrent()
        assertEquals(CallEnd.DECLINED, m3.ended().reason)
    }

    /** While a lost glare waits: an engine failure sends nothing; the winner's own end ends the wait, and its late offer is ignored. */
    @Test
    fun whileALostGlareWaits() = runTest {
        val m = machine()
        placed(m)
        val lost = engines.last
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        lost.emit(MediaEvent.Failed("test"))
        runCurrent()
        assertEquals(CallDirection.OUTGOING, m.live().direction)
        assertTrue(signalling.sent.none { it.startsWith("end(") })
        signalling.deliver(SignalEvent.End(GLARE_ID, CallReason.HANGUP))
        runCurrent()
        assertEquals(CallEnd.MISSED, m.ended().reason)
        assertTrue(signalling.sent.none { it.startsWith("end(") })
        signalling.deliver(offer(GLARE_ID))
        runCurrent()
        assertTrue("a winner that ended is not rung", m.state.value is CallState.Ended)
    }

    @Test
    fun anAnswerThatDoesNotVerifyEndsTheCall() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(SignalEvent.AnswerRejected(CALL_ID))
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
        assertEquals("end($CALL_ID, not_encrypted)", signalling.sent.last())
        assertTrue(engines.last.calls.none { it == "setKeys" || it == "acceptAnswer" })
    }

    @Test
    fun anAnswerForNoCallLeavesNoKeyBehind() = runTest {
        val m = machine()
        val a = answer()
        signalling.deliver(a)
        runCurrent()
        assertEquals(CallState.Idle, m.state.value)
        assertTrue(a.keys.send.all { it == 0.toByte() } && a.keys.receive.all { it == 0.toByte() })
    }

    @Test
    fun aMediaStackWhoseLoggingIsOnIsNotUsed() = runTest {
        val m = machine(e = FakeEngines(make = { throw MediaLoggingException("debug output is enabled") }))
        m.call("conn-1")
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
        assertTrue("nothing left the phone", signalling.sent.isEmpty())

        // The engine refuses the keys (the guard runs again before every key).
        val refusing = FakeEngines(make = { FakeEngine().apply { onKeys = { throw MediaLoggingException("a logger is injected") } } })
        val other = FakeSignalling()
        val m2 = machine(other, refusing)
        m2.call("conn-1")
        runCurrent()
        other.deliver(answer())
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, m2.ended().reason)
        assertEquals("end($CALL_ID, not_encrypted)", other.sent.last())
    }

    /**
     * (VAULT-MESSAGING 0.100.26) The callee's engine cannot be used when the member answers: the caller is told
     * not_encrypted when the stack cannot encrypt (its logging is on), failed for any other reason.
     */
    /** (VAULT-MESSAGING 0.100.26) A not_encrypted while this device rings (the callee's other device) is no missed call. */
    @Test
    fun notEncryptedWhileRingingHereIsNotAMissedCall() = runTest {
        val m = machine()
        signalling.deliver(offer())
        runCurrent()
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.NOT_ENCRYPTED))
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
    }

    @Test
    fun anEngineRefusedAtTheAnswerTellsTheCallerWhy() = runTest {
        for ((thrown, reason) in listOf(
            MediaLoggingException("debug output is enabled") to "not_encrypted",
            IllegalStateException("no audio device") to "failed",
        )) {
            val sent = FakeSignalling()
            val callee = machine(sent, FakeEngines(make = { throw thrown }))
            sent.deliver(offer())
            runCurrent()
            callee.answer()
            runCurrent()
            assertEquals(reason, if (reason == "failed") CallEnd.FAILED else CallEnd.NOT_ENCRYPTED, callee.ended().reason)
            assertEquals(reason, "end($CALL_ID, $reason)", sent.sent.last())
        }
    }

    @Test
    fun lockingTheVaultEndsTheCall() = runTest {
        val m = machine()
        placed(m)
        m.locking()
        runCurrent()
        assertEquals(CallEnd.LOCKED, m.ended().reason)
        assertEquals("end($CALL_ID, hangup)", signalling.sent.last())
        // And a ringing one is declined (the vault open again in between: a locking phone rings for none).
        m.dismiss()
        open = true
        signalling.deliver(offer())
        runCurrent()
        m.locking()
        runCurrent()
        assertEquals(CallEnd.LOCKED, m.ended().reason)
        assertEquals("end($CALL_ID, decline)", signalling.sent.last())
    }

    @Test
    fun thePostQuantumDtlsTrialIsOffUnlessADebugBuildAsksForIt() = runTest {
        assertFalse(MediaConfig().dtlsPqcTrial)
        val m = machine()
        placed(m)
        assertEquals(MediaConfig(dtlsPqcTrial = false), engines.config)
        val asked = FakeEngines()
        val m2 = machine(FakeSignalling(), asked, MediaConfig(dtlsPqcTrial = true))
        m2.call("conn-1")
        runCurrent()
        assertEquals(true, asked.config?.dtlsPqcTrial)
    }

    // --- two devices, the real negotiation in between ---

    private val one = listOf(MediaSuite.AES_128_GCM)
    private val both = listOf(MediaSuite.AES_256_GCM, MediaSuite.AES_128_GCM)

    private class Pair(
        val x: Exchange,
        val caller: CallMachine,
        val callee: CallMachine,
        val callerEngines: FakeEngines,
        val calleeEngines: FakeEngines,
    )

    private fun TestScope.pair(callerSuites: List<MediaSuite>, calleeSuites: List<MediaSuite>): Pair {
        val x = Exchange().also { it.calleeSuites = calleeSuites }
        val a = FakeEngines(callerSuites)
        val b = FakeEngines(calleeSuites)
        return Pair(x, machine(x.caller, a), machine(x.callee, b), a, b)
    }

    /** Call, ring, answer, and what the two media stacks then do with the keys they were given. */
    private fun TestScope.talk(p: Pair) {
        p.caller.call("peer")
        runCurrent()
        assertEquals(CallPhase.RINGING, (p.caller.state.value as CallState.Live).phase)
        p.callee.answer()
        runCurrent()
        val bothLive = p.caller.state.value is CallState.Live && p.callee.state.value is CallState.Live
        if (bothLive) p.x.connect(p.callerEngines.last, p.calleeEngines.last)
        runCurrent()
    }

    @Test
    fun aSuiteOneDeviceAndASuiteOneAndTwoDeviceTalkOnSuiteOne() = runTest {
        for ((a, b) in listOf(one to both, both to one)) {
            val p = pair(a, b)
            talk(p)
            assertEquals(CallPhase.ACTIVE, (p.caller.state.value as CallState.Live).phase)
            assertEquals(CallPhase.ACTIVE, (p.callee.state.value as CallState.Live).phase)
            assertEquals(MediaSuite.AES_128_GCM, p.callerEngines.last.suite)
            assertEquals(MediaSuite.AES_128_GCM, p.calleeEngines.last.suite)
        }
    }

    @Test
    fun twoDevicesThatCanDoSuiteTwoTalkOnSuiteOneInFormOneWithCryptorsMadeForIt() = runTest {
        // Form 1 offers and chooses suite 1 only (VAULT-MESSAGING "Call forms", rules 1 and 3).
        val p = pair(both, both)
        talk(p)
        assertEquals(CallPhase.ACTIVE, (p.caller.state.value as CallState.Live).phase)
        assertEquals(CallPhase.ACTIVE, (p.callee.state.value as CallState.Live).phase)
        for (e in listOf(p.callerEngines.last, p.calleeEngines.last)) {
            // Made for the call's suite before any SDP, and keyed for that same suite: nothing is remade.
            assertEquals(MediaSuite.AES_128_GCM, e.madeFor)
            assertEquals(MediaSuite.AES_128_GCM, e.suite)
        }
    }

    @Test
    fun aSuiteListChangedOnTheWayGivesNoCall() = runTest {
        val p = pair(both, both)
        p.x.onOffer = { it.replace("a=vettid-media-suites:1", "a=vettid-media-suites:2 1") }
        talk(p)
        // The callee answers 1 from the changed list, the caller derives with the list it sent: both set keys for
        // suite 1, but not the same keys: nothing decrypts, both end the call.
        assertEquals(MediaSuite.AES_128_GCM, p.callerEngines.last.suite)
        assertEquals(MediaSuite.AES_128_GCM, p.calleeEngines.last.suite)
        assertFalse(p.callerEngines.last.sendKey.contentEquals(p.calleeEngines.last.receiveKey))
        assertEquals(CallEnd.NOT_ENCRYPTED, (p.caller.state.value as CallState.Ended).reason)
        assertEquals(CallEnd.NOT_ENCRYPTED, (p.callee.state.value as CallState.Ended).reason)
        assertTrue(p.callerEngines.last.closed && p.calleeEngines.last.closed)
    }

    @Test
    fun aChoiceRewrittenOnTheWayGivesNoCall() = runTest {
        // A choice that was never offered is refused when it is read: the caller sets no key at all.
        for ((a, b) in listOf(one to both, both to both)) {
            val q = pair(a, b)
            q.x.onAnswer = { it.replace("a=vettid-media-suite:1", "a=vettid-media-suite:2") }
            talk(q)
            assertEquals(CallEnd.NOT_ENCRYPTED, (q.caller.state.value as CallState.Ended).reason)
            assertNull(q.callerEngines.last.suite)
            // (VAULT-MESSAGING 0.100.26) The callee is told why: not_encrypted, and shows the same.
            assertEquals("the callee is told", CallEnd.NOT_ENCRYPTED, (q.callee.state.value as CallState.Ended).reason)
        }
    }

    @Test
    fun aCallStartNeverOffersAnythingButSuiteOne() {
        // Guard (VAULT-MESSAGING "Call forms" rule 3, "Mixed releases"): whatever the engine can do, what a
        // `call.start` offers is [1] or nothing, until form 1 is retired.
        val s = FakeSignalling()
        for (suites in listOf(one, both, listOf(MediaSuite.AES_256_GCM), MediaSuite.entries.toList(), emptyList())) {
            val offered = s.offerable(suites)
            assertTrue("$suites -> $offered", offered.isEmpty() || offered == one)
            assertEquals(MediaSuite.AES_128_GCM in suites, offered == one)
        }
    }

    @Test
    fun aDeviceWithoutSuiteOnePlacesNoFormOneCall() = runTest {
        val p = pair(listOf(MediaSuite.AES_256_GCM), one)
        p.caller.call("peer")
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, (p.caller.state.value as CallState.Ended).reason)
        assertTrue("nothing was sent", p.x.caller.sent.isEmpty())
    }

    @Test
    fun aFormOneOfferWithoutSuiteOneDoesNotRing() = runTest {
        val p = pair(one, both)
        p.x.onOffer = { it.replace("a=vettid-media-suites:1", "a=vettid-media-suites:2") }
        p.caller.call("peer")
        runCurrent()
        assertTrue("the callee's engine was never made", p.calleeEngines.created.isEmpty())
        assertFalse(p.callee.state.value is CallState.Live)
    }

    @Test
    fun keysForAnotherSuiteThanTheCryptorsWereMadeForEndTheCall() = runTest {
        // The engine never remakes its cryptors: keys for another suite are refused, and the call ends as not encrypted.
        val s = FakeSignalling()
        val e = FakeEngines(both)
        val m = machine(s, e)
        s.answerResult = { fourKeys(MediaSuite.AES_256_GCM, 1, 2) }
        s.deliver(offer())
        runCurrent()
        m.answer()
        runCurrent()
        assertEquals(MediaSuite.AES_128_GCM, e.last.madeFor)
        assertNull("no key was taken", e.last.suite)
        assertEquals(CallEnd.NOT_ENCRYPTED, m.ended().reason)
        assertTrue(e.last.closed)
    }

    /**
     * The vault's end for this very call came before `call.start` was answered: the call is let go on the replay, and the
     * signalling is told to let it go too, whatever it remembered. (That no address is gathered for it is pinned by
     * [aGlareLostBeforeItWasPlacedGathersNoAddress]: here the replay closes the lane before queued work could run.)
     */
    @Test
    fun aCallWhoseEndCameBeforeItWasPlacedIsDropped() = runTest {
        val m = machine()
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.End(CALL_ID, "busy"))
        runCurrent()
        signalling.startGate!!.send(Unit)
        runCurrent()
        assertEquals(CallEnd.BUSY, m.ended().reason)
        assertEquals(listOf(CALL_ID), signalling.dropped)
        assertTrue(signalling.sent.none { it.startsWith("end") })
    }

    /**
     * The same for a glare lost before the start was answered: no address is gathered for the lost call, its media goes,
     * and it waits for the winner as before; with no winner, busy at the ring timer.
     */
    @Test
    fun aGlareLostBeforeItWasPlacedGathersNoAddress() = runTest {
        val m = machine()
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        signalling.startGate!!.send(Unit)
        runCurrent()
        val lost = engines.last
        assertTrue(lost.calls.none { it.startsWith("startGathering") })
        assertTrue(lost.closed)
        assertEquals("waits for the winner", CALL_ID, m.live().callId)
        advanceTimeBy(MAX_WAIT_MS)
        runCurrent()
        assertEquals(CallEnd.BUSY, m.ended().reason)
        assertEquals(listOf(CALL_ID), signalling.dropped)
    }

    /** However a call ends (the member, the vault, a timer), the signalling is told to let it go, once. */
    @Test
    fun everyEndedCallIsDroppedFromTheSignalling() = runTest {
        val m = machine()
        m.call("conn-1")
        runCurrent()
        m.hangUp()
        runCurrent()
        assertEquals(listOf(CALL_ID), signalling.dropped)
        m.dismiss()
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.HANGUP))
        runCurrent()
        assertEquals(listOf(CALL_ID, CALL_ID), signalling.dropped)
        m.dismiss()
        signalling.deliver(offer())
        runCurrent()
        advanceTimeBy(MAX_WAIT_MS)
        runCurrent()
        assertEquals(CallEnd.MISSED, m.ended().reason)
        assertEquals(listOf(CALL_ID, CALL_ID, CALL_ID), signalling.dropped)
    }

    /**
     * From a lock (the phase closed, then [CallMachine.vaultLocking]) no call is placed until the phase is open again: also
     * not a request already waiting in the inbox when the lock began. Nothing of it starts: no session, no engine, no `call.start`.
     */
    @Test
    fun noCallIsPlacedFromALockUntilTheVaultIsOpenAgain() = runTest {
        val m = machine()
        m.call("conn-1") // waiting in the inbox
        m.locking()
        runCurrent()
        m.call("conn-1")
        runCurrent()
        assertEquals(CallState.Idle, m.state.value)
        assertTrue(engines.created.isEmpty())
        assertTrue(signalling.sent.isEmpty())
        open = true
        m.call("conn-1")
        runCurrent()
        assertEquals(CallPhase.CALLING, m.live().phase)
        assertEquals(listOf("start(conn-1, [1])"), signalling.sent)
    }

    /** Nor does an offer ring, or a ringing call get answered, from [CallMachine.vaultLocking]: the lock declines it. */
    @Test
    fun noOfferRingsAndNoneIsAnsweredFromALock() = runTest {
        val m = machine()
        signalling.deliver(offer())
        m.locking()
        runCurrent()
        assertEquals("delivered as the lock began: not rung", CallState.Idle, m.state.value)
        assertTrue(signalling.sent.isEmpty())
        assertEquals("and let go in the signalling", listOf(CALL_ID), signalling.dropped)
        open = true
        signalling.deliver(offer())
        runCurrent()
        assertEquals(CallPhase.INCOMING, m.live().phase)
        m.answer()
        m.locking()
        runCurrent()
        assertEquals(CallEnd.LOCKED, m.ended().reason)
        assertTrue(engines.created.isEmpty())
        assertTrue(signalling.sent.none { it.startsWith("answer") })
        assertEquals("end($CALL_ID, decline)", signalling.sent.last())
    }

    /** A ringing outgoing call with the connection's own offer held (a glare's winner, perhaps). */
    private fun TestScope.ringingWithHeldOffer(m: CallMachine) {
        placed(m)
        signalling.deliver(offer(GLARE_ID))
        runCurrent()
    }

    /**
     * The vault's end of this call (declined) was waiting when the lock began: the call ends, and its held offer is not
     * rung on a phone that is locking (nobody would see it, and the lock's hang-up would decline it).
     */
    @Test
    fun aHeldOfferIsNotRungWhenTheCallEndsAsTheLockBegins() = runTest {
        val m = machine()
        ringingWithHeldOffer(m)
        signalling.afterNext = { m.locking() }
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.DECLINE))
        runCurrent()
        assertEquals(CallEnd.DECLINED, m.ended().reason)
        assertTrue(signalling.sent.none { it.startsWith("ringing") || it.startsWith("end(") })
        assertTrue("the held offer is let go in the signalling too", GLARE_ID in signalling.dropped)
    }

    /** The glare's end naming the held offer was waiting when the lock began: the winner is not answered. */
    @Test
    fun aHeldWinnerIsNotAnsweredWhenTheGlaresEndComesAsTheLockBegins() = runTest {
        val m = machine()
        ringingWithHeldOffer(m)
        signalling.afterNext = { m.locking() }
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        assertEquals(CallEnd.LOCKED, m.ended().reason)
        assertEquals("no engine for the winner", 1, engines.created.size)
        assertTrue(signalling.sent.none { it.startsWith("answer") || it.startsWith("end(") })
        assertTrue("the winner is let go in the signalling too", GLARE_ID in signalling.dropped)
    }

    /** A lost glare waits for its winner; the winner's offer was waiting when the lock began: it is not answered. */
    @Test
    fun aWinnersOfferIsNotAnsweredWhenItComesAsTheLockBegins() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        signalling.afterNext = { m.locking() }
        signalling.deliver(offer(GLARE_ID))
        runCurrent()
        assertEquals(CallEnd.LOCKED, m.ended().reason)
        assertEquals("no engine for the winner", 1, engines.created.size)
        assertTrue(signalling.sent.none { it.startsWith("answer") || it.startsWith("end(") })
        assertTrue("the winner's offer is let go in the signalling too", GLARE_ID in signalling.dropped)
    }

    /** Another call's end held while the start was out does not stop this call's gathering. */
    @Test
    fun anotherCallsEndHeldWhileTheStartWasOutLeavesTheGatheringAlone() = runTest {
        val m = machine()
        signalling.startGate = Channel(1)
        m.call("conn-1")
        runCurrent()
        signalling.deliver(SignalEvent.End("01JB2Z6V9K3M4N5P6Q7R8S9T77", CallReason.HANGUP))
        runCurrent()
        signalling.startGate!!.send(Unit)
        runCurrent()
        assertEquals(CallPhase.CALLING, m.live().phase)
        assertTrue(engines.last.calls.contains("startGathering(0)"))
    }

    /**
     * Starts the member hung up while the vault was answering are let go when it does, every one of them, however many
     * there are: their keys go.
     */
    @Test
    fun everyStartAnsweredForNoSessionIsDropped() = runTest {
        val m = machine()
        signalling.startGate = Channel(Channel.UNLIMITED)
        repeat(STARTS) {
            m.call("conn-1")
            runCurrent()
            m.hangUp()
            runCurrent()
            m.dismiss()
            runCurrent()
        }
        repeat(STARTS) { signalling.startGate!!.trySend(Unit) }
        runCurrent()
        assertEquals(List(STARTS) { CALL_ID }, signalling.dropped)
    }

    /** The other side's answer was waiting when the lock began: it is not taken, its keys go, and the lock ends the call. */
    @Test
    fun anAnswerWaitingAsTheLockBeginsIsNotTaken() = runTest {
        val m = machine()
        placed(m)
        val seen = mutableListOf<CallState>()
        backgroundScope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { m.state.collect { seen += it } }
        val a = answer()
        signalling.afterNext = { m.locking() }
        signalling.deliver(a)
        runCurrent()
        assertEquals(CallEnd.LOCKED, m.ended().reason)
        assertTrue("never connecting: $seen", seen.none { it is CallState.Live && it.phase == CallPhase.CONNECTING })
        assertTrue(a.keys.send.all { it == 0.toByte() } && a.keys.receive.all { it == 0.toByte() })
        assertEquals("end($CALL_ID, hangup)", signalling.sent.last())
    }

    /**
     * A closed vault with no hang-up of the lock coming (a lock an unlock overtook, its hook doing nothing): an answer or a
     * glare's winner the machine refuses ends the call there and then, not at the ring timer.
     */
    @Test
    fun aRefusedAnswerOrWinnerEndsTheCallWithoutWaitingForTheLocksHangUp() = runTest {
        val m = machine()
        placed(m)
        open = false
        signalling.deliver(answer())
        runCurrent()
        assertEquals(CallEnd.LOCKED, m.ended().reason)
        assertEquals("end($CALL_ID, hangup)", signalling.sent.last())

        val s2 = FakeSignalling()
        val m2 = machine(s2)
        m2.call("conn-1")
        runCurrent()
        s2.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        open = false
        s2.deliver(offer(GLARE_ID))
        runCurrent()
        assertEquals(CallEnd.LOCKED, m2.ended().reason)
        assertTrue("the vault ended the lost call already: nothing sent", s2.sent.none { it.startsWith("end(") || it.startsWith("answer") })
        assertTrue(GLARE_ID in s2.dropped)

        // A held winner, and the glare's end with the vault closed: not answered, the lost call ends at once, nothing sent.
        val s3 = FakeSignalling()
        val m3 = machine(s3)
        m3.call("conn-1")
        runCurrent()
        s3.deliver(offer(GLARE_ID))
        runCurrent()
        open = false
        s3.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        runCurrent()
        assertEquals(CallEnd.LOCKED, m3.ended().reason)
        assertTrue(s3.sent.none { it.startsWith("end(") || it.startsWith("answer") })
        assertTrue(GLARE_ID in s3.dropped)
    }

    /** With the vault open, a held offer the call does not ring (the member hung up) is let go in the signalling too. */
    @Test
    fun aHeldOfferNotRungAfterTheMembersHangUpIsLetGo() = runTest {
        val m = machine()
        placed(m)
        signalling.deliver(offer(GLARE_ID))
        runCurrent()
        m.hangUp()
        runCurrent()
        assertEquals(CallEnd.HUNG_UP, m.ended().reason)
        assertTrue(signalling.sent.none { it.startsWith("ringing") })
        assertTrue(GLARE_ID in signalling.dropped)
    }

    /** The phase alone decides, read live: a lock and an unlock that came and went start calls again with nothing to clear. */
    @Test
    fun callsArePlacedAgainOnceThePhaseIsOpenWithNothingToClear() = runTest {
        val m = machine()
        open = false
        m.call("conn-1")
        runCurrent()
        assertEquals(CallState.Idle, m.state.value)
        open = true
        m.call("conn-1")
        runCurrent()
        assertEquals(CallPhase.CALLING, m.live().phase)
    }

    /**
     * The app's scope runs on Dispatchers.Default: a message handled from the constructor could find a property of the
     * machine, or of the controller that built it, not set yet. Nothing is handled until [CallMachine.start], even an
     * offer already waiting on an eager dispatcher; then it is, and the machine starts once.
     */
    @Test
    fun nothingIsHandledUntilTheMachineIsStarted() = runTest {
        signalling.channel.send(offer())
        val eager = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val m = CallMachine(
            signalling, engines, eager, { T0.plusMillis(testScheduler.currentTime) }, { testScheduler.currentTime },
            config = { MediaConfig() }, vaultOpen = { open },
        )
        assertEquals("not handled from the constructor", CallState.Idle, m.state.value)
        m.start()
        assertEquals(CallPhase.INCOMING, m.live().phase)
        assertThrows(IllegalStateException::class.java) { m.start() }
    }

    private companion object {
        /** Longer than any ring or wait of the default timings. */
        const val MAX_WAIT_MS = 10 * 60_000L

        /** More starts than the old list of abandoned starts held (8). */
        const val STARTS = 9
    }
}
