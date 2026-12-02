package com.vettid.core.vault

import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Ed25519PrivateKey
import com.vettid.core.crypto.IkFingerprint
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.envelope.Timestamps
import com.vettid.core.crypto.envelope.Ulid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant

/**
 * (C4, VAULT-MESSAGING 0.98.0 §10.10 "Changing a call") A `call.update` from the other device is checked before any
 * of it is used: the call, `seq`, role, media, no share, the member and device that set the call up, and both
 * signatures over the update's transcript.
 */
@OptIn(MadeByCallApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)
class CallUpdateApiTest {
    private val sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"
    private val callId = Ulid.new()

    // This device is the callee: the peer (the caller) signs its updates.
    private val ownVault = Ed25519PrivateKey.generate()
    private val peerVault = Ed25519PrivateKey.generate()
    private val peerDevice = Ed25519PrivateKey.generate()
    private val otherDevice = Ed25519PrivateKey.generate()
    private val parties = CallWire.Parties(peerVault.publicKey, ownVault.publicKey)
    private val u = CallUpdates(callId, parties, peerDevice.publicKey, caller = false)
    private val pinned = IkFingerprint.format(peerVault.publicKey)

    private val exp = Instant.parse("2026-11-30T12:00:30Z")
    private val now = Instant.parse("2026-11-30T12:00:00Z")

    @Suppress("LongParameterList")
    private fun update(
        role: String = "offer",
        seq: Int = 1,
        media: String = "audio",
        device: Ed25519PrivateKey = peerDevice,
        vault: Ed25519PrivateKey = peerVault,
        signedSeq: Int = seq,
        signedRole: String = if (role == "offer") CallWire.ROLE_UPDATE_OFFER else CallWire.ROLE_UPDATE_ANSWER,
        extra: (MutableMap<String, kotlinx.serialization.json.JsonElement>) -> Unit = {},
    ): JsonObject {
        val mu = CallWire.updateMessage(signedRole, callId, signedSeq.toLong(), media, parties)
        val body = buildJsonObject {
            put("call_id", callId)
            put("seq", seq)
            put("role", role)
            put("media", media)
            put("sdp", if (media == "video") sdp + VIDEO_SECTION else sdp)
            put("peer_ik", Base64s.encodeStd(vault.publicKey))
            put("device_ik", Base64s.encodeStd(device.publicKey))
            put("device_sig", Base64s.encodeStd(CallWire.signShare(device, mu)))
            put("vault_sig", Base64s.encodeStd(vault.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(device.publicKey, mu))))
            if (role == "offer") {
                put("exp", Timestamps.formatMillis(exp))
                put("now", Timestamps.formatMillis(now))
            }
        }
        return JsonObject(body.toMutableMap().also(extra))
    }

    @Test
    fun aGoodOfferAndAnswerRead() {
        val o = parseCallUpdate(update(media = "video"), u, pinned)
        assertEquals(1, o.seq)
        assertEquals("offer", o.role)
        assertEquals("video", o.media)
        assertEquals("audio", parseCallUpdate(update(), u, pinned).media)
        assertEquals(java.time.Duration.ofSeconds(30), o.window?.lasts)
        val a = parseCallUpdate(update(role = "answer", seq = 3, media = "audio"), u, pinned)
        assertEquals(3, a.seq)
        assertEquals("answer", a.role)
        assertNull(a.window)
    }

    @Test
    fun anUpdateThatDoesNotCheckOutIsRefused() {
        val bad = mapOf(
            "another call" to update { it["call_id"] = JsonPrimitive(Ulid.new()) },
            "seq 0" to update { it["seq"] = JsonPrimitive(0) },
            "seq too high" to update { it["seq"] = JsonPrimitive(65536) },
            "seq as a string" to update { it["seq"] = JsonPrimitive("1") },
            "seq with a fraction" to update { it["seq"] = JsonPrimitive(1.5) },
            "seq 1.0" to update { it["seq"] = JsonPrimitive(1.0) },
            "seq with a leading zero" to update { it["seq"] = kotlinx.serialization.json.JsonUnquotedLiteral("01") },
            "seq negative" to update { it["seq"] = JsonPrimitive(-1) },
            "seq absent" to update { it.remove("seq") },
            "an unknown role" to update { it["role"] = JsonPrimitive("restart") },
            "an unknown media" to update { it["media"] = JsonPrimitive("screen") },
            "an offer without exp" to update { it.remove("exp") },
            "an offer whose now is not before exp" to update { it["now"] = JsonPrimitive(Timestamps.formatMillis(exp)) },
            "another device" to update(device = otherDevice),
            "another vault" to update(vault = Ed25519PrivateKey.generate()),
            "signed for another seq" to update(seq = 2, signedSeq = 1),
            "an offer's signature as an answer's" to update(role = "answer", signedRole = CallWire.ROLE_UPDATE_OFFER),
            "no SDP" to update { it.remove("sdp") },
            "two audio sections" to update {
                it["sdp"] = JsonPrimitive(sdp + "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n")
            },
        )
        for ((why, body) in bad) {
            assertThrows(why, CallMessageException::class.java) { parseCallUpdate(body, u, pinned) }
        }
        // None of a share's nine members: an update changes no key.
        for (member in listOf("ek", "enc", "ek_sig", "enc_sig", "ek_sig2", "suites", "suite", "offered", "confirm")) {
            val body = update { it[member] = JsonPrimitive("AAAA") }
            assertThrows(member, CallMessageException::class.java) { parseCallUpdate(body, u, pinned) }
        }
    }

    @Test
    fun anUpdateFromTheOtherMemberIsRefusedEvenWithItsOwnKeysPinned() {
        // The member's own vault key, pinned: still not the call's other member.
        val ownPinned = IkFingerprint.format(ownVault.publicKey)
        assertThrows(CallMessageException::class.java) { parseCallUpdate(update(vault = ownVault), u, ownPinned) }
    }

    @Test
    fun aStaleSeqCarriesTheHighest() {
        val e = VaultOpException("call.update", "bad_request", "", buildJsonObject { put("highest", 7) })
        assertEquals(7, e.highestSeq())
        assertNull(VaultOpException("call.update", "busy", "", buildJsonObject { put("highest", 7) }).highestSeq())
        assertNull(VaultOpException("call.update", "bad_request", "", buildJsonObject { put("highest", "7") }).highestSeq())
        assertNull(VaultOpException("call.update", "bad_request", "", null).highestSeq())
    }

    /** (C4) The signed `media` is tied to the SDP ("Sections"): video with an open video section, audio without one. */
    @Test
    fun anUpdatesMediaIsTiedToItsSdp() {
        val audioOverVideo = update { it["sdp"] = JsonPrimitive(sdp + VIDEO_SECTION) }
        assertThrows(CallMessageException::class.java) { parseCallUpdate(audioOverVideo, u, pinned) }
        val videoOverAudio = update(media = "video") { it["sdp"] = JsonPrimitive(sdp) }
        assertThrows(CallMessageException::class.java) { parseCallUpdate(videoOverAudio, u, pinned) }
        // A rejected video section (port 0, as the stack writes it) is audio.
        parseCallUpdate(update { it["sdp"] = JsonPrimitive(sdp + "m=video 0 UDP/TLS/RTP/SAVPF 0\r\na=inactive\r\n") }, u, pinned)
    }

    private companion object {
        const val VIDEO_SECTION = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendrecv\r\na=rtpmap:96 VP8/90000\r\n"
    }
}

