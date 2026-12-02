package com.vettid.core.calls

import com.vettid.core.crypto.call.CallWire
import org.junit.Assert.assertThrows
import org.junit.Test

/** (C4, the lead's ruling GC #21889 item 3) A Sections failure only of the call's video history is told apart. */
class SectionsHistoryTest {
    private val audio = "v=0\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\na=rtpmap:111 opus/48000/2\r\n"
    private val rejectedVideo = audio + "m=video 0 UDP/TLS/RTP/SAVPF 96\r\na=mid:1\r\na=rtpmap:96 VP8/90000\r\n"

    @Test
    fun aMissingVideoSectionAgainstTheHistoryIsAMismatch() {
        assertThrows(VideoHistoryMismatchException::class.java) {
            WebRtcMediaEngine.checkSections(audio, CallWire.MEDIA_AUDIO, videoExisted = true)
        }
    }

    @Test
    fun aVideoSectionWithNoHistoryIsAMismatch() {
        assertThrows(VideoHistoryMismatchException::class.java) {
            WebRtcMediaEngine.checkSections(rejectedVideo, CallWire.MEDIA_AUDIO, videoExisted = false)
        }
    }

    @Test
    fun anyOtherFailureIsNotEncrypted() {
        val notOpus = audio.replace("opus/48000/2", "PCMU/8000")
        assertThrows(MediaNotEncryptedException::class.java) {
            WebRtcMediaEngine.checkSections(notOpus, CallWire.MEDIA_AUDIO, videoExisted = true)
        }
        assertThrows(MediaNotEncryptedException::class.java) {
            WebRtcMediaEngine.checkSections(audio, CallWire.MEDIA_VIDEO, videoExisted = false)
        }
    }

    @Test
    fun aMatchingSdpPasses() {
        WebRtcMediaEngine.checkSections(rejectedVideo, CallWire.MEDIA_AUDIO, videoExisted = true)
        WebRtcMediaEngine.checkSections(audio, CallWire.MEDIA_AUDIO, videoExisted = false)
    }
}
