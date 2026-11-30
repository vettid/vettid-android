package com.vettid.core.crypto

import com.vettid.core.crypto.call.CallFrames
import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.crypto.hpke.KemPrivateKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * vettid-vault's call vectors (`calls.json`, VAULT-MESSAGING §10.10): the key agreement from both sides, the shares
 * of both roles and the vault-signed ICE configuration, byte for byte. Then the media keys the app derives from
 * `k_call` (docs/calls/CALL-MEDIA.md), whose expected values were computed independently (Python `hmac` and
 * `cryptography`) from the same vector.
 */
class CallVectorsTest {
    private val d = VectorDoc.load("calls.json")
    private val callId = d.str("call_id")
    private val ek = d.b64("ek_b64")
    private val enc = d.b64("enc_b64")
    private val kCall = d.hex("k_call_hex")
    private val offerKey = KemPrivateKey.fromSeed(d.hex("offer_kem_seed_hex"))

    private class Party(d: VectorDoc) {
        val device = Ed25519PrivateKey.fromSeed(d.hex("device_ik_seed_hex"))
        val vault = Ed25519PrivateKey.fromSeed(d.hex("vault_ik_seed_hex"))
        val deviceIk: ByteArray = d.b64("device_ik_b64")
        val vaultIk: ByteArray = d.b64("vault_ik_b64")
    }

    private val caller = Party(d.sub("caller"))
    private val callee = Party(d.sub("callee"))

    @Test
    fun labels() {
        assertEquals(CallWire.LABEL_CALL, d.str("label_call"))
        assertEquals(CallWire.LABEL_CALL_KEY, d.str("label_call_key"))
        assertEquals(CallWire.MEDIA_SALT, d.str("media_salt"))
        assertEquals(CallWire.LABEL_SHARE, d.str("label_share"))
        assertEquals(CallWire.LABEL_VOUCH, d.str("label_vouch"))
        assertEquals(CallWire.LABEL_ICE, d.str("label_ice"))
    }

    @Test
    fun theCallerDerivesTheVectorsKey() {
        assertBytes("ek", ek, offerKey.publicKey.bytes())
        assertBytes("k_call", kCall, CallWire.accept(offerKey, enc, callId))
    }

    @Test
    fun theAnswererProducesTheVectorsEncAndKey() {
        val a = deterministic(d.hex("answer_randomness_hex")) { CallWire.answer(ek, callId) }
        assertBytes("enc", enc, a.enc)
        assertBytes("k_call", kCall, a.kCall)
    }

    @Test
    fun aFreshAnswerAgreesAndIsBoundToTheCallAndTheKey() {
        val a = CallWire.answer(ek, callId)
        assertEquals(Suite.ENC_SIZE, a.enc.size)
        assertFalse(a.enc.contentEquals(enc))
        assertBytes("k_call", a.kCall, CallWire.accept(offerKey, a.enc, callId))
        val otherCall = runCatching { CallWire.accept(offerKey, a.enc, callId.dropLast(1) + "1") }.getOrNull()
        assertFalse(otherCall != null && otherCall.contentEquals(a.kCall))
        val otherKey = runCatching { CallWire.accept(CallWire.newOfferKey(), a.enc, callId) }.getOrNull()
        assertFalse(otherKey != null && otherKey.contentEquals(a.kCall))
    }

    @Test
    fun badSizesAndAnEmptyCallIdAreRefused() {
        assertThrows(CryptoException::class.java) { CallWire.answer(ek.copyOf(ek.size - 1), callId) }
        assertThrows(CryptoException::class.java) { CallWire.answer(ek + 0, callId) }
        assertThrows(CryptoException::class.java) { CallWire.answer(ek, "") }
        assertThrows(CryptoException::class.java) { CallWire.accept(offerKey, enc.copyOf(enc.size - 1), callId) }
        assertThrows(CryptoException::class.java) { CallWire.accept(offerKey, enc, "") }
    }

    private fun share(name: String, role: String, media: String, value: ByteArray, by: Party, other: Party) {
        val s = d.sub(name)
        assertEquals(role, s.str("role"))
        assertEquals(media, s.str("media"))
        val m = CallWire.shareMessage(role, callId, media, value)
        assertBytes("$name message", s.b64("message_b64"), m)
        val deviceSig = CallWire.signShare(by.device, m)
        assertBytes("$name device_sig", s.b64("device_sig_b64"), deviceSig)
        assertBytes("$name vouch message", s.b64("vouch_message_b64"), CallWire.vouchMessage(by.deviceIk, m))
        val vaultSig = by.vault.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(by.deviceIk, m))
        assertBytes("$name vault_sig", s.b64("vault_sig_b64"), vaultSig)
        CallWire.verifyShare(by.vaultIk, by.deviceIk, m, deviceSig, vaultSig)

        // Another vault's key, another device's key, a changed share, the other role: none verifies.
        assertThrows(CryptoException.Signature::class.java) { CallWire.verifyShare(other.vaultIk, by.deviceIk, m, deviceSig, vaultSig) }
        assertThrows(CryptoException.Signature::class.java) { CallWire.verifyShare(by.vaultIk, other.deviceIk, m, deviceSig, vaultSig) }
        val changed = m.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThrows(CryptoException.Signature::class.java) { CallWire.verifyShare(by.vaultIk, by.deviceIk, changed, deviceSig, vaultSig) }
        val swapped = if (role == CallWire.ROLE_OFFER) CallWire.ROLE_ANSWER else CallWire.ROLE_OFFER
        val otherRole = CallWire.shareMessage(swapped, callId, media, value)
        assertThrows(CryptoException.Signature::class.java) {
            CallWire.verifyShare(by.vaultIk, by.deviceIk, otherRole, deviceSig, vaultSig)
        }
        assertThrows(CryptoException.Signature::class.java) { CallWire.verifyShare(by.vaultIk, by.deviceIk, m, deviceSig, deviceSig) }
    }

    @Test
    fun theOfferShare() = share("offer_share", CallWire.ROLE_OFFER, CallWire.MEDIA_AUDIO, ek, caller, callee)

    @Test
    fun theAnswerShare() = share("answer_share", CallWire.ROLE_ANSWER, "", enc, callee, caller)

    @Test
    fun theIceConfigurations() {
        val exp = d.num("ice_exp")
        val before = Instant.ofEpochSecond(exp - 1)
        for (name in listOf("ice", "ice_no_servers")) {
            val v = d.sub(name)
            val config = v.b64("ice_config_b64")
            val sig = v.b64("ice_sig_b64")
            assertEquals(v.str("config"), String(config, Charsets.UTF_8))
            assertBytes("$name sig", sig, caller.vault.sign(CallWire.LABEL_ICE, config))
            val c = CallWire.verifyIce(caller.vaultIk, config, sig, callId, before)
            assertEquals(callId, c.callId)
            assertEquals(exp, c.exp.epochSecond)
            assertBytes("$name canonical", config, CallWire.marshalIce(c))
            val atExp = Instant.ofEpochSecond(exp)
            assertThrows(CryptoException.Time::class.java) { CallWire.verifyIce(caller.vaultIk, config, sig, callId, atExp) }
            assertThrows(CryptoException.Signature::class.java) { CallWire.verifyIce(callee.vaultIk, config, sig, callId, before) }
            assertThrows(CryptoException.Protocol::class.java) {
                CallWire.verifyIce(caller.vaultIk, config, sig, callId.dropLast(1) + "1", before)
            }
        }
        val servers = CallWire.parseIce(d.sub("ice").b64("ice_config_b64")).servers
        assertEquals(2, servers.size)
        assertEquals(listOf("stun:turn.example.org:3478"), servers[0].urls)
        assertNull(servers[0].credential)
        assertEquals("1800000000:$callId", servers[1].username)
        assertFalse("a credential is never printed", servers[1].toString().contains(servers[1].credential!!))
        assertTrue(CallWire.parseIce(d.sub("ice_no_servers").b64("ice_config_b64")).servers.isEmpty())
    }

    @Test
    fun anIceConfigurationThatIsNotCanonicalOrNotValidIsRefused() {
        val ok = String(d.sub("ice").b64("ice_config_b64"), Charsets.UTF_8)
        val bad = listOf(
            ok.replace("""{"v":1,"call_id"""", """{ "v":1,"call_id""""),
            ok.replace(""""v":1,""", """"v":2,"""),
            ok.replace("stun:turn.example.org:3478", "http://turn.example.org"),
            ok.replace("stun:turn.example.org:3478", "stun:"),
            ok.replace("stun:turn.example.org:3478", "stun:a b"),
            ok.replace(""","credential":"c2VjcmV0"""", ""),
            ok.replace(""""credential":"c2VjcmV0"""", """"credential":"""""),
            ok.replace("""{"urls":["stun:turn.example.org:3478"]},""", """{"urls":[]},"""),
            ok.replace(""""ice_servers":[""", """"extra":1,"ice_servers":["""),
            ok.replace(""""exp":1800000000""", """"exp":0"""),
        )
        for (b in bad) {
            assertFalse(b, b == ok)
            assertThrows(b, CryptoException::class.java) { CallWire.parseIce(b.toByteArray(Charsets.UTF_8)) }
        }
        val servers = List(CallWire.MAX_ICE_SERVERS + 1) { CallWire.IceServer(listOf("stun:x")) }
        val many = CallWire.IceConfig(callId, Instant.ofEpochSecond(1), servers)
        assertThrows(CryptoException.Format::class.java) { CallWire.marshalIce(many) }
    }

    // --- the media keys (docs/calls/CALL-MEDIA.md §3, §4) ---

    private val s1 = MediaSuite.AES_128_GCM
    private val one = CallMedia.Negotiated(s1, listOf(1))

    @Test
    fun theDirectionKeysAndFrameKeysOfTheVector() {
        val caller = CallMedia.directionKey(kCall, one, CallMedia.DIRECTION_CALLER, callId)
        val callee = CallMedia.directionKey(kCall, one, CallMedia.DIRECTION_CALLEE, callId)
        assertBytes("caller", Bytes.unhex("df07dfb74e30ab8b952a864b0214911649859b9d371d50cc04daa84d5c952c08"), caller)
        assertBytes("callee", Bytes.unhex("8e8b93784e37abb2257c2d42e47a0839e5aee933610f511c218199ebb7da637e"), callee)
        assertBytes("caller frame key", Bytes.unhex("df487affce123283952f691628c1c2de"), CallFrames.frameKey(caller, s1))
        assertBytes("callee frame key", Bytes.unhex("81e8788d323103611d582bd089af9be4"), CallFrames.frameKey(callee, s1))
    }

    @Test
    fun theChoiceAndTheOfferedListAreInTheKey() {
        val k = { n: CallMedia.Negotiated -> Bytes.hex(CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLER, callId)) }
        val two = CallMedia.Negotiated(MediaSuite.AES_256_GCM, listOf(2, 1))
        assertEquals("129e7ea015351c448613b72d821141780fbc2681c9562f2b47894d999c609617", k(two))
        // A list cut down to the weaker suite on the way: the caller (who offered 2 and 1) and the answerer (who saw
        // only 1) derive different keys for the same choice.
        assertEquals("eb7c3d3b7c0d8d3a42b85e908c9f9dbf5b76a56a11e91d0e9138134c7328aec0", k(CallMedia.Negotiated(s1, listOf(2, 1))))
        assertFalse(k(CallMedia.Negotiated(s1, listOf(2, 1))) == k(one))
        assertFalse(k(one) == Bytes.hex(CallMedia.directionKey(kCall, one, CallMedia.DIRECTION_CALLER, callId.dropLast(1) + "1")))
    }

    @Test
    fun aSealedAudioFrameOfTheVector() {
        val key = CallFrames.frameKey(CallMedia.directionKey(kCall, one, CallMedia.DIRECTION_CALLER, callId), s1)
        val frame = Bytes.unhex("78797a7b7c7d7e7f808182838485868788898a8b")
        val iv = CallFrames.iv(0x11223344, 960, 0)
        assertBytes("iv", Bytes.unhex("11223344000003c0000003c0"), iv)
        val sealed = CallFrames.seal(key, frame, CallFrames.AUDIO_CLEAR_SIZE, iv)
        assertBytes(
            "sealed",
            Bytes.unhex("780a14a5d44d9ba28ccf9ad78a82e7855c69d9584297c8aef4c5bf19d8a503b6d6aae36a11223344000003c0000003c00c00"),
            sealed,
        )
        assertEquals(frame.size + CallFrames.OVERHEAD, sealed.size)
        assertArrayEquals(frame, CallFrames.open(key, sealed, CallFrames.AUDIO_CLEAR_SIZE))
        // The other direction's key does not open it.
        val other = CallFrames.frameKey(CallMedia.directionKey(kCall, one, CallMedia.DIRECTION_CALLEE, callId), s1)
        assertNull(CallFrames.open(other, sealed, CallFrames.AUDIO_CLEAR_SIZE))
    }

    // (C4) VAULT-MESSAGING 0.98.0 §16: the video direction keys and call.update's signatures, computed independently
    // there (Python), not yet in calls.json: reproduced here from the spec's text.

    private fun hx(vararg parts: String): ByteArray = Bytes.unhex(parts.joinToString(""))

    /** Form 2's `k_call` (§16, "Form 2 names both vaults"), from which the video rows are computed. */
    private val kCall2 = d.hex("k_call2_hex")

    @Test
    fun theVideoLabel() {
        assertEquals("vettid/vms/2/call-media-video", MediaSuite.AES_128_GCM.videoLabel)
        assertEquals("vettid/vms/2/call-media-video", MediaSuite.AES_256_GCM.videoLabel)
    }

    private class VideoRow(val n: CallMedia.Negotiated, val direction: String, val key: String, val frameKey: String)

    @Test
    fun theVideoDirectionKeysAndFrameKeys() {
        val two = CallMedia.Negotiated(MediaSuite.AES_256_GCM, listOf(2, 1))
        val rows = listOf(
            VideoRow(
                one, CallMedia.DIRECTION_CALLER,
                "58ebe47acaf91ab3221a0bb0f8b3a11a93965015d18d061733210dc7c3173ad0",
                "16a200a892d61f3462150688f4dfc6db",
            ),
            VideoRow(
                one, CallMedia.DIRECTION_CALLEE,
                "0a1d01f9bdbf0b1aedd1b4b052f23662244b16fea5b1ea9b3c9692fae942fc9e",
                "096d8d41165d153be6e4cd5011f8ab21",
            ),
            VideoRow(
                two, CallMedia.DIRECTION_CALLER,
                "c3fd343f5dcaf9590ea57150015f658e6efbde12e4dad698902e74d13f28f572",
                "31d85acf0965608614a065dc931b04f2" + "7b2a9a80756ca1b0f2f1869c5901bd66",
            ),
            VideoRow(
                two, CallMedia.DIRECTION_CALLEE,
                "27b5902cbd0ec7f59ec29ae7a57e3a1e9dd532388c677c3db36d6e02a3990dff",
                "07b35d960d4932cafe103c366c58ebb1" + "0984b47829b006a96195c2f0821ae83c",
            ),
        )
        for (r in rows) {
            val k = CallMedia.videoDirectionKey(kCall2, r.n, r.direction, callId)
            assertBytes("k_dir_video ${r.direction} ${r.n.chosen}", Bytes.unhex(r.key), k)
            assertBytes("video frame key ${r.direction} ${r.n.chosen}", Bytes.unhex(r.frameKey), CallFrames.frameKey(k, r.n.chosen))
        }
        // The audio k_dir of form 2's first row, which the video key of that row is not.
        assertEquals(
            "f50365693517abe27d0128be02100c7fa28d4ef8b849a49a760edb0f9bf4c51f",
            Bytes.hex(CallMedia.directionKey(kCall2, one, CallMedia.DIRECTION_CALLER, callId)),
        )
        assertEquals(
            "c1fab1d6be18302437291d492dc21644faa17383e518150cc13004aaf5360d4c",
            Bytes.hex(CallMedia.videoDirectionKey(kCall2, CallMedia.Negotiated(s1, listOf(2, 1)), CallMedia.DIRECTION_CALLER, callId)),
        )
    }

    /** A device MUST test that an audio frame opens only under k_dir and a video frame only under k_dir_video. */
    @Test
    fun anAudioFrameOpensOnlyUnderAudioKeysAndAVideoFrameOnlyUnderVideoKeys() {
        val audio = CallFrames.frameKey(CallMedia.directionKey(kCall2, one, CallMedia.DIRECTION_CALLER, callId), s1)
        val video = CallFrames.frameKey(CallMedia.videoDirectionKey(kCall2, one, CallMedia.DIRECTION_CALLER, callId), s1)
        val frame = Bytes.unhex("78797a7b7c7d7e7f808182838485868788898a8b")
        val iv = CallFrames.iv(0x11223344, 960, 0)
        val sealedAudio = CallFrames.seal(audio, frame, CallFrames.AUDIO_CLEAR_SIZE, iv)
        val sealedVideo = CallFrames.seal(video, frame, CallFrames.AUDIO_CLEAR_SIZE, iv)
        assertArrayEquals(frame, CallFrames.open(audio, sealedAudio, CallFrames.AUDIO_CLEAR_SIZE))
        assertArrayEquals(frame, CallFrames.open(video, sealedVideo, CallFrames.AUDIO_CLEAR_SIZE))
        assertNull(CallFrames.open(video, sealedAudio, CallFrames.AUDIO_CLEAR_SIZE))
        assertNull(CallFrames.open(audio, sealedVideo, CallFrames.AUDIO_CLEAR_SIZE))
    }

    private val parties get() = CallWire.Parties(caller.vaultIk, callee.vaultIk)

    private class Update(val role: String, val seq: Long, val media: String, val mu: ByteArray, val sig: ByteArray, val vaultSig: ByteArray)

    private val offer1 = Update(
        CallWire.ROLE_UPDATE_OFFER, 1, CallWire.MEDIA_VIDEO,
        hx(
        "7570646174652d6f666665720030314a42325a3656394b334d344e355036513752385339543530003100766964656f00",
        "c050c5637a44fa8629fff3cccce2300cb362a63d99d95fc54145266f4332445af80cccdce4ae1c07ae208a2adf99a310",
        "ae4207e0306fa0236110b06827bbb8d0",
    ),
        hx(
        "98da08e87b394f47cb7306551652c1f3bd929e3088f4c3e7eb83c28b1e7de26a7e857ed79d04c269c650ff992b384fa0",
        "1480f46f9eba90f35dc24fcc15a6400b",
    ),
        hx(
        "98d5bdebd3cf4c11b2d1a1b73579a525eddcef84b973c642868d91273080a8afe7356c1b99b27db890957b359f500b4f",
        "f4665b809172d82bc65f0a1a223efc08",
    ),
    )
    private val answer1 = Update(
        CallWire.ROLE_UPDATE_ANSWER, 1, CallWire.MEDIA_VIDEO,
        hx(
        "7570646174652d616e737765720030314a42325a3656394b334d344e355036513752385339543530003100766964656f",
        "00c050c5637a44fa8629fff3cccce2300cb362a63d99d95fc54145266f4332445af80cccdce4ae1c07ae208a2adf99a3",
        "10ae4207e0306fa0236110b06827bbb8d0",
    ),
        hx(
        "ba8774bf9eb48b9ae6654d9d49e01c6a31bb719cfacaab2d5a3710eb411cf7fadcc4bf843956516cb8e7527e42f08269",
        "962308898b3f604272e446241d72ab06",
    ),
        hx(
        "c51d6f14aa294d05253aae5c6bf8d9054cbfb0eddf2644b460ffec8be4e821e58828effb938396bb9ae4184922ec4cd0",
        "b46243d67eaa7ea538a657edd6d73706",
    ),
    )
    private val offer2 = Update(
        CallWire.ROLE_UPDATE_OFFER, 2, CallWire.MEDIA_VIDEO,
        hx(
        "7570646174652d6f666665720030314a42325a3656394b334d344e355036513752385339543530003200766964656f00",
        "c050c5637a44fa8629fff3cccce2300cb362a63d99d95fc54145266f4332445af80cccdce4ae1c07ae208a2adf99a310",
        "ae4207e0306fa0236110b06827bbb8d0",
    ),
        hx(
        "7660f0d5b4ff5c8b9628929352a4637f75209e6c7ee6269c449265bc4a583287db599e9dece9e575a9c4658667f24299",
        "ab8d83ecb81f78e8d9b71f1dd3dcda00",
    ),
        hx(
        "fddc2b26cf2bace41b755b70dbf1f1cc53c6d9b5499a965a669cd9fd02e45f5865d0ac21c9e539d87e041911f2bdd236",
        "d483b261e4814d11e66ad1afe4c80403",
    ),
    )
    private val offer12 = Update(
        CallWire.ROLE_UPDATE_OFFER, 12, CallWire.MEDIA_AUDIO,
        hx(
        "7570646174652d6f666665720030314a42325a3656394b334d344e35503651375238533954353000313200617564696f",
        "00c050c5637a44fa8629fff3cccce2300cb362a63d99d95fc54145266f4332445af80cccdce4ae1c07ae208a2adf99a3",
        "10ae4207e0306fa0236110b06827bbb8d0",
    ),
        hx(
        "bddb3aa06e35f08a4e722dd9f19d0223ca1fd8537641eb834bf3e4d33e1404fe23bb8ee37ecf50035739a681820c501c",
        "9b1728214ece4f2a3c70d4f13157020d",
    ),
        hx(
        "df733c7153dbc8d526ce901c638874b8d74d833741aeb984c6957c9a69e487a22afb0df956081b5a825f72a0559e9aec",
        "63ca1a965b3e210d5fe9b91d3b396a04",
    ),
    )

    private fun reproduce(u: Update, by: Party) {
        val m = CallWire.updateMessage(u.role, callId, u.seq, u.media, parties)
        assertBytes("${u.role} ${u.seq} mu", u.mu, m)
        assertBytes("${u.role} ${u.seq} update_sig", u.sig, CallWire.signShare(by.device, m))
        assertBytes("${u.role} ${u.seq} vault_sig", u.vaultSig, by.vault.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(by.deviceIk, m)))
        CallWire.verifyShare(by.vaultIk, by.deviceIk, m, u.sig, u.vaultSig)
    }

    @Test
    fun theUpdateSignatures() {
        reproduce(offer1, caller)
        reproduce(answer1, callee)
        reproduce(offer2, caller)
        reproduce(offer12, caller)
    }

    private fun refused(by: Party, message: ByteArray, sig: ByteArray, vaultSig: ByteArray) =
        assertThrows(CryptoException.Signature::class.java) { CallWire.verifyShare(by.vaultIk, by.deviceIk, message, sig, vaultSig) }

    /** §16's negative cases: an offer's signatures never as an answer's or the reverse, a seq never as another's. */
    @Test
    fun anUpdateSignatureDoesNotMoveToAnotherRoleOrSeq() {
        refused(callee, offer1.mu, answer1.sig, answer1.vaultSig)
        refused(caller, answer1.mu, offer1.sig, offer1.vaultSig)
        refused(caller, offer2.mu, offer1.sig, offer1.vaultSig)
        refused(caller, offer1.mu, offer2.sig, offer2.vaultSig)
        refused(caller, offer12.mu, offer1.sig, offer1.vaultSig)
        // A valid vouch with another update's device signature is refused: the device's signature counts on its own.
        refused(caller, offer1.mu, offer2.sig, offer1.vaultSig)
        // A valid device signature with a vault signature moved from another update is refused too.
        assertThrows(CryptoException.Signature::class.java) {
            CallWire.verifyShare(caller.vaultIk, caller.deviceIk, offer1.mu, offer1.sig, offer2.vaultSig)
        }
    }

    /** A share's signatures never verify as an update's, nor an update's as a share's (the roles keep them apart). */
    @Test
    fun aShareSignatureIsNeverAnUpdates() {
        val s = d.sub("offer_share")
        val share = CallWire.shareMessage(CallWire.ROLE_OFFER, callId, CallWire.MEDIA_AUDIO, ek)
        val shareSig = s.b64("device_sig_b64")
        val shareVault = s.b64("vault_sig_b64")
        CallWire.verifyShare(caller.vaultIk, caller.deviceIk, share, shareSig, shareVault)
        refused(caller, offer1.mu, shareSig, shareVault)
        refused(caller, share, offer1.sig, offer1.vaultSig)
    }

    @Test
    fun aBadUpdateIsRefused() {
        val bad = listOf<() -> ByteArray>(
            { CallWire.updateMessage(CallWire.ROLE_OFFER, callId, 1, CallWire.MEDIA_VIDEO, parties) },
            { CallWire.updateMessage(CallWire.ROLE_UPDATE_OFFER, callId, 0, CallWire.MEDIA_VIDEO, parties) },
            { CallWire.updateMessage(CallWire.ROLE_UPDATE_OFFER, callId, CallWire.MAX_UPDATE_SEQ + 1, CallWire.MEDIA_VIDEO, parties) },
            { CallWire.updateMessage(CallWire.ROLE_UPDATE_OFFER, callId, 1, "screen", parties) },
            { CallWire.updateMessage(CallWire.ROLE_UPDATE_OFFER, "", 1, CallWire.MEDIA_VIDEO, parties) },
        )
        for (f in bad) assertThrows(CryptoException.Key::class.java) { f() }
        // The cap by literal ("Changing a call": seq 1 to 65,535), not only by the constant.
        assertEquals(65_535L, CallWire.MAX_UPDATE_SEQ)
        CallWire.updateMessage(CallWire.ROLE_UPDATE_OFFER, callId, 65_535L, CallWire.MEDIA_VIDEO, parties)
        assertThrows(CryptoException.Key::class.java) {
            CallWire.updateMessage(CallWire.ROLE_UPDATE_OFFER, callId, 65_536L, CallWire.MEDIA_VIDEO, parties)
        }
    }
}
