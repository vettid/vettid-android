package com.vettid.core.vault

import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.Suite
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.envelope.Timestamps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant

/**
 * (C4, VAULT-MESSAGING 0.98.0 §10.10 "Changing a call") What a call's `call.update`s are checked against, fixed when
 * the call was set up in form 2: its id, its two members ([parties], as the device named them then), the other
 * device's `device_ik` (the one that signed the call's offer or answer), and which side this device is. A form 1
 * call has none: it cannot be updated.
 */
class CallUpdates @MadeByCallApi constructor(
    val callId: String,
    internal val parties: CallWire.Parties,
    peerDeviceIk: ByteArray,
    /** Whether this device placed the call (its offer wins a glare inside the call). */
    val caller: Boolean,
) {
    internal val peerDeviceIk: ByteArray = peerDeviceIk.copyOf()

    /** The other member's vault identity key. */
    internal val peerIk: ByteArray get() = if (caller) parties.callee else parties.caller

    override fun toString(): String = "CallUpdates($callId)"
}

/** An accepted offer's window, both times the vault's clock: a device counts [lasts] from when it got them. */
data class UpdateWindow(val exp: Instant, val now: Instant) {
    val lasts: Duration get() = Duration.between(now, exp)
}

/** A checked `call.update` from the other device. [window] is the offer's (null for an answer). */
class ReceivedUpdate(
    val callId: String,
    val seq: Int,
    /** [ROLE_OFFER] or [ROLE_ANSWER]. */
    val role: String,
    /** `audio` or `video`. */
    val media: String,
    /** The SDP, checked as a call's SDP is. */
    val sdp: String,
    val window: UpdateWindow?,
) {
    override fun toString(): String = "ReceivedUpdate($callId, $seq, $role, $media)"

    companion object {
        const val ROLE_OFFER = "offer"
        const val ROLE_ANSWER = "answer"
    }
}

private val UPDATE_FORBIDDEN = listOf("ek", "enc", "ek_sig", "enc_sig", "ek_sig2", "suites", "suite", "offered", "confirm")

private fun signedRole(role: String): String = when (role) {
    ReceivedUpdate.ROLE_OFFER -> CallWire.ROLE_UPDATE_OFFER
    ReceivedUpdate.ROLE_ANSWER -> CallWire.ROLE_UPDATE_ANSWER
    else -> throw CallMessageException("update role")
}

private fun checkMedia(media: String) {
    if (media != CallWire.MEDIA_AUDIO && media != CallWire.MEDIA_VIDEO) throw CallMessageException("update media")
}

private fun checkSeq(seq: Int) {
    if (seq < 1 || seq > CallWire.MAX_UPDATE_SEQ) throw CallMessageException("update seq")
}

/**
 * Sends this device's `call.update` ([role] offer or answer) for [u]'s call, signed under the call's own keys
 * ([CallWire.updateMessage]); re-sent with the same inner id at [resendAfter], so a lost answer gets the same one.
 */
@Suppress("LongParameterList")
private suspend fun VaultApi.sendUpdate(
    u: CallUpdates,
    seq: Int,
    role: String,
    media: String,
    sdp: String,
    resendAfter: List<Duration>,
    timeout: Duration,
    stillWanted: () -> Boolean,
): JsonObject {
    checkSeq(seq)
    checkMedia(media)
    checkUpdateSdp(sdp, media)
    val mu = checked("update transcript") { CallWire.updateMessage(signedRole(role), u.callId, seq.toLong(), media, u.parties) }
    return device.opOnceRetried(
        "call.update",
        buildJsonObject {
            put("call_id", u.callId)
            put("seq", seq)
            put("role", role)
            put("media", media)
            put("sdp", sdp)
            put("update_sig", Base64s.encodeStd(device.signCallShare(mu)))
        },
        resendAfter,
        timeout,
        stillWanted,
    )
}

/**
 * (C4) An update offer: the vault answers `{exp, now}` once it has accepted it ([UpdateWindow]), or refuses it with
 * `not_found`, `bad_request` (with `{highest}` for a stale `seq`: [highestSeq]), `busy` or `limit`
 * ([VaultOpException]); a vault before C4 answers `unsupported_type`.
 */
@Suppress("LongParameterList")
suspend fun VaultApi.callUpdateOffer(
    u: CallUpdates,
    seq: Int,
    media: String,
    sdp: String,
    resendAfter: List<Duration>,
    timeout: Duration,
    stillWanted: () -> Boolean = { true },
): UpdateWindow {
    val o = sendUpdate(u, seq, ReceivedUpdate.ROLE_OFFER, media, sdp, resendAfter, timeout, stillWanted)
    return windowOf(o) ?: throw CallMessageException("update offer answered without exp and now")
}

/** (C4) An update answer to the offer with [seq]: the vault answers `{}`, and only then does the device apply it. */
@Suppress("LongParameterList")
suspend fun VaultApi.callUpdateAnswer(
    u: CallUpdates,
    seq: Int,
    media: String,
    sdp: String,
    resendAfter: List<Duration>,
    timeout: Duration,
    stillWanted: () -> Boolean = { true },
) {
    sendUpdate(u, seq, ReceivedUpdate.ROLE_ANSWER, media, sdp, resendAfter, timeout, stillWanted)
}

/** The `highest` a stale `seq`'s `bad_request` carries, so that the device catches up; null otherwise. */
fun VaultOpException.highestSeq(): Int? {
    if (code != "bad_request") return null
    val p = body?.get("highest") as? JsonPrimitive ?: return null
    return strictSeq(p)
}

private fun strictSeq(p: JsonPrimitive): Int? {
    if (p.isString || !SEQ.matches(p.content)) return null
    return p.content.toIntOrNull()?.takeIf { it in 1..CallWire.MAX_UPDATE_SEQ }
}

private val SEQ = Regex("[1-9][0-9]{0,4}")

private fun windowOf(o: JsonObject): UpdateWindow? {
    val exp = VaultJson.str(o, "exp") ?: return null
    val now = VaultJson.str(o, "now") ?: return null
    val w = checked("update exp") { UpdateWindow(Timestamps.parseMillis(exp), Timestamps.parseMillis(now)) }
    if (!w.now.isBefore(w.exp)) throw CallMessageException("update window")
    return w
}

/**
 * (C4) Checks a `call.update` event for [u]'s call before anything of it is used: the call, `seq` (a JSON integer 1
 * to 65,535), `role`, `media`, the SDP; none of a share's members (an update changes no key: one that carries them is
 * not used); `peer_ik` the key [pinnedFingerprint] shows and the call's other member; `device_ik` the call's other
 * device; the device's and its vault's signatures over [CallWire.updateMessage]; an offer's `{exp, now}`. The `seq`
 * and glare rules are the caller's ([CallUpdates] holds no state).
 */
@Suppress("UnusedReceiverParameter") // a VaultApi extension like the other call functions; nothing of the device is used
fun VaultApi.callUpdateIn(event: VaultMessage, u: CallUpdates, pinnedFingerprint: String): ReceivedUpdate =
    parseCallUpdate(event.body, u, pinnedFingerprint)

/** [callUpdateIn] of an event's body. */
internal fun parseCallUpdate(o: JsonObject, u: CallUpdates, pinnedFingerprint: String): ReceivedUpdate {
    if (o.callId() != u.callId) throw CallMessageException("update for another call")
    val seq = (o["seq"] as? JsonPrimitive)?.let(::strictSeq) ?: throw CallMessageException("update seq")
    val role = o.need("role")
    val signed = signedRole(role)
    val media = o.need("media")
    checkMedia(media)
    if (UPDATE_FORBIDDEN.any { o.containsKey(it) }) throw CallMessageException("an update carries a share")
    val sdp = updateSdpOf(o, media)
    checked("update signature") {
        val peerIk = peerIkOf(o, pinnedFingerprint)
        if (!Bytes.constantTimeEquals(peerIk, u.peerIk)) throw CallMessageException("update from another member")
        val deviceIk = o.b64("device_ik", Suite.ED25519_PUBLIC_SIZE)
        if (!Bytes.constantTimeEquals(deviceIk, u.peerDeviceIk)) throw CallMessageException("update from another device")
        CallWire.verifyShare(
            vaultIk = peerIk,
            deviceIk = deviceIk,
            message = CallWire.updateMessage(signed, u.callId, seq.toLong(), media, u.parties),
            deviceSig = o.b64("device_sig", Suite.ED25519_SIGNATURE_SIZE),
            vaultSig = o.b64("vault_sig", Suite.ED25519_SIGNATURE_SIZE),
        )
    }
    val window = if (role == ReceivedUpdate.ROLE_OFFER) {
        windowOf(o) ?: throw CallMessageException("update offer without exp and now")
    } else {
        null
    }
    return ReceivedUpdate(u.callId, seq, role, media, sdp, window)
}
