package com.vettid.core.crypto.session

import com.vettid.core.crypto.Bytes
import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.Ed25519
import com.vettid.core.crypto.Ed25519PrivateKey
import com.vettid.core.crypto.Kid
import com.vettid.core.crypto.Labels
import com.vettid.core.crypto.Randomness
import com.vettid.core.crypto.Suite
import com.vettid.core.crypto.altchan.DeviceAttest
import com.vettid.core.crypto.envelope.Envelope
import com.vettid.core.crypto.envelope.Inner
import com.vettid.core.crypto.envelope.Mode
import com.vettid.core.crypto.envelope.Sealer
import com.vettid.core.crypto.envelope.Ulid
import com.vettid.core.crypto.hpke.KemPrivateKey
import com.vettid.core.crypto.hpke.KemPublicKey
import com.vettid.core.crypto.json.JsonBuilder
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.StrictJson
import java.time.Duration
import java.time.Instant

/** Configuration of an hs.init (§6.1, §6.2). */
class InitiatorConfig(
    val purpose: Purpose,
    /** Invite id, pairing id, vault_id (first app), or empty for rekey (set from [current]). */
    val ctx: String,
    val identity: Ed25519PrivateKey,
    /** from.kem: the initiator's static ek. */
    val staticKem: KemPublicKey,
    val relay: RelayAddr,
    val token: String? = null,
    val reconnectToken: String? = null,
    val suites: List<Int> = listOf(Suite.SUITE_2),
    val profile: ByteArray? = null,
    val rotations: List<Rotation> = emptyList(),
    val deviceAttest: DeviceAttest? = null,
    /** A transfer's app key (§6.2, 0.15.0): SPKI DER, only with purpose app. */
    val apiKey: ByteArray? = null,
    /** (0.33.0, release R) A transfer's unlock secret (§6.2, §11.14.10): 32 bytes, only with [apiKey]. */
    val unlockSecret: ByteArray? = null,
    /** hs.init sender_kid all-zero instead of kid(staticKem). */
    val anonymousSender: Boolean = false,
    /** The pinned ik_R (or the stored ik for rekey/reconnect). */
    val responderIk: ByteArray,
    /** ek_R; not used for rekey. */
    val responderEk: KemPublicKey?,
    /** R's relay key on record: the expected collect sender of hs.resp. */
    val responderRelayKey: ByteArray,
    /** Rekey only: the epoch hs.init travels in; K_s = its rk. */
    val current: Epoch? = null,
    val pinnedSuite: Int = 0,
    val policy: Policy,
    /** Inner ids and time; generated when null. */
    val id: String? = null,
    val finId: String? = null,
    val now: Instant? = null,
    /** (0.86.0, §5.3, §10.8) The inner `features` list hs.init and hs.fin carry; null: none. */
    val features: List<String>? = null,
)

/** The initiator's result: the active epoch and hs.fin to deposit. */
class InitiatorResult(
    val epoch: Epoch,
    val fin: ByteArray,
    val resp: HsResp,
    /** The key sig_R verified under (pinned, or the end of a reconnect's chain). Store it. */
    val responderIk: ByteArray,
    /** The KEM key the last rotation announced, if any. */
    val responderKem: KemPublicKey?,
    val inner: Inner,
    /**
     * The short authentication string for a purpose with a SAS (§6.3, 0.10.3),
     * null otherwise. It exists only now, after sig_R verified; hs.fin reveals n_I.
     */
    val sas: String?,
)

/**
 * The initiator side of one handshake. [create] builds and seals hs.init with a
 * fresh ephemeral KEM key and, for a purpose with a SAS, commits to the nonce
 * n_I (0.10.3); [handleResp] verifies hs.resp (sig_R before any epoch key is
 * used) and returns the new epoch, the SAS and hs.fin, which reveals n_I. One
 * hs.resp per hs.init (§6.3): after it the state is gone.
 */
class Initiator private constructor(
    private val cfg: InitiatorConfig,
    val body: HsInit,
    private var eph: KemPrivateKey?,
    private val env: ByteArray,
    private var ks: ByteArray?,
    private var nI: ByteArray?,
) {
    val th1: ByteArray = Schedule.th1(env)

    private var done = false

    /** hs.init, ready to deposit. */
    fun envelope(): ByteArray = env.copyOf()

    /** The kid hs.resp carries as recipient_kid. */
    val ephKid: Kid get() = body.eph.kid

    @Synchronized
    fun abort() {
        done = true
        eph?.destroy()
        eph = null
        Bytes.wipe(ks, nI)
        ks = null
        nI = null
    }

    /**
     * Processes hs.resp. [collectSender] is the relay `sender` of the deposit.
     * A message that does not decrypt under eph leaves the handshake pending;
     * once one has decrypted, any failure aborts it (§6.3 "MUST abort").
     */
    @Synchronized
    fun handleResp(raw: ByteArray, collectSender: ByteArray, now: Instant): InitiatorResult {
        if (done) throw CryptoException.Used("handshake")
        if (!Ed25519.equalPublic(collectSender, cfg.responderRelayKey)) throw CryptoException.Protocol("relay sender")
        val e = Envelope.parse(raw)
        if (e.mode != Mode.SEALED) throw CryptoException.Protocol("wrong mode")
        if (!e.senderKid.isAnonymous) throw CryptoException.Protocol("sender kid")
        val (padded, exp) = Envelope.openSealed(e, eph ?: throw CryptoException.Used("handshake"))
        try {
            return complete(e, padded, exp.export(Labels.HS_KE, Suite.KEY_SIZE), now)
        } finally {
            Bytes.wipe(padded)
            abort() // success or failure after decryption both end the state
        }
    }

    private fun complete(e: Envelope, padded: ByteArray, ke: ByteArray, now: Instant): InitiatorResult {
        try {
            val inner = Inner.decode(padded, Mode.SEALED)
            if (inner.type != HsTypes.RESP) throw CryptoException.Protocol("type")
            inner.checkTime(now, true)
            val resp = HsResp.parse(inner.body, cfg.purpose)
            Suite.checkChosen(resp.suite, cfg.suites, cfg.pinnedSuite)
            var verifyIk = cfg.responderIk
            var newKem: KemPublicKey? = null
            if (cfg.purpose.takesRotations) {
                val (ik, kem) = Rotation.resolveChain(cfg.responderIk, resp.rotations)
                verifyIk = ik
                newKem = kem
            }
            val th = Schedule.th(env, e.header())
            val sched = Schedule.derive(ks!!, ke, th1, th)
            try {
                // §6.3: I MUST verify sig_R before using any epoch key.
                if (!Schedule.verifyResp(verifyIk, th, resp.sig())) throw CryptoException.Signature("sig_R")
                val n = nI
                val sas = if (cfg.purpose.hasSas) Schedule.sas(sched.prk, th, n!!, resp.sasNonce()!!) else null
                val epoch = Epoch.from(sched, Role.INITIATOR, resp.suite, cfg.policy, now)
                val fin = epoch.seal(
                    Inner(
                        id = cfg.finId ?: Ulid.new(now),
                        type = HsTypes.FIN,
                        ts = now,
                        body = HsFin(Schedule.signFin(cfg.identity, th), n).marshal(cfg.purpose),
                        features = cfg.features,
                    ),
                )
                return InitiatorResult(epoch, fin, resp, verifyIk.copyOf(), newKem, inner, sas)
            } finally {
                sched.destroy()
            }
        } finally {
            Bytes.wipe(ke)
        }
    }

    companion object {
        @Suppress("NestedBlockDepth", "CyclomaticComplexMethod")
        fun create(cfg: InitiatorConfig): Initiator {
            if (cfg.responderIk.size != Suite.ED25519_PUBLIC_SIZE || cfg.responderRelayKey.size != Suite.ED25519_PUBLIC_SIZE) {
                throw CryptoException.Protocol("config")
            }
            val rekey = cfg.purpose == Purpose.REKEY
            var ctx = cfg.ctx
            if (rekey) {
                val cur = cfg.current ?: throw CryptoException.Protocol("config")
                if (ctx.isEmpty()) ctx = cur.ctx else if (ctx != cur.ctx) throw CryptoException.Protocol("ctx")
            } else if (cfg.responderEk == null || cfg.current != null) {
                throw CryptoException.Protocol("config")
            }
            val now = cfg.now ?: Instant.now()
            val id = cfg.id ?: Ulid.new(now)
            val eph = KemPrivateKey.generate()
            // n_I is fixed before hs.init is built (§6.2), after the ephemeral key (§16's order of draws).
            val nI = if (cfg.purpose.hasSas) Randomness.bytes(HsLimits.SAS_NONCE_SIZE) else null
            try {
                val body = HsInit(
                    purpose = cfg.purpose,
                    ctx = ctx,
                    from = Principal(cfg.identity.publicKey, cfg.staticKem, cfg.relay),
                    eph = eph.publicKey,
                    token = cfg.token,
                    reconnectToken = cfg.reconnectToken,
                    suites = cfg.suites,
                    profile = cfg.profile,
                    rotations = cfg.rotations,
                    deviceAttest = cfg.deviceAttest,
                    apiKey = cfg.apiKey,
                    sasCommit = nI?.let { Schedule.sasCommit(it) },
                    unlockSecret = cfg.unlockSecret,
                )
                val bodyBytes = body.marshal()
                // (Release R) A transfer's unlock secret: the message's copy and the marshalled body are zeroed once sealed.
                body.wipeUnlockSecret()
                val inner = Inner(id = id, type = HsTypes.INIT, ts = now, body = bodyBytes, features = cfg.features)
                try {
                    return if (rekey) {
                        // §6.2: a rekey hs.init travels in session mode under the
                        // current epoch, and K_s is that epoch's rk.
                        val cur = cfg.current!!
                        val ks = cur.rkCopy()
                        Initiator(cfg, body, eph, cur.seal(inner), ks, nI)
                    } else {
                        val padded = Inner.encode(inner, Mode.SEALED)
                        try {
                            val senderKid = if (cfg.anonymousSender) Kid.ANONYMOUS else cfg.staticKem.kid
                            val sealer = Sealer(cfg.responderEk!!, senderKid)
                            val env = sealer.seal(padded)
                            Initiator(cfg, body, eph, env, sealer.export(Labels.HS_KS, Suite.KEY_SIZE), nI)
                        } finally {
                            Bytes.wipe(padded)
                        }
                    }
                } finally {
                    if (cfg.unlockSecret != null) Bytes.wipe(bodyBytes)
                }
            } catch (e: CryptoException) {
                eph.destroy()
                Bytes.wipe(nI)
                throw e
            }
        }
    }
}

/** Looks up the one static KEM key (current or retired) whose kid is [kid], or null (§4.4). */
fun interface KeyLookup {
    fun find(kid: Kid): KemPrivateKey?
}

/**
 * Configuration of hs.resp. Since 0.10.3 [PendingInit.respond] is not the
 * approval: where approval is needed hs.resp carries only a request token
 * (§6.4, §6.7, §7.1), and the epoch is activated at approval.
 */
class ResponderConfig(
    val identity: Ed25519PrivateKey,
    val token: String? = null,
    val reconnectToken: String? = null,
    val rotations: List<Rotation> = emptyList(),
    val pinnedSuite: Int = 0,
    val policy: Policy,
    /** The relay `sender` of the hs.init deposit; MUST equal from.relay.pk. */
    val collectSender: ByteArray,
    /** Relay key on record (rekey, reconnect). */
    val recordRelayKey: ByteArray? = null,
    /** Stored ik of the peer (rekey, reconnect). */
    val knownInitiatorIk: ByteArray? = null,
    /** The initiator's links followed up to [knownInitiatorIk], in order (rekey): only these are skipped (§3.4.1). */
    val followedLinks: List<Rotation> = emptyList(),
    /** If set, must equal hs.init ctx (required for reconnect). */
    val expectedCtx: String? = null,
    val id: String? = null,
    val now: Instant? = null,
    /** (0.86.0, §5.3) The inner `features` list hs.resp carries; null: none. */
    val features: List<String>? = null,
)

/** A decrypted, validated hs.init awaiting the responder's decision. */
class PendingInit private constructor(
    private val env: ByteArray,
    val inner: Inner,
    val body: HsInit,
    private var ks: ByteArray?,
) {
    val th1: ByteArray = Schedule.th1(env)
    private var used = false

    @Synchronized
    fun discard() {
        used = true
        Bytes.wipe(ks)
        ks = null
    }

    /** Builds hs.resp sealed to the initiator's ephemeral key, with sig_R over th. */
    @Synchronized
    fun respond(cfg: ResponderConfig): Pair<Responder, ByteArray> {
        if (used) throw CryptoException.Used("handshake")
        val verifyIk = checkInitiator(cfg)
        val chosen = Suite.negotiate(body.suites, cfg.pinnedSuite)
        // n_R is chosen only now, after hs.init has been opened (§6.2), before the hs.resp encapsulation (§16).
        val nR = if (body.purpose.hasSas) Randomness.bytes(HsLimits.SAS_NONCE_SIZE) else null
        val now = cfg.now ?: Instant.now()
        val sealer = Sealer(body.eph, Kid.ANONYMOUS)
        val ke = sealer.export(Labels.HS_KE, Suite.KEY_SIZE)
        val th = Schedule.th(env, sealer.header())
        val sched = try {
            Schedule.derive(ks!!, ke, th1, th)
        } finally {
            Bytes.wipe(ke)
        }
        try {
            val resp = HsResp(cfg.token, cfg.reconnectToken, chosen, cfg.rotations, Schedule.signResp(cfg.identity, th), nR)
            val inner = Inner(
                id = cfg.id ?: Ulid.new(now), type = HsTypes.RESP, ts = now, body = resp.marshal(body.purpose), features = cfg.features,
            )
            val padded = Inner.encode(inner, Mode.SEALED)
            val out = try {
                sealer.seal(padded)
            } finally {
                Bytes.wipe(padded)
            }
            discard()
            return Responder(sched, verifyIk, body.from.relay.pk(), chosen, cfg.policy, body.purpose, body.sasCommit(), nR) to out
        } catch (e: CryptoException) {
            sched.destroy()
            throw e
        }
    }

    // §6.3 and §6.6: returns the key sig_I must verify under. One branch per rule of the spec.
    @Suppress("CyclomaticComplexMethod")
    private fun checkInitiator(cfg: ResponderConfig): ByteArray {
        val from = body.from
        if (!Ed25519.equalPublic(cfg.collectSender, from.relay.pk())) throw CryptoException.Protocol("relay sender")
        if (cfg.expectedCtx != null && cfg.expectedCtx != body.ctx) throw CryptoException.Protocol("ctx")
        return when (body.purpose) {
            Purpose.REKEY -> {
                if (!Ed25519.equalPublic(cfg.collectSender, cfg.recordRelayKey)) throw CryptoException.Protocol("relay sender")
                // (§3.4.1 S8) The initiator's links since the signer of the current epoch, which this side may have
                // followed already, all or some.
                val known = cfg.knownInitiatorIk ?: throw CryptoException.Protocol("config")
                val new = Rotation.toFollow(known, cfg.followedLinks, body.rotations)
                val finalIk = new.lastOrNull()?.newIk() ?: known
                val last = body.rotations.lastOrNull()
                // Links all followed before must still lead up to the key held (§3.4): not to one that was left.
                if (last != null && !Ed25519.equalPublic(last.newIk(), finalIk)) throw CryptoException.Protocol("identity")
                val kem = last?.newKem
                if (!Ed25519.equalPublic(finalIk, from.ik())) throw CryptoException.Protocol("identity")
                if (kem != null && kem != from.kem) throw CryptoException.Protocol("identity")
                from.ik()
            }
            Purpose.RECONNECT -> {
                if (cfg.expectedCtx == null) throw CryptoException.Protocol("config")
                if (!Ed25519.equalPublic(cfg.collectSender, cfg.recordRelayKey)) throw CryptoException.Protocol("relay sender")
                val known = cfg.knownInitiatorIk ?: throw CryptoException.Protocol("config")
                val (finalIk, kem) = Rotation.resolveChain(known, body.rotations)
                if (!Ed25519.equalPublic(finalIk, from.ik())) throw CryptoException.Protocol("identity")
                if (kem != null && kem != from.kem) throw CryptoException.Protocol("identity")
                from.ik()
            }
            // A new peer or device: trust on first use, under approval and SAS.
            else -> from.ik()
        }
    }

    companion object {
        /** Decrypts a sealed-mode hs.init (every purpose except rekey). */
        fun open(raw: ByteArray, lookup: KeyLookup, now: Instant): PendingInit {
            val e = Envelope.parse(raw)
            if (e.mode != Mode.SEALED) throw CryptoException.Protocol("wrong mode")
            val sk = lookup.find(e.recipientKid) ?: throw CryptoException.Protocol("no key for kid")
            val (padded, exp) = Envelope.openSealed(e, sk)
            try {
                val inner = Inner.decode(padded, Mode.SEALED)
                if (inner.type != HsTypes.INIT) throw CryptoException.Protocol("type")
                inner.checkTime(now, true)
                val body = HsInit.parse(inner.body)
                if (body.purpose == Purpose.REKEY) throw CryptoException.Protocol("purpose")
                if (!e.senderKid.isAnonymous && e.senderKid != body.from.kem.kid) throw CryptoException.Protocol("sender kid")
                return PendingInit(raw.copyOf(), inner, body, exp.export(Labels.HS_KS, Suite.KEY_SIZE))
            } finally {
                Bytes.wipe(padded)
            }
        }

        /** Decrypts a session-mode rekey hs.init under the current epoch; K_s = its rk (§6.2). */
        fun openRekey(raw: ByteArray, current: Epoch, now: Instant): PendingInit {
            val e = Envelope.parse(raw)
            if (e.mode != Mode.SESSION) throw CryptoException.Protocol("wrong mode")
            val inner = current.open(e)
            if (inner.type != HsTypes.INIT) throw CryptoException.Protocol("type")
            inner.checkTime(now, true)
            val body = HsInit.parse(inner.body)
            if (body.purpose != Purpose.REKEY) throw CryptoException.Protocol("purpose")
            if (body.ctx != current.ctx) throw CryptoException.Protocol("ctx")
            return PendingInit(raw.copyOf(), inner, body, current.rkCopy())
        }
    }
}

/** The outcome of a valid hs.fin on the responder side (§6.3). */
class FinResult(
    /**
     * The established epoch. It is active at once for rekeys, reconnects and
     * handshakes answered without approval; otherwise the owner activates it at approval.
     */
    val epoch: Epoch,
    val inner: Inner,
    /** The short authentication string for a purpose with a SAS (0.10.3), null otherwise. */
    val sas: String?,
)

/** The responder after hs.resp, awaiting hs.fin. */
@Suppress("LongParameterList")
class Responder internal constructor(
    private val sched: Schedule,
    private val verifyIk: ByteArray,
    private val sender: ByteArray,
    private val suite: Int,
    private val policy: Policy,
    private val purpose: Purpose,
    private val commit: ByteArray?,
    private val nR: ByteArray?,
) {
    private var done = false

    /** Whether its hs.fin must verify under [ik]: the initiator's identity key when it was answered (§3.4.1 H5). */
    fun pins(ik: ByteArray): Boolean = Ed25519.equalPublic(verifyIk, ik)

    /** (recipient_kid, sender_kid) that hs.fin carries, for routing. */
    val kids: Pair<Kid, Kid> get() = sched.kidI2R to sched.kidR2I

    @Synchronized
    fun abort() {
        done = true
        sched.destroy()
        Bytes.wipe(nR)
    }

    /**
     * The persistent form, so that a restart between hs.resp and hs.fin does not lose the handshake (as the
     * vault keeps `st.Awaiting`, vettid-vault `ResponderState`). Contains secrets: store it only where the
     * session keys are stored (device storage, encrypted under a Keystore key).
     */
    @Synchronized
    fun export(): ByteArray {
        if (done) throw CryptoException.Used("handshake")
        val b = sched.export(JsonBuilder())
            .base64("verify_ik", verifyIk)
            .base64("sender", sender)
            .uint("suite", suite.toLong())
            .uint("max_age_s", policy.maxAge.seconds)
            .uint("max_messages", policy.maxMessages)
            .string("purpose", purpose.wire)
        commit?.let { b.base64("sas_commit", it) }
        nR?.let { b.base64("n_r", it) }
        return b.bytes()
    }

    /**
     * Opens hs.fin with the pending epoch's i2r key, verifies sig_I and, for a
     * purpose with a SAS, the commitment to n_I; only then is the epoch
     * established (§6.3). A message that does not decrypt, is malformed or
     * whose sig_I does not verify leaves the pending state as it is, so a forged
     * message cannot cancel a genuine handshake. An hs.fin whose sig_I verifies
     * but whose n_I does not open sas_commit can only come from the initiator:
     * the handshake is aborted ([CryptoException.Protocol] "sas_commit").
     */
    @Synchronized
    fun handleFin(raw: ByteArray, collectSender: ByteArray, now: Instant): FinResult {
        if (done) throw CryptoException.Used("handshake")
        if (!Ed25519.equalPublic(collectSender, sender)) throw CryptoException.Protocol("relay sender")
        val e = Envelope.parse(raw)
        if (e.mode != Mode.SESSION) throw CryptoException.Protocol("wrong mode")
        val pending = Epoch.from(sched, Role.RESPONDER, suite, policy, now)
        try {
            val inner = pending.open(e)
            // It opened under the pending epoch, so the initiator sent it after its hs.fin: keep it for later (§6.3).
            if (inner.type != HsTypes.FIN) throw CryptoException.Early("hs.fin")
            inner.checkTime(now, true)
            val fin = HsFin.parse(inner.body, purpose)
            if (!Schedule.verifyFin(verifyIk, sched.th, fin.sig())) throw CryptoException.Signature("sig_I")
            var sas: String? = null
            if (purpose.hasSas) {
                val nI = fin.sasNonce()!!
                if (!Schedule.checkSasCommit(commit!!, nI)) {
                    // Signed by the initiator: abort and destroy the state (§6.3).
                    abort()
                    throw CryptoException.Protocol("sas_commit")
                }
                sas = Schedule.sas(sched.prk, sched.th, nI, nR!!)
            }
            done = true
            sched.destroy()
            return FinResult(pending, inner, sas)
        } catch (ex: CryptoException) {
            pending.destroy()
            throw ex
        }
    }

    companion object {
        /** Restores a responder from [export]. */
        fun import(state: ByteArray): Responder {
            val o = StrictJson.parseObject(state)
            val purpose = Purpose.of(o.string("purpose"))
            val commit = if (o.has("sas_commit")) o.base64("sas_commit", Suite.HASH_SIZE) else null
            val nR = if (o.has("n_r")) o.base64("n_r", HsLimits.SAS_NONCE_SIZE) else null
            if (purpose.hasSas && (commit == null || nR == null)) throw CryptoException.Format("responder state")
            val suite = o.uint("suite", 0, MAX_SUITE).toInt()
            Suite.check(suite, 0)
            val max = StrictJson.MAX_SAFE_INTEGER
            return Responder(
                sched = schedule(o),
                verifyIk = o.base64("verify_ik", Suite.ED25519_PUBLIC_SIZE),
                sender = o.base64("sender", Suite.ED25519_PUBLIC_SIZE),
                suite = suite,
                policy = Policy(Duration.ofSeconds(o.uint("max_age_s", 0, max)), o.uint("max_messages", 0, max)),
                purpose = purpose,
                commit = commit,
                nR = nR,
            )
        }

        /** The schedule from the fields of [Schedule.export]. */
        private fun schedule(o: JsonObject): Schedule = Schedule(
            th1 = o.base64("th1", Suite.HASH_SIZE),
            th = o.base64("th", Suite.HASH_SIZE),
            prk = o.base64("prk", Suite.KEY_SIZE),
            kI2R = o.base64("k_i2r", Suite.KEY_SIZE),
            kR2I = o.base64("k_r2i", Suite.KEY_SIZE),
            kidI2R = Kid(o.base64("kid_i2r", Suite.KID_SIZE)),
            kidR2I = Kid(o.base64("kid_r2i", Suite.KID_SIZE)),
            rk = o.base64("rk", Suite.KEY_SIZE),
            epochId = o.base64("epoch_id", Suite.EPOCH_ID_SIZE),
        )

        private const val MAX_SUITE = 255L
    }
}
