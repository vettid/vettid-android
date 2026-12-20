@file:Suppress("MaxLineLength") // The approved texts, one a line.

package com.vettid.feature.calls

import android.content.Context
import org.robolectric.RuntimeEnvironment
import com.vettid.core.calls.CallDiagnostics
import com.vettid.core.calls.CallEnd
import com.vettid.core.calls.CallPhase
import com.vettid.core.calls.CallState
import com.vettid.core.calls.CallsDiagnostics
import com.vettid.core.calls.CallDirection
import com.vettid.core.calls.CallNotice
import com.vettid.core.calls.MediaConfig
import com.vettid.core.calls.MediaDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CallTextsTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    private fun ended(reason: CallEnd) = context.getString(CallTexts.ended(reason), "Ada Lovelace")

    /** The owner's approved texts (2026-10-12), word for word, one for every ending. */
    @Test
    fun everyEndingHasItsApprovedLine() {
        val approved = mapOf(
            CallEnd.HUNG_UP to "Call ended",
            CallEnd.PEER_HUNG_UP to "Ada Lovelace ended the call",
            CallEnd.DECLINED to "Ada Lovelace declined",
            CallEnd.DECLINED_HERE to "Call declined",
            CallEnd.BUSY to "Ada Lovelace is on another call",
            CallEnd.NO_ANSWER to "No answer",
            CallEnd.MISSED to "Missed call from Ada Lovelace",
            CallEnd.ANSWERED_ELSEWHERE to "Answered on another device",
            CallEnd.UNAVAILABLE to "This call is no longer available",
            CallEnd.OWN_VAULT_BUSY to "You are already on a call",
            CallEnd.OWNER_CHECK_REQUIRED to "Confirm it's you before calling. Your daily check is due.",
            CallEnd.NO_ADDRESS to "VettID cannot reach the network for calls. Check that this phone is online and that VettID is allowed to use the network.",
            CallEnd.COULD_NOT_CONNECT to "Couldn't connect the call. Try calling again.",
            CallEnd.CONNECTION_LOST to "Connection lost",
            CallEnd.NOT_ENCRYPTED to "This call couldn't be encrypted, so it was ended. Try calling again.",
            CallEnd.LOCKED to "Call ended because your vault was locked",
            CallEnd.FAILED to "The call failed. Try again.",
            // Approved 2026-11-12.
            CallEnd.CALLS_OFF to "Calls with Ada Lovelace are off.",
        )
        assertEquals(CallEnd.entries.toSet(), approved.keys)
        for ((reason, text) in approved) assertEquals(reason.name, text, ended(reason))
        assertEquals("no two endings share a line", approved.size, approved.values.toSet().size)
    }

    @Test
    fun theOtherApprovedTexts() {
        assertEquals("End-to-end encrypted. Only you and Ada Lovelace can hear this call.", context.getString(R.string.calls_encryption, "Ada Lovelace"))
        assertEquals("Ada Lovelace is calling", context.getString(CallTexts.phase(CallPhase.INCOMING, false)!!, "Ada Lovelace"))
        assertEquals("Calling…", context.getString(CallTexts.phase(CallPhase.STARTING, false)!!))
        assertEquals("Calling…", context.getString(CallTexts.phase(CallPhase.CALLING, false)!!))
        assertEquals("Ringing…", context.getString(CallTexts.phase(CallPhase.RINGING, false)!!))
        assertEquals("Connecting…", context.getString(CallTexts.phase(CallPhase.CONNECTING, false)!!))
        assertNull("an active call shows its time", CallTexts.phase(CallPhase.ACTIVE, false))
        assertEquals(
            "VettID needs the microphone so Ada Lovelace can hear you. It is used only during calls.",
            context.getString(R.string.calls_microphone_body, "Ada Lovelace"),
        )
        assertEquals(
            listOf("Answer", "Decline", "Mute", "Speaker", "Hang up"),
            listOf(R.string.calls_answer, R.string.calls_decline, R.string.calls_mute, R.string.calls_speaker, R.string.calls_hang_up).map(context::getString),
        )
        // Owner-approved 2026-11-25 (GC #18857).
        assertEquals("Mic starts once secured", context.getString(R.string.calls_microphone_waiting))
    }

    @Test
    fun endingsThatSayWhatToDoStayUntilTheyAreClosed() {
        assertTrue(CallTexts.staysOpen(CallEnd.NOT_ENCRYPTED) && CallTexts.staysOpen(CallEnd.NO_ADDRESS) && CallTexts.staysOpen(CallEnd.COULD_NOT_CONNECT))
        assertFalse(CallTexts.staysOpen(CallEnd.HUNG_UP) || CallTexts.staysOpen(CallEnd.PEER_HUNG_UP) || CallTexts.staysOpen(CallEnd.DECLINED))
    }

    @Test
    fun theClock() {
        assertEquals("0:00", CallTexts.clock(0))
        assertEquals("4:12", CallTexts.clock(252))
        assertEquals("1:04:12", CallTexts.clock(3852))
        assertEquals("0:00", CallTexts.clock(-3))
    }

    /** The test screen's lines: stable labels, and nothing but counts, states and types. */
    @Test
    fun theTestScreensLinesAreStableAndCarryNoIdentifier() {
        val call = CallState.Live("conn-secret-id", CallDirection.OUTGOING, CallPhase.ACTIVE, "01JB2Z6V9K3M4N5P6Q7R8S9T50")
        val media = MediaDiagnostics(inboundAudioStreams = 1, transport = mapOf("tlsVersion" to "FEFC", "dtlsState" to "connected"))
        val lines = CallTest.lines(true, MediaConfig(dtlsPqcTrial = true), call, CallDiagnostics(tapToRingingMs = 420, media = media), CallsDiagnostics(staleEnded = 1))
        val map = lines.toMap()
        assertEquals(lines.size, map.size)
        assertEquals("true", map["testsAllowed"])
        assertEquals("dtlsPqcTrial", map["faults"])
        assertEquals("live ACTIVE", map["call"])
        assertEquals("1", map["inboundAudioStreams"])
        assertEquals("FEFC", map["tlsVersion"])
        assertEquals("420", map["tapToRingingMs"])
        assertEquals("1", map["staleEnded"])
        for (label in listOf("sendCryptor", "receiveCryptor", "cryptorsMoved", "dtlsCipher", "srtpCipher", "path", "droppedForTime", "refused", "errors")) {
            assertTrue(label, map.containsKey(label))
        }
        val text = lines.joinToString("\n") { "${it.first}: ${it.second}" }
        assertFalse(text.contains("conn-secret-id") || text.contains("01JB2Z6V9K3M4N5P6Q7R8S9T50"))
        // Every switch flips its own flag and nothing else.
        for ((label, on) in CallTest.SWITCHES) {
            val c = CallTest.toggled(MediaConfig(), label)
            assertTrue(label, on(c))
            assertEquals(label, 1, CallTest.SWITCHES.count { it.second(c) })
        }
    }

    /** "Calls with <First> are off." takes the first name (the full one without it); every other ending the full one. */
    @Test
    fun theCallsOffEndingNamesTheFirstName() {
        fun ended(r: CallEnd) = CallState.Ended("c1", CallDirection.OUTGOING, r, "01JB2Z6V9K3M4N5P6Q7R8S9T50")
        val state = CallUiState(name = "Ada Lovelace", firstName = "Ada")
        assertEquals("\u2068Ada\u2069", endedName(ended(CallEnd.CALLS_OFF), state, "Ada Lovelace"))
        assertEquals("Ada Lovelace", endedName(ended(CallEnd.CALLS_OFF), state.copy(firstName = null), "Ada Lovelace"))
        for (r in CallEnd.entries - CallEnd.CALLS_OFF) assertEquals("$r", "Ada Lovelace", endedName(ended(r), state, "Ada Lovelace"))
    }

    /** (C5) The test screen's relay-only switch and the three counts of the calls' paths. */
    @Test
    fun theTestScreenHasRelayOnlyAndThePathCounts() {
        val on = CallTest.toggled(MediaConfig(), "relayOnly")
        assertTrue(on.relayOnly)
        assertFalse(CallTest.toggled(on, "relayOnly").relayOnly)
        val map = CallTest.lines(true, on, CallState.Idle, CallDiagnostics(), CallsDiagnostics(), com.vettid.core.calls.CallPaths(direct = 3, relayed = 2, unknown = 1)).toMap()
        assertEquals("-", map["incomingUnanswered"])
        assertEquals("-", map["tapToRingMs"])
        val counted = CallTest.lines(
            true, on, CallState.Idle, CallDiagnostics(), CallsDiagnostics(), unanswered = mapOf("busy" to 1, "timeout" to 3),
            tapToRing = listOf(900, 300, 1200, 600),
        ).toMap()
        assertEquals("4 (busy 1, timeout 3)", counted["incomingUnanswered"])
        assertEquals("n=4 min 300 median 600 max 1200", counted["tapToRingMs"])
        assertEquals("0", CallTest.unansweredLine(emptyMap()))
        assertEquals("relayOnly", map["faults"])
        assertEquals("3", map["callsDirect"])
        assertEquals("2", map["callsRelayed"])
        assertEquals("1", map["callsPathUnknown"])
    }

    /** (C5) The kept calls' paths: a count line (forced relays apart) and the newest ten, newest first. */
    @Test
    fun theTestScreenShowsTheKeptPathRecords() {
        val relay = com.vettid.core.calls.CandidateInfo("relay", "udp", "cellular")
        val host = com.vettid.core.calls.CandidateInfo("host", "udp", "wifi")
        val records = listOf(
            com.vettid.core.calls.CallPathRecord(true, relay, host, relayOnly = true),
            com.vettid.core.calls.CallPathRecord(true, relay, host),
            com.vettid.core.calls.CallPathRecord(false, host, host),
            com.vettid.core.calls.CallPathRecord(null),
        )
        val none = CallTest.lines(true, MediaConfig(), CallState.Idle, CallDiagnostics(), CallsDiagnostics()).toMap()
        assertEquals("n=0 direct 0 relayed 0 (forced 0) unknown 0", none["pathRecords"])
        assertEquals("-", none["pathRecent"])
        assertEquals("relayed 0 of 0 (-), direct via prflx 0; left out: forced 0, unknown 0; answered 0 (forced here 0)", none["pathShare"])
        // The note to clear both phones after a forced run is on the screen itself.
        assertEquals(CallTest.PATH_NOTE, none["pathNote"])
        assertTrue(CallTest.PATH_NOTE.startsWith("Clear paths on both phones"))
        val map = CallTest.lines(true, MediaConfig(), CallState.Idle, CallDiagnostics(), CallsDiagnostics(), records = records).toMap()
        assertEquals("n=4 direct 1 relayed 2 (forced 1) unknown 1", map["pathRecords"])
        assertEquals(
            "out unknown (-) ; out direct (host; host / udp / wifi | host / udp / wifi) ; " +
                "out relayed (this side; relay / udp / cellular | host / udp / wifi) ; " +
                "out relayed (forced; relay / udp / cellular | host / udp / wifi)",
            map["pathRecent"],
        )
        // The share counts placed calls only, without forced relays or unknown paths, and names direct via prflx.
        val prflx = com.vettid.core.calls.CandidateInfo("prflx", "udp", "")
        val out = listOf(
            com.vettid.core.calls.CallPathRecord(true, relay, host, outgoing = true),
            com.vettid.core.calls.CallPathRecord(true, relay, host, relayOnly = true, outgoing = true),
            com.vettid.core.calls.CallPathRecord(false, host, prflx, outgoing = true),
            com.vettid.core.calls.CallPathRecord(false, host, host, outgoing = true),
            com.vettid.core.calls.CallPathRecord(false, host, host, relayOnly = true, outgoing = true),
            com.vettid.core.calls.CallPathRecord(null, outgoing = true),
            com.vettid.core.calls.CallPathRecord(true, relay, host, outgoing = false),
            com.vettid.core.calls.CallPathRecord(false, host, host, outgoing = false),
            // Answered, and relayed because this phone's switch forced it: the caller counts it as relayed.
            com.vettid.core.calls.CallPathRecord(true, relay, host, relayOnly = true, outgoing = false),
            com.vettid.core.calls.CallPathRecord(false, host, host, relayOnly = true, outgoing = false),
        )
        assertEquals(
            "relayed 1 of 4 (25%), direct via prflx 1; left out: forced 1, unknown 1; answered 4 (forced here 1)",
            CallTest.pathShareLine(out),
        )
        assertEquals("n=10 direct 5 relayed 4 (forced 2) unknown 1", CallTest.pathRecordsLine(out))
        val third = List(3) { com.vettid.core.calls.CallPathRecord(it == 0, outgoing = true) }
        assertEquals(
            "relayed 1 of 3 (33%), direct via prflx 0; left out: forced 0, unknown 0; answered 0 (forced here 0)",
            CallTest.pathShareLine(third),
        )
        val twoThirds = List(3) { com.vettid.core.calls.CallPathRecord(it != 0, outgoing = true) }
        assertTrue(CallTest.pathShareLine(twoThirds).startsWith("relayed 2 of 3 (67%)"))
        val many = List(CallTest.PATH_RECENT + 3) { com.vettid.core.calls.CallPathRecord(it % 2 == 0) }
        val recent = CallTest.pathRecentLine(many).split(" ; ")
        assertEquals(CallTest.PATH_RECENT, recent.size)
        assertEquals(many.last().toString(), recent.first())
    }

    /** Review P2 of #128: the microphone prompt for answering goes when the call it was for is no longer ringing. */
    @Test
    fun aMicrophonePromptForAnAnswerEndsWithTheRinging() {
        val answer = com.vettid.core.calls.MicrophoneRequest(null)
        val place = com.vettid.core.calls.MicrophoneRequest("c1")
        val ringing = CallState.Live("c1", CallDirection.INCOMING, CallPhase.INCOMING)
        assertTrue(CallViewModel.stillWanted(answer, ringing))
        assertFalse("the caller gave up", CallViewModel.stillWanted(answer, CallState.Ended("c1", CallDirection.INCOMING, CallEnd.MISSED, null)))
        assertFalse(CallViewModel.stillWanted(answer, CallState.Idle))
        assertTrue("a call to place does not depend on another call", CallViewModel.stillWanted(place, CallState.Idle))
    }

    /** (C4) The video texts as the owner approved them with the spec (GC #21174; ANDROID-PLAN 0.1.148), word for word. */
    @Test
    fun theVideoTextsAreTheApprovedOnes() {
        fun t(id: Int, vararg a: Any) = context.getString(id, *a)
        assertEquals("Ada Lovelace is video calling", t(R.string.calls_video_incoming, "Ada Lovelace"))
        assertEquals("Answer with video", t(R.string.calls_answer_video))
        assertEquals("Voice only", t(R.string.calls_voice_only))
        assertEquals("Video", t(R.string.calls_video))
        assertEquals("Camera", t(R.string.calls_camera))
        assertEquals("Switch camera", t(R.string.calls_switch_camera))
        assertEquals("Asking Ada to turn on video\u2026", t(R.string.calls_video_asking, "Ada"))
        assertEquals("Ada wants to turn on video.", t(R.string.calls_video_asked, "Ada"))
        assertEquals("Turn on video", t(R.string.calls_video_turn_on))
        assertEquals("Not now", t(R.string.calls_video_not_now))
        assertEquals("Ada kept the call voice only.", t(R.string.calls_video_kept_voice, "Ada"))
        assertEquals("Ada switched to a voice call.", t(R.string.calls_video_switched_voice, "Ada"))
        assertEquals("Couldn't change the call. It's still going.", t(R.string.calls_change_failed))
        assertEquals("The camera isn't allowed. This is a voice call.", t(R.string.calls_camera_refused))
        // Owner decision a, GC #21846.
        assertEquals("Your camera stopped. The call is still going.", t(R.string.calls_camera_stopped))
        assertEquals("Camera, on", t(R.string.calls_cd_camera_on))
        assertEquals("Camera, off", t(R.string.calls_cd_camera_off))
        assertEquals("Video, off", t(R.string.calls_cd_video_off))
        // ANDROID-PLAN 0.1.42's rationale, kept (the lead's ruling #21467).
        assertEquals(
            "To show your face in a call, VettID needs the camera. It's used only while you're in a video call.",
            t(R.string.calls_camera_body),
        )
    }

    /** (C4) A camera prompt goes with what it was for. */
    @Test
    fun aCameraPromptEndsWithWhatItWasFor() {
        fun live(phase: CallPhase, video: Boolean = false, asked: Boolean = false) =
            CallState.Live("c1", CallDirection.INCOMING, phase, video = video, videoAsked = asked)
        val use = com.vettid.core.calls.CameraUse.entries.associateWith { com.vettid.core.calls.CameraRequest(it, "c1") }
        val ok = CallViewModel::cameraStillWanted
        assertTrue(ok(use.getValue(com.vettid.core.calls.CameraUse.CALL), CallState.Idle))
        assertTrue(ok(use.getValue(com.vettid.core.calls.CameraUse.ANSWER), live(CallPhase.INCOMING)))
        assertFalse(ok(use.getValue(com.vettid.core.calls.CameraUse.ANSWER), live(CallPhase.CONNECTING)))
        assertTrue(ok(use.getValue(com.vettid.core.calls.CameraUse.ADD), live(CallPhase.ACTIVE)))
        assertFalse("video came on meanwhile", ok(use.getValue(com.vettid.core.calls.CameraUse.ADD), live(CallPhase.ACTIVE, video = true)))
        assertTrue(ok(use.getValue(com.vettid.core.calls.CameraUse.ACCEPT), live(CallPhase.ACTIVE, asked = true)))
        assertFalse("the offer timed out", ok(use.getValue(com.vettid.core.calls.CameraUse.ACCEPT), live(CallPhase.ACTIVE)))
    }

    /** (C4, the review) A camera prompt holds only for the call it was for, never for the next one. */
    @Test
    fun aCameraPromptIsForItsOwnCall() {
        val a = CallState.Live("c1", CallDirection.INCOMING, CallPhase.INCOMING, callId = "A")
        val b = CallState.Live("c1", CallDirection.INCOMING, CallPhase.INCOMING, callId = "B")
        val answerA = com.vettid.core.calls.CameraRequest(com.vettid.core.calls.CameraUse.ANSWER, callId = "A")
        assertTrue(CallViewModel.cameraStillWanted(answerA, a))
        assertFalse("another call rings now", CallViewModel.cameraStillWanted(answerA, b))
    }

    /** (GC #21845 item 5) A call's camera prompt goes once a call is live: that call wins. */
    @Test
    fun aCallsCameraPromptGoesOnceACallIsLive() {
        val place = com.vettid.core.calls.CameraRequest(com.vettid.core.calls.CameraUse.CALL, "c2")
        assertTrue(CallViewModel.cameraStillWanted(place, CallState.Idle))
        assertFalse(CallViewModel.cameraStillWanted(place, CallState.Live("c1", CallDirection.INCOMING, CallPhase.INCOMING, callId = "A")))
    }

    /** (GC #21845 item 5) The microphone's prompt for an answer holds only for the call it was for. */
    @Test
    fun aMicrophonePromptForAnAnswerIsForItsOwnCall() {
        val a = CallState.Live("c1", CallDirection.INCOMING, CallPhase.INCOMING, callId = "A")
        val b = CallState.Live("c1", CallDirection.INCOMING, CallPhase.INCOMING, callId = "B")
        val answerA = com.vettid.core.calls.MicrophoneRequest(null, callId = "A")
        assertTrue(CallViewModel.stillWanted(answerA, a))
        assertFalse("another call rings now", CallViewModel.stillWanted(answerA, b))
    }

    /** (GC #21845 item 6; F2/F6) A line shows only with its own call, and not once that call has ended. */
    @Test
    fun aLineShowsOnlyWithItsCall() {
        val a = CallState.Live("c1", CallDirection.OUTGOING, CallPhase.ACTIVE, callId = "A")
        val b = CallState.Live("c1", CallDirection.OUTGOING, CallPhase.ACTIVE, callId = "B")
        val line = com.vettid.core.calls.CallLine(CallNotice.CHANGE_FAILED, "A")
        assertEquals(CallNotice.CHANGE_FAILED, CallViewModel.shownNotice(line, a))
        assertEquals(null, CallViewModel.shownNotice(line, b))
        assertEquals(null, CallViewModel.shownNotice(line, CallState.Ended("c1", CallDirection.OUTGOING, CallEnd.HUNG_UP, "A")))
        assertEquals("a line with no call", null, CallViewModel.shownNotice(com.vettid.core.calls.CallLine(CallNotice.CHANGE_FAILED, null), a))
    }
}

