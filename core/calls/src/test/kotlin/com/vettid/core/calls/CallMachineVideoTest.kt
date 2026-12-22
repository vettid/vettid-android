package com.vettid.core.calls

import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.vault.CallReason
import com.vettid.core.vault.ReceivedUpdate
import com.vettid.core.vault.UpdateWindow
import com.vettid.core.vault.VaultOpException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

/**
 * (C4, VAULT-MESSAGING 0.98.0 "Media in an update"; the lead's rulings GC #21315, #21537) Video in the call machine: a
 * video call placed and answered by the member's choice; video added and dropped by update; a drop applied at once and
 * pending until an audio offer is answered and applied; the other side's offer to add video asked of the member; the
 * failed-change count; the 12 h end; a second video stream.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // one class: every test shares the fakes and the helpers above
class CallMachineVideoTest {
    private val signalling = FakeSignalling()
    private val engines = FakeEngines(make = { FakeEngine().also { it.videoCapable = true } })

    private fun TestScope.machine(timings: CallTimings = CallTimings()) = CallMachine(
        signalling, engines, backgroundScope, { T0.plusMillis(testScheduler.currentTime) }, { testScheduler.currentTime },
        timings,
    ).also { it.start() }

    private fun keys() = fourKeys(MediaSuite.AES_128_GCM, 5, 6)
    private fun live(m: CallMachine) = m.state.value as CallState.Live
    private fun updatesSent() = signalling.sent.filter { it.startsWith("update") }
    private fun gate() = kotlinx.coroutines.channels.Channel<Unit>(1)

    private val answerSdp = "v=0\r\ns=answer\r\nm=audio 9 X 111\r\n"

    /** An outgoing form 2 call, active: with video when [video], answered with video when [answeredVideo]. */
    private fun TestScope.callerActive(m: CallMachine, video: Boolean = false, answeredVideo: Boolean = video): FakeEngine {
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
        m.call("conn-1", video)
        runCurrent()
        signalling.deliver(SignalEvent.Answer(CALL_ID, answerSdp + if (answeredVideo) VIDEO_SECTION else "", keys(), formTwo = true))
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        return engine
    }

    /** An incoming form 2 call of [media], answered here [withVideo] or not, and active. */
    private fun TestScope.calleeActive(m: CallMachine, media: String = CallWire.MEDIA_AUDIO, withVideo: Boolean = false): FakeEngine {
        signalling.deliver(
            SignalEvent.Offer(
                CALL_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true, media,
            ),
        )
        runCurrent()
        m.answer(withVideo)
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        return engine
    }

    private fun update(role: String, seq: Int, media: String, lasts: Long = 30) = SignalEvent.Update(
        ReceivedUpdate(
            CALL_ID, seq, role, media, "v=0\r\ns=peer\r\n",
            if (role == ReceivedUpdate.ROLE_OFFER) UpdateWindow(T0.plusSeconds(lasts), T0) else null,
        ),
    )

    // --- a video call ---

    @Test
    fun aVideoCallAnsweredWithVideoCarriesIt() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        assertEquals(listOf("offer"), engine.videoCalls)
        assertTrue(live(m).video)
    }

    @Test
    fun aVideoCallAnsweredWithoutVideoIsAVoiceCall() = runTest {
        val m = machine()
        callerActive(m, video = true, answeredVideo = false)
        assertFalse("no one-way video", live(m).video)
    }

    @Test
    fun aVideoCallAnsweredWithoutVideoIsAVoiceCallHere() = runTest {
        val m = machine()
        val engine = calleeActive(m, CallWire.MEDIA_VIDEO, withVideo = false)
        assertEquals(listOf("answer(decline)"), engine.videoCalls)
        assertFalse(live(m).video)
    }

    @Test
    fun aVideoCallAnsweredWithVideoByTheMembersChoice() = runTest {
        val m = machine()
        val engine = calleeActive(m, CallWire.MEDIA_VIDEO, withVideo = true)
        assertEquals(listOf("answer(accept)"), engine.videoCalls)
        assertTrue(live(m).video)
    }

    @Test
    fun anEngineWithoutVideoPlacesAVoiceCall() = runTest {
        val plain = FakeEngines()
        val m = CallMachine(
            signalling, plain, backgroundScope, { T0.plusMillis(testScheduler.currentTime) }, { testScheduler.currentTime },
        ).also { it.start() }
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
        m.call("conn-1", video = true)
        runCurrent()
        assertEquals(emptyList<String>(), plain.last.videoCalls)
    }

    // --- adding and dropping video ---

    @Test
    fun theMemberAddsVideoAndTheOtherSideAccepts() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        assertEquals(listOf("updateOffer(1, video)"), updatesSent())
        assertFalse("not before it is applied", live(m).video)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(live(m).video)
    }

    @Test
    fun theOtherSideSaysNoToVideo() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertFalse(live(m).video)
        assertEquals("the other side's no is not a failure", 0, m.changeFailures.value)
    }

    @Test
    fun aDropAppliesAtOnceAndStaysPendingUntilAnAudioOfferIsAnsweredAndApplied() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.setVideo(false)
        runCurrent()
        assertFalse("off here at once", live(m).video)
        assertEquals(false, engine.cameraOn)
        assertEquals(listOf("updateOffer(1, audio)"), updatesSent())
        assertEquals("counted once", 1, m.changeFailures.value)
        // Still pending: the other side's offer to add video is answered audio without asking.
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertFalse(live(m).videoAsked)
        assertEquals(listOf("updateOffer(1, audio)", "updateAnswer(2, audio)"), updatesSent())
        // Tried again 30 s after its failure; answered and applied, the drop is done. Not counted again.
        signalling.updateOfferResult = { UpdateWindow(T0.plusSeconds(30), T0) }
        advanceTimeBy(30_001)
        assertEquals("updateOffer(3, audio)", updatesSent().last())
        assertEquals(1, m.changeFailures.value)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 3, CallWire.MEDIA_AUDIO))
        runCurrent()
        // A later offer to add video is asked of the member again.
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 4, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(live(m).videoAsked)
    }

    /**
     * (GC #21537) A re-add after a drop turns the camera on again, the member's own choice, once the answer has video
     * (ANDROID-PLAN 0.1.148; the review of part 4): not while asking.
     */
    @Test
    fun aReAddTurnsTheCameraBackOn() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        m.setVideo(false)
        runCurrent()
        assertEquals(false, engine.cameraOn)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        m.setVideo(true)
        runCurrent()
        assertEquals("updateOffer(2, video)", updatesSent().last())
        assertEquals("not while asking", false, engine.cameraOn)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 2, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(true, engine.cameraOn)
    }

    /** A glare lost by the member's add-video offer re-sends it, and is no failure. */
    @Test
    fun aGlareLostByAnAddReSendsItAndIsNoFailure() = runTest {
        val m = machine()
        calleeActive(m)
        m.setVideo(true)
        runCurrent()
        assertEquals(listOf("updateOffer(1, video)"), updatesSent())
        // The caller's ICE restart (audio) wins.
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals(listOf("updateOffer(1, video)", "updateAnswer(1, audio)", "updateOffer(2, video)"), updatesSent())
        assertEquals(0, m.changeFailures.value)
    }

    /** ("Glare inside a call") A lost video offer, and the caller's video offer: answered with video without asking. */
    @Test
    fun aLostVideoOfferAnswersTheCallersVideoWithoutAsking() = runTest {
        val m = machine()
        calleeActive(m)
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertFalse(live(m).videoAsked)
        assertEquals("updateAnswer(1, video)", updatesSent()[1])
    }

    /** An ICE restart applied after the member asked for video does not take the wish away: the add still goes. */
    @Test
    fun anUnrelatedUpdateDoesNotUndoTheMembersWish() = runTest {
        val m = machine()
        callerActive(m)
        val g = gate()
        signalling.updateGate = g
        m.networkChanged()
        advanceTimeBy(2_001)
        m.setVideo(true) // while the restart (audio) is out
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        signalling.updateGate = null
        g.trySend(Unit)
        runCurrent()
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(2, video)"), updatesSent())
    }


    @Test
    fun aFailedAddIsCountedAndTheCallStaysAsItWas() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.setVideo(true)
        runCurrent()
        assertEquals(1, m.changeFailures.value)
        assertFalse(live(m).video)
        // A later change of network is no member's change: not counted, and it carries audio.
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals("a refused offer raises no seq", "updateOffer(1, audio)", updatesSent().last())
        assertEquals(1, m.changeFailures.value)
    }

    // --- the other side's offer to add video ---

    @Test
    fun theMemberIsAskedAndChooses() = runTest {
        val m = machine()
        val engine = callerActive(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(live(m).videoAsked)
        assertEquals("nothing answered yet", emptyList<String>(), updatesSent())
        m.answerVideoOffer(true)
        runCurrent()
        assertFalse(live(m).videoAsked)
        assertEquals(listOf("answer(accept)"), engine.videoCalls)
        assertEquals(listOf("updateAnswer(1, video)"), updatesSent())
        assertTrue(live(m).video)
    }

    @Test
    fun theMemberSaysNo() = runTest {
        val m = machine()
        val engine = callerActive(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        m.answerVideoOffer(false)
        runCurrent()
        assertEquals(listOf("answer(decline)"), engine.videoCalls)
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
        assertFalse(live(m).video)
    }

    /** ("Changing a call") No choice by exp - 5 s: answered audio; nothing turned on, and a late choice does nothing. */
    @Test
    fun noChoiceByExpMinusFiveSecondsAnswersAudio() = runTest {
        val m = machine()
        val engine = callerActive(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO, lasts = 10))
        runCurrent()
        advanceTimeBy(4_999)
        assertTrue(live(m).videoAsked)
        advanceTimeBy(2)
        assertFalse(live(m).videoAsked)
        assertEquals(listOf("updateAnswer(1, audio)"), updatesSent())
        assertEquals(listOf("answer(decline)"), engine.videoCalls)
        m.answerVideoOffer(true)
        runCurrent()
        assertEquals("too late", listOf("updateAnswer(1, audio)"), updatesSent())
    }

    @Test
    fun aVideoOfferInAVideoCallIsAnsweredWithVideoWithoutAsking() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertFalse(live(m).videoAsked)
        assertEquals(listOf("offer", "answer(accept)"), engine.videoCalls)
        assertEquals(listOf("updateAnswer(1, video)"), updatesSent())
    }

    @Test
    fun noOwnOfferWhileTheMemberIsAsked() = runTest {
        val m = machine()
        callerActive(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(emptyList<String>(), updatesSent())
        m.answerVideoOffer(false)
        runCurrent()
        assertEquals(listOf("updateAnswer(1, audio)", "updateOffer(2, audio)"), updatesSent())
    }

    // --- the 12 h end, and a second video stream ---

    @Test
    fun everyCallEndsTwelveHoursAfterItsAnswer() = runTest {
        val m = machine(CallTimings(maxCall = Duration.ofMinutes(5), diagnosticsEvery = Duration.ofHours(1)))
        callerActive(m, video = true)
        advanceTimeBy(Duration.ofMinutes(5).toMillis() - 10)
        assertTrue(m.state.value is CallState.Live)
        advanceTimeBy(20)
        assertEquals(CallEnd.HUNG_UP, (m.state.value as CallState.Ended).reason)
    }

    @Test
    fun aSecondConcurrentVideoStreamThatLastsEndsTheCall() = runTest {
        val m = machine(CallTimings(diagnosticsEvery = Duration.ofSeconds(1)))
        val engine = callerActive(m, video = true)
        var n = 0L
        // One stream receiving, and an old one that ended (its count no longer moves): not a second.
        engine.videoPackets[1L] = 500
        repeat(6) {
            n += 100
            engine.videoPackets[2L] = n
            advanceTimeBy(1_000)
        }
        assertTrue(m.state.value is CallState.Live)
        // Two receiving at once, for a moment (a re-add's overlap): nothing; for 3 s: the call ends.
        engine.videoPackets[3L] = 0
        var k = 0L
        repeat(2) {
            n += 100
            k += 100
            engine.videoPackets[2L] = n
            engine.videoPackets[3L] = k
            advanceTimeBy(1_000)
        }
        engine.videoPackets.remove(2L)
        repeat(3) {
            k += 100
            engine.videoPackets[3L] = k
            advanceTimeBy(1_000)
        }
        assertTrue(m.state.value is CallState.Live)
        engine.videoPackets[4L] = 0
        var q = 0L
        repeat(6) {
            k += 100
            q += 100
            engine.videoPackets[3L] = k
            engine.videoPackets[4L] = q
            advanceTimeBy(1_000)
        }
        assertEquals(CallEnd.NOT_ENCRYPTED, (m.state.value as CallState.Ended).reason)
        // (VAULT-MESSAGING 0.100.26) The other side is told why.
        assertEquals("end($CALL_ID, not_encrypted)", signalling.sent.last { it.startsWith("end") })
    }


    /** (GC #21334) The camera stops in the background and comes back with the app; a video turned on meanwhile waits. */
    @Test
    fun theCameraStopsInTheBackground() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        m.appInBackground(true)
        runCurrent()
        assertEquals(false, engine.cameraOn)
        m.appInBackground(false)
        runCurrent()
        assertEquals(true, engine.cameraOn)
    }


    /** The drop's retry holds back no ICE restart: the restart carries the drop itself (audio) at once. */
    @Test
    fun aRestartDuringTheDropsWaitGoesAtOnceAndCarriesIt() = runTest {
        val m = machine()
        callerActive(m, video = true)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.setVideo(false)
        runCurrent()
        signalling.updateOfferResult = { UpdateWindow(T0.plusSeconds(30), T0) }
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(1, audio)"), updatesSent())
    }

    /** The other side's no to the member's add closes the change: a later unrelated failure is not the member's. */
    @Test
    fun aDeclinedAddClosesTheChange() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(0, m.changeFailures.value)
    }

    /** A failed drop is tried again at most five times. */
    /**
     * (The lead's ruling GC #21795 item 3) A failed drop is tried again while it is pending, 30 s doubling to at most 10
     * minutes between tries, with no count; one failed drop counts once.
     */
    @Test
    fun aDropIsTriedAgainWithABackoff() = runTest {
        val m = machine()
        callerActive(m, video = true)
        val at = mutableListOf<Long>()
        signalling.updateOfferResult = {
            at += testScheduler.currentTime
            throw VaultOpException("call.update", "limit")
        }
        m.setVideo(false)
        runCurrent()
        advanceTimeBy(4_000_000)
        val gaps = at.zipWithNext { a, b -> (b - a) / 1_000 }
        assertEquals("30 s doubling to 10 minutes, with no count", listOf(30L, 60, 120, 240, 480, 600, 600, 600), gaps.take(8))
        assertTrue("still tried after the old five", gaps.size > 6)
        assertEquals("one failed drop counts once, whatever its retries", 1, m.changeFailures.value)
    }

    /** (Item 3) The other side's audio offer, answered and applied, ends a pending drop: no more tries. */
    @Test
    fun thePeersAudioOfferEndsAPendingDrop() = runTest {
        val m = machine()
        callerActive(m, video = true)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.setVideo(false)
        runCurrent()
        signalling.updateOfferResult = { UpdateWindow(T0.plusSeconds(30), T0) }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2, CallWire.MEDIA_AUDIO))
        runCurrent()
        advanceTimeBy(3_600_000)
        val offers = updatesSent().filter { it.startsWith("updateOffer") }
        assertEquals("no drop retry after both sides agreed on audio", listOf("updateOffer(1, audio)"), offers)
    }

    /** (Item 4) Drop, video again while the drop is out, drop again: the last choice stands, no video offer follows. */
    @Test
    fun aDropAgainCancelsTheWaitingReAdd() = runTest {
        val m = machine()
        callerActive(m, video = true)
        m.setVideo(false)
        runCurrent()
        m.setVideo(true)
        m.setVideo(false)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals(listOf("updateOffer(1, audio)"), updatesSent())
        assertFalse(live(m).video)
    }

    /** (Item 4) A re-add that waited for the drop and then fails is counted, and the wish ends. */
    @Test
    fun aReAddAfterTheDropThatFailsIsCounted() = runTest {
        val m = machine()
        callerActive(m, video = true)
        m.setVideo(false)
        runCurrent()
        m.setVideo(true) // waits for the drop's offer
        runCurrent()
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals("the re-add went", "updateOffer(2, video)", updatesSent().last())
        assertEquals("and failed, counted", 1, m.changeFailures.value)
        advanceTimeBy(3_600_000)
        assertEquals("the wish ended: not sent again", 1, updatesSent().count { it == "updateOffer(2, video)" })
    }

    /** (The lead's ruling on #474) A re-add while the drop's audio offer is out goes once it is applied. */
    @Test
    fun aReAddWhileTheDropIsOutGoesOnceItIsApplied() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        m.setVideo(false)
        runCurrent()
        m.setVideo(true) // the drop's offer (1) is out
        runCurrent()
        assertEquals(0, m.changeFailures.value)
        assertEquals(listOf("updateOffer(1, audio)"), updatesSent())
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(2, video)"), updatesSent())
        assertEquals("the camera waits for the answer", false, engine.cameraOn)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 2, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(true, engine.cameraOn)
    }

    /** (The lead's ruling on #474) A re-add while a failed drop waits for its retry: an ordinary failure, the drop pending. */
    @Test
    fun aReAddWhileAFailedDropWaitsIsRefused() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.setVideo(false)
        runCurrent()
        assertEquals(1, m.changeFailures.value)
        m.setVideo(true)
        runCurrent()
        assertEquals("counted", 2, m.changeFailures.value)
        assertEquals(false, engine.cameraOn)
        assertEquals(listOf("updateOffer(1, audio)"), updatesSent())
        // The drop's retry still goes, audio (I2c: counted).
        signalling.updateOfferResult = { UpdateWindow(T0.plusSeconds(30), T0) }
        val before = updatesSent().size
        advanceTimeBy(30_001)
        assertEquals("one retry", before + 1, updatesSent().size)
        assertEquals("updateOffer(1, audio)", updatesSent().last())
    }

    /** (The lead's ruling on #474, item 1) A video answer to an ICE restart is not the member's change: not counted. */
    @Test
    fun aRestartsVideoAnswerIsNotCounted() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue("not used", engine.calls.contains("rollbackUpdate"))
        assertEquals(0, m.changeFailures.value)
    }

    /** (Item 4) An ICE restart that fails while the member's add is owed neither counts nor cancels it. */
    @Test
    fun aFailedRestartLeavesTheMembersChange() = runTest {
        val m = machine()
        callerActive(m)
        val g = gate()
        signalling.updateGate = g
        var first = true
        signalling.updateOfferResult = {
            if (first) {
                first = false
                throw VaultOpException("call.update", "limit")
            }
            UpdateWindow(T0.plusSeconds(30), T0)
        }
        m.networkChanged()
        advanceTimeBy(2_001)
        m.setVideo(true) // owed behind the restart
        runCurrent()
        signalling.updateGate = null
        g.trySend(Unit)
        runCurrent()
        assertEquals(0, m.changeFailures.value)
        assertEquals(listOf("updateOffer(1, audio)", "updateOffer(1, video)"), updatesSent())
    }

    /** (Item 3) The decrypt hold covers the camera: off until the first frame decrypts. */
    @Test
    fun theDecryptHoldCoversTheCamera() = runTest {
        val m = machine()
        signalling.deliver(
            SignalEvent.Offer(
                CALL_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true, CallWire.MEDIA_VIDEO,
            ),
        )
        runCurrent()
        m.answer(true)
        runCurrent()
        val engine = engines.last
        assertEquals("held", false, engine.cameraOn)
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        assertEquals(true, engine.cameraOn)
    }

    /** (Mutant S03) A second stream for 2 s, gone, then back for 2 s: the window starts again, the call goes on. */
    @Test
    fun aSecondStreamsWindowStartsAgainWhenItEnds() = runTest {
        val m = machine(CallTimings(diagnosticsEvery = Duration.ofSeconds(1)))
        val engine = callerActive(m, video = true)
        var a = 0L
        var b = 0L
        fun look(second: Boolean) {
            a += 100
            if (second) b += 100
            engine.videoPackets[1L] = a
            engine.videoPackets[2L] = b
        }
        repeat(2) { look(true); advanceTimeBy(1_000) }
        repeat(2) { look(false); advanceTimeBy(1_000) }
        repeat(2) { look(true); advanceTimeBy(1_000) }
        repeat(1) { look(false); advanceTimeBy(1_000) }
        assertTrue(m.state.value is CallState.Live)
    }

    /** (Mutant T02) The callee's side ends the call too, 12 h after its answer, with a hang-up. */
    @Test
    fun theCalleeEndsTheCallTwelveHoursAfterItsAnswer() = runTest {
        val m = machine(CallTimings(maxCall = Duration.ofMinutes(5), diagnosticsEvery = Duration.ofHours(1)))
        calleeActive(m, CallWire.MEDIA_VIDEO, withVideo = true)
        advanceTimeBy(Duration.ofMinutes(5).toMillis() - 10)
        assertTrue(m.state.value is CallState.Live)
        advanceTimeBy(20)
        assertEquals(CallEnd.HUNG_UP, (m.state.value as CallState.Ended).reason)
        assertTrue(signalling.sent.toString(), signalling.sent.contains("end($CALL_ID, hangup)"))
    }

    /** (Mutant W01) The other side's no ends the member's wish: a later restart carries audio, and video is not asked again. */
    @Test
    fun theOtherSidesNoEndsTheWish() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals("nothing re-sent", listOf("updateOffer(1, video)"), updatesSent())
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(listOf("updateOffer(1, video)", "updateOffer(2, audio)"), updatesSent())
        assertFalse(live(m).video)
    }

    // --- (C4 part 4) what the call screen shows and does ---

    /** "Camera" turns the camera off and on with no update; the choice holds through the background. */
    @Test
    fun theCameraButtonTurnsTheCameraOffAndOnWithNoUpdate() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        m.setCameraOn(false)
        runCurrent()
        assertEquals(false, engine.cameraOn)
        assertFalse(live(m).cameraOn)
        m.appInBackground(true)
        m.appInBackground(false)
        runCurrent()
        assertEquals("the member's choice holds", false, engine.cameraOn)
        m.setCameraOn(true)
        runCurrent()
        assertEquals(true, engine.cameraOn)
        assertTrue(live(m).cameraOn)
        assertEquals("no update for the camera", emptyList<String>(), updatesSent())
    }

    /** "Switch camera" changes the camera with no update; the self-view knows which one. */
    @Test
    fun switchCameraChangesTheCameraWithNoUpdate() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        assertTrue(live(m).frontCamera)
        m.switchCamera()
        runCurrent()
        assertEquals(1, engine.switches)
        assertFalse(live(m).frontCamera)
        assertEquals(emptyList<String>(), updatesSent())
    }

    /** A camera tap in a voice call does nothing. */
    @Test
    fun theCameraButtonsDoNothingInAVoiceCall() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.setCameraOn(false)
        m.switchCamera()
        runCurrent()
        assertEquals(0, engine.switches)
        assertTrue("never on", engine.cameraOn != true)
    }

    /** The incoming screen knows a video call; answered voice only, it is a voice call. */
    @Test
    fun theRingingScreenKnowsAVideoCall() = runTest {
        val m = machine()
        signalling.deliver(
            SignalEvent.Offer(
                CALL_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true, CallWire.MEDIA_VIDEO,
            ),
        )
        runCurrent()
        assertTrue(live(m).videoCall)
        m.answer(withVideo = false)
        runCurrent()
        assertFalse("answered voice only: a voice call", live(m).video)
    }

    @Test
    fun theVoiceCallShowsTheWaitForTheOtherSidesAnswer() = runTest {
        val m2 = machine()
        callerActive(m2)
        assertFalse(live(m2).videoCall)
        m2.setVideo(true)
        runCurrent()
        assertTrue("asking", live(m2).askingVideo)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertFalse(live(m2).askingVideo)
    }

    /** The other side's no to the member's ask: "{First} kept the call voice only.", once. */
    @Test
    fun theOtherSidesNoIsTold() = runTest {
        val m = machine()
        callerActive(m)
        val told = mutableListOf<CallNotice>()
        backgroundScope.launch { m.notices.collect { told += it.notice } }
        runCurrent()
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals(listOf(CallNotice.KEPT_VOICE_ONLY), told)
    }

    /** The other side dropped video: "{First} switched to a voice call."; a restart of a voice call says nothing. */
    @Test
    fun theOtherSidesDropIsTold() = runTest {
        val m = machine()
        calleeActive(m, CallWire.MEDIA_VIDEO, withVideo = true)
        val told = mutableListOf<CallNotice>()
        backgroundScope.launch { m.notices.collect { told += it.notice } }
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertFalse(live(m).video)
        assertEquals(listOf(CallNotice.SWITCHED_TO_VOICE), told)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals("a voice call's restart: nothing more", listOf(CallNotice.SWITCHED_TO_VOICE), told)
    }

    // --- (C4 part 4, the review) the camera decided in one place ---

    /** Asking, in the background, and the answer arriving there: the camera never runs until the app is back. */
    @Test
    fun theCameraNeverRunsWhileAskingOrInTheBackground() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.setVideo(true)
        runCurrent()
        assertTrue("asking: not on", engine.cameraOn != true)
        m.appInBackground(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(live(m).video)
        assertEquals("answered in the background: still off", false, engine.cameraOn)
        assertFalse(live(m).cameraRunning)
        m.appInBackground(false)
        runCurrent()
        assertEquals(true, engine.cameraOn)
        assertTrue(live(m).cameraRunning)
    }

    /** A placed video call's camera stops in the background too (it was on from the start). */
    @Test
    fun aPlacedVideoCallsCameraStopsInTheBackground() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        assertEquals(true, engine.cameraOn)
        m.appInBackground(true)
        runCurrent()
        assertEquals(false, engine.cameraOn)
    }

    /** The decrypt hold: the camera not running, and the screen knows it (no self-view, no switch). */
    @Test
    fun theHoldIsNotARunningCamera() = runTest {
        val m = machine()
        signalling.deliver(
            SignalEvent.Offer(
                CALL_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true, CallWire.MEDIA_VIDEO,
            ),
        )
        runCurrent()
        m.answer(true)
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        assertTrue(live(m).cameraOn)
        assertFalse("held", live(m).cameraRunning)
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        assertTrue(live(m).cameraRunning)
    }

    /** A restart of a video call answered audio (the other side's drop): "switched to a voice call", never "kept". */
    @Test
    fun aRestartAnsweredAudioInAVideoCallIsASwitch() = runTest {
        val m = machine()
        callerActive(m, video = true)
        val told = mutableListOf<CallNotice>()
        backgroundScope.launch { m.notices.collect { told += it.notice } }
        runCurrent()
        m.networkChanged()
        advanceTimeBy(2_001)
        assertEquals(listOf("updateOffer(1, video)"), updatesSent())
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals(listOf(CallNotice.SWITCHED_TO_VOICE), told)
        assertEquals("not the member's change", 0, m.changeFailures.value)
    }

    /** A switch the stack could not make changes nothing the screen shows. */
    @Test
    fun aFailedSwitchLeavesTheFacing() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        engine.emit(MediaEvent.Camera(front = true)) // as a stack that could not switch would leave it
        runCurrent()
        assertTrue(live(m).frontCamera)
        m.switchCamera()
        runCurrent()
        assertFalse(live(m).frontCamera)
    }

    /** (GC #21779) The decrypt hold is lifted by audio's first decrypted frame only: a video frame does not. */
    @Test
    fun aVideoFrameDoesNotLiftTheHold() = runTest {
        val m = machine()
        signalling.deliver(
            SignalEvent.Offer(
                CALL_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true, CallWire.MEDIA_VIDEO,
            ),
        )
        runCurrent()
        m.answer(true)
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK, video = true))
        runCurrent()
        assertTrue("still held after a video frame", live(m).microphoneHeld)
        assertFalse("and the camera does not run", live(m).cameraRunning)
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        assertFalse("lifted by audio's", live(m).microphoneHeld)
    }

    // --- (GC #21795 item 1) the camera decided in one place ---

    private suspend fun kotlinx.coroutines.test.TestScope.heldVideoCallee(m: CallMachine): FakeEngine {
        signalling.deliver(
            SignalEvent.Offer(
                CALL_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true, CallWire.MEDIA_VIDEO,
            ),
        )
        runCurrent()
        m.answer(true)
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        return engine
    }

    /** Back in front during the decrypt hold: the camera stays off until the first frame decrypts. */
    @Test
    fun aReturnDuringTheHoldDoesNotStartTheCamera() = runTest {
        val m = machine()
        val engine = heldVideoCallee(m)
        m.appInBackground(true)
        m.appInBackground(false)
        runCurrent()
        assertTrue("held", live(m).microphoneHeld)
        assertTrue("never on during the hold", engine.cameraOn != true)
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        assertEquals(true, engine.cameraOn)
    }

    /** An add waiting for its answer: no camera, also across the background; on once the answer has video, in front. */
    @Test
    fun anAddInFlightNeverRunsTheCamera() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.setVideo(true)
        runCurrent()
        assertTrue("not while asking", engine.cameraOn != true)
        m.appInBackground(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(live(m).video)
        assertTrue("answered in the background: still off", engine.cameraOn != true)
        m.appInBackground(false)
        runCurrent()
        assertEquals(true, engine.cameraOn)
    }

    /** An add made during the decrypt hold waits for the hold too. */
    @Test
    fun anAddDuringTheHoldWaitsForIt() = runTest {
        val m = machine()
        signalling.deliver(
            SignalEvent.Offer(
                CALL_ID, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
                MediaSuite.AES_128_GCM, true, CallWire.MEDIA_AUDIO,
            ),
        )
        runCurrent()
        m.answer(false)
        runCurrent()
        val engine = engines.last
        engine.emit(MediaEvent.Connection(MediaConnection.CONNECTED))
        runCurrent()
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue("video agreed during the hold", live(m).video)
        assertTrue("held: off", engine.cameraOn != true)
        engine.emit(MediaEvent.Cryptor(MediaDirection.RECEIVE, CryptorState.OK))
        runCurrent()
        assertEquals(true, engine.cameraOn)
    }

    // --- (GC #21795 item 6) what was only read ---

    private fun videoOffer(id: String) = SignalEvent.Offer(
        id, "conn-1", "v=0\r\ns=offer\r\n", T0.plusSeconds(45), Duration.ofSeconds(45), emptyList(),
        MediaSuite.AES_128_GCM, true, CallWire.MEDIA_VIDEO,
    )

    private suspend fun kotlinx.coroutines.test.TestScope.lostGlareAnswer(lostVideo: Boolean): List<String> {
        val m = machine()
        m.call("conn-1", lostVideo)
        runCurrent()
        signalling.deliver(SignalEvent.End(CALL_ID, CallReason.BUSY, supersededBy = GLARE_ID))
        signalling.deliver(videoOffer(GLARE_ID))
        runCurrent()
        assertEquals(GLARE_ID, live(m).callId)
        return engines.last.videoCalls.filter { it.startsWith("answer(") }
    }

    /** (I5a) A lost video call answers a video winner with video. */
    @Test
    fun aLostVideoCallAnswersAVideoWinnerWithVideo() = runTest {
        assertEquals(listOf("answer(accept)"), lostGlareAnswer(lostVideo = true))
    }

    /** (I5b) A lost voice call answers a video winner without video: a glare never turns the camera on. */
    @Test
    fun aLostVoiceCallAnswersAVideoWinnerWithoutVideo() = runTest {
        assertEquals(listOf("answer(decline)"), lostGlareAnswer(lostVideo = false))
    }

    /** (I6a/I6b) This device's answer to the other side's drop undone: the call shows no video and an audio offer follows. */
    @Test
    fun anUndoneAnswerToADropShowsItAndOffersAudio() = runTest {
        val m = machine()
        callerActive(m, video = true)
        signalling.updateAnswerResult = { throw VaultOpException("call.update", "limit") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertFalse("the call shows no video", live(m).video)
        signalling.updateAnswerResult = {}
        advanceTimeBy(60_000)
        assertTrue("an audio offer follows: ${updatesSent()}", updatesSent().any { it.startsWith("updateOffer(") && it.endsWith("audio)") })
    }

    /** (I6b) An undone answer to the other side's restart of a voice call changes nothing and offers nothing. */
    @Test
    fun anUndoneAnswerToAVoiceRestartOffersNothing() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateAnswerResult = { throw VaultOpException("call.update", "limit") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        advanceTimeBy(60_000)
        assertTrue("nothing offered: ${updatesSent()}", updatesSent().none { it.startsWith("updateOffer(") })
    }

    /** (I4) busy, and a stale seq, re-send the change: neither is counted as a failure. */
    @Test
    fun busyAndAStaleSeqAreNotCounted() = runTest {
        val m = machine()
        callerActive(m)
        var attempt = 0
        signalling.updateOfferResult = {
            when (attempt++) {
                0 -> throw VaultOpException("call.update", "busy")
                1 -> throw VaultOpException("call.update", "bad_request", "", buildJsonObject { put("highest", 3) })
                else -> UpdateWindow(T0.plusSeconds(30), T0)
            }
        }
        m.setVideo(true)
        advanceTimeBy(65_000)
        assertTrue("re-sent: ${updatesSent()}", updatesSent().size >= 3)
        assertEquals(0, m.changeFailures.value)
    }

    /** (Nit O14) A second Video tap while video is on its way sends nothing more. */
    @Test
    fun aSecondVideoTapSendsNothingMore() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        advanceTimeBy(60_000)
        assertEquals("no duplicate after the answer either", listOf("updateOffer(1, video)"), updatesSent())
    }

    // --- (GC #21826) Fable's four ---

    /** (A6) An audio call's caller never has video set by an answer, whatever its SDP carries. */
    @Test
    fun anAudioCallsAnswerNeverSetsVideo() = runTest {
        val m = machine()
        callerActive(m, video = false, answeredVideo = true)
        assertFalse(live(m).video)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.declinedAsk(byTap: Boolean): FakeEngine {
        val m = machine()
        val engine = callerActive(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        if (byTap) m.answerVideoOffer(false) else advanceTimeBy(60_000)
        runCurrent()
        assertFalse(live(m).video)
        return engine
    }

    /** (A8) Declining the other side's ask never turns the camera on. */
    @Test
    fun aDeclinedAskNeverStartsTheCamera() = runTest {
        assertTrue(declinedAsk(byTap = true).cameraOn != true)
    }

    /** (A8) Nor does its exp - 5 s audio answer. */
    @Test
    fun anAskTimedOutNeverStartsTheCamera() = runTest {
        assertTrue(declinedAsk(byTap = false).cameraOn != true)
    }

    /** (A9) An update committed while a drop is pending does not turn video back on. */
    @Test
    fun aCommitDuringAPendingDropKeepsVideoOff() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        val commit = gate()
        engine.commitGate = commit
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO)) // a restart of the video call
        runCurrent()
        m.setVideo(false) // the member drops while that answer is being committed
        runCurrent()
        commit.trySend(Unit)
        runCurrent()
        assertFalse("video back on after a commit during the drop", live(m).video)
        assertTrue(engine.cameraOn != true)
    }

    /** (F11.1) Video tapped while the other side's ask is open: that is the member's yes to it, nothing dropped or sent twice. */
    @Test
    fun aVideoTapDuringThePeersAskAcceptsIt() = runTest {
        val m = machine()
        callerActive(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        m.setVideo(true)
        runCurrent()
        assertFalse(live(m).videoAsked)
        assertTrue(live(m).video)
        advanceTimeBy(60_000)
        assertEquals("one answer, no pointless offer", listOf("updateAnswer(1, video)"), updatesSent())
        assertEquals(0, m.changeFailures.value)
    }

    /** (F11.3) Voice only while the accepted ask's answer is on its way: a drop once it lands. */
    @Test
    fun voiceOnlyWhileTheAcceptIsOutIsADrop() = runTest {
        val m = machine()
        val engine = callerActive(m)
        val commit = gate()
        engine.commitGate = commit
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        m.answerVideoOffer(true)
        runCurrent()
        m.setVideo(false)
        runCurrent()
        commit.trySend(Unit)
        runCurrent()
        assertFalse("dropped", live(m).video)
        advanceTimeBy(5_000)
        val audioOffer = updatesSent().any { it.startsWith("updateOffer(") && it.endsWith("audio)") }
        assertTrue("the drop's audio offer goes: ${updatesSent()}", audioOffer)
    }

    /** (F11.2) A lost glare answered with video: the owed resend failing is not "couldn't change the call", the wish is met. */
    @Test
    fun aResendFailingAfterTheWishIsMetIsNotCounted() = runTest {
        val m = machine()
        calleeActive(m)
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO)) // the caller's video wins the glare
        runCurrent()
        assertTrue(live(m).video)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        advanceTimeBy(120_000)
        assertTrue(live(m).video)
        assertEquals("no failure told for a wish already met", 0, m.changeFailures.value)
    }

    // --- (The lead's revised ruling GC #21848, 2) ---

    /** This device's add rolled back at its window, then the other side's answer to it comes: the call ends, not as a security failure. */
    @Test
    fun aLateAnswerToAnUndoneAddEndsTheCall() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.setVideo(true)
        runCurrent()
        advanceTimeBy(60_000) // the window and its grace: rolled back
        assertTrue("rolled back", "rollbackUpdate" in engine.calls)
        assertTrue(m.state.value is CallState.Live)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as CallState.Ended).reason)
        assertTrue(m.diagnostics.value.endedForAnUndoneAdd)
    }

    /** With no late answer, the next audio updates go both ways and the call goes on. */
    @Test
    fun withNoLateAnswerAudioUpdatesStillPass() = runTest {
        val m = machine()
        val engine = callerActive(m)
        m.setVideo(true)
        runCurrent()
        advanceTimeBy(60_000)
        m.setVideo(false) // the member gives up the wish: audio from here
        runCurrent()
        m.networkChanged()
        advanceTimeBy(2_001)
        val own = updatesSent().last { it.startsWith("updateOffer(") }
        assertTrue("an audio offer: $own", own.endsWith("audio)"))
        val seq = own.substringAfter("(").substringBefore(",").toInt()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, seq, CallWire.MEDIA_AUDIO))
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, seq + 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertTrue("the peer's audio offer answered: ${updatesSent()}", updatesSent().any { it.startsWith("updateAnswer(${seq + 1}") })
        assertTrue(m.state.value is CallState.Live)
        assertFalse(m.diagnostics.value.endedForAnUndoneAdd)
        assertTrue(engine.calls.count { it == "rollbackUpdate" } >= 1)
    }

    // --- (GC #21845) ---

    /**
     * (Item 4; owner decision a, GC #21846) The camera stopping on its own: off (the toggle shows off, the self-view goes),
     * the call goes on, and one line for this call says so.
     */
    @Test
    fun theCameraStoppingTurnsItOffWithItsLine() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        val told = mutableListOf<CallLine>()
        backgroundScope.launch { m.notices.collect { told += it } }
        runCurrent()
        assertTrue("running", live(m).cameraRunning)
        engine.emit(MediaEvent.CameraStopped)
        runCurrent()
        assertFalse(live(m).cameraOn)
        assertFalse(live(m).cameraRunning)
        assertEquals(false, engine.cameraOn)
        assertTrue("the call goes on", live(m).video)
        assertEquals(listOf(CallLine(CallNotice.CAMERA_STOPPED, CALL_ID)), told)
        // Turned on again by the member: it runs again.
        m.setCameraOn(true)
        runCurrent()
        assertTrue(live(m).cameraRunning)
    }

    /** A camera that was not running stopping says nothing. */
    @Test
    fun aCameraNotRunningStoppingSaysNothing() = runTest {
        val m = machine()
        val engine = callerActive(m)
        val told = mutableListOf<CallLine>()
        backgroundScope.launch { m.notices.collect { told += it } }
        runCurrent()
        engine.emit(MediaEvent.CameraStopped)
        runCurrent()
        assertTrue(told.isEmpty())
    }

    /** (Item 4) Switch camera only with a camera facing each way, as the engine says; the facing is the engine's. */
    @Test
    fun switchingAndFacingAreTheEngines() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        assertFalse(live(m).canSwitchCamera)
        engine.canSwitch = true
        engine.emit(MediaEvent.Camera(front = false)) // a phone whose opened camera faces away
        runCurrent()
        assertTrue(live(m).canSwitchCamera)
        assertFalse("never mirrored", live(m).frontCamera)
    }

    /** (C11) "Kept the call voice only" only for an offer that carried the member's video, not a restart meanwhile. */
    @Test
    fun aRestartAnsweredAudioIsNoNo() = runTest {
        val m = machine()
        callerActive(m)
        val told = mutableListOf<CallNotice>()
        backgroundScope.launch { m.notices.collect { told += it.notice } }
        runCurrent()
        m.networkChanged()
        advanceTimeBy(2_001) // a restart (audio) is out
        m.setVideo(true) // the member's wish waits for it
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertFalse("a restart's audio answer is not the other side's no: $told", CallNotice.KEPT_VOICE_ONLY in told)
    }

    /** (Item 6) A failed change of the member's own is a line for its call. */
    @Test
    fun aFailedChangesLineIsForItsCall() = runTest {
        val m = machine()
        callerActive(m)
        val told = mutableListOf<CallLine>()
        backgroundScope.launch { m.notices.collect { told += it } }
        runCurrent()
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.setVideo(true)
        runCurrent()
        assertEquals(listOf(CallLine(CallNotice.CHANGE_FAILED, CALL_ID)), told)
    }

    // --- (GC #21889) ---

    /** The member's accept of the other side's video, its answer refused: the wish goes back, counted once. */
    private fun kotlinx.coroutines.test.TestScope.anAcceptRefused(): Pair<CallMachine, FakeEngine> {
        val m = machine()
        val engine = callerActive(m)
        signalling.updateAnswerResult = { throw VaultOpException("call.update", "limit") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        m.answerVideoOffer(true)
        runCurrent()
        signalling.updateAnswerResult = {}
        assertFalse(live(m).video)
        assertEquals("counted once", 1, m.changeFailures.value)
        return m to engine
    }

    /** (Item 1) After an undone accept the Video button still asks. */
    @Test
    fun anUndoneAcceptLeavesTheVideoButtonWorking() = runTest {
        val (m, _) = anAcceptRefused()
        val before = updatesSent().size
        m.setVideo(true)
        runCurrent()
        val add = updatesSent().drop(before).any { it.startsWith("updateOffer(") && it.endsWith("video)") }
        assertTrue("the add goes: ${updatesSent()}", add)
    }

    /** (Item 1) After an undone accept a later offer carries no video nobody asked for. */
    @Test
    fun anUndoneAcceptSendsNoAddLater() = runTest {
        val (m, _) = anAcceptRefused()
        m.networkChanged()
        advanceTimeBy(2_001)
        val offer = updatesSent().last { it.startsWith("updateOffer(") }
        assertTrue("a restart in audio: $offer", offer.endsWith("audio)"))
    }

    /** (Item 7, M02) Our answer to their add, unanswered by its window, then the vault's {} to it: the call ends. */
    @Test
    fun anAcceptUndoneThenAcceptedEndsTheCall() = answerToTheirAddUndoneThenAccepted(accept = true)

    @Test
    fun aNotNowUndoneThenAcceptedEndsTheCall() = answerToTheirAddUndoneThenAccepted(accept = false)

    private fun answerToTheirAddUndoneThenAccepted(accept: Boolean) = runTest {
        run {
            val m = machine()
            callerActive(m)
            val gate = gate()
            signalling.updateAnswerGate = gate
            signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
            runCurrent()
            m.answerVideoOffer(accept) // with video, or "Not now": an answer to their add either way
            runCurrent()
            advanceTimeBy(31_000) // its window passes unanswered: rolled back
            assertTrue("accept=$accept: live ${m.state.value} ${updatesSent()}", m.state.value is CallState.Live)
            gate.trySend(Unit) // the vault's {} after all
            runCurrent()
            assertEquals("accept=$accept", CallEnd.FAILED, (m.state.value as CallState.Ended).reason)
            assertTrue("marked", m.diagnostics.value.endedForAnUndoneAdd)
        }
    }

    /** (Item 7, M12) The same with no {}: the next audio updates go both ways. */
    @Test
    fun anAnswerToTheirAddUndoneWithNoAcceptanceGoesOn() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateAnswerResult = { throw java.io.IOException("no response") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        m.answerVideoOffer(true)
        runCurrent()
        signalling.updateAnswerResult = {}
        m.networkChanged()
        advanceTimeBy(2_001)
        val own = updatesSent().last { it.startsWith("updateOffer(") }
        val seq = own.substringAfter("(").substringBefore(",").toInt()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, seq, CallWire.MEDIA_AUDIO))
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, seq + 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertTrue(updatesSent().any { it.startsWith("updateAnswer(${seq + 1}") })
        assertTrue(m.state.value is CallState.Live)
    }

    /** (Item 7, M03) An own add the other side answered, which cannot be applied here: the call ends at once. */
    @Test
    fun anAnsweredAddRolledBackEndsAtOnce() = runTest {
        val m = machine()
        val engine = callerActive(m)
        engine.onUpdateAnswer = { throw IllegalStateException("not usable") }
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as CallState.Ended).reason)
        assertTrue(m.diagnostics.value.endedForAnUndoneAdd)
    }

    /** (Item 2) An add the vault refused for good is no mark: an answer to that seq later is no evidence. */
    @Test
    fun anAddRefusedByTheVaultIsNoMark() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.setVideo(true)
        runCurrent()
        signalling.updateOfferResult = { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
    }

    /** (Item 2) The callee's add that lost a glare is set aside by the caller: no mark. */
    @Test
    fun aCalleesLostGlareIsNoMark() = runTest {
        val m = machine()
        calleeActive(m)
        signalling.updateGate = gate() // this device's offers stay unaccepted: nothing clears a mark
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_AUDIO)) // the caller's offer wins
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO)) // anything at that seq later
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
    }

    /** (GC #21941 item 4) A newer own offer answered and applied clears the mark; merely accepted, it does not. */
    @Test
    fun aNewerCompletedExchangeClearsTheMark() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        advanceTimeBy(60_000) // the add's window: undone, marked
        m.setVideo(false)
        m.networkChanged()
        advanceTimeBy(2_001) // a newer own offer, accepted by its vault (its window): not yet a completed exchange
        runCurrent()
        val newer = updatesSent().last { it.startsWith("updateOffer(") }.substringAfter("(").substringBefore(",").toInt()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, newer, CallWire.MEDIA_AUDIO)) // answered and applied
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue("a stale mark ended the call", m.state.value is CallState.Live)
    }

    /** (Item 3) The other side's SDP differing only in its video history: an ordinary failure, both ways. */
    @Test
    fun aVideoHistoryMismatchInTheirOffer() = videoHistoryMismatch("offer")

    @Test
    fun aVideoHistoryMismatchInTheirAnswer() = videoHistoryMismatch("answer")

    private fun videoHistoryMismatch(way: String) = runTest {
        run {
            val m = machine()
            val engine = callerActive(m)
            if (way == "offer") {
                engine.onPrepareUpdateAnswer = { throw VideoHistoryMismatchException("x") }
                signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_AUDIO))
            } else {
                engine.onUpdateAnswer = { throw VideoHistoryMismatchException("x") }
                m.networkChanged()
                advanceTimeBy(2_001)
                signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
            }
            runCurrent()
            assertEquals(way, CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
            assertTrue(m.diagnostics.value.endedForAnUndoneAdd)
        }
    }

    /** (Item 7, M11) A placed video call's video and camera wait for the answer's video. */
    @Test
    fun aPlacedVideoCallsVideoWaitsForTheAnswer() = runTest {
        val m = machine()
        signalling.startResult = { PlacedCall(CALL_ID, T0.plusSeconds(45), emptyList(), true) }
        m.call("conn-1", video = true)
        runCurrent()
        assertFalse("not before the answer", live(m).video)
        assertTrue(engines.last.cameraOn != true)
        signalling.deliver(SignalEvent.Answer(CALL_ID, answerSdp + VIDEO_SECTION, keys(), formTwo = true))
        runCurrent()
        assertTrue(live(m).video)
    }

    /** (Item 2) An add whose offer was never made is no mark. */
    @Test
    fun anAddNeverMadeIsNoMark() = runTest {
        val m = machine()
        val engine = callerActive(m)
        engine.onCreateUpdateOffer = { throw IllegalStateException("no offer") }
        m.setVideo(true)
        runCurrent()
        engine.onCreateUpdateOffer = {}
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
    }

    /** (Item 2) "Is an add" is the call's at the update's start: a video call's restart is none. */
    @Test
    fun aVideoCallsRestartIsNoAdd() = runTest {
        val m = machine()
        callerActive(m, video = true)
        m.networkChanged()
        advanceTimeBy(2_001)
        advanceTimeBy(60_000) // its window: undone
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue("a restart of a video call is no add", m.state.value is CallState.Live)
    }

    /** (Item 2) Our answer to their add, its {} come but not committed here: the other side applies it, so the call ends. */
    @Test
    fun anAnswerToTheirAddNotCommittedEndsTheCall() = runTest {
        val m = machine()
        val engine = callerActive(m)
        engine.onCommitUpdateAnswer = { throw IllegalStateException("not set") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        m.answerVideoOffer(true)
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /** (Item 4) This device's own answer refused against its media: not encrypted. */
    @Test
    fun anOwnAnswerRefusedAsNotSecureEndsTheCall() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateAnswerResult = { throw CallSecurityException("call.update") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals(CallEnd.NOT_ENCRYPTED, (m.state.value as? CallState.Ended)?.reason)
    }

    /**
     * (GC #22021 item 3) The app gone to the background before the engine's stop arrives (the camera turned off for the
     * background meanwhile): the choice still goes off, the line waits for the return, and the return starts nothing.
     */
    @Test
    fun aCameraStopArrivingAfterTheBackgroundIsStillTold() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        val told = mutableListOf<CallLine>()
        backgroundScope.launch { m.notices.collect { told += it } }
        runCurrent()
        m.appInBackground(true)
        runCurrent()
        assertEquals(false, engine.cameraOn)
        engine.emit(MediaEvent.CameraStopped)
        runCurrent()
        assertTrue("not told while away", told.isEmpty())
        assertFalse(live(m).cameraOn)
        m.appInBackground(false)
        runCurrent()
        assertEquals(listOf(CallNotice.CAMERA_STOPPED), told.map { it.notice })
        assertEquals("the return starts no camera", false, engine.cameraOn)
        assertFalse(live(m).cameraRunning)
    }

    /** (GC #22021 item 3) A stop arriving after the member turned the camera off says nothing. */
    @Test
    fun aCameraStopAfterCameraOffSaysNothing() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        val told = mutableListOf<CallLine>()
        backgroundScope.launch { m.notices.collect { told += it } }
        runCurrent()
        m.setCameraOn(false)
        runCurrent()
        engine.emit(MediaEvent.CameraStopped)
        runCurrent()
        assertTrue(told.isEmpty())
        m.setCameraOn(true)
        runCurrent()
        assertTrue("the member's choice stands", live(m).cameraRunning)
    }

    /** (GC #21900 item 4) The camera stopping while away: its line waits for the return. */
    @Test
    fun aCameraStoppedWhileAwayIsToldOnTheReturn() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        val told = mutableListOf<CallLine>()
        backgroundScope.launch { m.notices.collect { told += it } }
        runCurrent()
        engine.emit(MediaEvent.CameraStopped) // as the member leaves: told now, but not seen
        runCurrent()
        m.appInBackground(true)
        runCurrent()
        assertEquals(1, told.size)
        m.appInBackground(false)
        runCurrent()
        assertEquals("told again on the return", listOf(CallNotice.CAMERA_STOPPED, CallNotice.CAMERA_STOPPED), told.map { it.notice })
        // Seen: a later return says nothing more.
        advanceTimeBy(10_000)
        m.appInBackground(true)
        m.appInBackground(false)
        runCurrent()
        assertEquals(2, told.size)
    }

    // --- (GC #21941) ---

    /** The peer's offer of [media] at [seq] answered here, its window passing unanswered, then the vault's {} after all. */
    private fun kotlinx.coroutines.test.TestScope.answerUndoneThenAccepted(seq: Int, media: String) {
        val g = gate()
        signalling.updateAnswerGate = g
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, seq, media))
        runCurrent()
        advanceTimeBy(31_000)
        g.trySend(Unit)
        runCurrent()
    }

    /** (Item 1, p1) A pending drop: the other side's video restart is no add (both still have the section). */
    @Test
    fun aRestartDuringAPendingDropIsNoAdd() = runTest {
        val m = machine()
        callerActive(m, video = true)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit") }
        m.setVideo(false) // Voice only: videoOn false at once, the drop pending (its offer refused)
        runCurrent()
        signalling.updateOfferResult = { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }
        answerUndoneThenAccepted(2, CallWire.MEDIA_VIDEO)
        assertTrue("a healthy call ended: ${m.state.value}", m.state.value is CallState.Live)
    }

    /** (p7, control) The same restart in a video call with no drop: live too. */
    @Test
    fun aRestartOfAVideoCallUndoneIsNoAdd() = runTest {
        val m = machine()
        callerActive(m, video = true)
        answerUndoneThenAccepted(1, CallWire.MEDIA_VIDEO)
        assertTrue(m.state.value is CallState.Live)
    }

    /** (Item 6, R11/M15) A video call's restart answered, its commit failing after {}: the call goes on. */
    @Test
    fun aVideoRestartsFailedCommitDoesNotEndTheCall() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        engine.onCommitUpdateAnswer = { throw IllegalStateException("not set") }
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
    }

    /** (Item 6, R05/M12) The undone add's seq used again: its mark goes, and a late answer to that seq is no evidence. */
    @Test
    fun aReusedSeqClearsTheMark() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw java.io.IOException("no response") } // may have reached: marked
        m.setVideo(true)
        runCurrent()
        signalling.updateOfferResult = { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }
        m.setVideo(false)
        m.networkChanged()
        advanceTimeBy(2_001) // seq 1 again (never accepted before): a restart
        assertTrue(updatesSent().count { it.startsWith("updateOffer(1,") } >= 2)
        advanceTimeBy(60_000) // its window passes: rolled back, no add
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertTrue("the reused seq's mark ended the call", m.state.value is CallState.Live)
    }

    /** (Item 6, R08/M11) A newer answer committed clears the mark. */
    @Test
    fun aCommittedAnswerClearsTheMark() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        advanceTimeBy(60_000) // undone, marked at 1
        m.setVideo(false)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_OFFER, 2, CallWire.MEDIA_AUDIO)) // answered and committed
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
    }

    /** (Item 4) A newer own offer merely accepted by its vault does not clear the mark. */
    @Test
    fun anAcceptedNewerOfferKeepsTheMark() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        advanceTimeBy(60_000) // undone, marked at 1
        m.setVideo(false)
        m.networkChanged()
        advanceTimeBy(2_001) // seq 2 accepted, not answered
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /** (Item 6, M06) An add for a call that cannot be updated never went: no mark. */
    @Test
    fun anAddForACallNotUpdatableIsNoMark() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw CallNotUpdatableException(CALL_ID) }
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
    }

    /** (Item 5) A refusal of a resent offer says nothing sure of its first copy: marked, so its answer ends the call. */
    @Test
    fun aResentRefusalIsReached() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw VaultOpException("call.update", "limit", resent = true) }
        m.setVideo(true)
        runCurrent()
        signalling.updateOfferResult = { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /**
     * (The lead's ruling GC #21959) A re-add after a drop makes a new mid in the recycled m-line: undone after the other
     * side applied it, the two sides would drift apart silently, so its late answer ends the call.
     */
    @Test
    fun aReAddUndoneThenAnsweredEndsTheCall() = runTest {
        val m = machine()
        callerActive(m, video = true)
        m.setVideo(false)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO)) // the drop applied
        runCurrent()
        m.setVideo(true) // added again
        runCurrent()
        val seq = updatesSent().last { it.startsWith("updateOffer(") }.substringAfter("(").substringBefore(",").toInt()
        advanceTimeBy(60_000) // its window: undone
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, seq, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /** (Nit) Their answer omitting the section our add just made is a malformed answer: FAILED, not an undone add. */
    @Test
    fun anAnswerOmittingOurAddIsMalformed() = runTest {
        val m = machine()
        val engine = callerActive(m)
        engine.onUpdateAnswer = { throw VideoHistoryMismatchException("x") }
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
        assertFalse("not recorded as an undone add", m.diagnostics.value.endedForAnUndoneAdd)
    }

    // --- (GC #21959) ---

    /** (Item 1) A video call answered Voice only: a later add makes a new transceiver, so undone then answered, it ends. */
    @Test
    fun anAddAfterAVoiceOnlyAnswerIsAnAdd() = runTest {
        val m = machine()
        calleeActive(m, CallWire.MEDIA_VIDEO, withVideo = false)
        m.setVideo(true)
        runCurrent()
        val seq = updatesSent().last { it.startsWith("updateOffer(") }.substringAfter("(").substringBefore(",").toInt()
        advanceTimeBy(60_000) // undone
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, seq, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /** (Item 1) Our add answered audio, then added again and undone: still an add. */
    @Test
    fun anAddAfterOneAnsweredAudioIsAnAdd() = runTest {
        val m = machine()
        callerActive(m)
        m.setVideo(true)
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO)) // kept voice only
        runCurrent()
        m.setVideo(true)
        runCurrent()
        val seq = updatesSent().last { it.startsWith("updateOffer(") }.substringAfter("(").substringBefore(",").toInt()
        advanceTimeBy(60_000)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, seq, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /** (Item 2) The undone add's seq used again and refused as stale: its first copy was accepted, so the mark stays. */
    @Test
    fun aReusedSeqRefusedAsStaleKeepsTheMark() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw java.io.IOException("no response") } // may have reached: marked at 1
        m.setVideo(true)
        runCurrent()
        signalling.updateOfferResult = { seq ->
            if (seq == 1) {
                throw VaultOpException("call.update", "bad_request", "", buildJsonObject { put("highest", 1) })
            }
            com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0)
        }
        m.setVideo(false)
        m.networkChanged()
        advanceTimeBy(2_001) // seq 1 again, refused as stale
        runCurrent()
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO)) // the first copy's answer
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /** (GC #21981) A camera switch that fails is the camera stopping: off, with its line. */
    @Test
    fun aFailedSwitchIsTheCameraStopping() = runTest {
        val m = machine()
        val engine = callerActive(m, video = true)
        val told = mutableListOf<CallNotice>()
        backgroundScope.launch { m.notices.collect { told += it.notice } }
        runCurrent()
        engine.switchFails = true
        m.switchCamera()
        runCurrent()
        assertFalse(live(m).cameraOn)
        assertFalse(live(m).cameraRunning)
        assertEquals(listOf(CallNotice.CAMERA_STOPPED), told)
    }

    // --- (GC #21986) the first copy's answer while its seq's reuse is out ---

    /** The undone add at seq 1, then an audio restart reusing seq 1 still at the vault (its response held). */
    private fun kotlinx.coroutines.test.TestScope.reuseOut(m: CallMachine): FakeEngine {
        val engine = callerActive(m)
        signalling.updateOfferResult = { throw java.io.IOException("no response") } // may have reached: marked at 1
        m.setVideo(true)
        runCurrent()
        signalling.updateOfferResult = { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }
        signalling.updateGate = gate() // the reuse's response from the vault waits
        m.setVideo(false)
        m.networkChanged()
        advanceTimeBy(2_001)
        assertTrue("seq 1 again", updatesSent().count { it.startsWith("updateOffer(1,") } >= 2)
        return engine
    }

    /** The first copy's answer (a video answer: our add) arrives first: the add was applied, the call ends. */
    @Test
    fun theFirstCopysAnswerDuringTheReuseEndsTheCall() = runTest {
        val m = machine()
        reuseOut(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /** The first copy's answer that does not apply to the reuse: ends too. */
    @Test
    fun anAnswerThatDoesNotApplyDuringTheReuseEndsTheCall() = runTest {
        val m = machine()
        val engine = reuseOut(m)
        engine.onUpdateAnswer = { throw IllegalStateException("not this offer's") }
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertEquals(CallEnd.FAILED, (m.state.value as? CallState.Ended)?.reason)
    }

    /** The reuse's own answer applies: the mark goes, and the call stays live. */
    @Test
    fun theReusesOwnAnswerAppliesAndStaysLive() = runTest {
        val m = machine()
        reuseOut(m)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
        // A late answer at that seq afterwards is no evidence any more.
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_VIDEO))
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
    }

    /**
     * (The pair on #474, nit) An own restart rolled back, its seq used again and that offer answered and applied: a late
     * copy of an answer at that seq asks for no restoring offer.
     */
    @Test
    fun aReusedSeqAppliedClearsItsRollbackMark() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw java.io.IOException("no response") }
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.updateOfferResult = { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }
        m.networkChanged() // the restart again, at the same seq (no response: its vault never said it had it)
        advanceTimeBy(2_001)
        assertTrue("seq 1 again: ${updatesSent()}", updatesSent().count { it.startsWith("updateOffer(1,") } >= 2)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        runCurrent()
        val sent = updatesSent().size
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        advanceTimeBy(10_000)
        assertEquals("no restoring offer: ${updatesSent()}", sent, updatesSent().size)
        assertTrue(m.state.value is CallState.Live)
    }

    /**
     * (GC #22230 item 3) An own restart its vault accepted, then rolled back unanswered: another offer at a higher seq
     * applied keeps the mark, so a late answer at the rolled-back seq still asks for a restoring offer.
     */
    @Test
    fun anotherSeqAppliedKeepsTheRollbackMark() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }
        m.networkChanged()
        advanceTimeBy(2_001)
        assertTrue("seq 1 out: ${updatesSent()}", updatesSent().any { it.startsWith("updateOffer(1,") })
        advanceTimeBy(60_000) // unanswered past its window: rolled back
        m.networkChanged()
        advanceTimeBy(2_001)
        assertTrue("seq 2 out: ${updatesSent()}", updatesSent().any { it.startsWith("updateOffer(2,") })
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 2, CallWire.MEDIA_AUDIO))
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        advanceTimeBy(10_000)
        assertTrue("the restoring offer: ${updatesSent()}", updatesSent().any { it.startsWith("updateOffer(3,") })
    }

    /**
     * (GC #22230 item 3) A rolled-back restart's seq used again while that copy's vault response is still out: an answer
     * at the seq may be the first copy's, so the mark stays until the vault accepts the reuse, and the next answer at the
     * seq still asks for the restoring offer.
     */
    @Test
    fun anAnswerAloneKeepsTheRollbackMarkOfAReusedSeq() = runTest {
        val m = machine()
        callerActive(m)
        signalling.updateOfferResult = { throw java.io.IOException("no response") }
        m.networkChanged()
        advanceTimeBy(2_001)
        signalling.updateOfferResult = { com.vettid.core.vault.UpdateWindow(T0.plusSeconds(30), T0) }
        signalling.updateGate = gate() // the reuse's response from its vault waits
        m.networkChanged()
        advanceTimeBy(2_001)
        assertTrue("seq 1 again: ${updatesSent()}", updatesSent().count { it.startsWith("updateOffer(1,") } >= 2)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO)) // the first copy's, maybe
        runCurrent()
        assertTrue(m.state.value is CallState.Live)
        signalling.deliver(update(ReceivedUpdate.ROLE_ANSWER, 1, CallWire.MEDIA_AUDIO))
        advanceTimeBy(10_000)
        assertTrue("the restoring offer: ${updatesSent()}", updatesSent().any { it.startsWith("updateOffer(2,") })
    }
}
