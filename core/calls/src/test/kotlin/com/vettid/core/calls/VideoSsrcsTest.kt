package com.vettid.core.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** ("Nonce uniqueness of video") A new video sender never reuses an SSRC of the call; the current one keeps its own. */
class VideoSsrcsTest {
    private val audio = "v=0\r\ns=-\r\n" +
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\na=ssrc:1 cname:x\r\n"

    private fun video(mid: String, ssrc: Long, rtx: Long? = null, port: String = "9"): String =
        audio + "m=video $port UDP/TLS/RTP/SAVPF 96 97\r\na=mid:$mid\r\n" +
            (rtx?.let { "a=ssrc-group:FID $ssrc $it\r\n" } ?: "") +
            "a=ssrc:$ssrc cname:x\r\n" +
            (rtx?.let { "a=ssrc:$it cname:x\r\n" } ?: "")

    @Test
    fun theSameSenderKeepsItsSsrcAndANewOneGetsANewSsrc() {
        val s = VideoSsrcs()
        s.check(video("1", 100))
        s.check(video("1", 100)) // the same sender again (a restart)
        s.check(audio) // dropped
        s.check(video("2", 200)) // re-added: a new mid, a new SSRC
    }

    /** The lead's GC #21779: a re-added sender has the same id and a new SSRC; it is not refused (it is a new sender). */
    @Test
    fun aReAddWithANewMidAndSsrcPasses() {
        val s = VideoSsrcs()
        s.check(video("1", 100))
        s.check(audio)
        s.check(video("3", 300))
    }

    @Test
    fun aNewSenderReusingAnSsrcEndsTheCall() {
        val s = VideoSsrcs()
        s.check(video("1", 100))
        s.check(audio)
        val e = assertThrows(MediaNotEncryptedException::class.java) { s.check(video("2", 100)) }
        assertEquals("media not encrypted: a video sender reuses an SSRC", e.message)
    }

    @Test
    fun theCurrentSenderChangingItsSsrcEndsTheCall() {
        val s = VideoSsrcs()
        s.check(video("1", 100))
        val e = assertThrows(MediaNotEncryptedException::class.java) { s.check(video("1", 101)) }
        assertEquals("media not encrypted: a video sender changed its SSRC", e.message)
    }

    @Test
    fun theFidGroupsPrimaryIsTheSsrc() {
        val s = VideoSsrcs()
        s.check(video("1", 100, rtx = 101))
        s.check(audio)
        // The rtx SSRC of the first sender is not what is compared: the primary is.
        assertThrows(MediaNotEncryptedException::class.java) { s.check(video("2", 100, rtx = 555)) }
    }

    @Test
    fun aRejectedSectionIsNoSenderAndAnOpenOneWithoutSsrcOrMidFailsClosed() {
        val s = VideoSsrcs()
        s.check(video("1", 100, port = "0"))
        s.check(video("1", 100, port = "00"))
        s.check(video("1", 100)) // the first sender: not refused by the rejected sections before
        assertThrows(MediaNotEncryptedException::class.java) { VideoSsrcs().check(audio + "m=video 9 X 96\r\na=mid:1\r\n") }
        assertThrows(MediaNotEncryptedException::class.java) { VideoSsrcs().check(audio + "m=video 9 X 96\r\na=ssrc:5 cname:x\r\n") }
    }
}
