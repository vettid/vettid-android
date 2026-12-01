package com.vettid.core.crypto.call

import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.kdf.Hkdf

/**
 * From `k_call` to the keys that encrypt a call's media frames (docs/calls/CALL-MEDIA.md; CALLS-PLAN 0.1.1 phase C1).
 *
 * The caller lists the [MediaSuite]s it can use in its SDP offer, the preferred one first; the answerer names the
 * one it chose in its SDP answer ([sdpWithOffer], [sdpWithChoice]); the vaults pass the SDP through unchanged. The
 * SDP is not signed, so the choice and the caller's list are bound into the key derivation instead: two devices
 * that do not agree on both derive different keys, and no media plays. Someone who changes the attribute on the way
 * can therefore end a call but cannot move it to a weaker suite.
 *
 * Each direction has its own key ([directionKey]), so that the frame cipher's nonce, which holds no randomness, can
 * never repeat under one key across the two senders.
 */
@Suppress("TooManyFunctions") // the suite in the SDP and the four direction keys of §10.10
object CallMedia {
    /** Session-level SDP attribute of an offer: the caller's suites, decimal, separated by one space. */
    const val ATTR_OFFERED = "vettid-media-suites"

    /** Session-level SDP attribute of an answer: the one suite the answerer chose. */
    const val ATTR_CHOSEN = "vettid-media-suite"

    /** Frames the calling device sends. */
    const val DIRECTION_CALLER = "caller"

    /** Frames the answering device sends. */
    const val DIRECTION_CALLEE = "callee"

    /** A direction key: the key material given to the frame cryptor. 32 bytes for every suite. */
    const val DIRECTION_KEY_SIZE = 32
    const val MAX_SUITES = 8
    private const val MAX_SUITE = 65535

    /**
     * What the two devices agreed: [chosen] is one of [offered], the caller's list exactly as it was sent (numbers
     * this build does not know included: they are part of what the keys are bound to).
     */
    data class Negotiated(val chosen: MediaSuite, val offered: List<Int>) {
        init {
            if (!validList(offered) || chosen.id !in offered) throw CryptoException.Suite("media suite not offered")
        }
    }

    private fun validList(l: List<Int>) = l.size in 1..MAX_SUITES && l.all { it in 1..MAX_SUITE } && l.distinct().size == l.size

    /**
     * `HKDF-SHA-256(ikm = k_call, salt = the suite's media label, info = chosen || 0x00 || offered || 0x00 ||
     * direction || 0x00 || call_id, L = 32)`: `chosen` in decimal, `offered` as decimal numbers joined by one
     * space, [direction] [DIRECTION_CALLER] or [DIRECTION_CALLEE] (who sends the frames). All ASCII.
     */
    fun directionKey(kCall: ByteArray, n: Negotiated, direction: String, callId: String): ByteArray =
        derive(kCall, n, direction, callId, n.chosen.mediaLabel)

    /**
     * (C4, VAULT-MESSAGING 0.98.0 "Video frames") `k_dir_video`: [directionKey] with the suite's video label as the salt
     * and the same info, so audio and video never share a GCM key. Nothing of it is negotiated; an update changes none
     * of its inputs.
     */
    fun videoDirectionKey(kCall: ByteArray, n: Negotiated, direction: String, callId: String): ByteArray =
        derive(kCall, n, direction, callId, n.chosen.videoLabel)

    private fun derive(kCall: ByteArray, n: Negotiated, direction: String, callId: String, salt: String): ByteArray {
        if (kCall.size != CallWire.KEY_SIZE) throw CryptoException.Key("k_call size")
        if (direction != DIRECTION_CALLER && direction != DIRECTION_CALLEE) throw CryptoException.Key("direction")
        if (callId.isEmpty()) throw CryptoException.Key("call id")
        val info = "${n.chosen.id}\u0000${n.offered.joinToString(" ")}\u0000$direction\u0000$callId".toByteArray(Charsets.UTF_8)
        return Hkdf.derive(kCall, salt.toByteArray(Charsets.US_ASCII), info, DIRECTION_KEY_SIZE)
    }

    /** The list a caller sends: [supported] in the registry's order of preference. */
    fun offerOf(supported: Collection<MediaSuite>): List<Int> {
        val list = MediaSuite.ordered(supported).map { it.id }
        if (list.isEmpty()) throw CryptoException.Suite("no media suite")
        return list
    }

    /**
     * The answerer's choice: the first of the caller's suites, in the caller's order, that the answerer supports.
     * Numbers the answerer does not know are skipped. None in common: no call.
     */
    fun choose(offered: List<Int>, supported: Collection<MediaSuite>): Negotiated {
        if (!validList(offered)) throw CryptoException.Suite("media suites")
        val chosen = offered.firstNotNullOfOrNull { id -> MediaSuite.byId(id)?.takeIf { it in supported } }
            ?: throw CryptoException.Suite("no common media suite")
        return Negotiated(chosen, offered)
    }

    /** [sdp] with the caller's suite list as a session-level attribute. */
    fun sdpWithOffer(sdp: String, offered: List<Int>): String {
        if (!validList(offered)) throw CryptoException.Suite("media suites")
        return withAttribute(sdp, ATTR_OFFERED, offered.joinToString(" "))
    }

    /** [sdp] with the answerer's choice as a session-level attribute. */
    fun sdpWithChoice(sdp: String, chosen: MediaSuite): String = withAttribute(sdp, ATTR_CHOSEN, chosen.id.toString())

    /** The caller's list in an SDP offer. Missing, repeated or malformed: no call. */
    fun offeredIn(sdp: String): List<Int> {
        val list = attribute(sdp, ATTR_OFFERED).split(' ').map { number(it) }
        if (!validList(list)) throw CryptoException.Suite("media suites")
        return list
    }

    /**
     * The answerer's choice in an SDP answer, as the caller reads it: it must be a suite the caller [offered] (its
     * own list, as it sent it, never one read back from anywhere) and one this build knows.
     */
    fun chosenIn(sdp: String, offered: List<Int>): Negotiated {
        val id = number(attribute(sdp, ATTR_CHOSEN))
        if (id !in offered) throw CryptoException.Suite("media suite not offered")
        return Negotiated(MediaSuite.byId(id) ?: throw CryptoException.Suite("unknown media suite"), offered)
    }

    /**
     * [sdp] without either attribute: what a device hands to its media stack. The attributes are VettID's, read
     * before this; no media stack needs to see them.
     */
    fun sdpWithout(sdp: String): String {
        val eol = if (sdp.contains("\r\n")) "\r\n" else "\n"
        return lines(sdp).filterNot { it.startsWith("a=$ATTR_OFFERED:") || it.startsWith("a=$ATTR_CHOSEN:") }.joinToString(eol)
    }

    /**
     * [sdp] without its `a=ssrc:` and `a=ssrc-group:` lines: what a device hands to its media stack as the **other
     * side's** description. A receiver that is told an SSRC gets its frame decryption for that one stream only, and
     * the stack then plays RTP that arrives on any other SSRC of the section through a default stream with no frame
     * decryption at all. Told none, the receiver's frame decryption is the section's default and covers the first
     * and every later stream (docs/calls/CALL-MEDIA.md §7 rule 2; read from the stack's source).
     */
    fun sdpWithoutSsrc(sdp: String): String {
        val eol = if (sdp.contains("\r\n")) "\r\n" else "\n"
        return lines(sdp).filterNot { it.startsWith("a=ssrc:") || it.startsWith("a=ssrc-group:") }.joinToString(eol)
    }

    /**
     * The only shape of SDP a VettID device makes or takes today: **exactly one media section, audio, Opus alone**.
     * A device prepares frame encryption for one audio section before it applies the other side's SDP; any further
     * section (a second audio section, video, a data channel) would be media that no frame cryptor covers, so an
     * offer or an answer with one is refused before it reaches the media stack (an offer does not ring).
     */
    fun requireOneOpusAudioSection(sdp: String) {
        val all = lines(sdp)
        val media = all.filter { it.startsWith("m=") }
        if (media.size != 1) throw CryptoException.Protocol("sdp: ${media.size} media sections")
        val parts = media[0].removePrefix("m=").split(' ')
        if (parts.size < M_LINE_MIN || parts[0] != "audio") throw CryptoException.Protocol("sdp: not one audio section")
        val payloads = parts.drop(M_LINE_MIN - 1)
        val opus = all.filter { it.startsWith(RTPMAP) }.mapNotNull { l ->
            val (pt, codec) = l.removePrefix(RTPMAP).split(' ', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            pt.takeIf { codec.substringBefore('/').equals("opus", ignoreCase = true) }
        }.toSet()
        if (payloads.any { it !in opus }) throw CryptoException.Protocol("sdp: a codec other than Opus")
    }

    /**
     * (C4, VAULT-MESSAGING 0.98.0 "Sections") Checks an offer's or answer's sections against the signed [media]
     * (`audio` or `video`), so that no media the frame encryption is not prepared for reaches the stack:
     * - an audio section first, every payload type on it Opus;
     * - at most one video section, second, every payload type on it VP8, H.264, or the stack's `rtx`, `red`, `ulpfec`
     *   (`flexfec-03` is never set: the lead's ruling, GC #21242). A rejected one (`port 0`) may list payload types
     *   with no `a=rtpmap`, as the stack writes it; any `a=rtpmap` it has must still be one of those (GC #21286);
     * - with `media: "audio"` a video section is `port 0`; with `media: "video"` it is there and open;
     * - [videoExisted]: once a call has had a video section it is in every later SDP (true), never before (false), or
     *   either (null: the caller does not know the call's history; the engine checks it with the history);
     * - no simulcast (`a=simulcast`, `a=rid`), and no one-way media (no one-way video in C4, owner decision GC #21162):
     *   `sendonly`, `recvonly` and `inactive` are refused at session level and in an open video section, matched as the
     *   stack reads an attribute (`a=<dir>` then the end of the line, `:` or a space; GC #21409).
     * Anything else (a second audio or video section, any other section, a data channel) is refused.
     */
    fun requireSections(sdp: String, media: String, videoExisted: Boolean? = false) {
        require(media == CallWire.MEDIA_AUDIO || media == CallWire.MEDIA_VIDEO) { "media" }
        val all = lines(sdp)
        val starts = all.indices.filter { all[it].startsWith("m=") }
        if (starts.isEmpty() || starts.size > 2) throw CryptoException.Protocol("sdp: ${starts.size} media sections")
        val session = all.subList(0, starts[0])
        if (session.any(::oneWay)) throw CryptoException.Protocol("sdp: one-way media")
        if (all.any { it.startsWith("a=simulcast") || it.startsWith("a=rid") }) throw CryptoException.Protocol("sdp: simulcast")
        // The stack reads a `port 0` section with `a=bundle-only` as open, not rejected: never accepted, anywhere.
        if (all.any { isAttribute(it, "a=bundle-only") }) throw CryptoException.Protocol("sdp: bundle-only")
        val sections = starts.mapIndexed { i, from -> all.subList(from, starts.getOrElse(i + 1) { all.size }) }
        requireOpusSection(sections[0])
        val video = sections.getOrNull(1)
        if (video == null) {
            if (media == CallWire.MEDIA_VIDEO) throw CryptoException.Protocol("sdp: video without a video section")
            if (videoExisted == true) throw CryptoException.Protocol("sdp: the call's video section is missing")
            return
        }
        if (videoExisted == false && media == CallWire.MEDIA_AUDIO) throw CryptoException.Protocol("sdp: a video section in an audio call")
        requireVideoSection(video, media)
    }

    /** The one video section: open with `media: "video"`, `port 0` with `media: "audio"`, its codecs and directions. */
    private fun requireVideoSection(video: List<String>, media: String) {
        val m = video[0].removePrefix("m=").split(' ')
        if (m.size < M_LINE_MIN || m[0] != "video") throw CryptoException.Protocol("sdp: the second section is not video")
        val rejected = m[1] == "0"
        if (media == CallWire.MEDIA_AUDIO && !rejected) throw CryptoException.Protocol("sdp: open video with media audio")
        if (media == CallWire.MEDIA_VIDEO && rejected) throw CryptoException.Protocol("sdp: video rejected with media video")
        if (!rejected && video.any(::oneWay)) throw CryptoException.Protocol("sdp: one-way video")
        val maps = rtpmaps(video)
        if (maps.values.any { it !in VIDEO_CODECS }) throw CryptoException.Protocol("sdp: a video codec not allowed")
        if (!rejected && m.drop(M_LINE_MIN - 1).any { it !in maps }) throw CryptoException.Protocol("sdp: a video format without a codec")
    }

    /**
     * (C4, the lead's note GC #21537) This device's own SDP before it is sent: a rejected video section (`port 0`) keeps
     * only the payload types of [VIDEO_CODECS] (with their `a=rtpmap`, `a=fmtp` and `a=rtcp-fb` lines), so that what the
     * stack lists for a section it rejected never makes the other side refuse the SDP. A payload type with no `a=rtpmap`
     * stays (the stack's own rejected section has none). With nothing left, the format is `0`, as the stack writes it.
     * Line endings are kept; anything else is unchanged.
     */
    fun trimRejectedVideo(sdp: String): String {
        val crlf = sdp.contains("\r\n")
        val all = lines(sdp)
        val start = all.indexOfFirst { it.startsWith("m=video ") }
        if (start < 0) return sdp
        val m = all[start].removePrefix("m=").split(' ')
        if (m.size < M_LINE_MIN || m[1] != "0") return sdp
        val end = (start + 1 until all.size).firstOrNull { all[it].startsWith("m=") } ?: all.size
        val section = all.subList(start, end)
        val maps = rtpmaps(section)
        val dropped = maps.filterValues { it !in VIDEO_CODECS }.keys
        if (dropped.isEmpty()) return sdp
        val kept = m.drop(M_LINE_MIN - 1).filter { it !in dropped }.ifEmpty { listOf("0") }
        val head = (m.take(M_LINE_MIN - 1) + kept).joinToString(" ", prefix = "m=")
        val body = section.drop(1).filterNot { l ->
            listOf("a=rtpmap:", "a=fmtp:", "a=rtcp-fb:").any { p -> l.startsWith(p) && l.removePrefix(p).substringBefore(' ') in dropped }
        }
        return (all.subList(0, start) + head + body + all.subList(end, all.size)).joinToString(if (crlf) "\r\n" else "\n")
    }

    /**
     * (C4, the lead's ruling GC #21779 on #21598) This device's own offer with its video section rejected in place: once an
     * offer that added video has gone out, the call has had video, so a later offer after its rollback keeps that m-line on
     * the same line, rejected. The section's port becomes `0`, its direction `a=inactive`, its SSRC, msid and simulcast lines
     * go, its `mid` stays and leaves the session's BUNDLE group, and its formats are trimmed as [trimRejectedVideo] does.
     * Line endings are kept; an SDP with no open video section is returned as it is.
     */
    fun rejectVideo(sdp: String): String {
        val crlf = sdp.contains("\r\n")
        val all = lines(sdp)
        val start = all.indexOfFirst { it.startsWith("m=video ") }
        if (start < 0) return sdp
        val m = all[start].removePrefix("m=").split(' ')
        if (m.size < M_LINE_MIN || m[1] == "0") return sdp
        val end = (start + 1 until all.size).firstOrNull { all[it].startsWith("m=") } ?: all.size
        val gone = listOf(
            "a=sendrecv", "a=sendonly", "a=recvonly", "a=inactive", "a=ssrc:", "a=ssrc-group:", "a=msid:", "a=msid-semantic", "a=rid:",
            "a=simulcast:", "a=bundle-only",
        )
        val body = all.subList(start + 1, end).filterNot { l -> gone.any { l == it || l.startsWith(it) } } + "a=inactive"
        val mid = body.firstOrNull { it.startsWith("a=mid:") }?.removePrefix("a=mid:")?.trim()
        val head = (listOf(m[0], "0") + m.drop(2)).joinToString(" ", prefix = "m=")
        val session = all.subList(0, start).map { l ->
            if (mid != null && l.startsWith("a=group:BUNDLE")) l.split(' ').filter { it != mid }.joinToString(" ") else l
        }
        val out = (session + head + body + all.subList(end, all.size)).joinToString(if (crlf) "\r\n" else "\n")
        return trimRejectedVideo(if (sdp.endsWith("\n") && !out.endsWith("\n")) out + if (crlf) "\r\n" else "\n" else out)
    }

    /** (C4) The media an SDP carries: `video` with an open video section (port not 0), else `audio`. */
    fun mediaOf(sdp: String): String =
        lines(sdp).firstOrNull { it.startsWith("m=video ") }?.split(' ')?.getOrNull(1)?.takeIf { it != "0" }
            ?.let { CallWire.MEDIA_VIDEO } ?: CallWire.MEDIA_AUDIO

    /** The section's payload types: all Opus. */
    private fun requireOpusSection(section: List<String>) {
        val parts = section[0].removePrefix("m=").split(' ')
        if (parts.size < M_LINE_MIN || parts[0] != "audio") throw CryptoException.Protocol("sdp: not an audio section first")
        val maps = rtpmaps(section)
        if (parts.drop(M_LINE_MIN - 1).any { maps[it] != "opus" }) throw CryptoException.Protocol("sdp: a codec other than Opus")
    }

    /** A section's `a=rtpmap:<pt> <codec>/...` lines: payload type to codec name, lower case. */
    private fun rtpmaps(section: List<String>): Map<String, String> = section.filter { it.startsWith(RTPMAP) }.associate { l ->
        val (pt, codec) = l.removePrefix(RTPMAP).split(' ', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        pt to codec.substringBefore('/').lowercase()
    }

    /** `a=sendonly`, `a=recvonly` or `a=inactive`, as the stack matches an attribute (its name, then the end, `:` or a space). */
    private fun oneWay(line: String): Boolean = ONE_WAY.any { isAttribute(line, it) }

    /** Whether [line] is the attribute [name] as the stack matches it: the name, then the end of the line, `:` or a space. */
    private fun isAttribute(line: String, name: String): Boolean =
        line.startsWith(name) && (line.length == name.length || line[name.length] == ':' || line[name.length] == ' ')

    private val ONE_WAY = listOf("a=sendonly", "a=recvonly", "a=inactive")

    /** The video codecs of CALLS-PLAN §4 and the stack's repair and redundancy formats; never `flexfec-03`. */
    private val VIDEO_CODECS = setOf("vp8", "h264", "rtx", "red", "ulpfec")

    private const val RTPMAP = "a=rtpmap:"

    /** `m=<media> <port> <proto> <fmt>`: at least one format. */
    private const val M_LINE_MIN = 4

    private fun number(s: String): Int {
        if (s.isEmpty() || s.length > 5 || s[0] == '0' || !s.all { it in '0'..'9' }) throw CryptoException.Suite("media suite number")
        return s.toInt()
    }

    private fun lines(sdp: String): List<String> = sdp.split("\r\n", "\n")

    /** The value of the one session-level `a=<name>:` line (before the first `m=`). */
    private fun attribute(sdp: String, name: String): String {
        val session = lines(sdp).takeWhile { !it.startsWith("m=") }
        val prefix = "a=$name:"
        // The attribute anywhere else, or twice, is not something a VettID device wrote.
        val all = lines(sdp).count { it.startsWith(prefix) }
        val found = session.filter { it.startsWith(prefix) }
        if (found.size != 1 || all != 1) throw CryptoException.Suite("media suite attribute")
        return found[0].substring(prefix.length)
    }

    private fun withAttribute(sdp: String, name: String, value: String): String {
        val eol = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val l = lines(sdp).filterNot { it.startsWith("a=$ATTR_OFFERED:") || it.startsWith("a=$ATTR_CHOSEN:") }.toMutableList()
        val at = l.indexOfFirst { it.startsWith("m=") }.let { if (it < 0) l.indexOfLast { s -> s.isNotEmpty() } + 1 else it }
        l.add(at, "a=$name:$value")
        return l.joinToString(eol)
    }
}
