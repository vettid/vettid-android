package com.vettid.core.vault

import com.vettid.core.crypto.call.CallWire
import org.junit.Assert.assertThrows
import org.junit.Test

/** (C4, VAULT-MESSAGING 0.98.0 "Sections") An answer's SDP to an audio or a video call, own or the other side's. */
class CallAnswerSdpTest {
    private val audio = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n" +
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"
    private val video = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendrecv\r\na=rtpmap:96 VP8/90000\r\n"
    private val rejected = "m=video 0 UDP/TLS/RTP/SAVPF 0\r\na=inactive\r\n"

    @Test
    fun aVideoCallMayBeAnsweredWithOrWithoutVideo() {
        checkAnswerSdp(CallWire.MEDIA_VIDEO, audio + video)
        // Answered without video: the section is there, rejected, as the stack writes it.
        checkAnswerSdp(CallWire.MEDIA_VIDEO, audio + rejected)
        assertThrows("the video section gone", CallMessageException::class.java) { checkAnswerSdp(CallWire.MEDIA_VIDEO, audio) }
    }

    @Test
    fun anAudioCallIsAnsweredWithAudioAlone() {
        checkAnswerSdp(CallWire.MEDIA_AUDIO, audio)
        assertThrows(CallMessageException::class.java) { checkAnswerSdp(CallWire.MEDIA_AUDIO, audio + video) }
        assertThrows(CallMessageException::class.java) { checkAnswerSdp(CallWire.MEDIA_AUDIO, audio + rejected) }
    }
}
