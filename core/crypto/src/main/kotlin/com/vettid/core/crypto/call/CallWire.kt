package com.vettid.core.crypto.call

import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.Ed25519
import com.vettid.core.crypto.Ed25519PrivateKey
import com.vettid.core.crypto.Suite
import com.vettid.core.crypto.hpke.HpkeRecipient
import com.vettid.core.crypto.hpke.HpkeSender
import com.vettid.core.crypto.hpke.KemPrivateKey
import com.vettid.core.crypto.hpke.KemPublicKey
import com.vettid.core.crypto.json.JsonBuilder
import com.vettid.core.crypto.json.StrictJson
import com.vettid.core.crypto.json.asObject
import com.vettid.core.crypto.json.asString
import com.vettid.core.crypto.kdf.Hkdf
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The wire crypto of call signalling (VAULT-MESSAGING §10.10), the Kotlin counterpart of vettid-vault's
 * `vms/callwire`, checked against its vectors (`calls.json`).
 *
 * The media key never passes through a vault: the calling device makes an ephemeral KEM key and keeps its private
 * half, the answering device encapsulates to it, and the vaults only pass `ek` and `enc` along. Each share is signed
 * by the device that made it and vouched for by that device's vault; the other device checks both signatures under
 * the connection's identity key before it uses the share.
 */
// One object for the call's wire crypto, form 1 and form 2 together, as vettid-vault's `vms/callwire` is one package:
// the two forms share labels, sizes and checks, and splitting them would hide that a form 2 call also carries form 1.
@Suppress("TooManyFunctions")
object CallWire {
    const val LABEL_CALL = "vettid/vms/2/call"
    const val LABEL_CALL_KEY = "vettid/vms/2/call-key"
    const val LABEL_ICE = "vettid/vms/2/ice"
    const val LABEL_SHARE = "vettid/vms/2/call-share"
    const val LABEL_VOUCH = "vettid/vms/2/call-vouch"
    const val MEDIA_SALT = "vettid-call-v1"
    const val ROLE_OFFER = "offer"
    const val ROLE_ANSWER = "answer"

    /** (C2) Form 2's roles: the suites are signed with the share, and both members are named (0.88.16). */
    const val ROLE_OFFER2 = "offer2"
    const val ROLE_ANSWER2 = "answer2"

    /** (C4) `call.update`'s roles (VAULT-MESSAGING 0.98.0 "Changing a call"): no role of the shares starts with `update-`. */
    const val ROLE_UPDATE_OFFER = "update-offer"
    const val ROLE_UPDATE_ANSWER = "update-answer"

    /** (C4) `call.update`'s `seq` is 1 to 65,535 ("Changing a call"); the jump limit is the vault's. */
    const val MAX_UPDATE_SEQ = 65_535L

    /** (C2) The salt of `k_confirm`. */
    const val LABEL_CONFIRM = "vettid/vms/2/call-confirm"

    /** (C2) `confirm`'s length. */
    const val CONFIRM_SIZE = 32
    const val MEDIA_AUDIO = "audio"
    const val MEDIA_VIDEO = "video"

    /** `k_call`. */
    const val KEY_SIZE = 32
    const val MAX_ICE_SERVERS = 8
    const val MAX_URLS = 4
    const val MAX_URL = 512
    const val MAX_ICE_FIELD = 512
    const val MAX_ICE_CONFIG = 8192
    const val MAX_CALL_ID = 64
    private const val ICE_CONFIG_FORMAT = 1L
    private const val MAX_EXP = 1L shl 40
    private val schemes = listOf("stun:", "stuns:", "turn:", "turns:")

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun callInfo(callId: String): ByteArray {
        if (callId.isEmpty()) throw CryptoException.Key("call id")
        return (LABEL_CALL + callId).toByteArray(Charsets.UTF_8)
    }

    /** The calling device's ephemeral KEM key: its public half (`ek`, 1,216 bytes) goes into `call.start`. */
    fun newOfferKey(): KemPrivateKey = KemPrivateKey.generate()

    /**
     * `k_call = HKDF-SHA-256(ikm = K, salt = "vettid-call-v1", info, L = 32)`; [k] is wiped. [info] is `call_id`, and
     * in form 2 `call_id || caller_ik || callee_ik` ([partiesInfo]).
     */
    private fun mediaKey(k: ByteArray, info: ByteArray): ByteArray = try {
        Hkdf.derive(k, ascii(MEDIA_SALT), info, KEY_SIZE)
    } finally {
        Bytes.wipe(k)
    }

    /**
     * (C2, VAULT-MESSAGING 0.88.16) The two members of a call as form 2 names them: the calling and the called
     * member's vault identity keys (32 bytes each). They travel in no message. This device fills them in from its own
     * records: its own vault's key (the one its ICE configurations verify under) and the connection's key as its vault
     * gives it (`peer_ik`, checked against the connection, rule 6). The calling device fixes them when it places the
     * call and uses the same for the answer.
     */
    class Parties(caller: ByteArray, callee: ByteArray) {
        val caller: ByteArray = caller.copyOf()
        val callee: ByteArray = callee.copyOf()

        init {
            if (caller.size != Suite.ED25519_PUBLIC_SIZE || callee.size != Suite.ED25519_PUBLIC_SIZE) {
                throw CryptoException.Key("call parties")
            }
        }

        override fun toString(): String = "Parties"
    }

    private fun partiesInfo(callId: String, p: Parties): ByteArray =
        Bytes.concat(callId.toByteArray(Charsets.UTF_8), p.caller, p.callee)

    /** What the answering device gets: [enc] for `call.answer` and [kCall], which stays on the device. */
    class Answered(val enc: ByteArray, val kCall: ByteArray)

    /**
     * Run by the answering device: `(enc, ctx) = SetupBaseS(ek, "vettid/vms/2/call" || call_id)`,
     * `K = ctx.Export("vettid/vms/2/call-key", 32)`, and `k_call` from K.
     */
    fun answer(ek: ByteArray, callId: String): Answered {
        if (ek.size != Suite.EK_SIZE) throw CryptoException.Key("call ek size")
        val sender = HpkeSender.setup(KemPublicKey.parse(ek), callInfo(callId))
        return Answered(sender.enc(), mediaKey(sender.export(LABEL_CALL_KEY, KEY_SIZE), callId.toByteArray(Charsets.UTF_8)))
    }

    /**
     * (C2) [answer] for a form 2 call: `k_call` names both members, `info = call_id || caller_ik || callee_ik`, so the
     * two sides of a call that a third vault passes on derive different keys (0.88.16, the second lock).
     */
    fun answer2(ek: ByteArray, callId: String, parties: Parties): Answered {
        if (ek.size != Suite.EK_SIZE) throw CryptoException.Key("call ek size")
        val sender = HpkeSender.setup(KemPublicKey.parse(ek), callInfo(callId))
        return Answered(sender.enc(), mediaKey(sender.export(LABEL_CALL_KEY, KEY_SIZE), partiesInfo(callId, parties)))
    }

    /** Run by the calling device on the answer's `enc` (1,120 bytes): the same `k_call`. */
    fun accept(offerKey: KemPrivateKey, enc: ByteArray, callId: String): ByteArray {
        if (enc.size != Suite.ENC_SIZE) throw CryptoException.Key("call enc size")
        return mediaKey(
            HpkeRecipient.setup(enc, offerKey, callInfo(callId)).export(LABEL_CALL_KEY, KEY_SIZE),
            callId.toByteArray(Charsets.UTF_8),
        )
    }

    /** (C2) [accept] for a form 2 call: the `k_call` of [answer2], with the parties fixed when the call was placed. */
    fun accept2(offerKey: KemPrivateKey, enc: ByteArray, callId: String, parties: Parties): ByteArray {
        if (enc.size != Suite.ENC_SIZE) throw CryptoException.Key("call enc size")
        return mediaKey(
            HpkeRecipient.setup(enc, offerKey, callInfo(callId)).export(LABEL_CALL_KEY, KEY_SIZE),
            partiesInfo(callId, parties),
        )
    }

    /** (C2) `list(x)`: the numbers in decimal without leading zeros, joined by one space. */
    fun suiteList(list: List<Int>): String = list.joinToString(" ")

    private fun m2(role: String, callId: String, media: String, suites: String, parties: Parties, share: ByteArray): ByteArray {
        val zero = byteArrayOf(0)
        return Bytes.concat(
            ascii(role), zero, callId.toByteArray(Charsets.UTF_8), zero, ascii(media), zero, ascii(suites), zero,
            parties.caller, parties.callee, share,
        )
    }

    /**
     * (C2) A form 2 offer's signed bytes:
     * `"offer2" || 0 || call_id || 0 || media || 0 || list(offered) || 0 || caller_ik || callee_ik || ek`.
     */
    fun offerMessage2(callId: String, media: String, offered: List<Int>, parties: Parties, ek: ByteArray): ByteArray =
        m2(ROLE_OFFER2, callId, media, suiteList(offered), parties, ek)

    /**
     * (C2) A form 2 answer's signed bytes: `"answer2" || 0 || call_id || 0 || "" || 0 || chosen || 0 || list(offered)
     * || 0 || caller_ik || callee_ik || enc`; [offered] is the caller's list as the answering device read it.
     */
    fun answerMessage2(callId: String, chosen: Int, offered: List<Int>, parties: Parties, enc: ByteArray): ByteArray =
        m2(ROLE_ANSWER2, callId, "", "$chosen\u0000${suiteList(offered)}", parties, enc)

    /** (C2) `k_confirm = HKDF-SHA-256(ikm = k_call, salt = "vettid/vms/2/call-confirm", info = call_id, L = 32)`. */
    fun confirmKey(kCall: ByteArray, callId: String): ByteArray {
        if (kCall.size != KEY_SIZE) throw CryptoException.Key("k_call size")
        if (callId.isEmpty()) throw CryptoException.Key("call id")
        return Hkdf.derive(kCall, ascii(LABEL_CONFIRM), callId.toByteArray(Charsets.UTF_8), KEY_SIZE)
    }

    /**
     * (C2) `confirm = HMAC-SHA-256(k_confirm, chosen || 0x00 || list(offered) || 0x00 || call_id || caller_ik ||
     * callee_ik)`, computed by the answering device.
     */
    fun confirm(kConfirm: ByteArray, chosen: Int, offered: List<Int>, callId: String, parties: Parties): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(kConfirm, "HmacSHA256"))
        mac.update("$chosen\u0000${suiteList(offered)}\u0000$callId".toByteArray(Charsets.UTF_8))
        mac.update(parties.caller)
        mac.update(parties.callee)
        return mac.doFinal()
    }

    /** (C2) The calling device's check of `confirm`, in constant time, before it sets any key. */
    fun verifyConfirm(
        kConfirm: ByteArray,
        chosen: Int,
        offered: List<Int>,
        callId: String,
        parties: Parties,
        confirm: ByteArray?,
    ): Boolean =
        confirm != null && confirm.size == CONFIRM_SIZE &&
            Bytes.constantTimeEquals(confirm(kConfirm, chosen, offered, callId, parties), confirm)

    /**
     * The signed bytes of a share: `role || 0x00 || call_id || 0x00 || media || 0x00 || share`. For [ROLE_OFFER] the
     * share is `ek` and [media] is `audio` or `video`; for [ROLE_ANSWER] it is `enc` and [media] is empty.
     */
    fun shareMessage(role: String, callId: String, media: String, share: ByteArray): ByteArray {
        val zero = byteArrayOf(0)
        return Bytes.concat(ascii(role), zero, callId.toByteArray(Charsets.UTF_8), zero, ascii(media), zero, share)
    }

    /**
     * (C4) The signed bytes of a `call.update`: `mu = role || 0x00 || call_id || 0x00 || seq || 0x00 || media || 0x00 ||
     * caller_ik (32) || callee_ik (32)`, [role] [ROLE_UPDATE_OFFER] or [ROLE_UPDATE_ANSWER], [seq] in decimal ASCII
     * without leading zeros (1 to [MAX_UPDATE_SEQ]), [media] `audio` or `video`, the two vault identity keys of [parties]. It is signed
     * and checked as a share ([signShare], [vouchMessage], [verifyShare]); the SDP and `exp` are not in it.
     */
    fun updateMessage(role: String, callId: String, seq: Long, media: String, parties: Parties): ByteArray {
        if (role != ROLE_UPDATE_OFFER && role != ROLE_UPDATE_ANSWER) throw CryptoException.Key("update role")
        if (seq !in 1..MAX_UPDATE_SEQ) throw CryptoException.Key("update seq")
        if (media != MEDIA_AUDIO && media != MEDIA_VIDEO) throw CryptoException.Key("update media")
        if (callId.isEmpty()) throw CryptoException.Key("call id")
        val zero = byteArrayOf(0)
        return Bytes.concat(
            ascii(role), zero, callId.toByteArray(Charsets.UTF_8), zero, ascii(seq.toString()), zero, ascii(media), zero,
            parties.caller, parties.callee,
        )
    }

    /** The device's signature over a share (`ek_sig`, `enc_sig`): Ed25519(device ik, "vettid/vms/2/call-share" || m). */
    fun signShare(deviceIk: Ed25519PrivateKey, message: ByteArray): ByteArray = deviceIk.sign(LABEL_SHARE, message)

    /** What the signing device's vault signs: `device_ik (32) || m`. */
    fun vouchMessage(deviceIk: ByteArray, message: ByteArray): ByteArray = Bytes.concat(deviceIk, message)

    /**
     * Checks a vouched share from the other side of a call: the device's signature under [deviceIk] and its vault's
     * under [vaultIk] (the connection's identity key, `peer_ik`). A share that fails MUST NOT be used.
     */
    fun verifyShare(vaultIk: ByteArray, deviceIk: ByteArray, message: ByteArray, deviceSig: ByteArray, vaultSig: ByteArray) {
        if (!Ed25519.verify(deviceIk, LABEL_SHARE, message, deviceSig) ||
            !Ed25519.verify(vaultIk, LABEL_VOUCH, vouchMessage(deviceIk, message), vaultSig)
        ) {
            throw CryptoException.Signature("call share")
        }
    }

    /** One entry of an ICE configuration; [username] and [credential] are both set or both null. */
    data class IceServer(val urls: List<String>, val username: String? = null, val credential: String? = null) {
        override fun toString(): String = "IceServer(urls=$urls, ${if (credential == null) "no credential" else "[redacted]"})"
    }

    /** The vault-signed ICE configuration of one call. */
    data class IceConfig(val callId: String, val exp: Instant, val servers: List<IceServer>)

    private fun validUrl(u: String): Boolean =
        u.toByteArray(Charsets.UTF_8).size <= MAX_URL && u.all { it.code in 0x21..0x7e } &&
            schemes.any { u.startsWith(it) && u.length > it.length }

    private fun validField(s: String?): Boolean =
        s == null || (s.isNotEmpty() && s.toByteArray(Charsets.UTF_8).size <= MAX_ICE_FIELD && s.none { it.code < 0x20 || it.code == 0x7f })

    /** The configuration's canonical bytes (members in the order shown in §10.10, no whitespace). */
    fun marshalIce(c: IceConfig): ByteArray {
        val bad = c.callId.isEmpty() || c.callId.toByteArray(Charsets.UTF_8).size > MAX_CALL_ID || c.exp.epochSecond !in 1..MAX_EXP ||
            c.servers.size > MAX_ICE_SERVERS ||
            c.servers.any { s ->
                s.urls.isEmpty() || s.urls.size > MAX_URLS || !s.urls.all(::validUrl) || !validField(s.username) ||
                    !validField(s.credential) || (s.username == null) != (s.credential == null)
            }
        if (bad) throw CryptoException.Format("ice config")
        val servers = c.servers.map { s ->
            val b = JsonBuilder().raw("urls", JsonBuilder.array(s.urls.map(JsonBuilder::quote)))
            if (s.username != null && s.credential != null) b.string("username", s.username).string("credential", s.credential)
            b.build()
        }
        return JsonBuilder().uint("v", ICE_CONFIG_FORMAT).string("call_id", c.callId).uint("exp", c.exp.epochSecond)
            .raw("ice_servers", JsonBuilder.array(servers)).bytes()
    }

    /** Parses configuration bytes strictly: they must be in canonical form. */
    fun parseIce(config: ByteArray): IceConfig {
        if (config.size > MAX_ICE_CONFIG) throw CryptoException.Format("ice config size")
        val o = StrictJson.parseObject(config)
        o.uint("v", ICE_CONFIG_FORMAT, ICE_CONFIG_FORMAT)
        val servers = o.array("ice_servers").map { raw ->
            val s = raw.asObject()
            val urls = s.array("urls").map { it.asString() }
            IceServer(urls, s.optString("username")?.ifEmpty { null }, s.optString("credential")?.ifEmpty { null })
        }
        val c = IceConfig(o.string("call_id"), Instant.ofEpochSecond(o.uint("exp", 1, MAX_EXP)), servers)
        if (!marshalIce(c).contentEquals(config)) throw CryptoException.Format("ice config not canonical")
        return c
    }

    /**
     * Run by an owner device on the ICE configuration its vault sent with a call: the signature under the vault's
     * current identity key, the strict format, the call id and the expiry. A device MUST NOT use servers from any
     * other source.
     */
    fun verifyIce(vaultIk: ByteArray, config: ByteArray, sig: ByteArray, callId: String, now: Instant): IceConfig {
        Ed25519.requireValid(vaultIk, LABEL_ICE, config, sig, "ice config")
        val c = parseIce(config)
        if (c.callId != callId) throw CryptoException.Protocol("ice config of another call")
        if (!now.isBefore(c.exp)) throw CryptoException.Time("ice config expired")
        return c
    }
}
