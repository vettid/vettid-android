package com.vettid.core.crypto

import com.vettid.core.crypto.envelope.Envelope
import com.vettid.core.crypto.envelope.Inner
import com.vettid.core.crypto.envelope.Mode
import com.vettid.core.crypto.envelope.Ulid
import com.vettid.core.crypto.hpke.KemPrivateKey
import com.vettid.core.crypto.session.Epoch
import com.vettid.core.crypto.session.HsFin
import com.vettid.core.crypto.session.HsInit
import com.vettid.core.crypto.session.Initiator
import com.vettid.core.crypto.session.InitiatorConfig
import com.vettid.core.crypto.session.InitiatorResult
import com.vettid.core.crypto.session.KeyLookup
import com.vettid.core.crypto.session.Keyring
import com.vettid.core.crypto.session.Mailbox
import com.vettid.core.crypto.session.PendingInit
import com.vettid.core.crypto.session.Policy
import com.vettid.core.crypto.session.Purpose
import com.vettid.core.crypto.session.RelayAddr
import com.vettid.core.crypto.session.Relay
import com.vettid.core.crypto.session.Responder
import com.vettid.core.crypto.session.ResponderConfig
import com.vettid.core.crypto.session.Rotation
import com.vettid.core.crypto.session.Schedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** Handshake, epochs and rekeys beyond the vectors: the failure rules of §6.3 and §6.5. */
class SessionTest {
    private val now = Instant.parse("2026-10-01T12:00:00Z")

    private class Party(val ik: Ed25519PrivateKey = Ed25519PrivateKey.generate(), val kem: KemPrivateKey = KemPrivateKey.generate()) {
        val relayKey = Ed25519PrivateKey.generate()
        val relay = RelayAddr("https://relay.vettid.org", Mailbox.id(relayKey.publicKey), relayKey.publicKey)
        val lookup = KeyLookup { if (it == kem.publicKey.kid) kem else null }
    }

    private val app = Party()
    private val vault = Party()
    private val token = "v4.public.dGVzdA"

    private fun appInit(policy: Policy = Policy.VAULT_TO_DEVICE) = Initiator.create(
        InitiatorConfig(
            purpose = Purpose.APP,
            ctx = "vault-0001",
            identity = app.ik,
            staticKem = app.kem.publicKey,
            relay = app.relay,
            token = token,
            responderIk = vault.ik.publicKey,
            responderEk = vault.kem.publicKey,
            responderRelayKey = vault.relayKey.publicKey,
            policy = policy,
            now = now,
        ),
    )

    private fun respCfg(identity: Ed25519PrivateKey = vault.ik) =
        ResponderConfig(
            identity = identity,
            token = token,
            policy = Policy.VAULT_TO_DEVICE,
            collectSender = app.relayKey.publicKey,
            now = now,
        )

    /** Runs a full app pairing handshake and returns (app epoch, vault epoch). */
    private fun pair(): Pair<Epoch, Epoch> {
        val i = appInit()
        val p = PendingInit.open(i.envelope(), vault.lookup, now)
        val (r, resp) = p.respond(respCfg())
        val res = i.handleResp(resp, vault.relayKey.publicKey, now)
        val fr = r.handleFin(res.fin, app.relayKey.publicKey, now)
        // 0.10.3: both sides know the same 6-digit SAS only after the nonces are exchanged.
        assertEquals(6, res.sas!!.length)
        assertEquals(res.sas, fr.sas)
        return res.epoch to fr.epoch
    }

    @Test
    fun sasCommitmentFields() {
        val i = appInit()
        // hs.init commits to n_I (32 bytes of SHA-256); the responder's n_R follows in hs.resp.
        assertEquals(32, i.body.sasCommit()!!.size)
        val (_, resp) = PendingInit.open(i.envelope(), vault.lookup, now).respond(respCfg())
        val res = i.handleResp(resp, vault.relayKey.publicKey, now)
        assertEquals(32, res.resp.sasNonce()!!.size)
        // One hs.resp per hs.init: once hs.fin is out (n_I revealed), another hs.resp is refused.
        assertThrows(CryptoException.Used::class.java) { i.handleResp(resp, vault.relayKey.publicKey, now) }
    }

    @Test
    fun sasCommitMismatchAbortsTheHandshake() {
        val i = appInit()
        val (r, resp) = PendingInit.open(i.envelope(), vault.lookup, now).respond(respCfg())
        val res = i.handleResp(resp, vault.relayKey.publicKey, now)
        // A correctly signed hs.fin whose n_I does not open sas_commit (only the initiator can send one).
        val th = Schedule.th(i.envelope(), resp.copyOf(1140))
        val bad = HsFin(Schedule.signFin(app.ik, th), ByteArray(32) { 0x55 }).marshal(Purpose.APP)
        val forged = res.epoch.seal(Inner(id = "01JB2Z6V9K3M4N5P6Q7R8S9T0W", type = "hs.fin", ts = now, body = bad))
        assertThrows(CryptoException.Protocol::class.java) { r.handleFin(forged, app.relayKey.publicKey, now) }
        // The state is destroyed: the genuine hs.fin is refused afterwards.
        assertThrows(CryptoException.Used::class.java) { r.handleFin(res.fin, app.relayKey.publicKey, now) }
    }

    @Test
    fun aTransfersAppKeyTravelsInHsInitOnlyForPurposeApp() {
        // §6.2 (0.15.0): `api_key`, the new app's P-256 SPKI DER, after `device_attest` and before `sas_commit`.
        val spki = ByteArray(91) { it.toByte() }
        val i = Initiator.create(
            InitiatorConfig(
                purpose = Purpose.APP, ctx = "vault-0001", identity = app.ik, staticKem = app.kem.publicKey, relay = app.relay,
                token = token, apiKey = spki, responderIk = vault.ik.publicKey, responderEk = vault.kem.publicKey,
                responderRelayKey = vault.relayKey.publicKey, policy = Policy.VAULT_TO_DEVICE, now = now,
            ),
        )
        val json = String(i.body.marshal())
        assertTrue(json.contains("\"api_key\":\"${Base64s.encodeStd(spki)}\""))
        assertTrue(json.indexOf("\"api_key\"") < json.indexOf("\"sas_commit\""))
        assertTrue(HsInit.parse(i.body.marshal()).apiKey()!!.contentEquals(spki))
        // The vault still answers it like any app pairing.
        val p = PendingInit.open(i.envelope(), vault.lookup, now)
        assertTrue(p.body.apiKey()!!.contentEquals(spki))
        // Absent for every other purpose.
        val b = appInit().body
        assertEquals(null, b.apiKey())
        val conn = HsInit(Purpose.CONNECTION, b.ctx, b.from, b.eph, b.token, suites = b.suites, apiKey = spki, sasCommit = b.sasCommit())
        assertThrows(CryptoException.Format::class.java) { conn.marshal() }
    }

    @Test
    fun sasFieldsPresentExactlyForSasPurposes() {
        val i = appInit()
        val body = i.body
        // Without sas_commit, an app hs.init is malformed.
        val stripped = HsInit(body.purpose, body.ctx, body.from, body.eph, body.token, suites = body.suites)
        assertThrows(CryptoException.Format::class.java) { stripped.marshal() }
        // hs.fin of a SAS purpose must reveal n_I; one of a rekey must not.
        val sig = ByteArray(64)
        assertThrows(CryptoException.Format::class.java) { HsFin(sig).marshal(Purpose.CONNECTION) }
        assertThrows(CryptoException.Format::class.java) { HsFin(sig, ByteArray(32)).marshal(Purpose.REKEY) }
        assertThrows(CryptoException.Format::class.java) { HsFin(sig, ByteArray(31)).marshal(Purpose.APP) }
        assertEquals(false, Purpose.REKEY.hasSas || Purpose.RECONNECT.hasSas)
    }

    @Test
    fun pairingRoundTripAndTraffic() {
        val (a, v) = pair()
        val m = Inner(id = "01JB2Z6V9K3M4N5P6Q7R8S9T0V", type = "vault.status", ts = now)
        assertEquals("vault.status", v.open(Envelope.parse(a.seal(m))).type)
        assertEquals(1L, a.open(Envelope.parse(v.seal(m))).seq)
        // A message cannot be opened by the direction that sent it.
        assertThrows(CryptoException.Protocol::class.java) { a.open(Envelope.parse(a.seal(m))) }
    }

    @Test
    fun badSigRAbortsAfterDecryption() {
        val i = appInit()
        val p = PendingInit.open(i.envelope(), vault.lookup, now)
        // A responder signing with another ik: sig_R does not verify under the pinned key.
        val (_, resp) = p.respond(respCfg(identity = Ed25519PrivateKey.generate()))
        assertThrows(CryptoException.Signature::class.java) { i.handleResp(resp, vault.relayKey.publicKey, now) }
        // The handshake is destroyed: even a genuine answer is refused now.
        assertThrows(CryptoException.Used::class.java) { i.handleResp(resp, vault.relayKey.publicKey, now) }
    }

    @Test
    fun junkDoesNotCancelThePendingHandshake() {
        val i = appInit()
        val p = PendingInit.open(i.envelope(), vault.lookup, now)
        val (_, resp) = p.respond(respCfg())
        // Wrong collect sender, garbage, a message to another key: dropped, the handshake stays pending.
        assertThrows(CryptoException.Protocol::class.java) { i.handleResp(resp, app.relayKey.publicKey, now) }
        assertThrows(CryptoException.Format::class.java) { i.handleResp(ByteArray(100), vault.relayKey.publicKey, now) }
        val stray = Inner.encode(Inner(id = "01JB2Z6V9K3M4N5P6Q7R8S9T0V", type = "hs.resp", ts = now), Mode.SEALED)
        val other = Envelope.sealSealed(KemPrivateKey.generate().publicKey, Kid.ANONYMOUS, stray).first
        assertThrows(CryptoException.Protocol::class.java) { i.handleResp(other, vault.relayKey.publicKey, now) }
        i.handleResp(resp, vault.relayKey.publicKey, now)
    }

    @Test
    fun responderChecks() {
        val i = appInit()
        // hs.init's collect sender must be from.relay.pk.
        val p = PendingInit.open(i.envelope(), vault.lookup, now)
        assertThrows(CryptoException.Protocol::class.java) {
            p.respond(respCfg().let { ResponderConfig(it.identity, token, policy = it.policy, collectSender = vault.relayKey.publicKey) })
        }
        // No key for the kid.
        assertThrows(CryptoException.Protocol::class.java) { PendingInit.open(i.envelope(), KeyLookup { null }, now) }
        // Too old for a durable type.
        assertThrows(CryptoException.Time::class.java) { PendingInit.open(i.envelope(), vault.lookup, now.plus(Duration.ofDays(17))) }
        // A forged hs.fin is dropped and the pending responder survives.
        val (r, resp) = PendingInit.open(i.envelope(), vault.lookup, now).respond(respCfg())
        val res = i.handleResp(resp, vault.relayKey.publicKey, now)
        val forged = res.fin.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThrows(CryptoException.Decrypt::class.java) { r.handleFin(forged, app.relayKey.publicKey, now) }
        assertThrows(CryptoException.Protocol::class.java) { r.handleFin(res.fin, vault.relayKey.publicKey, now) }
        r.handleFin(res.fin, app.relayKey.publicKey, now)
    }

    @Test
    fun rekeyInSessionMode() {
        val (a, v) = pair()
        val keyringA = Keyring().also { it.activate(a, now) }
        val keyringV = Keyring().also { it.activate(v, now) }
        val i = Initiator.create(
            InitiatorConfig(
                purpose = Purpose.REKEY, ctx = "", identity = app.ik, staticKem = app.kem.publicKey, relay = app.relay,
                responderIk = vault.ik.publicKey, responderEk = null, responderRelayKey = vault.relayKey.publicKey,
                current = a, policy = Policy.VAULT_TO_DEVICE, now = now,
            ),
        )
        assertEquals(Mode.SESSION, Envelope.parse(i.envelope()).mode)
        val p = PendingInit.openRekey(i.envelope(), v, now)
        assertEquals(a.ctx, p.body.ctx)
        val (r, resp) = p.respond(
            ResponderConfig(
                identity = vault.ik, policy = Policy.VAULT_TO_DEVICE, collectSender = app.relayKey.publicKey,
                recordRelayKey = app.relayKey.publicKey, knownInitiatorIk = app.ik.publicKey, now = now,
            ),
        )
        val res: InitiatorResult = i.handleResp(resp, vault.relayKey.publicKey, now)
        val v2 = r.handleFin(res.fin, app.relayKey.publicKey, now).epoch
        assertNotEquals(Bytes.hex(a.id), Bytes.hex(res.epoch.id))

        // A message sealed in the old epoch before activation still opens after it (receive keys kept).
        val m = Inner(id = "01JB2Z6V9K3M4N5P6Q7R8S9T0V", type = "x.y", ts = now)
        val late = v.seal(m)
        keyringA.activate(res.epoch, now)
        keyringV.activate(v2, now)
        assertFalse(a.canSend())
        assertThrows(CryptoException.Protocol::class.java) { a.seal(m) }
        assertEquals("x.y", keyringA.open(Envelope.parse(late), now).first.type)
        assertEquals("x.y", keyringV.open(Envelope.parse(res.epoch.seal(m)), now).first.type)
        // After 16 days the old receive key is gone.
        keyringA.prune(now.plus(Duration.ofDays(17)))
        assertThrows(CryptoException.Protocol::class.java) { keyringA.open(Envelope.parse(late), now.plus(Duration.ofDays(17))) }
        // A rekey hs.init is accepted only under the current epoch.
        assertThrows(CryptoException.Protocol::class.java) { PendingInit.openRekey(i.envelope(), v2, now) }
    }

    /**
     * The responder of a rekey survives a restart between hs.resp and hs.fin (as the vault's st.Awaiting): its
     * export restores to a responder that completes the handshake. A message of the new epoch that comes before
     * hs.fin is [CryptoException.Early] (keep it for later) and leaves the handshake pending.
     */
    @Test
    fun aRekeyResponderExportsAndAMessageAheadOfHsFinIsEarly() {
        val (a, v) = pair()
        val i = Initiator.create(
            InitiatorConfig(
                purpose = Purpose.REKEY, ctx = "", identity = app.ik, staticKem = app.kem.publicKey, relay = app.relay,
                responderIk = vault.ik.publicKey, responderEk = null, responderRelayKey = vault.relayKey.publicKey,
                current = a, policy = Policy.VAULT_TO_DEVICE, now = now,
            ),
        )
        val (r, resp) = PendingInit.openRekey(i.envelope(), v, now).respond(
            ResponderConfig(
                identity = vault.ik, policy = Policy.VAULT_TO_DEVICE, collectSender = app.relayKey.publicKey,
                recordRelayKey = app.relayKey.publicKey, knownInitiatorIk = app.ik.publicKey, now = now,
            ),
        )
        val state = r.export()
        r.abort() // the process ends; only the export is left
        val restored = Responder.import(state)
        val res = i.handleResp(resp, vault.relayKey.publicKey, now)
        val early = res.epoch.seal(Inner(id = "01JB2Z6V9K3M4N5P6Q7R8S9T0X", type = "message.new", ts = now))
        assertThrows(CryptoException.Early::class.java) { restored.handleFin(early, app.relayKey.publicKey, now) }
        val v2 = restored.handleFin(res.fin, app.relayKey.publicKey, now).epoch
        assertEquals(Bytes.hex(res.epoch.id), Bytes.hex(v2.id))
        assertEquals("message.new", v2.open(Envelope.parse(early)).type)
        // Done: nothing to export any more; a damaged export does not restore.
        assertThrows(CryptoException.Used::class.java) { restored.export() }
        assertThrows(CryptoException::class.java) { Responder.import("{}".toByteArray()) }
    }

    @Test
    fun reconnectFollowsTheRotationChain() {
        val (a, _) = pair()
        // The vault rotated its ik and kem since the last epoch.
        val newIk = Ed25519PrivateKey.generate()
        val newKem = KemPrivateKey.generate()
        val rot = Rotation.create(vault.ik, newIk, newKem.publicKey)
        val i = Initiator.create(
            InitiatorConfig(
                purpose = Purpose.RECONNECT, ctx = a.ctx, identity = app.ik, staticKem = app.kem.publicKey, relay = app.relay,
                token = token, reconnectToken = token, responderIk = vault.ik.publicKey, responderEk = newKem.publicKey,
                responderRelayKey = vault.relayKey.publicKey, policy = Policy.VAULT_TO_VAULT, now = now,
            ),
        )
        val p = PendingInit.open(i.envelope(), KeyLookup { if (it == newKem.publicKey.kid) newKem else null }, now)
        val (r, resp) = p.respond(
            ResponderConfig(
                identity = newIk, token = token, reconnectToken = token, rotations = listOf(rot), policy = Policy.VAULT_TO_VAULT,
                collectSender = app.relayKey.publicKey, recordRelayKey = app.relayKey.publicKey,
                knownInitiatorIk = app.ik.publicKey, expectedCtx = a.ctx, now = now,
            ),
        )
        val res = i.handleResp(resp, vault.relayKey.publicKey, now)
        assertTrue(Ed25519.equalPublic(newIk.publicKey, res.responderIk))
        assertEquals(newKem.publicKey, res.responderKem)
        r.handleFin(res.fin, app.relayKey.publicKey, now)
        // A broken chain is refused.
        val forged = Rotation.create(Ed25519PrivateKey.generate(), newIk, newKem.publicKey)
        assertThrows(CryptoException.Signature::class.java) { Rotation.resolveChain(vault.ik.publicKey, listOf(forged)) }
        assertThrows(CryptoException.Signature::class.java) { Rotation.create(newIk, newIk, newKem.publicKey) }
    }

    /** (§3.4.1 S8) A vault's rekey carries its links since the signer of the current epoch; at most 32. */
    @Test
    fun rekeyCarriesTheVaultsRotationLinks() {
        val (a, v) = pair()
        val keys = (0..33).map { if (it == 0) vault.ik to vault.kem else Ed25519PrivateKey.generate() to KemPrivateKey.generate() }
        val links = keys.zipWithNext { x, y -> Rotation.create(x.first, y.first, y.second.publicKey) }
        fun answer(n: Int, known: Int, verifyAs: Int = n): InitiatorResult {
            val i = Initiator.create(
                InitiatorConfig(
                    purpose = Purpose.REKEY, ctx = "", identity = keys[n].first, staticKem = keys[n].second.publicKey, relay = vault.relay,
                    responderIk = app.ik.publicKey, responderEk = null, responderRelayKey = app.relayKey.publicKey,
                    current = v, policy = Policy.VAULT_TO_DEVICE, now = now, rotations = links.take(n),
                ),
            )
            val (r, resp) = PendingInit.openRekey(i.envelope(), a, now).respond(
                ResponderConfig(
                    identity = app.ik, policy = Policy.VAULT_TO_DEVICE, collectSender = vault.relayKey.publicKey,
                    recordRelayKey = vault.relayKey.publicKey, knownInitiatorIk = keys[known].first.publicKey,
                    followedLinks = links.take(known), now = now,
                ),
            )
            assertTrue(r.pins(keys[verifyAs].first.publicKey))
            assertFalse(r.pins(keys[n + 1].first.publicKey))
            return i.handleResp(resp, app.relayKey.publicKey, now).also { r.handleFin(it.fin, vault.relayKey.publicKey, now) }
        }
        answer(1, known = 0)
        answer(2, known = 1) // the first followed before
        answer(2, known = 2) // both
        answer(32, known = 0)
        assertThrows(CryptoException.Protocol::class.java) { answer(2, known = 3) } // this side is further
        assertThrows(CryptoException.Format::class.java) { answer(33, known = 0) }
    }

    @Test
    fun keyringExportKeepsCurrentAndRetainedEpochs() {
        val (a1, v1) = pair()
        val (a2, v2) = pair()
        val k = Keyring()
        k.activate(a1, now)
        k.activate(a2, now.plusSeconds(60)) // a1 retired: receive key kept for 16 days, send key gone
        val restored = Keyring.import(k.export())
        val m = Inner(id = "01JB2Z6V9K3M4N5P6Q7R8S9T0V", type = "x.y", ts = now)
        // Both the old and the current epoch still open what the peer sends.
        assertEquals("x.y", restored.open(Envelope.parse(v1.seal(m)), now.plusSeconds(120)).first.type)
        assertEquals("x.y", restored.open(Envelope.parse(v2.seal(m)), now.plusSeconds(120)).first.type)
        // Only the current one sends; the retained one expires with its retention.
        assertEquals("x.y", v2.open(Envelope.parse(restored.current()!!.seal(m))).type)
        assertThrows(CryptoException.Protocol::class.java) {
            restored.open(Envelope.parse(v1.seal(m)), now.plus(Epoch.RECEIVE_KEY_RETENTION).plusSeconds(120))
        }
        assertEquals(0, Keyring.import(Keyring().export()).let { if (it.current() == null) 0 else 1 })
    }

    /** A rekey hs.init of the initiator (here standing for the vault) under its epoch [current]. */
    private fun rekeyInitiator(current: Epoch) = Initiator.create(
        InitiatorConfig(
            purpose = Purpose.REKEY, ctx = "", identity = app.ik, staticKem = app.kem.publicKey, relay = app.relay,
            responderIk = vault.ik.publicKey, responderEk = null, responderRelayKey = vault.relayKey.publicKey,
            current = current, policy = Policy.VAULT_TO_DEVICE, now = now,
        ),
    )

    private val rekeyRespCfg = ResponderConfig(
        identity = vault.ik, policy = Policy.VAULT_TO_DEVICE, collectSender = app.relayKey.publicKey,
        recordRelayKey = app.relayKey.publicKey, knownInitiatorIk = app.ik.publicKey, now = now,
    )

    /** A rekey the initiator side starts under [initiatorCurrent], answered by the responder (the device) under [current]. */
    private fun rekey(current: Epoch, initiatorCurrent: Epoch): Pair<Epoch, Epoch> {
        val i = rekeyInitiator(initiatorCurrent)
        val (r, resp) = PendingInit.openRekey(i.envelope(), current, now).respond(rekeyRespCfg)
        val res = i.handleResp(resp, vault.relayKey.publicKey, now)
        return r.handleFin(res.fin, app.relayKey.publicKey, now).epoch to res.epoch
    }

    private fun ping() = Inner(id = Ulid.new(now), type = "x.y", ts = now)

    /**
     * §6.3.1 "Responder" (0.87.0): the responder (a device) keeps its confirmed epoch's rk and receive key while a newer
     * one is current: it still opens messages and takes a rekey, survives an export, and keeps its keys up to the given
     * time (48 days) rather than 16 days. Mirrors vettid-ios `aKeptConfirmedEpochStillOpensAndTakesARekey`.
     */
    @Test
    fun aKeptConfirmedEpochStillOpensAndTakesARekey() {
        val (a1, v1) = pair()
        val k = Keyring()
        k.activate(v1, now)
        val (v2, _) = rekey(v1, a1)
        val until = now.plus(Duration.ofDays(48))
        k.activateKeeping(v2, now, until)
        assertFalse(v1.canSend())
        assertTrue(v1.hasRk())
        assertSame(v1, k.find(v1.id, now))
        assertSame(v2, k.current())
        // Survives a restart with its rk.
        val restored = Keyring.import(k.export())
        val kept = restored.find(v1.id, now)!!
        assertTrue(kept.hasRk())
        assertFalse(kept.canSend())
        assertEquals("x.y", restored.open(Envelope.parse(a1.seal(ping())), now).first.type)
        // A rekey under the confirmed epoch opens with its rk (§6.2: K_s is the epoch's rk).
        PendingInit.openRekey(rekeyInitiator(a1).envelope(), kept, now)
        // After 16 days a plain activation would have dropped it; kept, it still opens up to `until`.
        val day20 = now.plus(Duration.ofDays(20))
        restored.prune(day20)
        assertEquals("x.y", restored.open(Envelope.parse(a1.seal(ping())), day20).first.type)
        restored.prune(until.plusSeconds(1))
        assertNull(restored.find(v1.id, until.plusSeconds(1)))
        assertThrows(CryptoException.Protocol::class.java) { restored.open(Envelope.parse(a1.seal(ping())), until.plusSeconds(1)) }
    }

    /** `release` drops the rk at once and only ever shortens the receive key's life; a plain activation drops the rk as before. */
    @Test
    fun releaseDropsTheRkAndOnlyShortensTheKeys() {
        val (a1, v1) = pair()
        val k = Keyring()
        k.activate(v1, now)
        val (v2, _) = rekey(v1, a1)
        k.activateKeeping(v2, now, now.plus(Duration.ofDays(48)))
        // A release never lengthens the life.
        k.release(v1.id, now.plus(Duration.ofDays(60)))
        assertFalse(v1.hasRk())
        val day47 = now.plus(Duration.ofDays(47))
        assertSame("not lengthened past 48 days, and not cut", v1, k.find(v1.id, day47))
        assertNull(k.find(v1.id, now.plus(Duration.ofDays(49))))
        k.release(v1.id, now.plus(Duration.ofDays(16)))
        val day17 = now.plus(Duration.ofDays(17))
        assertNull(k.find(v1.id, day17))
        assertThrows(CryptoException.Protocol::class.java) { k.open(Envelope.parse(a1.seal(ping())), day17) }
        // A plain activation deletes the rk at once, as before.
        val k2 = Keyring()
        val (_, w1) = pair()
        k2.activate(w1, now)
        val (_, w2) = pair()
        k2.activate(w2, now)
        assertFalse(w1.hasRk())
        assertTrue(w2.hasRk())
    }

    /** hs.init, hs.fin and hs.resp carry the configured inner `features` (§5.3, §10.8); without it none. */
    @Test
    fun handshakeMessagesCarryTheFeatures() {
        val f = listOf("hs_confirm")
        val i = Initiator.create(
            InitiatorConfig(
                purpose = Purpose.APP, ctx = "vault-0001", identity = app.ik, staticKem = app.kem.publicKey, relay = app.relay,
                token = token, responderIk = vault.ik.publicKey, responderEk = vault.kem.publicKey,
                responderRelayKey = vault.relayKey.publicKey, policy = Policy.VAULT_TO_DEVICE, now = now, features = f,
            ),
        )
        val p = PendingInit.open(i.envelope(), vault.lookup, now)
        assertEquals(f, p.inner.features)
        val (r, resp) = p.respond(respCfg())
        val res = i.handleResp(resp, vault.relayKey.publicKey, now)
        assertNull("hs.resp without the member", res.inner.features)
        assertEquals(f, r.handleFin(res.fin, app.relayKey.publicKey, now).inner.features)
        // A rekey's hs.resp.
        val (a1, v1) = pair()
        val ri = rekeyInitiator(a1)
        val (_, rresp) = PendingInit.openRekey(ri.envelope(), v1, now).respond(
            ResponderConfig(
                identity = vault.ik, policy = Policy.VAULT_TO_DEVICE, collectSender = app.relayKey.publicKey,
                recordRelayKey = app.relayKey.publicKey, knownInitiatorIk = app.ik.publicKey, now = now, features = f,
            ),
        )
        assertEquals(f, ri.handleResp(rresp, vault.relayKey.publicKey, now).inner.features)
    }

    @Test
    fun epochPolicyExportAndImport() {
        val (a, v) = pair()
        assertFalse(a.needsRekey(now.plus(Duration.ofDays(6))))
        assertTrue(a.needsRekey(now.plus(Duration.ofDays(7))))
        val m = Inner(id = "01JB2Z6V9K3M4N5P6Q7R8S9T0V", type = "x.y", ts = now)
        a.seal(m)
        val restored = Epoch.import(a.export())
        assertEquals(3L, v.open(Envelope.parse(restored.seal(m))).seq) // hs.fin, m, then this: the counter survives
        assertEquals("Epoch[redacted]", restored.toString())
        val small = Policy(Duration.ofDays(1), maxMessages = 2)
        val (b, _) = run {
            val i = appInit(small)
            val (r, resp) = PendingInit.open(i.envelope(), vault.lookup, now).respond(respCfg())
            val res = i.handleResp(resp, vault.relayKey.publicKey, now)
            r.handleFin(res.fin, app.relayKey.publicKey, now)
            res.epoch to Unit
        }
        // hs.fin was the first message sent in the epoch; the second reaches the bound.
        assertFalse(b.needsRekey(now))
        b.seal(m)
        assertTrue(b.needsRekey(now))
        // Simultaneous rekeys: the lower th1 wins.
        assertTrue(Epoch.ourRekeyWins(byteArrayOf(0, 1), byteArrayOf(0, 2)))
        assertFalse(Epoch.ourRekeyWins(byteArrayOf(1), byteArrayOf(0)))
    }

    @Test
    fun relayShapes() {
        Relay.validateUrl("https://relay.vettid.org")
        Relay.validateUrl("http://127.0.0.1:8080")
        Relay.validateUrl("http://localhost:8080/base")
        val bad = listOf(
            "http://relay.vettid.org", "https://u@relay.vettid.org", "https://relay.vettid.org?x", "https://relay.vettid.org#f",
            "ftp://relay.vettid.org", "https://", "relay.vettid.org", "https://relay .org",
        )
        for (u in bad) {
            assertThrows(u, CryptoException.Format::class.java) { Relay.validateUrl(u) }
        }
        assertTrue(Relay.isValidToken("v4.public.abc-_.x"))
        assertFalse(Relay.isValidToken("v4.public."))
        assertFalse(Relay.isValidToken("v4.local.abc"))
        assertFalse(Relay.isValidToken("v4.public.a+b"))
    }
}
