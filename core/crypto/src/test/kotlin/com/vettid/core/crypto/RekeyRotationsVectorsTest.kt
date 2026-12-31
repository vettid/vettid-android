package com.vettid.core.crypto

import com.vettid.core.crypto.envelope.Envelope
import com.vettid.core.crypto.envelope.Inner
import com.vettid.core.crypto.envelope.Timestamps
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.StrictJson
import com.vettid.core.crypto.json.asObject
import com.vettid.core.crypto.session.Epoch
import com.vettid.core.crypto.session.PendingInit
import com.vettid.core.crypto.session.Policy
import com.vettid.core.crypto.session.Responder
import com.vettid.core.crypto.session.ResponderConfig
import com.vettid.core.crypto.session.Role
import com.vettid.core.crypto.session.Rotation
import com.vettid.core.crypto.session.Schedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * vettid-vault's `rekey_rotations.json` (§6.5, §3.4.1 S8 and "A device or agent and its vault's links"): the vault's rekey of
 * `handshake.json`'s session after its identity key changed, answered with this app's own steps ([Rotation.judge],
 * then [PendingInit.respond]), byte for byte. The refused cases send nothing.
 */
class RekeyRotationsVectorsTest {
    private val keys = VectorDoc.load("keys.json")
    private val hs = VectorDoc.load("handshake.json")
    private val cases = VectorDoc.load("rekey_rotations.json").o.array("cases").map { it.asObject() }
    private val paired: Instant = Timestamps.parseMillis(hs.sub("inputs").str("ts"))
    private val vaultRelay = keys.sub("vault").b64("relay_pk_b64")

    /** The app's side of `handshake.json`'s epoch: it was the initiator there. */
    private fun epoch(): Epoch = Epoch.from(
        Schedule.derive(hs.hex("K_s_hex"), hs.hex("K_e_hex"), hs.hex("th1_hex"), hs.hex("th_hex")),
        Role.INITIATOR,
        suite = Suite.SUITE_2,
        policy = Policy.VAULT_TO_DEVICE,
        now = paired,
    )

    private fun JsonObject.links(k: String): List<Rotation> = optArray(k)?.map { Rotation.parse(it.asObject()) }.orEmpty()

    /** Answers the case's `hs.init` as the app does: the links judged first, then the answer; the links to follow with it. */
    private fun answer(c: JsonObject, now: Instant): Triple<List<Rotation>, Responder, ByteArray> {
        val d = VectorDoc(c)
        val inp = d.sub("inputs")
        val pending = PendingInit.openRekey(d.b64("hs_init_envelope_b64"), epoch(), now)
        assertEquals(c.string("hs_init_body"), String(pending.body.marshal()))
        val stored = d.b64("responder_stored_vault_ik_b64")
        val known = c.links("responder_known")
        val judged = Rotation.judge(stored, known, emptyList(), pending.body.rotations)
        judged.refusal?.let { throw it }
        // Only resp_one_link: the responder's own key changed, key 4 of identity_rotate.json.
        val rotated = c.string("name") == "resp_one_link"
        val own = Ed25519PrivateKey.fromSeed(if (rotated) rep(0xe0, 31) + 4.toByte() else keys.sub("initiator").hex("ik_seed_hex"))
        val (responder, resp) = deterministic(inp.hex("resp_encapsulation_randomness_hex")) {
            pending.respond(
                ResponderConfig(
                    identity = own,
                    rotations = if (rotated) c.links("followed") else emptyList(),
                    policy = Policy.VAULT_TO_DEVICE,
                    collectSender = vaultRelay,
                    recordRelayKey = vaultRelay,
                    knownInitiatorIk = stored,
                    followedLinks = known,
                    id = inp.str("resp_id"),
                    now = now,
                ),
            )
        }
        return Triple(judged.follow, responder, resp)
    }

    private fun now(c: JsonObject): Instant = Timestamps.parseMillis(VectorDoc(c).sub("inputs").str("ts"))

    @Test
    fun theCasesThatCompleteGiveTheVectorsBytesAndKeys() {
        val valid = cases.filter { it.bool("valid") }
        assertEquals(
            listOf("init_one_link", "init_two_links", "init_followed_then_new", "resp_one_link", "init_all_followed"),
            valid.map { it.string("name") },
        )
        for (c in valid) {
            val name = c.string("name")
            val d = VectorDoc(c)
            val (follow, responder, resp) = answer(c, now(c))
            assertBytes("$name hs.resp", d.b64("hs_resp_envelope_b64"), resp)
            if (name != "resp_one_link") {
                // `followed` and the final key are the vault's; in resp_one_link they are this side's own.
                assertEquals(name, c.links("followed").map { it.marshal() }, follow.map { it.marshal() })
                assertTrue(name, responder.pins(d.b64("final_ik_b64")))
                val from = VectorDoc(StrictJson.parseObject(c.string("hs_init_body").toByteArray())).sub("from")
                assertEquals("$name: the KEM key it says is the last link's", d.str("final_kem_b64"), from.str("kem"))
            }
            val fin = d.b64("hs_fin_envelope_b64")
            finIsRefusedUnderTheKeyLeft(name, c, responder, fin)
            val done = responder.handleFin(fin, vaultRelay, now(c)).epoch
            val want = d.sub("new_epoch")
            assertBytes("$name epoch_id", want.hex("epoch_id_hex"), done.id)
            assertBytes("$name rk", want.hex("rk_hex"), done.rkCopy())
            // The keys as the vault holds them: what it sends under k_i2r opens here, and what this side sends under k_r2i there.
            assertBytes("$name kid_i2r", want.hex("kid_i2r_hex"), done.recvKid.bytes())
            val sent = done.seal(Inner(id = "01JB2Z6V9K3M4N5P6Q7R8S9T13", type = "test.ping", ts = now(c)))
            assertBytes("$name kid_r2i", want.hex("kid_r2i_hex"), Envelope.parse(sent).recipientKid!!.bytes())
            Envelope.openSession(Envelope.parse(sent), want.hex("k_r2i_hex"))
        }
    }

    /** Where the vault's key moved: its `hs.fin` is not accepted under the key this side held before the links. */
    private fun finIsRefusedUnderTheKeyLeft(name: String, c: JsonObject, responder: Responder, fin: ByteArray) {
        val (left, final) = c.string("responder_stored_vault_ik_b64") to c.string("final_ik_b64")
        if (name == "resp_one_link" || left == final) return
        val state = String(responder.export())
        assertTrue("$name: the state holds the final key", state.contains("\"verify_ik\":\"$final\""))
        val under = Responder.import(state.replace("\"verify_ik\":\"$final\"", "\"verify_ik\":\"$left\"").toByteArray())
        val e = runCatching { under.handleFin(fin, vaultRelay, now(c)) }.exceptionOrNull()
        assertTrue("$name under the key left: $e", e is CryptoException.Signature)
    }

    @Test
    fun theRefusedCasesGetNoAnswer() {
        val refused = cases.filterNot { it.bool("valid") }
        assertEquals(
            listOf(
                "init_broken_chain", "init_back_to_left_key", "init_from_ik_not_last",
                "init_from_kem_not_last", "init_old_ik_without_links",
            ),
            refused.map { it.string("name") },
        )
        // The file's `refusal`, as this library's exceptions say it.
        val said = mapOf("ErrRotation" to "rotation chain", "ErrIdentity" to "identity", "ik_rollback" to "ik_rollback")
        for (c in refused) {
            val name = c.string("name")
            val e = runCatching { answer(c, now(c)) }.exceptionOrNull()
            assertTrue("$name is refused: $e", e is CryptoException)
            assertTrue("$name for the reason the file gives: $e", e!!.message.orEmpty().contains(said.getValue(c.string("refusal"))))
        }
    }
}
