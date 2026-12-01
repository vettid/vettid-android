package com.vettid.core.crypto

import com.vettid.core.crypto.call.CallFrames
import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CallMediaTest {
    private val offer =
        "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=group:BUNDLE 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\n"
    private val opus = "a=rtpmap:111 opus/48000/2\r\n"
    private val s1 = MediaSuite.AES_128_GCM
    private val s2 = MediaSuite.AES_256_GCM
    private val kCall = ByteArray(32) { (it * 7).toByte() }
    private val callId = "01JB2Z6V9K3M4N5P6Q7R8S9T50"

    /** One device of a call: what its engine can do, and the keys it ends up with. */
    private class Keys(val suite: MediaSuite, val send: ByteArray, val receive: ByteArray)

    private fun keys(n: CallMedia.Negotiated, caller: Boolean): Keys {
        val a = CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLER, callId)
        val b = CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLEE, callId)
        return if (caller) Keys(n.chosen, a, b) else Keys(n.chosen, b, a)
    }

    /**
     * A whole negotiation through the SDP, as the two devices run it. [onOffer] and [onAnswer] are someone on the
     * path changing the SDP. Returns the caller's and the answerer's keys.
     */
    private fun negotiate(
        caller: List<MediaSuite>,
        answerer: List<MediaSuite>,
        onOffer: (String) -> String = { it },
        onAnswer: (String) -> String = { it },
    ): Pair<Keys, Keys> {
        val sent = CallMedia.offerOf(caller)
        val offerSdp = onOffer(CallMedia.sdpWithOffer(offer, sent))
        val chosen = CallMedia.choose(CallMedia.offeredIn(offerSdp), answerer)
        val answerSdp = onAnswer(CallMedia.sdpWithChoice(offer, chosen.chosen))
        // The caller checks the answer against the list it sent, never against one it reads back.
        val atCaller = CallMedia.chosenIn(answerSdp, sent)
        return keys(atCaller, caller = true) to keys(chosen, caller = false)
    }

    private fun agree(k: Pair<Keys, Keys>) = k.first.suite == k.second.suite &&
        k.first.send.contentEquals(k.second.receive) && k.first.receive.contentEquals(k.second.send)

    @Test
    fun theRegistryIsClosedAndItsNumbersAreFixed() {
        assertEquals(listOf(1, 2), MediaSuite.entries.map { it.id })
        assertEquals(s1, MediaSuite.byId(1))
        assertEquals(s2, MediaSuite.byId(2))
        assertNull(MediaSuite.byId(3))
        assertEquals(16, s1.frameKeySize)
        assertEquals(32, s2.frameKeySize)
        assertEquals(listOf(s2, s1), MediaSuite.PREFERENCE)
        assertEquals("suite 1 by default: what every engine can do and all form 1 allows", listOf(s1), MediaSuite.DEFAULT)
        assertTrue(MediaSuite.entries.none { it.pqDtlsRequired })
        assertEquals(listOf(2, 1), CallMedia.offerOf(setOf(s1, s2)))
        assertEquals(listOf(1), CallMedia.offerOf(listOf(s1)))
        assertThrows(CryptoException.Suite::class.java) { CallMedia.offerOf(emptyList()) }
    }

    @Test
    fun formOneOffersAndChoosesSuiteOneOnly() {
        // VAULT-MESSAGING §10.10 "Call forms", rules 1 and 3: no second suite is offered or chosen while any
        // `call.start` carries form 1, i.e. until form 1 is retired ("Mixed releases"); key confirmation (form 2) is
        // necessary but not sufficient.
        assertEquals(listOf(s1), MediaSuite.formOne(listOf(s2, s1)))
        assertEquals(listOf(s1), MediaSuite.formOne(MediaSuite.entries))
        assertEquals(emptyList<MediaSuite>(), MediaSuite.formOne(listOf(s2)))
        assertEquals(listOf(1), CallMedia.offerOf(MediaSuite.formOne(listOf(s2, s1))))
        assertThrows(CryptoException.Suite::class.java) { CallMedia.offerOf(MediaSuite.formOne(listOf(s2))) }
        assertEquals(CallMedia.Negotiated(s1, listOf(2, 1)), CallMedia.choose(listOf(2, 1), MediaSuite.formOne(listOf(s2, s1))))
        assertThrows(CryptoException.Suite::class.java) { CallMedia.choose(listOf(2), MediaSuite.formOne(listOf(s2, s1))) }
    }

    @Test
    fun aSuiteOneDeviceAndASuiteOneAndTwoDeviceAgreeOnOne() {
        // Either may be the caller.
        for (k in listOf(negotiate(listOf(s1), listOf(s1, s2)), negotiate(listOf(s1, s2), listOf(s1)))) {
            assertEquals(s1, k.first.suite)
            assertTrue(agree(k))
        }
    }

    @Test
    fun twoSuiteOneAndTwoDevicesAgreeOnTwo() {
        val k = negotiate(listOf(s1, s2), listOf(s1, s2))
        assertEquals(s2, k.first.suite)
        assertTrue(agree(k))
        // Not the keys of a suite 1 call with the same call key.
        val one = negotiate(listOf(s1), listOf(s1))
        assertFalse(k.first.send.contentEquals(one.first.send))
        assertEquals(32, CallFrames.frameKey(k.first.send, s2).size)
        assertEquals(
            "e2637ed9e4ab88d26b3f34869104e58d355e1eb7b6c5b7d3aea521bda4fd83da",
            Bytes.hex(CallFrames.frameKey(Bytes.unhex("129e7ea015351c448613b72d821141780fbc2681c9562f2b47894d999c609617"), s2)),
        )
    }

    @Test
    fun noOneOnThePathCanMoveACallToAWeakerSuite() {
        val both = listOf(s1, s2)
        // The offer's list cut down to suite 1: the answerer picks 1 for the list "1", the caller knows it sent
        // "2 1". Both believe suite 1; the keys differ, so nothing decrypts and the call ends.
        val cut = negotiate(both, both, onOffer = { it.replace("a=vettid-media-suites:2 1", "a=vettid-media-suites:1") })
        assertEquals(s1, cut.first.suite)
        assertEquals(s1, cut.second.suite)
        assertFalse(agree(cut))
        // The list reordered: the same.
        val reordered = negotiate(both, both, onOffer = { it.replace("a=vettid-media-suites:2 1", "a=vettid-media-suites:1 2") })
        assertFalse(agree(reordered))
        // The answer's choice rewritten from 2 to 1: the answerer encrypts for suite 2, the caller derives for 1.
        val rewritten = negotiate(both, both, onAnswer = { it.replace("a=vettid-media-suite:2", "a=vettid-media-suite:1") })
        assertEquals(s1, rewritten.first.suite)
        assertEquals(s2, rewritten.second.suite)
        assertFalse(agree(rewritten))
        // A choice the caller never offered, a number nobody knows, or no attribute at all: refused at once.
        assertThrows(CryptoException.Suite::class.java) {
            negotiate(listOf(s1), both, onAnswer = { it.replace("a=vettid-media-suite:1", "a=vettid-media-suite:2") })
        }
        assertThrows(CryptoException.Suite::class.java) {
            negotiate(both, both, onAnswer = { it.replace("a=vettid-media-suite:2", "a=vettid-media-suite:9") })
        }
        assertThrows(CryptoException.Suite::class.java) { negotiate(both, both, onAnswer = { CallMedia.sdpWithout(it) }) }
        assertThrows(CryptoException.Suite::class.java) { negotiate(both, both, onOffer = { CallMedia.sdpWithout(it) }) }
    }

    @Test
    fun unknownNumbersInAnOfferAreSkippedAndStayInTheBinding() {
        // A newer caller offers a suite 7 this build does not know, then 1.
        val n = CallMedia.choose(listOf(7, 1), listOf(s1, s2))
        assertEquals(CallMedia.Negotiated(s1, listOf(7, 1)), n)
        assertFalse(
            CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLER, callId)
                .contentEquals(CallMedia.directionKey(kCall, CallMedia.Negotiated(s1, listOf(1)), CallMedia.DIRECTION_CALLER, callId)),
        )
        // Nothing in common: no call.
        assertThrows(CryptoException.Suite::class.java) { CallMedia.choose(listOf(7), listOf(s1, s2)) }
        assertThrows(CryptoException.Suite::class.java) { CallMedia.choose(listOf(2), listOf(s1)) }
        assertThrows(CryptoException.Suite::class.java) { CallMedia.Negotiated(s2, listOf(1)) }
    }

    @Test
    fun theOfferCarriesTheListAsASessionAttribute() {
        val sdp = CallMedia.sdpWithOffer(offer, listOf(1))
        assertEquals(
            "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=group:BUNDLE 0\r\na=vettid-media-suites:1\r\n" +
                "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\n",
            sdp,
        )
        assertEquals(listOf(1), CallMedia.offeredIn(sdp))
        assertEquals(listOf(2, 1), CallMedia.offeredIn(CallMedia.sdpWithOffer(offer, listOf(2, 1))))
        assertEquals(offer, CallMedia.sdpWithout(sdp))
        assertEquals(offer, CallMedia.sdpWithout(CallMedia.sdpWithChoice(offer, s1)))
        assertEquals(offer, CallMedia.sdpWithout(offer))
        // Written twice: once.
        assertEquals(sdp, CallMedia.sdpWithOffer(sdp, listOf(1)))
        // Line feeds alone, and no media section.
        assertEquals("v=0\ns=-\na=vettid-media-suites:1\nm=audio 9 X 0\n", CallMedia.sdpWithOffer("v=0\ns=-\nm=audio 9 X 0\n", listOf(1)))
        assertEquals("v=0\ns=-\na=vettid-media-suites:1\n", CallMedia.sdpWithOffer("v=0\ns=-\n", listOf(1)))
    }

    @Test
    fun aMissingRepeatedMisplacedOrMalformedAttributeMeansNoCall() {
        val bad = listOf(
            offer,
            offer.replace("a=group", "a=vettid-media-suites:1\r\na=vettid-media-suites:1\r\na=group"),
            offer + "a=vettid-media-suites:1\r\n",
            offer.replace("a=group", "a=vettid-media-suites:\r\na=group"),
            offer.replace("a=group", "a=vettid-media-suites:01\r\na=group"),
            offer.replace("a=group", "a=vettid-media-suites:1  2\r\na=group"),
            offer.replace("a=group", "a=vettid-media-suites:1 1\r\na=group"),
            offer.replace("a=group", "a=vettid-media-suites:0\r\na=group"),
            offer.replace("a=group", "a=vettid-media-suites:70000\r\na=group"),
            offer.replace("a=group", "a=vettid-media-suites:1 x\r\na=group"),
            offer.replace("a=group", "a=vettid-media-suites:1 2 3 4 5 6 7 8 9\r\na=group"),
        )
        for (sdp in bad) assertThrows(sdp, CryptoException.Suite::class.java) { CallMedia.offeredIn(sdp) }
        assertThrows(CryptoException.Suite::class.java) { CallMedia.chosenIn(offer, listOf(1)) }
        assertThrows(CryptoException.Suite::class.java) { CallMedia.chosenIn(CallMedia.sdpWithOffer(offer, listOf(1)), listOf(1)) }
    }

    /** Review F1: media in a section the frame cryptors do not cover would play unencrypted. */
    @Test
    fun onlyOneAudioSectionWithOpusAloneIsACall() {
        CallMedia.requireOneOpusAudioSection(offer + opus)
        CallMedia.requireOneOpusAudioSection((offer + opus).replace("\r\n", "\n"))
        CallMedia.requireOneOpusAudioSection(offer.replace(" 111\r\n", " 111 63\r\n") + opus + "a=rtpmap:63 OPUS/48000/2\r\n")
        val bad = listOf(
            "v=0\r\ns=-\r\n", // no media
            offer + opus + "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:1\r\n", // a second audio section
            offer + opus + "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=rtpmap:96 VP8/90000\r\n",
            offer + opus + "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n",
            (offer + opus).replace("m=audio", "m=video"),
            offer, // no rtpmap for its payload type
            offer.replace(" 111\r\n", " 111 0\r\n") + opus, // Opus and something else
            offer + "a=rtpmap:111 PCMU/8000\r\n",
            "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF\r\n",
        )
        for (sdp in bad) assertThrows(sdp, CryptoException.Protocol::class.java) { CallMedia.requireOneOpusAudioSection(sdp) }
    }

    /** Review N1: a signalled SSRC would leave every other SSRC of the section outside the frame decryption. */
    @Test
    fun theOtherSidesSdpReachesTheStackWithoutSsrcLines() {
        val withSsrc = offer + opus + "a=msid:vettid audio0\r\na=ssrc:1234 cname:x\r\na=ssrc:1234 msid:vettid audio0\r\n" +
            "a=ssrc-group:FID 1234 5678\r\na=ssrc:5678 cname:x\r\n"
        assertEquals(offer + opus + "a=msid:vettid audio0\r\n", CallMedia.sdpWithoutSsrc(withSsrc))
        assertEquals(offer + opus, CallMedia.sdpWithoutSsrc(offer + opus))
        assertEquals("v=0\na=msid:a b\n", CallMedia.sdpWithoutSsrc("v=0\na=ssrc:1 cname:x\na=msid:a b\n"))
        // Still one Opus audio section.
        CallMedia.requireOneOpusAudioSection(CallMedia.sdpWithoutSsrc(withSsrc))
    }

    @Test
    fun keysOfTheWrongSizeOrDirectionAreRefused() {
        val n = CallMedia.Negotiated(s1, listOf(1))
        assertThrows(CryptoException.Key::class.java) { CallMedia.directionKey(ByteArray(16), n, CallMedia.DIRECTION_CALLER, "c") }
        assertThrows(CryptoException.Key::class.java) { CallMedia.directionKey(ByteArray(32), n, "both", "c") }
        assertThrows(CryptoException.Key::class.java) { CallMedia.directionKey(ByteArray(32), n, CallMedia.DIRECTION_CALLER, "") }
    }

    @Test
    fun ivIsSsrcTimestampAndTimestampMinusCounter() {
        assertArrayEquals(Bytes.unhex("0a0b0c0d" + "00010000" + "0000fffd"), CallFrames.iv(0x0a0b0c0d, 0x10000, 3))
        // The counter wraps at 65535, not 65536.
        assertArrayEquals(CallFrames.iv(1, 500, 0), CallFrames.iv(1, 500, 0xFFFF))
    }

    @Test
    fun aWrongKeyAChangedHeaderOrAPlainFrameDoesNotOpen() {
        for (suite in MediaSuite.entries) {
            val key = CallFrames.frameKey(ByteArray(32) { 7 }, suite)
            val frame = ByteArray(40) { it.toByte() }
            val sealed = CallFrames.seal(key, frame, 1, CallFrames.iv(1, 2, 3))
            assertArrayEquals(frame, CallFrames.open(key, sealed, 1))
            assertNull(CallFrames.open(CallFrames.frameKey(ByteArray(32) { 8 }, suite), sealed, 1))
            assertNull(CallFrames.open(key, sealed.copyOf().also { it[0] = (it[0] + 1).toByte() }, 1))
            assertNull(CallFrames.open(key, sealed.copyOf().also { it[5] = (it[5] + 1).toByte() }, 1))
            assertNull(CallFrames.open(key, frame, 1))
            assertNull(CallFrames.open(key, ByteArray(1), 1))
        }
    }

    // --- (C4) "Sections": one audio section and at most one video section (VAULT-MESSAGING 0.98.0) ---

    private val audio = offer + opus
    private val video = "m=video 9 UDP/TLS/RTP/SAVPF 96 97 98 99\r\na=mid:1\r\na=sendrecv\r\n" +
        "a=rtpmap:96 VP8/90000\r\na=rtpmap:97 rtx/90000\r\na=rtpmap:98 H264/90000\r\na=rtpmap:99 ulpfec/90000\r\n"

    /** The video section as the stack writes it when rejected: `port 0`, `a=inactive`, no `a=rtpmap` (GC #21286). */
    private val rejected = "m=video 0 UDP/TLS/RTP/SAVPF 0\r\na=mid:1\r\na=inactive\r\n"

    @Test
    fun aVideoCallHasOneOpenVideoSectionSecond() {
        CallMedia.requireSections(audio + video, CallWire.MEDIA_VIDEO)
        CallMedia.requireSections(audio + video, CallWire.MEDIA_VIDEO, videoExisted = true)
        CallMedia.requireSections((audio + video).replace("\r\n", "\n"), CallWire.MEDIA_VIDEO, videoExisted = null)
        CallMedia.requireSections(audio + video.replace("H264", "red"), CallWire.MEDIA_VIDEO)
        val bad = mapOf(
            "no video section" to audio,
            "video rejected" to audio + rejected,
            "video first" to video + audio,
            "two video sections" to audio + video + video.replace("mid:1", "mid:2"),
            "a third section" to audio + video + "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n",
            "VP9" to audio + video.replace("VP8", "VP9"),
            "AV1" to audio + video.replace("VP8", "AV1"),
            "flexfec" to audio + video.replace("ulpfec", "flexfec-03"),
            "a format with no codec" to audio + video.replace(" 99\r\n", " 99 100\r\n"),
            "simulcast" to audio + video + "a=simulcast:send 1;2\r\n",
            "rid" to audio + video + "a=rid:1 send\r\n",
            "sendonly" to audio + video.replace("a=sendrecv", "a=sendonly"),
            "recvonly" to audio + video.replace("a=sendrecv", "a=recvonly"),
            "inactive" to audio + video.replace("a=sendrecv", "a=inactive"),
            "sendonly with a trailing space" to audio + video.replace("a=sendrecv", "a=sendonly "),
            "sendonly with a value" to audio + video.replace("a=sendrecv", "a=sendonly:x"),
            "sendonly at session level" to audio.replace("t=0 0\r\n", "t=0 0\r\na=sendonly\r\n") + video,
            "inactive at session level" to audio.replace("t=0 0\r\n", "t=0 0\r\na=inactive\r\n") + video,
            "a codec other than Opus" to offer + "a=rtpmap:111 PCMU/8000\r\n" + video,
        )
        for ((why, sdp) in bad) {
            assertThrows(why, CryptoException.Protocol::class.java) { CallMedia.requireSections(sdp, CallWire.MEDIA_VIDEO) }
        }
        // An attribute that only starts like a direction is not one.
        CallMedia.requireSections(audio + video + "a=sendonlyx\r\n", CallWire.MEDIA_VIDEO)
    }

    @Test
    fun anAudioCallHasNoOpenVideo() {
        CallMedia.requireSections(audio, CallWire.MEDIA_AUDIO)
        // Once video has existed in the call, its section stays, rejected (port 0), as the stack writes it.
        CallMedia.requireSections(audio + rejected, CallWire.MEDIA_AUDIO, videoExisted = true)
        CallMedia.requireSections(audio + rejected, CallWire.MEDIA_AUDIO, videoExisted = null)
        CallMedia.requireSections(audio, CallWire.MEDIA_AUDIO, videoExisted = null)
        // A rejected section may keep its codecs, if they are allowed ones.
        CallMedia.requireSections(audio + video.replace("m=video 9", "m=video 0"), CallWire.MEDIA_AUDIO, videoExisted = true)
        val bad = mapOf(
            "open video with media audio" to (audio + video to true),
            "a video section before video existed" to (audio + rejected to false),
            "the video section gone once it existed" to (audio to true),
            "a rejected section with a codec not allowed" to (audio + rejected + "a=rtpmap:0 VP9/90000\r\n" to true),
            "one-way at session level" to (audio.replace("t=0 0\r\n", "t=0 0\r\na=recvonly\r\n") to false),
        )
        for ((why, c) in bad) {
            assertThrows(why, CryptoException.Protocol::class.java) {
                CallMedia.requireSections(c.first, CallWire.MEDIA_AUDIO, videoExisted = c.second)
            }
        }
    }

    @Test
    fun theMediaAnSdpCarries() {
        assertEquals(CallWire.MEDIA_VIDEO, CallMedia.mediaOf(audio + video))
        assertEquals(CallWire.MEDIA_AUDIO, CallMedia.mediaOf(audio + rejected))
        assertEquals(CallWire.MEDIA_AUDIO, CallMedia.mediaOf(audio))
    }

    /** (C4, GC #21537) A rejected video section is trimmed to the allowed codecs before it is sent. */
    @Test
    fun aRejectedVideoSectionIsTrimmedToTheAllowedCodecs() {
        val listed = "m=video 0 UDP/TLS/RTP/SAVPF 96 45 98\r\na=mid:1\r\na=inactive\r\n" +
            "a=rtpmap:96 VP8/90000\r\na=rtcp-fb:96 nack\r\na=rtpmap:45 AV1/90000\r\na=fmtp:45 level-idx=5\r\n" +
            "a=rtcp-fb:45 nack\r\na=rtpmap:98 VP9/90000\r\n"
        val trimmed = CallMedia.trimRejectedVideo(audio + listed)
        val kept = "m=video 0 UDP/TLS/RTP/SAVPF 96\r\na=mid:1\r\na=inactive\r\na=rtpmap:96 VP8/90000\r\na=rtcp-fb:96 nack\r\n"
        assertEquals(audio + kept, trimmed)
        CallMedia.requireSections(trimmed, CallWire.MEDIA_AUDIO, videoExisted = true)
        // One disallowed codec alone: the format becomes 0, as the stack writes a rejected section.
        val one = CallMedia.trimRejectedVideo(audio + "m=video 0 UDP/TLS/RTP/SAVPF 98\r\na=mid:1\r\na=rtpmap:98 VP9/90000\r\n")
        assertEquals(audio + "m=video 0 UDP/TLS/RTP/SAVPF 0\r\na=mid:1\r\n", one)
        CallMedia.requireSections(one, CallWire.MEDIA_AUDIO, videoExisted = true)
        // Unchanged: an open section, a rejected one with nothing to drop, no video, and LF endings kept.
        assertEquals(audio + video, CallMedia.trimRejectedVideo(audio + video))
        assertEquals(audio + rejected, CallMedia.trimRejectedVideo(audio + rejected))
        assertEquals(audio, CallMedia.trimRejectedVideo(audio))
        val lf = (audio + "m=video 0 UDP/TLS/RTP/SAVPF 98\r\na=rtpmap:98 VP9/90000\r\n").replace("\r\n", "\n")
        assertEquals((audio + "m=video 0 UDP/TLS/RTP/SAVPF 0\r\n").replace("\r\n", "\n"), CallMedia.trimRejectedVideo(lf))
    }

    /** (The pair on #473) The stack reads `port 0` with `a=bundle-only` as open: refused anywhere, matched as an attribute. */
    @Test
    fun bundleOnlyIsRefused() {
        // On a rejected section, under media audio (each passes without it).
        for (sdp in listOf(audio + rejected + "a=bundle-only\r\n", audio + rejected + "a=bundle-only \r\n")) {
            CallMedia.requireSections(audio + rejected, CallWire.MEDIA_AUDIO, videoExisted = null)
            assertThrows(CryptoException.Protocol::class.java) { CallMedia.requireSections(sdp, CallWire.MEDIA_AUDIO, videoExisted = null) }
        }
        // In an open video section and at session level, under media video (GC #21779: each passes without it).
        CallMedia.requireSections(audio + video, CallWire.MEDIA_VIDEO, videoExisted = null)
        for (sdp in listOf(
            audio + video + "a=bundle-only\r\n",
            audio.replace("t=0 0\r\n", "t=0 0\r\na=bundle-only\r\n") + video,
        )) {
            assertThrows(CryptoException.Protocol::class.java) { CallMedia.requireSections(sdp, CallWire.MEDIA_VIDEO, videoExisted = null) }
        }
        // Only the attribute itself.
        CallMedia.requireSections(audio + rejected + "a=bundle-onlyx\r\n", CallWire.MEDIA_AUDIO, videoExisted = true)
    }

    /** (GC #21779) `port 00` is not `port 0`: the stack opens it, so under media audio it is refused. */
    @Test
    fun portDoubleZeroIsNotRejected() {
        CallMedia.requireSections(audio + video.replace("m=video 9", "m=video 0"), CallWire.MEDIA_AUDIO, videoExisted = true)
        assertThrows(CryptoException.Protocol::class.java) {
            CallMedia.requireSections(audio + video.replace("m=video 9", "m=video 00"), CallWire.MEDIA_AUDIO, videoExisted = true)
        }
    }

    /** A second section that is audio, or a data channel, is refused whatever the media. */
    @Test
    fun aSecondSectionMustBeVideo() {
        for (media in listOf(CallWire.MEDIA_AUDIO, CallWire.MEDIA_VIDEO)) {
            for (second in listOf(
                "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n",
                "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n",
                "m=audio 0 UDP/TLS/RTP/SAVPF 0\r\n",
            )) {
                assertThrows(media + second, CryptoException.Protocol::class.java) {
                    CallMedia.requireSections(audio + second, media, videoExisted = null)
                }
            }
        }
    }

    /** The trim leaves an open section as it is, even one listing a codec the check refuses (the check refuses it). */
    @Test
    fun theTrimLeavesAnOpenSection() {
        val open = audio + video.replace(" 99\r\n", " 99 45\r\n") + "a=rtpmap:45 AV1/90000\r\n"
        assertEquals(open, CallMedia.trimRejectedVideo(open))
        assertThrows(CryptoException.Protocol::class.java) { CallMedia.requireSections(open, CallWire.MEDIA_VIDEO) }
    }

    /**
     * (GC #21779 on #21598) An offer whose video add was rolled back after it went out keeps the video m-line, rejected: the
     * peer's Sections check, for which video has existed, takes it under media audio; the mid stays and leaves BUNDLE.
     */
    @Test
    fun aRejectedVideoInPlaceIsTakenByThePeer() {
        val offer = audio.replace("t=0 0\r\n", "t=0 0\r\na=group:BUNDLE 0 1\r\n") +
            "m=video 9 UDP/TLS/RTP/SAVPF 96 98\r\na=mid:1\r\na=sendrecv\r\na=msid:s t\r\na=rtpmap:96 VP8/90000\r\n" +
            "a=rtpmap:98 VP9/90000\r\na=ssrc-group:FID 5 6\r\na=ssrc:5 cname:x\r\na=ssrc:6 cname:x\r\n"
        assertThrows(CryptoException.Protocol::class.java) { CallMedia.requireSections(offer, CallWire.MEDIA_AUDIO, videoExisted = true) }
        val rejected = CallMedia.rejectVideo(offer)
        CallMedia.requireSections(rejected, CallWire.MEDIA_AUDIO, videoExisted = true)
        assertEquals(CallWire.MEDIA_AUDIO, CallMedia.mediaOf(rejected))
        for (gone in listOf("a=ssrc", "a=msid:", "a=sendrecv", "VP9")) assertFalse(gone, rejected.contains(gone))
        assertTrue(rejected.contains("a=mid:1\r\n") && rejected.contains("a=inactive") && rejected.contains("m=video 0 "))
        assertTrue("left BUNDLE", rejected.contains("a=group:BUNDLE 0\r\n"))
        assertEquals("nothing to reject", audio, CallMedia.rejectVideo(audio))
    }
}

