// Fixtures (spec vectors, JSON bodies of the fake relay, member API and vault) stay on one line each. One class:
// every test shares the in-process fake vault and relay below.
@file:Suppress("MaxLineLength", "LargeClass")

package com.vettid.core.vault

import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Ed25519PrivateKey
import com.vettid.core.crypto.Kid
import com.vettid.core.crypto.call.CallMedia
import com.vettid.core.crypto.call.CallWire
import com.vettid.core.crypto.call.MediaSuite
import com.vettid.core.crypto.envelope.Envelope
import com.vettid.core.crypto.envelope.Inner
import com.vettid.core.crypto.envelope.Mode
import com.vettid.core.crypto.envelope.Ulid
import com.vettid.core.crypto.invite.InviteBundle
import com.vettid.core.crypto.invite.InviteKind
import com.vettid.core.crypto.invite.InviteQr
import com.vettid.core.crypto.hpke.KemPrivateKey
import com.vettid.core.crypto.json.JsonBuilder
import com.vettid.core.crypto.json.StrictJson
import com.vettid.core.crypto.json.asObject
import com.vettid.core.crypto.json.asUint
import com.vettid.core.crypto.session.Initiator
import com.vettid.core.crypto.session.InitiatorConfig
import com.vettid.core.crypto.session.Keyring
import com.vettid.core.crypto.session.Mailbox
import com.vettid.core.crypto.session.PendingInit
import com.vettid.core.crypto.session.Policy
import com.vettid.core.crypto.session.Principal
import com.vettid.core.crypto.session.Purpose
import com.vettid.core.crypto.session.RelayAddr
import com.vettid.core.crypto.session.Responder
import com.vettid.core.crypto.session.ResponderConfig
import com.vettid.core.crypto.session.Rotation
import com.vettid.core.relay.DepositTokens
import com.vettid.core.relay.LeaveUnacked
import com.vettid.core.relay.RelayAuth
import com.vettid.core.relay.RelayClient
import com.vettid.core.relay.RelayException
import com.vettid.core.relay.RelayMessage
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The vault client against an in-process fake vault built from
 * `:core:crypto` (the responder side of the handshake, epochs, tokens) and a
 * local relay that only records deposits. Messages reach the device through
 * [VaultDevice.handle], as the collector would deliver them.
 */
class VaultDeviceTest {
    private lateinit var relay: MockWebServer
    private val deposits = LinkedBlockingQueue<Pair<String, ByteArray>>() // mailbox, payload
    private val claims = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    /** When set, the relay refuses every deposit with this code ([refuseStatus], 403 by default). */
    @Volatile
    private var refuseDeposits: String? = null

    @Volatile
    private var refuseStatus = 403

    /** When set, a refused deposit's body also carries this `quota` (RELAY-PROTOCOL §7.1). */
    @Volatile
    private var refuseQuota: String? = null

    /** The token of each deposit the relay refused, and of each it took; the payload of each refused. */
    private val refusedTokens = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val refusedBodies = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    private val acceptedTokens = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** When set, a deposit under this token is refused `token_expired` (401): a token the vault has replaced. */
    @Volatile
    private var expiredToken: String? = null

    /** When set, a deposit waits for it (a send in progress); [depositsStarted] counts the deposits that arrived. */
    @Volatile
    private var depositGate: java.util.concurrent.CountDownLatch? = null
    private val depositsStarted = java.util.concurrent.atomic.AtomicInteger()

    /** When set, a refused deposit waits for it before its answer (a refusal in flight); [refusalsStarted] counts arrivals. */
    @Volatile
    private var refuseGate: java.util.concurrent.CountDownLatch? = null
    private val refusalsStarted = java.util.concurrent.atomic.AtomicInteger()

    /** Deposits the relay refused (any code). */
    private val refused = java.util.concurrent.atomic.AtomicInteger()

    /** When true, GET /v1/mailbox serves [queued] (empty after a short wait); otherwise it answers 404. */
    @Volatile
    private var serveMailbox = false

    /** The query of each GET /v1/mailbox. */
    private val collectQueries = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** When true, GET /v1/mailbox answers only after 5 s. */
    @Volatile
    private var slowCollect = false

    /** When set, GET /v1/mailbox is refused with this code (403). */
    @Volatile
    private var refuseCollect: String? = null
    private val queued = LinkedBlockingQueue<RelayMessage>()

    /** How many queued messages one collect hands out (a batch). */
    @Volatile
    private var batchSize = 1

    /** When set, a collect (GET) is answered with a dropped connection (a lost response, an I/O error). */
    @Volatile
    private var dropCollect = false

    /** The `wait` of the last collect served from [queued]. */
    @Volatile
    private var lastCollectWait: String? = null

    /** How many of the next collects (GET) are refused: a 429, then 503s. */
    private val refuseCollects = java.util.concurrent.atomic.AtomicInteger(0)

    /** When set, only the next collect (GET) is refused at once with a 503 (an attempt that fails fast). */
    private val failNextCollectFast = java.util.concurrent.atomic.AtomicBoolean(false)

    /** When set, only the next collect (GET) is dropped; the one after it is served (a lost response, then the retry). */
    private val dropNextCollect = java.util.concurrent.atomic.AtomicBoolean(false)

    /** When set, acks (DELETE) are refused with 403. */
    @Volatile
    private var refuseAck = false

    /** When set, a collect that took a message from [queued] holds it until this opens (a lease in flight). */
    @Volatile
    private var leaseGate: java.util.concurrent.CountDownLatch? = null
    private val acked = LinkedBlockingQueue<String>()

    /** The fake vault's keys and session with the device. */
    private inner class FakeVault(
        val ik: Ed25519PrivateKey = Ed25519PrivateKey.generate(),
        val kem: KemPrivateKey = KemPrivateKey.generate(),
    ) {
        val relayKey = Ed25519PrivateKey.generate()
        val relayUrl = relay.url("/").toString().trimEnd('/')
        val mailbox = Mailbox.id(relayKey.publicKey)
        val vaultId = "0123456789abcdef0123456789abcdef"
        val keyring = Keyring()
        var responder: Responder? = null
        val sender = RelayAuth.encodeKey(relayKey.publicKey)

        fun principal() = Principal(ik.publicKey, kem.publicKey, RelayAddr(relayUrl, mailbox, relayKey.publicKey))

        fun tokenFor(
            d: VaultDevice,
        ) = DepositTokens.mintStanding(relayKey, RelayAuth.encodeKey(d.relayAddr.pk()), d.relayAddr.url, Instant.now(), tokenLife)

        fun msg(payload: ByteArray, from: String = sender) = RelayMessage(Ulid.new(), "", from, null, payload)

        /** vault.enrolled (§11.3), sealed to the device's KEM key. */
        fun enrolled(d: VaultDevice, sentVaultId: String = vaultId): RelayMessage {
            val bundle = JsonBuilder().uint("v", 1).uint("suite", 2).raw("ik", JsonBuilder.quote(Base64s.encodeStd(ik.publicKey)))
                .raw("kem", JsonBuilder.quote(Base64s.encodeStd(kem.publicKey.bytes())))
                .raw("relay", JsonBuilder().string("url", relayUrl).string("mailbox", mailbox).base64("pk", relayKey.publicKey).build()).bytes()
            val body = JsonBuilder().string("vault_id", sentVaultId).base64("vault_bundle", bundle).string("token", tokenFor(d)).uint("state_seq", 2).bytes()
            val inner = Inner(id = Ulid.new(), type = "vault.enrolled", ts = Instant.now(), body = body)
            return msg(Envelope.sealSealed(d.kemKey, Kid.ANONYMOUS, Inner.encode(inner, Mode.SEALED)).first)
        }

        /** Answers the device's hs.init (purpose app). */
        fun respond(raw: ByteArray, d: VaultDevice, at: Instant = Instant.now()): RelayMessage {
            val p = PendingInit.open(raw, { k -> if (k == kem.publicKey.kid) kem else null }, at)
            assertEquals(Purpose.APP, p.body.purpose)
            assertEquals(vaultId, p.body.ctx)
            assertEquals(listOf("approval_document", "hs_confirm"), p.inner.features) // §5.3, §10.8 (0.87.0): every message the device deposits
            val (r, env) = p.respond(
                ResponderConfig(identity = ik, token = tokenFor(d), policy = Policy.VAULT_TO_DEVICE, collectSender = d.relayAddr.pk(), now = at),
            )
            responder = r
            return msg(env)
        }

        fun fin(raw: ByteArray, d: VaultDevice) {
            val fr = responder!!.handleFin(raw, d.relayAddr.pk(), Instant.now())
            assertEquals(listOf("approval_document", "hs_confirm"), fr.inner.features)
            // The enrollment handshake carries the commitment (0.10.3); no code is shown, but both sides have it.
            assertEquals(6, fr.sas!!.length)
            keyring.activate(fr.epoch, Instant.now())
        }

        fun seal(type: String, body: String, re: String? = null, status: String? = null, id: String = Ulid.new()): RelayMessage =
            msg(keyring.current()!!.seal(Inner(id = id, type = type, ts = Instant.now(), re = re, status = status, body = body.toByteArray())))

        fun open(raw: ByteArray): Inner = keyring.open(Envelope.parse(raw), Instant.now()).first
    }

    private fun nextDeposit(): Pair<String, ByteArray> = deposits.poll(10, TimeUnit.SECONDS) ?: error("no deposit")

    /**
     * After a rekey's verified `hs.fin`: `hs.confirm` (body `{}`, not a request, the inner `features`) under the new epoch
     * [epoch] (the vault's side), then `device.features` (VAULT-MESSAGING §6.3.1 "Responder", §10.2).
     */
    private fun expectConfirm(epoch: com.vettid.core.crypto.session.Epoch) {
        val raw = nextDeposit().second
        assertEquals(epoch.recvKid, Envelope.parse(raw).recipientKid)
        val c = epoch.open(Envelope.parse(raw))
        assertEquals("hs.confirm", c.type)
        assertNull(c.re)
        assertNull(c.exp)
        assertEquals("{}", String(c.body))
        assertEquals(listOf("approval_document", "hs_confirm"), c.features)
        val f = epoch.open(Envelope.parse(nextDeposit().second))
        assertEquals("device.features", f.type)
        assertEquals("""{"features":["approval_document","hs_confirm"]}""", String(f.body))
        assertEquals(listOf("approval_document", "hs_confirm"), f.features)
    }

    /**
     * Takes the `device.features` the device deposits after each epoch it activates (VAULT-MESSAGING §10.2, 0.87.0) and
     * checks it: this app's list, in the body and as the inner `features`.
     */
    private fun takeFeatures(v: FakeVault): Inner {
        val m = v.open(nextDeposit().second)
        assertEquals("device.features", m.type)
        assertEquals("""{"features":["approval_document","hs_confirm"]}""", String(m.body))
        assertEquals(listOf("approval_document", "hs_confirm"), m.features)
        assertNull(m.re)
        return m
    }

    @Before
    fun start() {
        relay = MockWebServer()
        relay.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (path == "/v1/mailbox" && request.method == "GET") collectQueries.add(request.url.encodedQuery ?: "")
                return when {
                    path == "/v1/mailbox" && request.method == "GET" && refuseCollects.getAndUpdate { maxOf(it - 1, 0) } > 0 ->
                        if (refuseCollects.get() == 1) {
                            MockResponse.Builder().code(429).body("""{"code":"rate_limited","message":""}""").build()
                        } else {
                            MockResponse.Builder().code(503).body("""{"code":"unavailable","message":""}""").build()
                        }
                    path == "/v1/mailbox" && request.method == "GET" && failNextCollectFast.compareAndSet(true, false) ->
                        MockResponse.Builder().code(503).body("""{"code":"unavailable","message":""}""").build()
                    path == "/v1/mailbox" && request.method == "GET" && slowCollect ->
                        MockResponse.Builder().code(200).body("""{"messages":[]}""").headersDelay(5, TimeUnit.SECONDS).build()
                    path == "/v1/register" -> MockResponse.Builder().code(201).body(
                        """{"mailbox_id":"x","limits":{"max_payload_bytes":262144,"message_ttl_seconds":1,"visibility_timeout_seconds":60,""" +
                            """"max_token_lifetime_seconds":1,"open_token_max_lifetime_seconds":1,"max_claim_bytes":1,"claim_ttl_seconds":1}}""",
                    ).build()
                    path.startsWith("/v1/mailbox/") && request.method == "POST" && expiredToken != null &&
                        request.headers["Authorization"] == "VettID-Deposit $expiredToken" -> {
                        refused.incrementAndGet()
                        MockResponse.Builder().code(401).body("""{"code":"token_expired","message":""}""").build()
                    }
                    path.startsWith("/v1/mailbox/") && request.method == "POST" && refuseDeposits != null -> {
                        refusalsStarted.incrementAndGet()
                        refuseGate?.await(10, TimeUnit.SECONDS)
                        refused.incrementAndGet()
                        refusedTokens.add(request.headers["Authorization"].orEmpty().removePrefix("VettID-Deposit "))
                        runCatching { refusedBodies.add(StrictJson.parseObject(request.body!!.toByteArray()).base64("payload")) }
                        val q = refuseQuota?.let { ""","quota":"$it"""" } ?: ""
                        MockResponse.Builder().code(refuseStatus).body("""{"code":"$refuseDeposits","message":""$q}""").build()
                    }
                    path == "/v1/mailbox" && request.method == "GET" && dropNextCollect.compareAndSet(true, false) ->
                        MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                    path == "/v1/mailbox" && request.method == "GET" && dropCollect ->
                        MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.CloseSocket()).build()
                    path == "/v1/mailbox" && request.method == "GET" && refuseCollect != null ->
                        MockResponse.Builder().code(403).body("""{"code":"$refuseCollect","message":""}""").build()
                    path == "/v1/mailbox" && request.method == "GET" && serveMailbox -> {
                        lastCollectWait = request.url.queryParameter("wait")
                        val m = queued.poll(200, TimeUnit.MILLISECONDS)
                        // A collect that leased a message and has not delivered it yet ([leaseGate]).
                        if (m != null) leaseGate?.await(10, TimeUnit.SECONDS)
                        val taken = listOfNotNull(m) + (1 until batchSize).mapNotNull { queued.poll() }
                        val msgs = taken.joinToString(",") {
                            JsonBuilder().string("msg_id", it.msgId).string("sender", it.sender).base64("payload", it.payload()).build()
                        }
                        MockResponse.Builder().code(200).body("""{"messages":[$msgs]}""").build()
                    }
                    path.startsWith("/v1/mailbox/") && request.method == "DELETE" && refuseAck ->
                        MockResponse.Builder().code(403).body("""{"code":"token_revoked","message":""}""").build()
                    path.startsWith("/v1/mailbox/") && request.method == "DELETE" -> {
                        acked.add(path.removePrefix("/v1/mailbox/"))
                        MockResponse.Builder().code(204).build()
                    }
                    path.startsWith("/v1/mailbox/") && request.method == "POST" -> {
                        depositsStarted.incrementAndGet()
                        depositGate?.await(10, TimeUnit.SECONDS)
                        acceptedTokens.add(request.headers["Authorization"].orEmpty().removePrefix("VettID-Deposit "))
                        val o = StrictJson.parseObject(request.body!!.toByteArray())
                        deposits.add(path.removePrefix("/v1/mailbox/") to o.base64("payload"))
                        MockResponse.Builder().code(201).body("""{"msg_id":"${Ulid.new()}"}""").build()
                    }
                    path.startsWith("/v1/claim/") && request.method == "GET" -> claims.remove(path.removePrefix("/v1/claim/"))?.let {
                        MockResponse.Builder().code(200).addHeader("Content-Type", "application/octet-stream").body(okio.Buffer().write(it)).build()
                    } ?: MockResponse.Builder().code(404).body("""{"code":"claim_unknown","message":""}""").build()
                    else -> MockResponse.Builder().code(404).body("""{"code":"not_found","message":""}""").build()
                }
            }
        }
        relay.start()
    }

    @After
    fun stop() {
        keyCollectors.cancel()
        relay.close()
    }

    /** The collectors of [collectKeyChanges]: apart from each test's scope, which waits for its children. */
    private val keyCollectors = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())

    /** The phone's monotonic clock as [DeviceConfig.elapsedMs] reads it (milliseconds), for the vault-clock test. */
    @Volatile
    private var elapsed = 0L

    /** How far the phone's wall clock is ahead of real time (milliseconds), for a vault answer stamped minutes later. */
    @Volatile
    private var clockAheadMs = 0L

    /** How long the vault's tokens live: longer in a test that lets more than their 30 days pass with none replaced. */
    private var tokenLife = DepositTokens.STANDING_TTL

    private val phoneClock = object : java.time.Clock() {
        override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?): java.time.Clock = this
        override fun instant(): Instant = Instant.now().plusMillis(clockAheadMs)
    }

    private fun config(
        store: DeviceStateStore,
        timeout: java.time.Duration = java.time.Duration.ofSeconds(5),
        trust: com.vettid.core.altchan.AltTrust? = null,
        transferDropped: (DroppedTransfer) -> Boolean = { true },
    ) =
        DeviceConfig(
            name = "phone", relayUrl = relay.url("/").toString().trimEnd('/'), http = OkHttpClient(), store = store, requestTimeout = timeout,
            clock = phoneClock,
            elapsedMs = { elapsed },
            settleWait = java.time.Duration.ofMillis(800),
            trust = trust,
            transferDropped = transferDropped,
        )

    /** Enrollment, the first handshake and device.paired: a device with a live session. */
    private suspend fun pairedDevice(
        scope: CoroutineScope,
        store: DeviceStateStore = InMemoryDeviceStateStore(),
        secrets: DeviceSecrets = DeviceSecrets.generate(),
        timeout: java.time.Duration = java.time.Duration.ofSeconds(5),
        v: FakeVault = FakeVault(),
    ): Pair<VaultDevice, FakeVault> {
        val d = VaultDevice.create(config(store, timeout), secrets)
        d.handle(v.enrolled(d))
        d.awaitEnrolled(java.time.Duration.ofSeconds(1))
        assertEquals(v.vaultId, d.vaultId)
        val paired = scope.async(Dispatchers.IO) { d.completeEnrollment(java.time.Duration.ofSeconds(10)) }
        val (mbx, init) = nextDeposit()
        assertEquals(v.mailbox, mbx)
        d.handle(v.respond(init, d))
        v.fin(nextDeposit().second, d)
        d.handle(v.seal("device.paired", """{"device_id":"dev-1","role":"app","vault_id":"${v.vaultId}","release":"${"a3".repeat(48)}","release_number":3}"""))
        paired.await()
        assertEquals("dev-1", d.deviceId)
        assertTrue(d.paired.value)
        assertEquals(3, d.altState.releaseNumber)
        takeFeatures(v) // the pairing's device.features (§10.2)
        return d to v
    }

    /** A `vault.enrolled` that names no vault (an empty `vault_id`) is refused whole: no vault, no id, not enrolled. */
    @Test
    fun anEnrolmentWithAnEmptyVaultIdIsRefused() = runBlocking<Unit> {
        withTimeout(30_000) {
            val d = VaultDevice.create(config(InMemoryDeviceStateStore(), java.time.Duration.ofSeconds(5)), DeviceSecrets.generate())
            val v = FakeVault()
            d.handle(v.enrolled(d, sentVaultId = ""))
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { d.awaitEnrolled(java.time.Duration.ofMillis(300)) }
            }
            assertNull(d.vaultId)
            // The same enrolment naming its vault is then taken.
            d.handle(v.enrolled(d))
            d.awaitEnrolled(java.time.Duration.ofSeconds(1))
            assertEquals(v.vaultId, d.vaultId)
        }
    }

    /** A `device.paired` whose `vault_id` is empty is no id: the one the enrolment gave stays. */
    @Test
    fun anEmptyPairedVaultIdKeepsTheEnrolledOne() = runBlocking<Unit> {
        withTimeout(30_000) {
            val d = VaultDevice.create(config(InMemoryDeviceStateStore(), java.time.Duration.ofSeconds(5)), DeviceSecrets.generate())
            val v = FakeVault()
            d.handle(v.enrolled(d))
            d.awaitEnrolled(java.time.Duration.ofSeconds(1))
            val paired = async(Dispatchers.IO) { d.completeEnrollment(java.time.Duration.ofSeconds(10)) }
            val (_, init) = nextDeposit()
            d.handle(v.respond(init, d))
            v.fin(nextDeposit().second, d)
            d.handle(v.seal("device.paired", """{"device_id":"dev-1","role":"app","vault_id":"","release":"${"a3".repeat(48)}","release_number":3}"""))
            paired.await()
            assertEquals("dev-1", d.deviceId)
            assertEquals(v.vaultId, d.vaultId)
        }
    }

    @Test
    fun enrollPairRequestAndEvents() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            // A request and its response (§8.1).
            val status = async(Dispatchers.IO) { api.status() }
            val req = v.open(nextDeposit().second)
            assertEquals("vault.status", req.type)
            d.handle(v.seal("vault.status", """{"vault_id":"${v.vaultId}","state_seq":4,"header_seq":4,"provisional":false,"devices":1,"connections":0}""", re = req.id, status = Inner.STATUS_OK))
            assertEquals(4, status.await().stateSeq)

            // An error response carries the spec's code (§10.1).
            val failing = async(Dispatchers.IO) { runCatching { api.itemGet("nope") } }
            val r2 = v.open(nextDeposit().second)
            d.handle(
                v.msg(
                    v.keyring.current()!!.seal(
                        Inner(id = Ulid.new(), type = r2.type, ts = Instant.now(), re = r2.id, status = Inner.STATUS_ERROR, error = com.vettid.core.crypto.envelope.InnerError("not_found")),
                    ),
                ),
            )
            val e = failing.await().exceptionOrNull() as VaultOpException
            assertEquals("not_found", e.code)

            // Events reach the inbox and the flow; a duplicate msg_id or inner id is dropped (§8.2).
            val m = v.seal("message.new", """{"connection_id":"c1","message_id":"m1","direction":"in","text":"hi","sent_at":"2026-10-04T00:00:00.000Z","delivered":true,"read":false}""")
            d.handle(m)
            d.handle(m)
            val id = Ulid.new()
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m2","direction":"in","text":"again","sent_at":"x"}""", id = id))
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m2","direction":"in","text":"again","sent_at":"x"}""", id = id))
            assertEquals("hi", VaultJson.str(api.awaitEvent("message.new") { VaultJson.str(it, "text") == "hi" }, "text"))
            assertEquals("again", VaultJson.str(api.awaitEvent("message.new"), "text"))
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { d.awaitEvent("message.new", java.time.Duration.ofMillis(200)) }
            }

            // Only the vault's relay key may send to the device (§6.3).
            d.handle(v.msg(v.keyring.current()!!.seal(Inner(id = Ulid.new(), type = "message.new", ts = Instant.now(), body = "{}".toByteArray())), RelayAuth.encodeKey(Ed25519PrivateKey.generate().publicKey)))
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { d.awaitEvent("message.new", java.time.Duration.ofMillis(200)) }
            }

            // relay.token.refresh from the vault is answered with a fresh standing token (§7.2).
            d.handle(v.seal("relay.token.refresh", "{}"))
            val ans = v.open(nextDeposit().second)
            assertEquals("relay.token.refresh", ans.type)
            assertNotNull(ans.re)
            val tok = VaultJson.str(VaultJson.parseObject(ans.body), "token")!!
            val c = DepositTokens.verify(tok, d.relayAddr.pk())
            assertEquals(RelayAuth.encodeKey(v.relayKey.publicKey), c.sub)
        }
    }

    /**
     * 0.10.5 (§6.7, §6.7.1): the owner rejects after the new device's hs.fin; the vault sends
     * device.pair.rejected under the handshake's epoch. The device stops waiting, drops the epoch and
     * the request token of hs.resp, and sends nothing back; a redelivery or a late device.paired is dropped.
     */
    @Test
    fun pairingRejectedEndsTheWaitAndDropsTheHandshake() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val d = VaultDevice.create(config(store), DeviceSecrets.generate())
            val v = FakeVault()
            d.handle(v.enrolled(d))
            d.awaitEnrolled(java.time.Duration.ofSeconds(1))
            val waiting = async(Dispatchers.IO) { runCatching { d.completeEnrollment(java.time.Duration.ofSeconds(10)) } }
            val (_, init) = nextDeposit()
            d.handle(v.respond(init, d))
            v.fin(nextDeposit().second, d)
            val rejected = v.seal("device.pair.rejected", "{}")
            d.handle(rejected)
            assertTrue(waiting.await().exceptionOrNull() is PairingRejectedException)
            assertTrue(!d.paired.value)
            assertNull(d.deviceId)
            // The request token and the epoch are gone, also from the persisted state.
            val saved = stateJson.decodeFromString(DeviceState.serializer(), String(store.load()!!))
            assertEquals("", saved.vault!!.token)
            assertEquals(0L, saved.vault!!.tokenExpMs)
            // Nothing was sent back.
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            // A redelivery (new msg_id) or a device.paired after it finds no epoch: dropped.
            d.handle(v.msg(rejected.payload()))
            d.handle(v.seal("device.paired", """{"device_id":"dev-1","role":"app","vault_id":"${v.vaultId}"}"""))
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { d.awaitEvent("device.paired", java.time.Duration.ofMillis(200)) }
            }
            assertTrue(!d.paired.value)
            // Pairing again needs a new code: there is no token to start a handshake with.
            assertThrows(VaultStateException::class.java) { runBlocking { d.completeEnrollment(java.time.Duration.ofMillis(200)) } }
        }
    }

    /** §11.14.10 (owner decision 2026-10-23): before a transfer's approval, the vault gets a standing token with its full 30 days. */
    @Test
    fun aRenewedIssuedTokenReachesTheVaultWithItsFullThirtyDays() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val before = Instant.now(phoneClock)
            d.renewIssuedToken()
            val m = v.open(nextDeposit().second)
            assertEquals("relay.token.issued", m.type)
            val o = VaultJson.parseObject(m.body)
            assertEquals("standing", VaultJson.str(o, "kind"))
            val c = DepositTokens.verify(VaultJson.str(o, "token")!!, d.relayAddr.pk())
            assertEquals(RelayAuth.encodeKey(v.relayKey.publicKey), c.sub)
            // Its full 30 days, from now (issued back-dated a little, as every standing token).
            assertEquals(DepositTokens.STANDING_TTL, java.time.Duration.between(c.iat, c.exp))
            assertTrue("issued now", !c.iat.isBefore(before.minus(java.time.Duration.ofMinutes(10))))
        }
    }

    /**
     * §11.14.10 (review of #189): an older `relay.token.issued` still queued in the outbox is dropped by the renewal, so it
     * cannot flush after the fresh token and replace it at the vault.
     */
    @Test
    fun aRenewalDropsAnOlderQueuedTokenFromTheOutbox() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            refuseStatus = 503
            refuseDeposits = "unavailable"
            val old = buildJsonObject {
                put("kind", "standing")
                put("token", "an-older-token")
            }
            assertTrue(runCatching { d.send("relay.token.issued", old) }.exceptionOrNull() is RelayException)
            assertEquals(listOf("relay.token.issued"), savedState(store).outbox.map { it.type })
            refuseDeposits = null
            d.renewIssuedToken()
            val fresh = v.open(nextDeposit().second)
            assertEquals("relay.token.issued", fresh.type)
            assertTrue(VaultJson.str(VaultJson.parseObject(fresh.body), "token") != "an-older-token")
            assertTrue("the older one is gone", savedState(store).outbox.isEmpty())
            d.flushOutbox()
            assertNull("nothing follows the renewal", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * §11.14.10 (owner decision 2026-10-23): the old phone renews the vault's token for its mailbox before each approval
     * it sends: the renewal is accepted by the relay (deposited) before the approval is deposited, and an approval sent
     * again after `busy` renews again.
     */
    @Test
    fun eachTransferApprovalIsPrecededByADepositedTokenRenewal() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            withCredential(d, v, api)
            val utk = KemPrivateKey.generate()
            val first = async(Dispatchers.IO) { runCatching { api.transferApprove("t-1", "246802", "password one", beforeSend = { d.renewIssuedToken() }) } }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            d.handle(v.seal(get.type, """{"utks":[${utkEntry("00112233445566cc", utk)}]}""", re = get.id, status = Inner.STATUS_OK))
            val renewal = v.open(nextDeposit().second)
            assertEquals("relay.token.issued", renewal.type)
            assertEquals("standing", VaultJson.str(VaultJson.parseObject(renewal.body), "kind"))
            val a1 = v.open(nextDeposit().second)
            assertEquals("device.transfer.approve", a1.type)
            d.handle(
                v.msg(
                    v.keyring.current()!!.seal(
                        Inner(id = Ulid.new(), type = a1.type, ts = Instant.now(), re = a1.id, status = Inner.STATUS_ERROR,
                            error = com.vettid.core.crypto.envelope.InnerError("busy")),
                    ),
                ),
            )
            assertEquals("busy", (first.await().exceptionOrNull() as VaultOpException).code)

            // The old app tries again: renewed again, before the new approval.
            val second = async(Dispatchers.IO) { api.transferApprove("t-1", "246802", "password one", beforeSend = { d.renewIssuedToken() }) }
            val get2 = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get2.type)
            d.handle(v.seal(get2.type, """{"utks":[${utkEntry("00112233445566dd", KemPrivateKey.generate())}]}""", re = get2.id, status = Inner.STATUS_OK))
            assertEquals("relay.token.issued", v.open(nextDeposit().second).type)
            val a2 = v.open(nextDeposit().second)
            assertEquals("device.transfer.approve", a2.type)
            d.handle(v.seal(a2.type, """{"unlink":"after_new_unlock"}""", re = a2.id, status = Inner.STATUS_OK))
            assertTrue(second.await().keepUntilNewUnlock)
        }
    }

    /** A paired device drops a device.pair.rejected (only a device waiting for device.paired acts on it). */
    @Test
    fun aPairedDeviceIgnoresAPairingRejection() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            d.handle(v.seal("device.pair.rejected", "{}"))
            assertTrue(d.paired.value)
            assertEquals("dev-1", d.deviceId)
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { d.awaitEvent("device.pair.rejected", java.time.Duration.ofMillis(200)) }
            }
            // The session still works.
            val status = async(Dispatchers.IO) { d.op("vault.status") }
            val req = v.open(nextDeposit().second)
            d.handle(v.seal("vault.status", """{"vault_id":"x"}""", re = req.id, status = Inner.STATUS_OK))
            assertEquals("x", VaultJson.str(status.await(), "vault_id"))
        }
    }

    /**
     * (#19721 step 4) A rekey tells [VaultDevice.onHeard] at its `hs.init` (once: a replay under a new msg_id is not fresh)
     * and at its verified `hs.fin`.
     */
    @Test
    fun aRekeysInitAndFinAreToldAndAReplayedInitIsNot() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            var heard = 0
            d.onHeard = { heard++ }
            val ini = v.rekeyInit(d)
            val init = ini.envelope()
            d.handle(v.msg(init))
            val resp = nextDeposit().second
            assertEquals("the hs.init", 1, heard)
            repeat(3) { d.handle(v.msg(init)) } // replayed under new msg_ids
            assertEquals("a replayed hs.init", 1, heard)
            val res = ini.handleResp(resp, d.relayAddr.pk(), Instant.now())
            v.keyring.activate(res.epoch, Instant.now())
            d.handle(v.msg(res.fin))
            assertEquals("the hs.fin", 2, heard)
            expectConfirm(res.epoch)
        }
    }

    @Test
    fun answersAVaultInitiatedRekey() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val ini = Initiator.create(
                InitiatorConfig(
                    purpose = Purpose.REKEY, ctx = "", identity = v.ik, staticKem = v.kem.publicKey, relay = v.principal().relay,
                    responderIk = d.identityKey, responderEk = null, responderRelayKey = d.relayAddr.pk(), current = v.keyring.current(),
                    policy = Policy.VAULT_TO_DEVICE,
                ),
            )
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), Instant.now())
            v.keyring.activate(res.epoch, Instant.now())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
            // The device now answers in the new epoch.
            val status = async(Dispatchers.IO) { d.op("vault.status") }
            val raw = nextDeposit().second
            val req = v.open(raw)
            assertEquals(res.epoch.recvKid, Envelope.parse(raw).recipientKid)
            d.handle(v.seal("vault.status", """{"vault_id":"x"}""", re = req.id, status = Inner.STATUS_OK))
            assertEquals("x", VaultJson.str(status.await(), "vault_id"))
        }
    }

    /**
     * A replaced phone (its relay key on the vault's denylist, §7.4) has every deposit to the vault refused with
     * `token_revoked`. The device counts them until the vault speaks to it again; other refusals do not count.
     */
    @Test
    fun refusedDepositsToTheVaultAreCountedUntilTheVaultSpeaks() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            assertEquals(0, d.vaultRefusals.value)
            refuseDeposits = RelayException.TOKEN_REVOKED
            repeat(3) {
                val e = runCatching { api.status() }.exceptionOrNull()
                assertTrue(e is RelayException && e.code == RelayException.TOKEN_REVOKED)
            }
            assertEquals(3, d.vaultRefusals.value)
            refuseDeposits = RelayException.TOKEN_EXPIRED
            runCatching { api.status() }
            assertEquals(3, d.vaultRefusals.value)
            refuseDeposits = null
            // Any message the vault seals to this device under the session shows that it still knows it.
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m1","direction":"in","text":"hi","sent_at":"x"}"""))
            assertEquals(0, d.vaultRefusals.value)
            refuseDeposits = RelayException.TOKEN_REVOKED
            runCatching { api.status() }
            assertEquals(1, d.vaultRefusals.value)
            d.clearVaultRefusals()
            assertEquals(0, d.vaultRefusals.value)
            refuseDeposits = null
        }
    }

    /** A request whose send fails leaves its exception as it was, tagged with the operation (ANDROID-PLAN 0.1.95). */
    @Test
    fun aFailedSendIsTaggedWithItsOperationAndKeepsItsClass() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            val api = VaultApi(d)
            refuseDeposits = RelayException.TOKEN_EXPIRED
            val e = runCatching { api.status() }.exceptionOrNull()
            assertTrue(e is RelayException)
            assertEquals("vault.status", e?.opType)
            refuseDeposits = null
        }
    }

    /**
     * W9 staging (2026-10-06): the old phone of a recovery found a vault message in its mailbox whose answer the
     * relay refused with `token_revoked` (the vault had denylisted it, §7.4). The refusal escaped the handler, ended
     * the collector and killed the process, and the unacked message did the same at every launch, so the
     * `device.unlinked` behind it was never read. Now the refused answer is counted as a refusal by the vault
     * (RefusalWatch then offers the erase), the message is handled once and acked, and the next one is read.
     */
    @Test
    fun aRefusedAnswerToTheVaultNeitherThrowsNorRepeats() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            refuseDeposits = RelayException.TOKEN_REVOKED
            val refresh = v.seal("relay.token.refresh", "{}")
            d.handle(refresh) // does not throw
            assertEquals(1, refused.get())
            assertEquals(1, d.vaultRefusals.value)
            // The message was handled once, also across a restart (its msg_id was saved with the refusal).
            val again = VaultDevice.load(config(store), secrets)!!
            again.handle(refresh)
            assertEquals(1, refused.get())
            // A rekey whose answer is refused: counted the same way, nothing thrown.
            val ini = Initiator.create(
                InitiatorConfig(
                    purpose = Purpose.REKEY, ctx = "", identity = v.ik, staticKem = v.kem.publicKey, relay = v.principal().relay,
                    responderIk = d.identityKey, responderEk = null, responderRelayKey = d.relayAddr.pk(), current = v.keyring.current(),
                    policy = Policy.VAULT_TO_DEVICE,
                ),
            )
            d.handle(v.msg(ini.envelope()))
            assertEquals(2, refused.get())
            assertEquals(1, d.vaultRefusals.value) // the rekey came from the vault (reset), then its answer was refused
            refuseDeposits = null
        }
    }

    /** Other relay errors on an answer neither throw nor count as a refusal by the vault. */
    @Test
    fun otherRelayErrorsOnAnAnswerAreNotRefusals() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            for (code in listOf(RelayException.TOKEN_EXPIRED, RelayException.MAILBOX_UNKNOWN, RelayException.TOKEN_INVALID)) {
                refuseDeposits = code
                d.handle(v.seal("relay.token.refresh", "{}"))
                assertEquals(code, 0, d.vaultRefusals.value)
            }
            refuseDeposits = null
        }
    }

    /** The collector itself: a refused answer is acked and the device.unlinked behind it arrives; nothing escapes. */
    @Test
    fun theCollectorSurvivesARefusedAnswerAndReadsTheNextMessage() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val escaped = LinkedBlockingQueue<Throwable>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> escaped.add(e) })
            refuseDeposits = RelayException.TOKEN_REVOKED
            serveMailbox = true
            val refresh = v.seal("relay.token.refresh", "{}")
            val unlinked = v.seal("device.unlinked", """{"reason":"replaced"}""")
            queued.add(refresh)
            queued.add(unlinked)
            val job = d.start(scope)
            assertEquals("replaced", VaultJson.str(d.awaitEvent("device.unlinked", java.time.Duration.ofSeconds(10)).body, "reason"))
            assertEquals(refresh.msgId, acked.poll(10, TimeUnit.SECONDS))
            assertEquals(unlinked.msgId, acked.poll(10, TimeUnit.SECONDS))
            assertTrue(job.isActive)
            job.cancel()
            assertTrue(escaped.isEmpty())
            serveMailbox = false
            refuseDeposits = null
        }
    }

    /**
     * (A6 audit N3, review F2) "The mailbox was read after then" holds only once a collect that went out after the mark
     * reached the relay: not while collecting is refused, and not for a read from before the mark.
     */
    @Test
    fun theRelayCountsAsReadOnlyAfterACollectThatReachedIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            val before = System.nanoTime()
            assertFalse(d.relayReadSince(before))
            refuseCollect = RelayException.TOKEN_REVOKED
            assertTrue(runCatching { d.pollOnce() }.isFailure)
            assertFalse("a refused collect is no read", d.relayReadSince(before))
            refuseCollect = null
            serveMailbox = true
            d.pollOnce()
            assertTrue(d.relayReadSince(before))
            assertFalse("not for a mark after it", d.relayReadSince(System.nanoTime()))
            serveMailbox = false
        }
    }

    /** (#186 gap) A round of the background collection (start()) counts as a read of the mailbox too. */
    @Test
    fun aRoundOfTheRunningCollectionCountsAsARead() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            val before = System.nanoTime()
            serveMailbox = true
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            while (!d.relayReadSince(before)) kotlinx.coroutines.delay(20)
            assertTrue(d.relayReadSince(before))
            scope.cancel()
            serveMailbox = false
        }
    }

    /** A terminal relay error on collecting ends the collection quietly; a later start collects again. */
    @Test
    fun aTerminalCollectErrorEndsTheCollectionWithoutEscaping() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            val escaped = LinkedBlockingQueue<Throwable>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> escaped.add(e) })
            refuseCollect = RelayException.TOKEN_REVOKED
            d.start(scope).join()
            assertEquals(RelayException.TOKEN_REVOKED, d.collectionEnded.value)
            assertTrue(escaped.isEmpty())
            refuseCollect = null
            serveMailbox = true
            val job = d.start(scope)
            assertNull(d.collectionEnded.value)
            assertTrue(job.isActive)
            job.cancel()
            serveMailbox = false
        }
    }

    private fun savedState(store: DeviceStateStore) = stateJson.decodeFromString(DeviceState.serializer(), String(store.load()!!))

    /**
     * A deposit refused with a stale or replayed signature (a request signed before the phone froze) stays in the
     * outbox and goes out at the next flush, signed afresh; a terminal refusal drops it (§8.6).
     */
    @Test
    fun aDepositRefusedForAStaleSignatureStaysInTheOutbox() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            refuseStatus = 401
            refuseDeposits = RelayException.TIMESTAMP_STALE
            val e = runCatching { d.send("message.send", buildJsonObject { put("text", "hi") }) }.exceptionOrNull()
            assertTrue(e is RelayException && e.code == RelayException.TIMESTAMP_STALE)
            assertEquals(RelayClient.DEFAULT_ATTEMPTS, refused.get()) // each attempt signed afresh, then kept
            assertEquals(1, savedState(store).outbox.size)
            refuseDeposits = null
            d.flushOutbox()
            assertEquals("message.send", v.open(nextDeposit().second).type)
            assertEquals(0, savedState(store).outbox.size)
            // A terminal refusal drops the entry.
            refuseStatus = 403
            refuseDeposits = RelayException.TOKEN_INVALID
            runCatching { d.send("message.send", buildJsonObject { put("text", "again") }) }
            assertEquals(0, savedState(store).outbox.size)
            refuseDeposits = null
        }
    }

    /**
     * The vault rekeys at every unlock and switches to the new epoch on hs.resp (vettid-vault inbound.go, §6.5).
     * An app that ends between its hs.resp and the vault's hs.fin keeps the handshake (persisted), so the hs.fin
     * after the restart completes it. A message of the new epoch ahead of hs.fin is neither recorded as seen nor
     * acked (LeaveUnacked), and its redelivery opens after hs.fin.
     */
    @Test
    fun aRekeySurvivesARestartAndAMessageAheadOfItsFinWaits() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val ini = Initiator.create(
                InitiatorConfig(
                    purpose = Purpose.REKEY, ctx = "", identity = v.ik, staticKem = v.kem.publicKey, relay = v.principal().relay,
                    responderIk = d.identityKey, responderEk = null, responderRelayKey = d.relayAddr.pk(), current = v.keyring.current(),
                    policy = Policy.VAULT_TO_DEVICE,
                ),
            )
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), Instant.now())
            v.keyring.activate(res.epoch, Instant.now())
            d.stop() // the process ends before hs.fin arrives
            val again = VaultDevice.load(config(store), secrets)!!
            val early = v.seal("message.new", """{"connection_id":"c1","message_id":"m9","direction":"in","text":"early","sent_at":"x"}""")
            assertThrows(LeaveUnacked::class.java) { runBlocking { again.handle(early) } }
            assertTrue(savedState(store).seen[early.msgId] == null)
            again.handle(v.msg(res.fin))
            assertTrue(savedState(store).vault!!.awaiting.isEmpty())
            expectConfirm(res.epoch)
            again.handle(early) // the relay's redelivery: same msg_id
            assertEquals("early", VaultJson.str(again.awaitEvent("message.new", java.time.Duration.ofSeconds(2)).body, "text"))
            // The device now answers in the new epoch.
            val status = async(Dispatchers.IO) { again.op("vault.status") }
            val raw = nextDeposit().second
            assertEquals(res.epoch.recvKid, Envelope.parse(raw).recipientKid)
            again.handle(v.seal("vault.status", """{"vault_id":"x"}""", re = v.open(raw).id, status = Inner.STATUS_OK))
            assertEquals("x", VaultJson.str(status.await(), "vault_id"))
        }
    }

    /**
     * (VAULT-MESSAGING §6.5: an `hs.init` answered before is acked and dropped; §6.3: a resend carries the same
     * bytes) A rekey `hs.init` the vault deposits again (a new msg_id) makes no second responder: once the relay has accepted
     * its `hs.resp` nothing is sent; while that deposit may not have arrived (a retryable failure), the same bytes go again,
     * also after a restart; and once the rekey is done nothing at all.
     */
    @Test
    fun aRedeliveredRekeyInitMakesNoSecondResponder() = runBlocking<Unit> {
        withTimeout(60_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            // Accepted at once: the redelivery is dropped.
            val ini = v.rekeyInit(d)
            val init = ini.envelope()
            d.handle(v.msg(init))
            val first = nextDeposit().second
            d.handle(v.msg(init)) // the vault's re-deposit (a new msg_id, §6.5)
            noHandshakeAnswer(v.keyring.current()!!)
            assertEquals("one responder", 1, savedState(store).vault!!.awaiting.size)
            assertNull("its bytes are not kept once accepted", savedState(store).vault!!.awaiting.single().resp)
            // A second rekey whose hs.resp deposit fails retryably: the redelivery sends the same bytes, after a restart too.
            val ini2 = v.rekeyInit(d)
            val init2 = ini2.envelope()
            refuseDeposits = "unavailable"
            refuseStatus = 503
            runCatching { d.handle(v.msg(init2)) }
            refuseDeposits = null
            refuseStatus = 403
            assertEquals("two responders", 2, savedState(store).vault!!.awaiting.size)
            d.stop()
            val again = VaultDevice.load(config(store), secrets)!!
            again.handle(v.msg(init2))
            val second = nextDeposit().second
            again.handle(v.msg(init2))
            noHandshakeAnswer(v.keyring.current()!!)
            assertEquals("still two responders", 2, savedState(store).vault!!.awaiting.size)
            // It is the answer to init2: its hs.fin completes that rekey.
            val res = ini2.handleResp(second, again.relayAddr.pk(), deviceNow())
            again.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
            again.handle(v.msg(init2)) // once the rekey is done: no answer at all
            noHandshakeAnswer(res.epoch, v.keyring.current()!!)
        }
    }

    /**
     * A re-sent `hs.resp` refused for good says nothing of the first attempt, which may
     * be at the vault: the responder and the mark stay, the re-sending stops, and no second, different `hs.resp` follows.
     */
    @Test
    fun aRefusedResendOfAnUnknownRespMakesNoSecondAnswer() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val init = v.rekeyInit(d).envelope()
            refuseDeposits = "unavailable"
            refuseStatus = 503
            runCatching { d.handle(v.msg(init)) } // the outcome unknown (the relay may have stored it)
            refuseDeposits = RelayException.TOKEN_REVOKED
            refuseStatus = 403
            runCatching { d.handle(v.msg(init)) } // the re-send refused for good
            refuseDeposits = null
            d.handle(v.msg(init))
            noHandshakeAnswer(v.keyring.current()!!)
            assertEquals("one responder, kept for the first attempt's hs.fin", 1, savedState(store).vault!!.awaiting.size)
        }
    }

    /**
     * The device's own re-send is a re-send (`first = false`): a 503 on the
     * first deposit, `token_revoked` on the collection start's re-send, then the vault's re-deposit of the same `hs.init`:
     * no `hs.resp`, and the responder kept for the first attempt's `hs.fin`.
     */
    @Test
    fun aRefusedSelfResendMakesNoSecondAnswer() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val init = v.rekeyInit(d).envelope()
            refuseDeposits = "unavailable"
            refuseStatus = 503
            runCatching { d.handle(v.msg(init)) }
            refuseDeposits = RelayException.TOKEN_REVOKED
            refuseStatus = 403
            d.tickConfirm() // the re-send, refused for good
            refuseDeposits = null
            d.handle(v.msg(init)) // the vault's re-deposit
            d.tickConfirm()
            noHandshakeAnswer(v.keyring.current()!!)
            assertEquals("one responder", 1, savedState(store).vault!!.awaiting.size)
        }
    }

    /** The device's own re-send waits for a save that holds the responder: none while the store fails. */
    @Test
    fun theSelfResendWaitsForASave() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            val init = v.rekeyInit(d).envelope()
            store.fail = true
            runCatching { d.handle(v.msg(init)) }
            runCatching { d.tickConfirm() }
            assertNull("no hs.resp while no save holds its responder", deposits.poll(500, TimeUnit.MILLISECONDS))
        }
    }

    /** The device's own re-send also goes after a handled message, not only at a collection start. */
    @Test
    fun theSelfResendGoesAfterAHandledMessage() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val ini = v.rekeyInit(d)
            refuseDeposits = "unavailable"
            refuseStatus = 503
            runCatching { d.handle(v.msg(ini.envelope())) }
            refuseDeposits = null
            refuseStatus = 403
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m1","direction":"in","text":"hi","sent_at":"x"}"""))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * (RELAY-PROTOCOL §7.1, VAULT-MESSAGING 0.88.8 §8.6) After a `quota_exceeded` the device's own re-send
     * waits (1 minute first), so it is not sent again unchanged at every message; after the wait it goes.
     */
    @Test
    fun theSelfResendWaitsAfterAQuotaRefusal() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val ini = v.rekeyInit(d)
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            runCatching { d.handle(v.msg(ini.envelope())) }
            refuseDeposits = null
            refuseStatus = 403
            d.tickConfirm()
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m1","direction":"in","text":"hi","sent_at":"x"}"""))
            noHandshakeAnswer(v.keyring.current()!!) // nothing deposited during the wait but session messages
            elapsed += 61_000
            d.tickConfirm()
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * The device's own re-send of an `hs.resp` is not held by a shut send gate (owner decision 2026-11-12, a: holding it would
     * hold the vault's rekey until the handshake expires): at a collection start and after a handled message alike.
     */
    @Test
    fun theSelfResendGoesWhileTheGateIsShut() = runBlocking<Unit> {
        withTimeout(30_000) {
            for (afterMessage in listOf(false, true)) {
                val (d, v) = pairedDevice(this)
                val ini = v.rekeyInit(d)
                refuseDeposits = "unavailable"
                refuseStatus = 503
                runCatching { d.handle(v.msg(ini.envelope())) }
                refuseDeposits = null
                refuseStatus = 403
                d.sendGate = VaultDevice.SendGate { false }
                if (afterMessage) {
                    d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m1","direction":"in","text":"hi","sent_at":"x"}"""))
                } else {
                    d.tickConfirm()
                }
                val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
                d.handle(v.msg(res.fin))
                assertArrayEquals("the epoch is active", res.epoch.id, d.currentEpochId)
                d.stop()
            }
        }
    }

    /**
     * An `hs.init` the vault deposits again while its `hs.resp` waits after a `quota_exceeded` sends nothing at once: the
     * wait's end sends the same bytes.
     */
    @Test
    fun aRedepositedInitDuringTheQuotaWaitSendsNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val ini = v.rekeyInit(d)
            val init = ini.envelope()
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            runCatching { d.handle(v.msg(init)) }
            refuseDeposits = null
            refuseStatus = 403
            d.handle(v.msg(init)) // the vault's re-deposit: a new msg_id, the same bytes
            noHandshakeAnswer(v.keyring.current()!!) // nothing deposited during the wait but session messages
            elapsed += 61_000
            d.tickConfirm()
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * A responder restored with its `hs.resp` kept may have had that `hs.resp` reach the relay before the restart (a stop
     * after the deposit, its answer lost): a refusal for good of the re-send then keeps the responder and its mark, and the
     * vault's re-deposit of the `hs.init` gets no second, different `hs.resp`.
     */
    @Test
    fun aRestoredRespRefusedAtItsResendMakesNoSecondAnswer() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val init = v.rekeyInit(d).envelope()
            refuseDeposits = RelayException.QUOTA_EXCEEDED // nothing stored, in this process; its bytes kept
            refuseStatus = 429
            runCatching { d.handle(v.msg(init)) }
            d.stop()
            val again = VaultDevice.load(config(store), secrets)!!
            refuseDeposits = RelayException.TOKEN_REVOKED
            refuseStatus = 403
            again.tickConfirm() // the re-send after the restart, refused for good
            refuseDeposits = null
            again.handle(v.msg(init)) // the vault's re-deposit
            noHandshakeAnswer(v.keyring.current()!!)
            assertEquals("one responder, kept", 1, savedState(store).vault!!.awaiting.size)
        }
    }

    /**
     * An `hs.resp` refused for its quota (nothing stored), then refused for good at its re-send: no copy can have reached the
     * relay, so the responder and its mark end, and the vault's re-deposit of the `hs.init` is answered afresh, once.
     */
    @Test
    fun aRefusedResendAfterAQuotaRefusalIsAnsweredAfresh() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val ini = v.rekeyInit(d)
            val init = ini.envelope()
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            runCatching { d.handle(v.msg(init)) }
            refuseDeposits = RelayException.TOKEN_REVOKED
            refuseStatus = 403
            elapsed += 61_000
            d.tickConfirm() // the re-send, refused for good
            refuseDeposits = null
            assertTrue("the responder ended", savedState(store).vault!!.awaiting.isEmpty())
            d.handle(v.msg(init)) // the vault's re-deposit
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * (VAULT-MESSAGING §8.6) Any deposit the relay accepts to the vault's mailbox ends an `hs.resp`'s quota wait: the next
     * collection start sends it, with no time passed.
     */
    @Test
    fun anAcceptedDepositEndsTheRespsQuotaWait() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val ini = v.rekeyInit(d)
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            runCatching { d.handle(v.msg(ini.envelope())) }
            refuseDeposits = null
            refuseStatus = 403
            d.sendOnce("presence.ping") // accepted by the relay
            assertEquals("presence.ping", v.open(nextDeposit().second).type)
            d.tickConfirm()
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * An `hs.resp`'s quota wait is announced as a mailbox's backoff is ([VaultDevice.quotaBackoffSet]), and the owner's flush
     * at its end sends it.
     */
    @Test
    fun theRespsQuotaWaitIsAnnouncedAndItsFlushSendsIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val seen = java.util.concurrent.CopyOnWriteArrayList<Long>()
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { d.quotaBackoffSet.collect { seen += it.ms } }
            val ini = v.rekeyInit(d)
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            runCatching { d.handle(v.msg(ini.envelope())) }
            refuseDeposits = null
            refuseStatus = 403
            assertTrue("announced", 60_000L in seen)
            elapsed += 61_000
            d.flushOutbox()
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
            watcher.cancel()
        }
    }

    /**
     * With the relay answering 5xx, the first re-send goes at once, and from the second attempt with no answer it waits:
     * not one deposit per handled message.
     */
    @Test
    fun repeatedUnansweredResendsWait() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val ini = v.rekeyInit(d)
            refuseDeposits = "unavailable"
            refuseStatus = 503
            runCatching { d.handle(v.msg(ini.envelope())) } // the first attempt: no answer
            d.tickConfirm() // the second, at once: no answer, a wait starts
            val tried = refusedBodies.size
            d.tickConfirm()
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m1","direction":"in","text":"hi","sent_at":"x"}"""))
            assertEquals("nothing tried during the wait", tried, refusedBodies.size)
            refuseDeposits = null
            refuseStatus = 403
            elapsed += 61_000
            d.tickConfirm()
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * (VAULT-MESSAGING §8.6) An `hs.resp` refused `quota: token` is not sent again under that token, however long: it goes
     * under the vault's next standing token.
     */
    @Test
    fun aRespRefusedForItsTokensQuotaWaitsForANewToken() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val spent = d.vaultToken!!
            val ini = v.rekeyInit(d)
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_TOKEN
            runCatching { d.handle(v.msg(ini.envelope())) }
            val tried = refusedBodies.size
            elapsed += 3_700_000
            d.tickConfirm()
            d.flushOutbox()
            assertEquals("never again under the spent token", tried, refusedBodies.size)
            refuseDeposits = null
            refuseStatus = 403
            refuseQuota = null
            Thread.sleep(1_100) // a later exp than the held token's (whole seconds)
            val fresh = v.tokenFor(d)
            d.handle(v.seal("relay.token.issued", """{"kind":"standing","token":"$fresh"}"""))
            assertNotEquals(spent, d.vaultToken)
            val res = generateSequence { deposits.poll(2, TimeUnit.SECONDS)?.second }
                .firstNotNullOfOrNull { raw -> runCatching { ini.handleResp(raw, d.relayAddr.pk(), deviceNow()) }.getOrNull() }
            assertNotNull("the hs.resp went under the new token", res)
            d.handle(v.msg(res!!.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * An `hs.resp` deposit cancelled while in flight (a stop) may have reached the relay: a later refusal for good of its
     * re-send keeps the responder and its mark, and the vault's re-deposit of the `hs.init` gets no second, different
     * `hs.resp`.
     */
    @Test
    fun aCancelledRespDepositCountsAsPossiblyArrived() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val init = v.rekeyInit(d).envelope()
            val gate = java.util.concurrent.CountDownLatch(1)
            depositGate = gate
            val before = depositsStarted.get()
            val handling = launch(Dispatchers.IO) { runCatching { d.handle(v.msg(init)) } }
            while (depositsStarted.get() == before) kotlinx.coroutines.delay(10)
            handling.cancel() // the request is at the relay; its answer never comes back
            handling.join()
            depositGate = null
            gate.countDown() // the relay stores it
            nextDeposit()
            refuseDeposits = RelayException.TOKEN_REVOKED
            refuseStatus = 403
            d.tickConfirm() // the re-send, refused for good
            refuseDeposits = null
            d.handle(v.msg(init)) // the vault's re-deposit
            noHandshakeAnswer(v.keyring.current()!!)
            assertEquals("one responder, kept", 1, savedState(store).vault!!.awaiting.size)
        }
    }

    /**
     * A flush sends only the `hs.resp`s whose wait has ended: one whose attempt just went unanswered goes again at the next
     * collection start or handled message, not a second time at once in the same start's flush.
     */
    @Test
    fun aFlushSendsOnlyTheRespsThatWaited() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            refuseDeposits = "unavailable"
            refuseStatus = 503
            runCatching { d.handle(v.msg(v.rekeyInit(d).envelope())) } // no answer
            val tried = refusedBodies.size
            d.flushOutbox()
            assertEquals("not tried again by the flush", tried, refusedBodies.size)
            refuseDeposits = null
            refuseStatus = 403
        }
    }

    /**
     * An `hs.resp`'s wait and a mailbox's longer quota backoff overlap: the owner keeps one flush, so the soonest end is
     * announced, and the flush at it announces what is left of the mailbox's backoff, so the held `call.end` still gets a
     * flush at its end.
     */
    @Test
    fun overlappingWaitsEachGetAFlush() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val seen = java.util.concurrent.CopyOnWriteArrayList<Long>()
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { d.quotaBackoffSet.collect { seen += it.ms } }
            val min = VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_MAILBOX
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }.isFailure)
            elapsed += min
            d.flushOutbox() // refused again: the mailbox waits 2 minutes
            runCatching { d.handle(v.msg(v.rekeyInit(d).envelope())) } // the hs.resp waits 1 minute
            assertEquals("the soonest end, each time", listOf(min, min * 2, min), seen.toList())
            elapsed += min + 1_000
            refuseDeposits = RelayException.TOKEN_REVOKED
            refuseStatus = 403
            refuseQuota = null
            d.flushOutbox() // the hs.resp's wait ended: tried, refused for good (no new wait); the mailbox's backoff still runs
            assertEquals("what is left of the mailbox's backoff", min - 1_000, seen.last())
            watcher.cancel()
            refuseDeposits = null
            refuseQuota = null
            refuseStatus = 403
            d.stop()
        }
    }

    /**
     * A stop and a start while an `hs.resp` waits: the collection start announces what is left of its wait again, so the
     * owner's flush at its end, under the new stop count, sends it.
     */
    @Test
    fun aRestartDuringARespWaitAnnouncesItAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val seen = java.util.concurrent.CopyOnWriteArrayList<Long>()
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { d.quotaBackoffSet.collect { seen += it.ms } }
            val ini = v.rekeyInit(d)
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            runCatching { d.handle(v.msg(ini.envelope())) }
            refuseDeposits = null
            refuseStatus = 403
            val min = VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            elapsed += min / 3
            d.stop()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            withTimeout(5_000) { while (seen.last() != min - min / 3) kotlinx.coroutines.delay(20) }
            elapsed += min
            d.flushOutbox(d.stopCount)
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
            scope.cancel()
            watcher.cancel()
            d.stop()
        }
    }

    /** An `hs.resp` refused for good never reached the vault: a redelivered `hs.init` is answered afresh, once. */
    @Test
    fun aRefusedRekeyRespIsAnsweredAfresh() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val ini = v.rekeyInit(d)
            val init = ini.envelope()
            refuseDeposits = RelayException.TOKEN_REVOKED
            runCatching { d.handle(v.msg(init)) }
            refuseDeposits = null
            d.handle(v.msg(init))
            val resp = nextDeposit().second
            assertEquals("one responder", 1, savedState(store).vault!!.awaiting.size)
            val res = ini.handleResp(resp, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * The device re-sends an `hs.resp` whose deposit may not have
     * arrived by itself, as an outbox does: one attempt, refused 503, makes exactly one request; the collection start then
     * deposits the same bytes, once; and after a restart the relay's redelivery of the same msg_id (dropped by `seen`) needs
     * nothing: the collection start sends it.
     */
    @Test
    fun anUnsentRespIsDepositedAgainByTheDeviceItself() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val ini = v.rekeyInit(d)
            val msg = v.msg(ini.envelope())
            refuseDeposits = "unavailable"
            refuseStatus = 503
            val before = refused.get()
            runCatching { d.handle(msg) }
            assertEquals("one attempt: not sent again by the client after a 5xx", 1, refused.get() - before)
            refuseDeposits = null
            refuseStatus = 403
            d.stop() // a crash after the save, before the deposit got through
            val again = VaultDevice.load(config(store), secrets)!!
            again.handle(msg) // the relay's redelivery: the same msg_id, dropped by `seen`
            noHandshakeAnswer(v.keyring.current()!!)
            again.tickConfirm() // a collection start: the kept hs.resp goes out by itself
            val resp = nextDeposit().second
            again.tickConfirm()
            noHandshakeAnswer(v.keyring.current()!!) // one hs.resp in all
            val res = ini.handleResp(resp, again.relayAddr.pk(), deviceNow())
            again.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /**
     * (§8.3) A redelivered `hs.init` whose responder no save holds (the store failing) sends
     * nothing: its `hs.resp` goes only once a save has written the responder.
     */
    @Test
    fun aRedeliveredRekeyInitSendsNothingBeforeASaveHoldsIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            val ini = v.rekeyInit(d)
            val init = ini.envelope()
            store.fail = true
            runCatching { d.handle(v.msg(init)) }
            runCatching { d.handle(v.msg(init)) }
            assertNull("no hs.resp while no save holds its responder", deposits.poll(500, TimeUnit.MILLISECONDS))
            store.fail = false
            d.handle(v.msg(init))
            val resp = nextDeposit().second
            val res = ini.handleResp(resp, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
        }
    }

    /** No handshake answer (a sealed `hs.resp`, which opens under no session epoch) among the deposits of the next 500 ms. */
    private fun noHandshakeAnswer(vararg epochs: com.vettid.core.crypto.session.Epoch) {
        while (true) {
            val raw = deposits.poll(500, TimeUnit.MILLISECONDS)?.second ?: return
            val session = epochs.any { e -> runCatching { e.open(Envelope.parse(raw)) }.isSuccess }
            assertTrue("no hs.resp", session)
        }
    }

    /** A collection that ended starts again with [VaultDevice.ensureCollecting]; never after stop(). */
    @Test
    fun anEndedCollectionStartsAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            refuseCollect = RelayException.SIGNATURE_INVALID
            d.start(scope).join()
            assertEquals(RelayException.SIGNATURE_INVALID, d.collectionEnded.value)
            assertTrue(!d.collecting)
            refuseCollect = null
            serveMailbox = true
            val m = v.seal("message.new", """{"connection_id":"c1","message_id":"m3","direction":"in","text":"after","sent_at":"x"}""")
            queued.add(m)
            assertTrue(d.ensureCollecting())
            assertTrue(d.collecting)
            assertNull(d.collectionEnded.value)
            assertTrue(!d.ensureCollecting()) // already running
            assertEquals("after", VaultJson.str(d.awaitEvent("message.new", java.time.Duration.ofSeconds(10)).body, "text"))
            assertEquals(m.msgId, acked.poll(10, TimeUnit.SECONDS))
            d.stop()
            assertTrue(!d.ensureCollecting())
            serveMailbox = false
            scope.cancel()
        }
    }

    @Test
    fun stateSurvivesARestart() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            d.stop()
            val again = VaultDevice.load(config(store), secrets)!!
            assertEquals("dev-1", again.deviceId)
            assertEquals(v.vaultId, again.vaultId)
            // The restored keyring still talks to the vault.
            val r = async(Dispatchers.IO) { again.op("vault.status") }
            val req = v.open(nextDeposit().second)
            again.handle(v.seal("vault.status", "{}", re = req.id, status = Inner.STATUS_OK))
            r.await()
            assertNull(VaultDevice.load(config(InMemoryDeviceStateStore()), secrets))
        }
    }

    /** Sends one credential operation and returns its opened sealed payload; the operation is then left unanswered. */
    private suspend fun CoroutineScope.sealedPayloadOf(
        d: VaultDevice,
        v: FakeVault,
        utkId: String,
        /** (0.47.0) A change or a renew asks `credential.version` first: answered with this version. */
        version: Long? = null,
        op: suspend () -> Unit,
    ): com.vettid.core.crypto.json.JsonObject {
        val utk = KemPrivateKey.generate()
        val job = async(Dispatchers.IO) { runCatching { op() } }
        if (version != null) answerVersion(d, v, version)
        val get = v.open(nextDeposit().second)
        assertEquals("credential.utk.get", get.type)
        val utkJson = """{"utk_id":"$utkId","ek":"${Base64s.encodeStd(utk.publicKey.bytes())}","expires_at":"2099-01-01T00:00:00.000Z"}"""
        d.handle(v.seal(get.type, """{"utks":[$utkJson]}""", re = get.id, status = Inner.STATUS_OK))
        val req = v.open(nextDeposit().second)
        val body = StrictJson.parseObject(req.body)
        val payload = com.vettid.core.crypto.credential.CredentialSeal.openPayload(utk, v.vaultId, utkId, req.type, req.id, body.base64("sealed"))
        // Answered (refused), so that the operation is settled (§11.14.9) and the next one may be sent.
        d.handle(v.error(req.id, req.type, "bad_request"))
        job.await()
        return StrictJson.parseObject(payload)
    }

    /**
     * Release R (VAULT-MESSAGING 0.33.0 §11.14.7, §11.14.9): `credential.create` and `credential.password.change` carry
     * the PIN when given, and passwords are normalized to NFC only for a vault of release R; a vault before it gets
     * every password exactly as typed.
     */
    /**
     * The end-of-keep check (release R): device.list over the session is accepted only as the answer to this request.
     * An earlier answer delivered again (a host replaying it) is not taken for a new request, which then gets no answer.
     */
    @Test
    fun aReplayedAnswerIsNotTakenForANewRequest() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            val first = async(Dispatchers.IO) { api.deviceList() }
            val r1 = v.open(nextDeposit().second)
            assertEquals("device.list", r1.type)
            val answer = v.seal("device.list", """{"devices":[{"id":"dev-1","kind":"app","name":"phone"}]}""", re = r1.id, status = Inner.STATUS_OK)
            d.handle(answer)
            val listed = first.await()["devices"] as kotlinx.serialization.json.JsonArray
            assertEquals("dev-1", ((listed[0] as kotlinx.serialization.json.JsonObject)["id"] as JsonPrimitive).content)
            // A new request, answered only by the old answer again: no answer.
            val second = async(Dispatchers.IO) { runCatching { api.deviceList() } }
            val r2 = v.open(nextDeposit().second)
            assertTrue(r2.id != r1.id)
            runCatching { d.handle(answer) } // dropped however the device treats a duplicate
            val out = second.await()
            assertTrue(out.isFailure)
            assertTrue(out.exceptionOrNull() is VaultStateException)
        }
    }

    /**
     * ANDROID-PLAN 0.1.53 AA1 (VAULT-MESSAGING §10.3, §10.11): ending a device's access, removing it and the grant list
     * (for an agent's grants, and without `agent_id` for the paused agents) carry the members the vault reads.
     */
    @Test
    fun devicesAndAgentsRequestsCarryTheirMembers() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            suspend fun request(type: String, send: suspend () -> Unit): com.vettid.core.crypto.json.JsonObject {
                val job = async(Dispatchers.IO) { send() }
                val r = v.open(nextDeposit().second)
                assertEquals(type, r.type)
                d.handle(v.seal(type, if (type == "leash.grant.list") """{"grants":[],"suspended":[]}""" else "{}", re = r.id, status = Inner.STATUS_OK))
                job.await()
                return StrictJson.parseObject(r.body)
            }
            assertEquals("a1", request("device.session.end") { api.deviceSessionEnd("a1") }.string("device_id"))
            assertEquals("d1", request("device.unlink") { api.deviceUnlink("d1") }.string("device_id"))
            assertEquals("a2", request("leash.grant.list") { api.leashGrantList("a2") }.string("agent_id"))
            val all = request("leash.grant.list") { api.leashGrantList() }
            assertFalse("no agent_id asks for every agent", all.has("agent_id"))
        }
    }

    /**
     * ANDROID-PLAN 0.1.116 §4 AA3 (VAULT-MESSAGING §10.11): revoking a grant and resuming an agent carry exactly their one
     * member; `leash.grant.issue` carries the members it was given and no others (no `grant_id` for a new grant, no
     * `version`, no limits for an `ask` grant).
     */
    @Test
    fun permissionRequestsCarryExactlyTheirMembers() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            suspend fun body(type: String, answer: String = "{}", send: suspend () -> Unit): kotlinx.serialization.json.JsonObject {
                val job = async(Dispatchers.IO) { send() }
                val r = v.open(nextDeposit().second)
                assertEquals(type, r.type)
                d.handle(v.seal(type, answer, re = r.id, status = Inner.STATUS_OK))
                job.await()
                return kotlinx.serialization.json.Json.parseToJsonElement(String(r.body)) as kotlinx.serialization.json.JsonObject
            }
            fun obj(s: String) = kotlinx.serialization.json.Json.parseToJsonElement(s) as kotlinx.serialization.json.JsonObject
            assertEquals(obj("""{"grant_id":"g1"}"""), body("leash.grant.revoke") { api.leashGrantRevoke("g1") })
            assertEquals(obj("""{"agent_id":"a1"}"""), body("leash.agent.resume") { api.leashAgentResume("a1") })
            assertEquals(
                obj("""{"agent_id":"a1","scope":"message.list"}"""),
                body("leash.grant.issue") { api.leashGrantIssue(LeashGrantRequest("a1", "message.list")) },
            )
            val full = LeashGrantRequest(
                "a1", "message.send", grantId = "g1", version = 3, approval = "auto", connections = listOf("c1", "c2"),
                perHour = 60, perDay = 1_000, expiresAt = "2026-12-03T10:00:00Z", statusTtl = 900,
            )
            assertEquals(
                obj(
                    """{"agent_id":"a1","grant_id":"g1","version":3,"scope":"message.send","approval":"auto","connections":["c1","c2"],""" +
                        """"per_hour":60,"per_day":1000,"expires_at":"2026-12-03T10:00:00Z","status_ttl":900}""",
                ),
                body("leash.grant.issue", """{"grant_id":"g1"}""") { api.leashGrantIssue(full) },
            )
            assertEquals("LeashGrantRequest", full.toString())
        }
    }

    /**
     * "Pair a desktop" (owner decision 2026-11-05; VAULT-MESSAGING §10.3): `device.pair.create` carries exactly the role, and
     * `device.pair.approve` carries the pairing and the first session, never `grants`.
     */
    @Test
    fun pairingRequestsCarryTheRoleAndNoGrants() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            suspend fun body(type: String, send: suspend () -> Unit): kotlinx.serialization.json.JsonObject {
                val job = async(Dispatchers.IO) { send() }
                val r = v.open(nextDeposit().second)
                assertEquals(type, r.type)
                d.handle(v.seal(type, "{}", re = r.id, status = Inner.STATUS_OK))
                job.await()
                return kotlinx.serialization.json.Json.parseToJsonElement(String(r.body)) as kotlinx.serialization.json.JsonObject
            }
            fun obj(s: String) = kotlinx.serialization.json.Json.parseToJsonElement(s) as kotlinx.serialization.json.JsonObject
            assertEquals(obj("""{"role":"desktop"}"""), body("device.pair.create") { api.devicePairCreate("desktop") })
            assertEquals(obj("""{"role":"agent"}"""), body("device.pair.create") { api.devicePairCreate("agent") })
            // (0.94.0 §6.7.2) The short code: form "code"; without it no form (the vault's "link").
            assertEquals(obj("""{"role":"agent","form":"code"}"""), body("device.pair.create") { api.devicePairCreate("agent", code = true) })
            assertEquals(obj("""{"role":"desktop","form":"code"}"""), body("device.pair.create") { api.devicePairCreate("desktop", code = true) })
            assertEquals(
                obj("""{"pairing_id":"p1","session_seconds":3600}"""),
                body("device.pair.approve") { api.devicePairApprove("p1", 3600) },
            )
            assertEquals(obj("""{"pairing_id":"p1"}"""), body("device.pair.approve") { api.devicePairApprove("p1", null) })
            // Only an agent or a desktop; an app is a transfer (§6.7.1) and never created here.
            assertThrows(IllegalArgumentException::class.java) { runBlocking { api.devicePairCreate("app") } }
        }
    }

    /** Release R: a recovery is finished only on a paired phone (after its credential.get), never before. */
    @Test
    fun aRecoveryIsFinishedOnlyOnAPairedPhone() = runBlocking<Unit> {
        val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
        assertFalse(d.recoveryOpenedNotFinished)
        assertThrows(VaultStateException::class.java) { runBlocking { d.finishRecoveryOpen() } }
    }

    @Test
    fun releaseRCredentialPayloadsCarryThePinAndNormalizeOnlyForReleaseR() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val nfd = "Cafe\u0301 au lait now"
            val nfc = "Caf\u00e9 au lait now"
            assertTrue(nfd != nfc)
            // Before release R: as typed, and no PIN.
            val before = VaultApi(d)
            val p0 = sealedPayloadOf(d, v, "00112233445566a1") { before.credentialCreate(nfd) }
            assertEquals(nfd, p0.string("password"))
            assertFalse(p0.has("pin"))
            // Release R: the PIN, and NFC.
            val r = VaultApi(d) { true }
            val p1 = sealedPayloadOf(d, v, "00112233445566a2") { r.credentialCreate(nfd, "975310") }
            assertEquals(nfc, p1.string("password"))
            assertEquals("975310", p1.string("pin"))
            d.keepCredential("QkxPQg==", 3)
            val p2 = sealedPayloadOf(d, v, "00112233445566a3", version = 3) { before.credentialChangePassword(nfd, nfd + "!") }
            assertEquals(nfd, p2.string("password"))
            assertEquals("$nfd!", p2.string("new_password"))
            assertFalse(p2.has("pin"))
            val p3 = sealedPayloadOf(d, v, "00112233445566a4", version = 3) { r.credentialChangePassword(nfd, nfd + "!", "975310") }
            assertEquals(nfc, p3.string("password"))
            assertEquals("$nfc!", p3.string("new_password"))
            assertEquals("975310", p3.string("pin"))
        }
    }

    @Test
    fun credentialOperationsSealToUtksAndKeepTheBlob() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            val utk = KemPrivateKey.generate()
            val create = async(Dispatchers.IO) { api.credentialCreate("password one") }
            // The pool is empty: credential.utk.get first.
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            val utkJson = """{"utk_id":"00112233445566aa","ek":"${Base64s.encodeStd(utk.publicKey.bytes())}","expires_at":"2099-01-01T00:00:00.000Z"}"""
            d.handle(v.seal(get.type, """{"utks":[$utkJson]}""", re = get.id, status = Inner.STATUS_OK))
            val cr = v.open(nextDeposit().second)
            assertEquals("credential.create", cr.type)
            val body = StrictJson.parseObject(cr.body)
            assertEquals("00112233445566aa", body.string("utk_id"))
            val payload = com.vettid.core.crypto.credential.CredentialSeal.openPayload(utk, v.vaultId, "00112233445566aa", cr.type, cr.id, body.base64("sealed"))
            assertEquals("password one", StrictJson.parseObject(payload).string("password"))
            d.handle(v.seal(cr.type, """{"credential":"QkxPQg==","version":1,"key":"k","utks":[]}""", re = cr.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            assertEquals(1, StrictJson.parseObject(ack.body).uint("version", 0, 10))
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            create.await()
            assertEquals(1L, d.credentialVersion)
            assertEquals(0, d.utkCount)
        }
    }

    /**
     * The daily owner check (VAULT-MESSAGING 0.13.0 §3.6.1): one `vault.owner_check` with the blob, the PIN, the
     * password and a hold change sealed together to one UTK; the new blob is kept and acked. A request answered
     * `owner_check_required` is signalled (§3.6.3); `vault.status` reports the check and `vault.held` its counts.
     */
    @Test
    fun ownerCheckSealsPinPasswordAndHoldTogether() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            val utk = KemPrivateKey.generate()
            d.keepCredential("QkxPQg==", 3)
            val check = async(Dispatchers.IO) { api.ownerCheck("975310", "password one", hold = false, holdOffUntil = "2026-10-09T12:00:00Z") }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            val utkJson = """{"utk_id":"00112233445566bb","ek":"${Base64s.encodeStd(utk.publicKey.bytes())}","expires_at":"2099-01-01T00:00:00.000Z"}"""
            d.handle(v.seal(get.type, """{"utks":[$utkJson]}""", re = get.id, status = Inner.STATUS_OK))
            val oc = v.open(nextDeposit().second)
            assertEquals(VaultApi.TYPE_OWNER_CHECK, oc.type)
            val body = StrictJson.parseObject(oc.body)
            assertEquals("QkxPQg==", body.string("credential"))
            assertEquals("00112233445566bb", body.string("utk_id"))
            val payload = StrictJson.parseObject(
                com.vettid.core.crypto.credential.CredentialSeal.openPayload(utk, v.vaultId, "00112233445566bb", oc.type, oc.id, body.base64("sealed")),
            )
            assertEquals("975310", payload.string("pin"))
            assertEquals("password one", payload.string("password"))
            assertEquals(false, payload.bool("hold"))
            assertEquals("2026-10-09T12:00:00Z", payload.string("hold_off_until"))
            d.handle(
                v.seal(
                    oc.type,
                    """{"credential":"TkVX","version":4,"utks":[],"deadline":"2026-10-07T12:00:00.000Z","interval_seconds":86400,"hold":false,"hold_off_until":"2026-10-09T12:00:00Z"}""",
                    re = oc.id, status = Inner.STATUS_OK,
                ),
            )
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            val passed = check.await()
            assertEquals("2026-10-07T12:00:00.000Z", passed.deadline)
            assertEquals(false, passed.hold)
            assertEquals(4L, d.credentialVersion)
            assertEquals("TkVX", d.credentialBlob())

            // Held: a refused request is signalled, with its type.
            // Subscribed before the refusal arrives (a SharedFlow without replay).
            val signal = async(Dispatchers.Unconfined, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000) { d.ownerCheckRequired.first() }
            }
            val refused = async(Dispatchers.IO) { runCatching { api.messageSend("c1", "draft") } }
            val ms = v.open(nextDeposit().second)
            d.handle(
                v.msg(
                    v.keyring.current()!!.seal(
                        Inner(id = Ulid.new(), type = ms.type, ts = Instant.now(), re = ms.id, status = Inner.STATUS_ERROR,
                            error = com.vettid.core.crypto.envelope.InnerError("owner_check_required")),
                    ),
                ),
            )
            assertEquals("owner_check_required", (refused.await().exceptionOrNull() as VaultOpException).code)
            assertEquals("message.send", signal.await().type)

            val status = async(Dispatchers.IO) { api.status() }
            val sr = v.open(nextDeposit().second)
            d.handle(
                v.seal(
                    "vault.status",
                    """{"vault_id":"${v.vaultId}","state_seq":9,"owner_check":{"state":"held","deadline":"2026-10-07T12:00:00.000Z","interval_seconds":3600,"failures":2,"hold":true}}""",
                    re = sr.id, status = Inner.STATUS_OK,
                ),
            )
            val oc2 = status.await().ownerCheck!!
            assertEquals("held", oc2.state)
            assertEquals(2, oc2.failures)
            assertEquals(3600L, oc2.intervalSeconds)
            assertNull(oc2.holdOffUntil)

            val held = async(Dispatchers.Unconfined, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000) { api.held.first() }
            }
            d.handle(v.seal("vault.held", """{"deadline":"2026-10-07T12:00:00.000Z","waiting":{"messages":3,"requests":1,"calls":0,"other":2}}"""))
            assertEquals(HeldCounts(3, 1, 0, 2), held.await().waiting)
        }
    }

    /** A test attester that records the challenge (the dev stack's TEST attester checks it for real). */
    private class RecordingAttester : com.vettid.core.altchan.Attester {
        val pair: java.security.KeyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        var challenge: ByteArray? = null

        override fun attest(challenge: ByteArray): com.vettid.core.crypto.altchan.DeviceAttest {
            this.challenge = challenge
            return com.vettid.core.crypto.altchan.DeviceAttest.android(listOf(pair.public.encoded))
        }

        override fun assert(message: ByteArray): com.vettid.core.crypto.altchan.DeviceAssertion = error("not used")
    }

    /** The old app's transfer QR (§6.7.1): a claim with an app bundle on the vault's relay. */
    private fun transferLink(
        v: FakeVault,
        inviteId: String,
        kind: InviteKind = InviteKind.APP,
        exp: Instant = Instant.now().plusSeconds(600),
        timeScale: Long? = null,
    ): String {
        val e = exp.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val tok = DepositTokens.mintOpen(v.relayKey, v.relayUrl, Instant.now(), java.time.Duration.ofMinutes(10))
        val (blob, kb, h) = InviteBundle.seal(InviteBundle(kind, inviteId, false, v.principal(), tok, e, timeScale = timeScale).marshal())
        val claimId = "abcdefghijklmnopqrstuvwxy" + "234567"[claims.size % 6]
        claims[claimId] = blob
        return InviteQr(kind, v.relayUrl, claimId, h, kb, e.epochSecond).link()
    }

    /** §6.7.1: the new app scans, sends the attested hs.init, shows the SAS after hs.fin, and is paired at the approval. */
    @Test
    fun directTransferToThisPhone() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            val inviteId = Ulid.new()
            val att = RecordingAttester()
            d.startTransfer(transferLink(v, inviteId), att)
            val (mbx, init) = nextDeposit()
            assertEquals(v.mailbox, mbx)
            val p = PendingInit.open(init, { k -> if (k == v.kem.publicKey.kid) v.kem else null }, Instant.now())
            assertEquals(Purpose.APP, p.body.purpose)
            assertEquals(inviteId, p.body.ctx)
            assertEquals("phone", StrictJson.parseObject(p.body.profile!!).string("name"))
            // §6.7: the attestation is over the challenge with the hs.init id, an empty vault id and its ts.
            assertNotNull(p.body.deviceAttest)
            val ts = com.vettid.core.crypto.envelope.Timestamps.formatMillis(p.inner.ts)
            org.junit.Assert.assertArrayEquals(com.vettid.core.crypto.altchan.AltChannel.devattChallenge(p.inner.id, "", ts), att.challenge)
            assertNull(d.pairingSas.value)
            val (r, env) = p.respond(ResponderConfig(identity = v.ik, token = v.tokenFor(d), policy = Policy.VAULT_TO_DEVICE, collectSender = d.relayAddr.pk()))
            d.handle(v.msg(env))
            val fr = r.handleFin(nextDeposit().second, d.relayAddr.pk(), Instant.now())
            v.keyring.activate(fr.epoch, Instant.now())
            // Both sides show the same code.
            assertEquals(fr.sas, d.pairingSas.value)
            val paired = async(Dispatchers.IO) { d.awaitTransfer(java.time.Duration.ofSeconds(10)) }
            d.handle(v.seal("device.paired", """{"device_id":"dev-2","role":"app","vault_id":"${v.vaultId}","release":"${"a3".repeat(48)}","release_number":3,"token":"${v.tokenFor(d)}","transfer":true,"credential_version":5,"user_guid":"member-0017"}"""))
            // §6.7.1 (0.17.0): the member's user_guid, which this phone's unlocks need.
            assertEquals("member-0017", paired.await())
            assertEquals("dev-2", d.deviceId)
            assertEquals(v.vaultId, d.vaultId)
            assertTrue(d.paired.value)
            assertEquals(3, d.altState.releaseNumber)
        }
    }

    // --- A6 audit N1: a transfer to this phone resumes ---

    /** The new phone's hs.init answered and its hs.fin taken: the code is shown (the vault's side of §6.7.1 step 2). */
    private fun FakeVault.answerTransfer(d: VaultDevice): String {
        val p = PendingInit.open(nextDeposit().second, { k -> if (k == kem.publicKey.kid) kem else null }, Instant.now())
        val (r, env) = p.respond(ResponderConfig(identity = ik, token = tokenFor(d), policy = Policy.VAULT_TO_DEVICE, collectSender = d.relayAddr.pk()))
        runBlocking { d.handle(msg(env)) }
        val fr = r.handleFin(nextDeposit().second, d.relayAddr.pk(), Instant.now())
        keyring.activate(fr.epoch, Instant.now())
        return fr.sas!!
    }

    private fun FakeVault.transferPaired(d: VaultDevice) =
        seal("device.paired", """{"device_id":"dev-2","role":"app","vault_id":"$vaultId","release":"${"a3".repeat(48)}","release_number":3,"token":"${tokenFor(d)}","transfer":true,"credential_version":5,"user_guid":"member-0017"}""")

    /**
     * (A6 audit N1) The process is killed after the code was shown; the old phone approves meanwhile. After the restart the
     * transfer is still pending with its code, and the device.paired that waited on the relay completes it in the message
     * handler, with no screen waiting; the member's user_guid is kept for the app until it has taken the credential over.
     */
    @Test
    fun aTransferKilledAfterTheCodeIsCompletedByALateDevicePaired() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val v = FakeVault()
            val d = VaultDevice.create(config(store), secrets)
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            assertNotNull("pending from its hs.init", d.transferInPending)
            assertNull("no code before hs.resp", d.transferInPending!!.sas)
            val sas = v.answerTransfer(d)
            d.stop() // killed here
            val again = VaultDevice.load(config(store), secrets)!!
            val t = again.transferInPending!!
            assertEquals("the code is shown again", sas, t.sas)
            assertFalse(t.paired)
            assertNull(again.deviceId)
            // Nobody waits: the handler applies it.
            again.handle(v.transferPaired(again))
            assertEquals("dev-2", again.deviceId)
            assertEquals(v.vaultId, again.vaultId)
            assertTrue(again.paired.value)
            assertEquals(3, again.altState.releaseNumber)
            assertTrue(again.transferInPending!!.paired)
            assertEquals("member-0017", again.transferInPending!!.userGuid)
            // Killed again before the credential was taken over: still pending, and the wait returns at once.
            again.stop()
            val third = VaultDevice.load(config(store), secrets)!!
            assertEquals("dev-2", third.deviceId)
            assertTrue(third.transferInPending!!.paired)
            assertEquals("member-0017", third.awaitTransfer(java.time.Duration.ofMillis(50)))
            // A cancel now drops nothing: the vault is this phone's.
            third.abandonTransfer()
            assertEquals("dev-2", third.deviceId)
            assertTrue(third.hasVault)
            third.finishTransferIn()
            assertNull(third.transferInPending)
            third.stop()
            assertNull(VaultDevice.load(config(store), secrets)!!.transferInPending)
        }
    }

    /**
     * (A6 audit N1, #187 recheck) The deadline while the collection runs and has leased the waiting device.paired (its
     * collect is out, the message not delivered yet): the deadline's own collect sees nothing, so it waits for that round,
     * and then the transfer is paired and nothing is dropped. The drop, asked after, keeps everything.
     */
    @Test
    fun theDeadlineWaitsForARoundThatLeasedTheDevicePaired() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            leaseGate = java.util.concurrent.CountDownLatch(1)
            queued.add(v.transferPaired(d))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            while (queued.isNotEmpty()) kotlinx.coroutines.delay(10) // leased by the collection's round
            val deadline = async(Dispatchers.IO) { kotlinx.coroutines.withTimeoutOrNull(10_000) { d.awaitCollectorRound(); d.collectOnce(); d.awaitCollectorRound() } }
            kotlinx.coroutines.delay(500)
            assertFalse("waits for the round that holds it", deadline.isCompleted)
            assertFalse(d.transferInPending!!.paired)
            leaseGate!!.countDown() // the round delivers it
            assertNotNull(deadline.await())
            assertTrue(d.transferInPending!!.paired)
            d.abandonTransfer() // the deadline's drop, asked after: refused for a paired device
            assertEquals("dev-2", d.deviceId)
            assertTrue(d.hasVault)
            assertTrue(d.transferInPending!!.paired)
            scope.cancel()
            leaseGate = null
            serveMailbox = false
        }
    }

    /**
     * (#187 recheck) The other order: the drop is asked while the collection's handler applies the device.paired. Both run
     * under the device's lock: whichever comes second sees the first. A paired transfer is never dropped; a dropped one
     * cannot be paired later (its keyring is gone), and the app offers a new code.
     */
    @Test
    fun aDropAndAPairingNeverMeetHalfWay() = runBlocking<Unit> {
        withTimeout(30_000) {
            repeat(2) { order ->
                val v = FakeVault()
                val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
                d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
                v.answerTransfer(d)
                val paired = v.transferPaired(d)
                if (order == 0) {
                    d.handle(paired)
                    takeFeatures(v) // the pairing's device.features (§10.2)
                    d.abandonTransfer()
                    assertTrue("paired first: kept", d.transferInPending!!.paired && d.hasVault && d.deviceId == "dev-2")
                } else {
                    d.abandonTransfer()
                    d.handle(paired)
                    assertNull("dropped first: nothing pairs it later", d.transferInPending)
                    assertNull(d.deviceId)
                    assertFalse(d.hasVault)
                }
            }
        }
    }

    /**
     * (A6 audit N1; VAULT-MESSAGING 0.56.2 §11.14.10 rule 5) The deadline's one collect (`wait=0`): a device.paired that
     * waits on the relay is applied by it; an empty mailbox brings nothing; a refused collect throws (and the caller drops).
     */
    @Test
    fun theDeadlinesCollectAppliesAWaitingDevicePaired() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            assertEquals("nothing waiting", 0, d.collectOnce())
            assertFalse(d.transferInPending!!.paired)
            refuseCollect = RelayException.TOKEN_REVOKED
            assertTrue(runCatching { d.collectOnce() }.isFailure)
            refuseCollect = null
            queued.add(v.transferPaired(d))
            assertEquals(1, d.collectOnce())
            assertTrue(d.transferInPending!!.paired)
            assertEquals("dev-2", d.deviceId)
            assertEquals("acked", 1, acked.size)
            serveMailbox = false
        }
    }

    /**
     * (#336 re-check, items 1 and 2) The settlement window's collect asks a small batch (a backlog on a slow link still
     * arrives within its bound), and each attempt ends at its wait + the transport bound, the body read included.
     */
    @Test
    fun theSettlementsCollectAsksASmallBatchWithinItsBound() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            collectQueries.clear()
            assertEquals(0, d.settleCollect(java.time.Duration.ZERO))
            assertTrue(collectQueries.toList().toString(), collectQueries.all { "max=${VaultDevice.SETTLE_COLLECT_MAX}" in it })
            assertEquals(32, VaultDevice.SETTLE_COLLECT_MAX)
            slowCollect = true
            val t0 = System.nanoTime()
            assertTrue(runCatching { d.settleCollect(java.time.Duration.ZERO, java.time.Duration.ofMillis(300)) }.isFailure)
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("ended after $ms ms", ms < 4_000)
            slowCollect = false
            serveMailbox = false
        }
    }

    /**
     * (GC #6847, #336's Opus L1) A first attempt that fails fast does not stretch the window's collect past its bound: the
     * retry (here a slow one) gets only what is left of the whole request's deadline.
     */
    @Test
    fun aFastFailingFirstAttemptDoesNotStretchTheSettlementsCollect() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            collectQueries.clear()
            failNextCollectFast.set(true)
            slowCollect = true // a second attempt waits 5 s: cut at what is left of the bound
            val bound = 4_500L // above the client's 3 s floor for a retry ([RelayClient.MIN_ATTEMPT_MS])
            val t0 = System.nanoTime()
            assertTrue(runCatching { d.settleCollect(java.time.Duration.ZERO, java.time.Duration.ofMillis(bound)) }.isFailure)
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("ended after $ms ms, within its bound of $bound", ms < bound + 1_500)
            assertEquals("the retry was made, cut to what was left", 2, collectQueries.size)
            slowCollect = false
        }
    }

    /**
     * (The review of 4de9019c, High 1) Two refusals at the window's final look (`wait=0`), within its bound, are the relay
     * client's to retry: the look still answers, so the window sees no refusal and drops nothing.
     */
    @Test
    fun twoRefusalsAtTheFinalLookWithinTheBoundStillAnswer() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            collectQueries.clear()
            refuseCollects.set(2) // a 429 and a 503
            assertEquals(0, d.settleCollect(java.time.Duration.ZERO, java.time.Duration.ofSeconds(10)))
            assertEquals("three attempts, the last answered", 3, collectQueries.size)
            serveMailbox = false
        }
    }

    /**
     * (GC #6847, #336's Opus L3; VAULT-MESSAGING §8.6, RELAY-PROTOCOL §7.1) `quota_exceeded` for the token: the entry is
     * never sent under that token again, nor is a later entry under it; once the vault gives a new standing token both go
     * under it. The device asks for no fresh token itself.
     */
    @Test
    fun aTokenQuotaWaitsForANewTokenAndIsNeverResentUnderTheSpentOne() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val spent = d.vaultToken!!
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_TOKEN
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }.isFailure)
            assertEquals(1, refused.get())
            assertEquals(spent, savedState(store).outbox.single().quotaToken)
            // A later entry under the spent token waits behind it, unsent; a flush sends nothing.
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c2") }) }.isFailure)
            d.flushOutbox()
            d.flushOutbox()
            assertEquals("never sent again under the spent token", 1, refused.get())
            assertEquals(listOf(spent, spent), savedState(store).outbox.map { it.quotaToken })
            assertNull("no refresh asked", deposits.poll(200, TimeUnit.MILLISECONDS))
            // (#345, item 2) Nothing goes under a token known to be spent, the device's own refresh included: it waits too.
            assertTrue(runCatching { d.send("relay.token.refresh") }.isFailure)
            assertEquals("the refresh was not sent under it", 1, refused.get())
            assertEquals(listOf(spent, spent, spent), savedState(store).outbox.map { it.quotaToken })
            // The vault's new standing token: both go, under it.
            refuseDeposits = null
            refuseQuota = null
            Thread.sleep(1_100) // a later exp than the held token's (whole seconds)
            val fresh = v.tokenFor(d)
            d.handle(v.seal("relay.token.issued", """{"kind":"standing","token":"$fresh"}"""))
            assertEquals(fresh, d.vaultToken)
            acceptedTokens.clear()
            // (Low 1) A new entry goes after the ones waiting before it, in order.
            d.send("call.end", buildJsonObject { put("call_id", "c3") })
            val sent = generateSequence { deposits.poll(2, TimeUnit.SECONDS)?.second }.take(4).map { v.open(it) }.toList()
            assertEquals(
                listOf("call.end" to """{"call_id":"c1"}""", "call.end" to """{"call_id":"c2"}""", "relay.token.refresh" to "{}", "call.end" to """{"call_id":"c3"}"""),
                sent.map { it.type to String(it.body) },
            )
            assertTrue(savedState(store).outbox.isEmpty())
            assertEquals(listOf(spent), refusedTokens.toList())
            assertEquals("all under the new token", listOf(fresh, fresh, fresh, fresh), acceptedTokens.toList())
            d.stop()
        }
    }

    /**
     * (#345's blind reviews, item 2) An entry is never re-addressed to a held token known to be spent: A, refused under the
     * first token, is re-addressed to the vault's next one and refused under it too; the refresh waiting on the first
     * token then waits on, and nothing more is deposited.
     */
    @Test
    fun nothingIsReAddressedToAHeldTokenKnownToBeSpent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val first = d.vaultToken!!
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_TOKEN
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "A") }) }.isFailure)
            assertTrue(runCatching { d.send("relay.token.refresh") }.isFailure)
            Thread.sleep(1_100)
            val second = v.tokenFor(d)
            d.handle(v.seal("relay.token.issued", """{"kind":"standing","token":"$second"}"""))
            d.flushOutbox()
            d.flushOutbox()
            assertEquals("A under each token once; the refresh under neither", listOf(first, second), refusedTokens.toList())
            assertEquals(listOf(second, first), savedState(store).outbox.map { it.quotaToken })
            d.stop()
        }
    }

    /**
     * (#345's blind reviews, item 1) While the mailbox waits, an earlier entry still in the outbox after its try holds a new
     * one for the next flush: B fails again (503) when C comes, so C is not even tried; then all go, B before C.
     */
    @Test
    fun aNewEntryWaitsWhileAnEarlierOneIsStillOut() = runBlocking<Unit> {
        withTimeout(60_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_MAILBOX
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "B") }) }.isFailure)
            elapsed += VaultDevice.QUOTA_BACKOFF_MIN.toMillis() // the backoff over: B may be tried again
            refuseDeposits = "unavailable"
            refuseStatus = 503
            refuseQuota = null
            refusedBodies.clear()
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "C") }) }.isFailure)
            val tried = refusedBodies.map { String(v.open(it).body) }.toSet()
            assertEquals("B tried, C held", setOf("""{"call_id":"B"}"""), tried)
            refuseDeposits = null
            d.flushOutbox()
            val sent = generateSequence { deposits.poll(2, TimeUnit.SECONDS)?.second }.take(2).map { String(v.open(it).body) }.toList()
            assertEquals(listOf("B", "C").map { """{"call_id":"$it"}""" }, sent)
            d.stop()
        }
    }

    /**
     * (The re-check of f97eb7e0, Low 2) An earlier entry not tried since a transport failure (B, not marked) is not
     * overtaken by a new one (C) once a fresh token lets the waiting entries go: B, then A (refused for the token's quota),
     * then C.
     */
    @Test
    fun aNewEntryNeverOvertakesAnUnmarkedEarlierOne() = runBlocking<Unit> {
        withTimeout(60_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            refuseDeposits = "unavailable"
            refuseStatus = 503
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "B") }) }.isFailure)
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_TOKEN
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "A") }) }.isFailure)
            assertEquals(listOf(null, d.vaultToken), savedState(store).outbox.map { it.quotaToken })
            refuseDeposits = null
            refuseQuota = null
            Thread.sleep(1_100)
            val fresh = v.tokenFor(d)
            d.handle(v.seal("relay.token.issued", """{"kind":"standing","token":"$fresh"}"""))
            d.send("call.end", buildJsonObject { put("call_id", "C") })
            val sent = generateSequence { deposits.poll(2, TimeUnit.SECONDS)?.second }.take(3).map { String(v.open(it).body) }.toList()
            assertEquals(listOf("B", "A", "C").map { """{"call_id":"$it"}""" }, sent)
            assertTrue(savedState(store).outbox.isEmpty())
            d.stop()
        }
    }

    /**
     * (GC #6847) `quota_exceeded` for the mailbox: the entry stays and is tried again only after a backoff (1 min, then
     * doubled), never at every flush; a deposit the relay takes ends the backoff. With no `quota` it is the mailbox's too (a
     * device's token has none).
     */
    @Test
    fun aMailboxQuotaBacksOffAndAQuotaWithoutAMemberIsTheMailboxs() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_MAILBOX
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }.isFailure)
            assertNull("the mailbox's: no token wait", savedState(store).outbox.single().quotaToken)
            d.flushOutbox()
            assertEquals("not again before the backoff", 1, refused.get())
            elapsed += VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            d.flushOutbox()
            assertEquals("again after a minute", 2, refused.get())
            elapsed += VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            d.flushOutbox()
            assertEquals("the backoff doubled", 2, refused.get())
            elapsed += VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            refuseDeposits = null
            d.flushOutbox()
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
            assertTrue(savedState(store).outbox.isEmpty())

            // (The review of 4de9019c, Medium 1) No `quota` (a relay before 0.9.2): for a device, the mailbox's, never a token wait.
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseQuota = null
            refused.set(0)
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c2") }) }.isFailure)
            assertNull("no token wait", savedState(store).outbox.single().quotaToken)
            d.flushOutbox()
            assertEquals("backing off", 1, refused.get())
            elapsed += VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            d.flushOutbox()
            assertEquals("from a minute again: the deposit taken earlier ended the old backoff", 2, refused.get())
            // (Low 2) A deposit straight to the vault that the relay takes ends the backoff too.
            refuseDeposits = null
            d.sendOnce("call.ringing", buildJsonObject { put("call_id", "x") }, Instant.now().plusSeconds(30))
            d.flushOutbox()
            assertTrue("sent at once", savedState(store).outbox.isEmpty())
            refuseDeposits = null
            refuseStatus = 403
            d.stop()
        }
    }

    /** (Show held as held) Which failures of a durable send leave the entry in the outbox (and so are "held", not lost). */
    @Test
    fun whichFailuresKeepTheEntryInTheOutbox() {
        assertTrue(VaultDevice.keptInOutbox(VaultDevice.QuotaWait()))
        assertTrue(VaultDevice.keptInOutbox(RelayException(429, RelayException.QUOTA_EXCEEDED, "")))
        assertTrue(VaultDevice.keptInOutbox(RelayException(503, "unavailable", "")))
        assertTrue(VaultDevice.keptInOutbox(java.io.IOException("connection reset")))
        assertFalse("a terminal refusal removed it", VaultDevice.keptInOutbox(RelayException(403, "token_revoked", "")))
        assertFalse("nothing was queued", VaultDevice.keptInOutbox(VaultStateException("no session with the vault")))
        assertFalse(VaultDevice.keptInOutbox(IllegalStateException("x")))
    }

    /**
     * (Show held as held) A mailbox quota's backoff is announced with its length, each time it is set (a minute, then
     * doubled), so the app can flush when it ends; a token's quota (a wait for a fresh token) announces nothing.
     */
    @Test
    fun aMailboxQuotaBackoffIsAnnouncedWithItsLength() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, _) = pairedDevice(this, store)
            val seen = java.util.concurrent.CopyOnWriteArrayList<Long>()
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { d.quotaBackoffSet.collect { seen += it.ms } }
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_MAILBOX
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }.isFailure)
            elapsed += VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            d.flushOutbox()
            val min = VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            assertEquals(listOf(min, min * 2), seen.toList())
            refuseQuota = RelayException.QUOTA_TOKEN
            elapsed += min * 2
            d.flushOutbox()
            assertEquals("a token's quota is no backoff", 2, seen.size)
            watcher.cancel()
            refuseDeposits = null
            refuseStatus = 403
            d.stop()
        }
    }

    /**
     * (Show held as held) Each quota backoff is announced with the stop count it is announced at, taken together: a flush asked
     * for under an announcement's count deposits nothing after a stop since; a start during the backoff (a reconnect) announces
     * what is left of it under its own count, and a flush asked for under that one deposits the held `call.end`; a stop with no
     * start announces nothing. Stop, start and the backoff's end are interleaved here step by step.
     */
    @Test
    fun aRestartDuringAQuotaBackoffAnnouncesItAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            val seen = java.util.concurrent.CopyOnWriteArrayList<VaultDevice.QuotaBackoff>()
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { d.quotaBackoffSet.collect { seen += it } }
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_MAILBOX
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }.isFailure)
            val min = VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            val c0 = d.stopCount
            assertEquals(listOf(VaultDevice.QuotaBackoff(min, c0)), seen.toList())
            elapsed += min / 3
            d.stop()
            assertEquals("a stop alone announces nothing", 1, seen.size)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            val c1 = d.stopCount
            assertTrue(c1 != c0)
            assertEquals("the rest, under the new count", VaultDevice.QuotaBackoff(min - min / 3, c1), seen[1])
            scope.cancel()
            d.stop() // no collection in the way of the steps below
            val c2 = d.stopCount
            // A refusal now is announced under the count of its moment.
            elapsed += min
            d.flushOutbox(c2)
            assertEquals(VaultDevice.QuotaBackoff(min * 2, c2), seen.last())
            refuseDeposits = null
            refuseQuota = null
            refuseStatus = 403
            elapsed += min * 2
            d.flushOutbox(c0)
            d.flushOutbox(c1)
            assertNull("asked for before a stop: nothing", deposits.poll(300, TimeUnit.MILLISECONDS))
            d.flushOutbox(seen.last().stopCount)
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
            watcher.cancel()
        }
    }

    /** A `call.end` held in the outbox, and the relay set to refuse the next deposit for a mailbox quota once [refuseGate] opens. */
    private suspend fun heldCallEndAndAQuotaRefusalInFlight(d: VaultDevice) {
        d.sendGate = VaultDevice.SendGate { false }
        d.send("call.end", buildJsonObject { put("call_id", "c1") })
        d.sendGate = VaultDevice.SendGate { true }
        refuseDeposits = RelayException.QUOTA_EXCEEDED
        refuseStatus = 429
        refuseQuota = RelayException.QUOTA_MAILBOX
        refuseGate = java.util.concurrent.CountDownLatch(1)
        refusalsStarted.set(0)
    }

    /**
     * (Show held as held) A flush asked for at count c0 whose deposit is in flight when the device is stopped, and refused for a
     * mailbox quota after the stop, with no start since: its backoff is announced under c0, so the owner's flush when it ends
     * deposits nothing (nothing goes after a stop that no flush was asked for since).
     */
    @Test
    fun aQuotaRefusalAfterAStopWithNoStartSendsNothingWhenItEnds() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            val seen = java.util.concurrent.CopyOnWriteArrayList<VaultDevice.QuotaBackoff>()
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { d.quotaBackoffSet.collect { seen += it } }
            heldCallEndAndAQuotaRefusalInFlight(d)
            val c0 = d.stopCount
            val flush = async(Dispatchers.IO) { d.flushOutbox(c0) }
            while (refusalsStarted.get() == 0) kotlinx.coroutines.delay(10)
            d.stop() // the deposit is out at the relay
            refuseGate!!.countDown()
            flush.await()
            refuseGate = null
            val min = VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            assertEquals(VaultDevice.QuotaBackoff(min, c0), seen.last())
            refuseDeposits = null
            refuseQuota = null
            refuseStatus = 403
            elapsed += min
            d.flushOutbox(seen.last().stopCount) // the owner's flush when the backoff ends
            assertNull("nothing after the stop", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(1, d.outboxEntries.size)
            watcher.cancel()
        }
    }

    /**
     * As [aQuotaRefusalAfterAStopWithNoStartSendsNothingWhenItEnds], driven by a send: its own `call.end`'s deposit is in flight
     * when the device is stopped and refused for a quota after it, with no start since. The backoff is announced under the
     * send's count, so the owner's flush when it ends deposits nothing.
     */
    @Test
    fun aSendsQuotaRefusalAfterAStopWithNoStartSendsNothingWhenItEnds() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            val seen = java.util.concurrent.CopyOnWriteArrayList<VaultDevice.QuotaBackoff>()
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { d.quotaBackoffSet.collect { seen += it } }
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_MAILBOX
            refuseGate = java.util.concurrent.CountDownLatch(1)
            refusalsStarted.set(0)
            val c0 = d.stopCount
            val send = async(Dispatchers.IO) { runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) } }
            while (refusalsStarted.get() == 0) kotlinx.coroutines.delay(10)
            d.stop() // the send's deposit is out at the relay
            refuseGate!!.countDown()
            assertTrue("the send says it waits", send.await().isFailure)
            refuseGate = null
            val min = VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            assertEquals(VaultDevice.QuotaBackoff(min, c0), seen.last())
            refuseDeposits = null
            refuseQuota = null
            refuseStatus = 403
            elapsed += min
            d.flushOutbox(seen.last().stopCount) // the owner's flush when the backoff ends
            assertNull("nothing after the stop", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(1, d.outboxEntries.size)
            watcher.cancel()
        }
    }

    /**
     * The same refusal after a stop and a start (a reconnect) is announced under the current count: the owner's flush when it
     * ends deposits the held `call.end` (the stop and the start came before the refusal, and the start had no backoff to
     * announce).
     */
    @Test
    fun aQuotaRefusalAfterAStopAndAStartGoesWhenItEnds() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            val seen = java.util.concurrent.CopyOnWriteArrayList<VaultDevice.QuotaBackoff>()
            val watcher = launch(kotlinx.coroutines.Dispatchers.Unconfined) { d.quotaBackoffSet.collect { seen += it } }
            heldCallEndAndAQuotaRefusalInFlight(d)
            val c0 = d.stopCount
            val flush = async(Dispatchers.IO) { d.flushOutbox(c0) }
            while (refusalsStarted.get() == 0) kotlinx.coroutines.delay(10)
            d.stop()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            val c1 = d.stopCount
            refuseGate!!.countDown()
            flush.await()
            refuseGate = null
            val min = VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            assertEquals(VaultDevice.QuotaBackoff(min, c1), seen.last())
            refuseDeposits = null
            refuseQuota = null
            refuseStatus = 403
            elapsed += min
            d.flushOutbox(seen.last().stopCount)
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
            scope.cancel()
            watcher.cancel()
            d.stop()
        }
    }

    /**
     * (A6 audit N1) The device's own wait ending drops nothing (the dropping is the 11-minute deadline's, after its
     * collect, in the app): an approval that comes later still completes the transfer.
     */
    @Test
    fun aWaitThatEndsDropsNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            assertTrue(runCatching { d.awaitTransfer(java.time.Duration.ofMillis(200)) }.exceptionOrNull() is kotlinx.coroutines.TimeoutCancellationException)
            assertTrue("the session is kept", d.hasVault)
            assertNotNull(d.transferInPending)
            d.handle(v.transferPaired(d))
            assertEquals("member-0017", d.awaitTransfer(java.time.Duration.ofSeconds(1)))
            assertEquals("dev-2", d.deviceId)
        }
    }

    /**
     * (A6 audit N1) Killed after hs.init and before hs.resp: no code was shown and no hs.fin sent, so nothing can complete
     * (the vault times it out, §6.7.1): the pending record says so (no code), and a cancel drops it. A rejection drops it too.
     */
    @Test
    fun aTransferWithoutACodeOrRejectedIsNotResumed() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val v = FakeVault()
            val d = VaultDevice.create(config(store), secrets)
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            nextDeposit() // the hs.init, never answered before the kill
            d.stop()
            val again = VaultDevice.load(config(store), secrets)!!
            assertNull(again.transferInPending!!.sas)
            again.abandonTransfer()
            assertNull(again.transferInPending)
            assertFalse(again.hasVault)
            // A rejected one goes as the rejection comes, with or without a screen waiting.
            again.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(again)
            again.handle(v.seal("device.pair.rejected", "{}"))
            assertNull(again.transferInPending)
            assertNull(again.deviceId)
            // A device.paired that is not a transfer's is not taken as one: for a transfer it is a failed transfer, dropped
            // (VAULT-MESSAGING §6.7.1: a transfer's always says `transfer: true` and carries the user_guid).
            again.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(again)
            again.handle(v.seal("device.paired", """{"device_id":"dev-3","role":"app","vault_id":"${v.vaultId}"}"""))
            assertNull(again.deviceId)
            assertNull(again.transferInPending)
        }
    }

    /** §6.7.1: only a transfer's device.paired gives a user_guid, and only a well-formed one. */
    @Test
    fun aTransfersUserGuidIsCheckedBeforeItIsKept() {
        fun guid(body: String) = VaultDevice.transferUserGuid(VaultJson.parseObject(body.toByteArray()))
        assertEquals("u1", guid("""{"transfer":true,"user_guid":"u1"}"""))
        assertEquals("a".repeat(128), guid("""{"transfer":true,"user_guid":"${"a".repeat(128)}"}"""))
        // None, or a plain pairing's: none (a transfer's answer without one is a failed transfer).
        assertNull(guid("""{"transfer":true}"""))
        assertNull(guid("""{"user_guid":"u1"}"""))
        assertNull(guid("""{"transfer":false,"user_guid":"u1"}"""))
        assertNull(guid("""{"transfer":"true","user_guid":"u1"}"""))
        // It must fit the unlock's signing string (§11.4): 1–128 printable ASCII, no spaces or line breaks.
        assertNull(guid("""{"transfer":true,"user_guid":""}"""))
        assertNull(guid("""{"transfer":true,"user_guid":"${"a".repeat(129)}"}"""))
        assertNull(guid("""{"transfer":true,"user_guid":"a b"}"""))
        assertNull(guid("""{"transfer":true,"user_guid":"a\nb"}"""))
        assertNull(guid("""{"transfer":true,"user_guid":"é"}"""))
        assertNull(guid("""{"transfer":true,"user_guid":"a\u0007b"}"""))
        assertNull(guid("""{"transfer":true,"user_guid":"\u007f"}"""))
        assertNull(guid("""{"transfer":true,"user_guid":7}"""))
        // The same check for every stored value read back (validUserGuid).
        for (bad in listOf("", "a".repeat(129), "a b", "é", "a\u0007b", "a\nb", "\u007f", "a\tb", "\uD83D\uDE00")) {
            assertFalse(bad.map { it.code }.toString(), VaultDevice.validUserGuid(bad))
        }
        for (ok in listOf("u1", "a".repeat(128), "!~", "8f14e45f-ceea-467f-a0e6-1e1e2c2b5a3d")) assertTrue(ok, VaultDevice.validUserGuid(ok))
    }

    /**
     * The `device.paired` of a transfer that does not carry what every vault release the app accepts sends (`transfer: true`
     * and a valid `user_guid`, VAULT-MESSAGING §6.7.1) is a failed transfer, caught as the handler reads it: nothing of it
     * is stored (no device id, vault id, release or token) or sent (no `device.features`), the transfer is dropped as every
     * unpaired transfer is (its attested key and phone key deleted), and the wait ends with [TransferWithoutUserGuidException],
     * whether it was waiting already or comes after (the settlement's look). The next scan is not taken for it.
     */
    @Test
    fun aTransferWithoutAValidUserGuidFailsAndKeepsNothing() = runBlocking<Unit> {
        withTimeout(60_000) {
            val head = """"device_id":"dev-2","role":"app","release":"${"a3".repeat(48)}","release_number":3,"credential_version":5"""
            val bodies = listOf(
                """{$head,"transfer":true}""",
                """{$head,"transfer":true,"user_guid":""}""",
                """{$head,"transfer":true,"user_guid":"${"a".repeat(129)}"}""",
                """{$head,"transfer":true,"user_guid":"a b"}""",
                """{$head,"transfer":true,"user_guid":7}""",
                """{$head,"transfer":true,"user_guid":null}""",
                """{$head,"transfer":"true","user_guid":"member-0017"}""",
                """{$head,"user_guid":"member-0017"}""",
            )
            for ((i, b) in bodies.withIndex()) {
                for (waiting in listOf(true, false)) {
                    val store = InMemoryDeviceStateStore()
                    val phone = PhoneKeyStandIn(store)
                    val secrets = appSecrets()
                    val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), secrets)
                    val v = FakeVault()
                    d.scan(v, phone, "att-$i")
                    v.answer(nextDeposit().second, d)
                    val release = d.altState.releaseNumber
                    deposits.clear()
                    val wait = if (waiting) async(Dispatchers.IO) { runCatching { d.awaitTransfer(java.time.Duration.ofSeconds(10)) } } else null
                    if (wait != null) kotlinx.coroutines.delay(100) // the wait is in place
                    d.handle(v.seal("device.paired", b.replace("}", ""","vault_id":"${v.vaultId}","token":"${v.tokenFor(d)}"}""")))
                    val ended = wait?.await() ?: runCatching { d.awaitTransfer(java.time.Duration.ofSeconds(1)) }
                    val why = "body $i, waiting $waiting"
                    assertTrue(why, ended.exceptionOrNull() is TransferWithoutUserGuidException)
                    assertNull(why, d.transferInPending)
                    assertNull(why, d.deviceId)
                    assertNull(why, d.vaultId)
                    assertFalse(why, d.hasVault)
                    assertFalse(why, d.paired.value)
                    assertNull(why, d.pairingSas.value)
                    assertEquals(why, release, d.altState.releaseNumber)
                    assertEquals(why, listOf(listOf("att-$i")), phone.drops.toList())
                    assertNull(why, phone.key)
                    assertFalse(why, d.droppedTransferPending)
                    val saved = String(store.load()!!)
                    assertFalse(why, "dev-2" in saved)
                    assertFalse(why, v.vaultId in saved)
                    assertTrue(why, "\"transferIn\":null" in saved)
                    assertNull("$why: nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
                    // A restart finds nothing of it but the fact, to be told once (no key or id: checked on the file above).
                    assertTrue(why, d.droppedNoUserGuid)
                    assertTrue(why, "\"noUserGuidDrop\":true" in saved)
                    d.stop()
                    val again = VaultDevice.load(config(store, transferDropped = phone::onDrop), secrets)!!
                    assertNull(why, again.transferInPending)
                    assertNull(why, again.deviceId)
                    assertTrue(why, again.droppedNoUserGuid)
                    assertTrue("$why: told once", again.takeNoUserGuidDrop())
                    assertFalse("$why: not twice", again.takeNoUserGuidDrop())
                    again.stop()
                    val third = VaultDevice.load(config(store, transferDropped = phone::onDrop), secrets)!!
                    assertFalse("$why: not after another restart", third.droppedNoUserGuid)
                    third.stop()
                }
            }
        }
    }

    /**
     * The drop for a missing user_guid and its mark are one save with the message's seen mark: a process that cannot save
     * (or dies before it does) keeps the open transfer on disk and no mark; the redelivered device.paired is handled again,
     * and dropped, with the mark, then.
     */
    @Test
    fun aCrashBeforeTheNoGuidDropIsSavedLeavesNothingAndTheRedeliveryDropsIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val inner = InMemoryDeviceStateStore()
            var failSave = false
            val store = object : DeviceStateStore {
                override fun load() = inner.load()
                override fun save(state: ByteArray) {
                    if (failSave) throw java.io.IOException("no space left")
                    inner.save(state)
                }
                override fun clear() = inner.clear()
            }
            val secrets = appSecrets()
            val phone = PhoneKeyStandIn(inner)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), secrets)
            assertFalse("nothing to tell on a new device", d.droppedNoUserGuid)
            val v = FakeVault()
            d.scan(v, phone, "att-1")
            v.answer(nextDeposit().second, d)
            val started = d.transferInPending!!.startedAt
            val msg = v.seal("device.paired", """{"device_id":"dev-2","role":"app","vault_id":"${v.vaultId}","transfer":true}""")
            failSave = true
            assertTrue("the drop's save fails", runCatching { d.handle(msg) }.isFailure)
            val before = String(inner.load()!!)
            assertFalse("no mark without the drop", "\"noUserGuidDrop\":true" in before)
            val reloaded = VaultDevice.load(config(inner, transferDropped = phone::onDrop), secrets)!!
            assertEquals("the open transfer is still on disk", started, reloaded.transferInPending?.startedAt)
            assertFalse(reloaded.droppedNoUserGuid)
            assertTrue(phone.drops.isEmpty())
            // The relay delivers it again: dropped, with the mark, in one save.
            reloaded.handle(msg)
            assertNull(reloaded.transferInPending)
            assertNull(reloaded.deviceId)
            assertTrue(reloaded.droppedNoUserGuid)
            val after = String(inner.load()!!)
            assertTrue("\"noUserGuidDrop\":true" in after)
            assertTrue("\"transferIn\":null" in after)
            assertEquals(listOf(listOf("att-1")), phone.drops.toList())
            reloaded.stop()
        }
    }

    /** After a transfer failed for its user_guid, the next scan waits for its own answer, and completes with a valid one. */
    @Test
    fun theNextTransferAfterAFailedOneIsNotTakenForIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), appSecrets())
            val v = FakeVault()
            d.scan(v, phone, "att-1")
            v.answer(nextDeposit().second, d)
            d.handle(v.seal("device.paired", """{"device_id":"dev-2","role":"app","vault_id":"${v.vaultId}","transfer":true}"""))
            assertTrue(runCatching { d.awaitTransfer(java.time.Duration.ofMillis(50)) }.exceptionOrNull() is TransferWithoutUserGuidException)
            val v2 = FakeVault()
            d.scan(v2, phone, "att-2")
            v2.answer(nextDeposit().second, d)
            assertTrue(
                "waits for its own answer",
                runCatching { d.awaitTransfer(java.time.Duration.ofMillis(200)) }.exceptionOrNull() is kotlinx.coroutines.TimeoutCancellationException,
            )
            assertFalse("the new scan clears the untold failure", d.droppedNoUserGuid)
            assertFalse(String(store.load()!!).contains("\"noUserGuidDrop\":true"))
            d.handle(v2.transferPaired(d))
            assertEquals("member-0017", d.awaitTransfer(java.time.Duration.ofSeconds(1)))
            assertEquals("dev-2", d.deviceId)
            assertEquals(listOf(listOf("att-1")), phone.drops.toList())
        }
    }

    /**
     * A paired transfer an older app build stored without the member's user_guid (it took a `device.paired` without one):
     * the wait never returns it as a transfer to complete ([TransferWithoutUserGuidException]); the paired device itself is
     * kept, as every paired transfer is (the app fails closed at the unlock).
     */
    @Test
    fun aPairedTransferStoredWithoutAUserGuidIsAFailure() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val v = FakeVault()
            val d = VaultDevice.create(config(store), secrets)
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            d.handle(v.transferPaired(d))
            d.stop()
            val saved = String(store.load()!!)
            val field = ",\"userGuid\":\"member-0017\""
            assertTrue(field in saved)
            // None (an older app build's record), or a stored value that is no user_guid (a damaged record).
            val stored = listOf("") + listOf("", "a".repeat(129), "a b", "é", "a\u0007b", "a\nb", "\u007f").map {
                ",\"userGuid\":" + kotlinx.serialization.json.JsonPrimitive(it)
            }
            for (bad in stored) {
                store.save(saved.replace(field, bad).toByteArray())
                val old = VaultDevice.load(config(store), secrets)!!
                assertTrue(bad, old.transferInPending!!.paired)
                assertTrue(bad, runCatching { old.awaitTransfer(java.time.Duration.ofMillis(50)) }.exceptionOrNull() is TransferWithoutUserGuidException)
                assertEquals(bad, "dev-2", old.deviceId)
                old.stop()
            }
        }
    }

    /**
     * A transfer's wait never applies a `device.paired` without a valid `user_guid`, also one the handler handed on (here
     * to a phone whose transfer is finished): it ends with [TransferWithoutUserGuidException] and the device is unchanged.
     */
    @Test
    fun aTransfersWaitNeverAppliesAnAnswerWithoutAUserGuid() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val v = FakeVault()
            val d = VaultDevice.create(config(store), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            d.handle(v.transferPaired(d))
            d.awaitEvent("device.paired", java.time.Duration.ofSeconds(1)) // the good one, taken
            d.finishTransferIn()
            assertNull(d.transferInPending)
            d.handle(v.seal("device.paired", """{"device_id":"dev-9","role":"app","vault_id":"v-other","transfer":true}"""))
            assertTrue(runCatching { d.awaitTransfer(java.time.Duration.ofSeconds(1)) }.exceptionOrNull() is TransferWithoutUserGuidException)
            assertEquals("dev-2", d.deviceId)
            assertEquals(v.vaultId, d.vaultId)
        }
    }

    /**
     * (review L-series) The settlement drops only the transfer it settles: `abandonTransfer(onlyStartedAt)` does nothing
     * for another transfer (one the member started again meanwhile) and drops the matching one.
     */
    @Test
    fun abandonTransferOnlyDropsTheTransferItWasAskedFor() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            val started = d.transferInPending!!.startedAt
            d.abandonTransfer(onlyStartedAt = started.minusMillis(1))
            assertNotNull("another transfer's start: kept", d.transferInPending)
            d.abandonTransfer(onlyStartedAt = started)
            assertNull("the matching one: dropped", d.transferInPending)
        }
    }

    // --- a dropped transfer's epoch-1 secret and attested key go (VAULT-MESSAGING §6.7.1, §11.14.10 rule 5) ---

    /**
     * A stand-in for the app's phone key on the other side of [DeviceConfig.transferDropped] (`TransferKeyDrop` in
     * `:core:data`, tested there with the real `PhoneSecrets`): one key, reused for every scan until the hook deletes it,
     * as the app's code before the fix did (`PhoneSecrets.reuseOrCreate` while the record said ("", 1)). The app now makes
     * a new key at every scan as well; these tests keep the reuse so that they show the DEVICE's half alone (every drop
     * reaches the delete, in order, under the lock) already stops the secret coming back. The secret is an HMAC
     * of that key, as `UnlockSecret.compute`'s form 1 is. [events] records the order: the hook must run after the drop was
     * saved ("drop:saved", the store already holds no transfer) and before the next scan's secret.
     */
    private class PhoneKeyStandIn(private val store: InMemoryDeviceStateStore) {
        @Volatile
        var key: ByteArray? = null
        val drops = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()

        /** "throw" (a crash right after the drop's save), "false" (the app's delete did not hold), or null: it works. */
        @Volatile
        var failWith: String? = null

        @Volatile
        var gate: java.util.concurrent.CountDownLatch? = null
        val entered = java.util.concurrent.Semaphore(0)

        fun secret(): ByteArray {
            val k = key ?: ByteArray(32).also { java.security.SecureRandom().nextBytes(it); key = it }
            events += "secret"
            return javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(k, "HmacSHA256")) }
                .doFinal("unlock-secret epoch 1".toByteArray())
        }

        fun onDrop(d: DroppedTransfer): Boolean {
            entered.release()
            gate?.await(10, TimeUnit.SECONDS)
            val saved = String(store.load()!!)
            events += when {
                "\"transferIn\":null" !in saved -> "drop:NOT-saved"
                "\"droppedTransfer\":{" in saved -> "drop:saved"
                else -> "sweep" // the start-up sweep: no transfer, nothing recorded
            }
            when (failWith) {
                "throw" -> error("killed")
                "false" -> return false
            }
            drops += d.attestKeys
            key = null
            return true
        }
    }

    /** A device with an app key (a release-R `hs.init` carries the secret only with `api_key`). */
    private fun appSecrets() = DeviceSecrets(
        Ed25519PrivateKey.generate(), KemPrivateKey.generate(), Ed25519PrivateKey.generate(),
        java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().public.encoded,
    )

    /** The epoch-1 secret a vault reads from the new phone's `hs.init` (what a first, hostile QR's vault would learn). */
    private fun FakeVault.secretIn(init: ByteArray): ByteArray =
        PendingInit.open(init, { k -> if (k == kem.publicKey.kid) kem else null }, Instant.now()).body.unlockSecret()!!

    /** [answerTransfer] for an `hs.init` already taken from the relay. */
    private fun FakeVault.answer(init: ByteArray, d: VaultDevice): String {
        val p = PendingInit.open(init, { k -> if (k == kem.publicKey.kid) kem else null }, Instant.now())
        val (r, env) = p.respond(ResponderConfig(identity = ik, token = tokenFor(d), policy = Policy.VAULT_TO_DEVICE, collectSender = d.relayAddr.pk()))
        runBlocking { d.handle(msg(env)) }
        val fr = r.handleFin(nextDeposit().second, d.relayAddr.pk(), Instant.now())
        keyring.activate(fr.epoch, Instant.now())
        return fr.sas!!
    }

    private suspend fun VaultDevice.scan(v: FakeVault, phone: PhoneKeyStandIn, alias: String) =
        startTransfer(transferLink(v, Ulid.new()), RecordingAttester(), attestedKey = { alias }) { phone.secret() }

    /** Every device-level drop of a transfer to this phone, as the app reaches it in `:core:data`. */
    private enum class Drop {
        /** The member's confirmed cancel (`abandonTransferIn`): `abandonTransfer()`, the code shown. */
        CANCEL,

        /** The 60 s wait for `hs.resp` ran out (`transferIn`'s timeout): `abandonTransfer()`, nothing answered. */
        NO_ANSWER_60S,

        /** `evaluate()`'s DROP at start: a restarted process, `abandonTransfer()`. */
        DROP_AT_START,

        /** The settlement's drop at the deadline: `abandonTransfer(onlyStartedAt)`. */
        SETTLEMENT,

        /** The settlement's dead-mailbox drop: `abandonTransfer(onlyStartedAt)`, nothing answered. */
        MAILBOX_GONE,

        /** `device.pair.rejected` (the message handler's [VaultDevice.dropPairing]). */
        REJECTED,
    }

    /**
     * The bug: after any dropped transfer the next scan of ANY transfer QR (another vault's included) sent the same epoch-1
     * secret, so a first QR that was an attacker's taught that vault the secret this phone later presents to the member's
     * real vault. For every kind of drop: the app's hook runs once, after the drop was saved, naming the transfer's
     * attested key; and the next scan, to another vault, sends a DIFFERENT secret.
     */
    @Test
    fun everyDropOfATransferHasTheNextScanSendANewSecret() = runBlocking<Unit> {
        withTimeout(60_000) {
            for (kind in Drop.entries) {
                val store = InMemoryDeviceStateStore()
                val secrets = appSecrets()
                val phone = PhoneKeyStandIn(store)
                var d = VaultDevice.create(config(store, transferDropped = phone::onDrop), secrets)
                val hostile = FakeVault()
                d.scan(hostile, phone, "att-1")
                val init = nextDeposit().second
                val sent = hostile.secretIn(init)
                when (kind) {
                    Drop.CANCEL -> {
                        hostile.answer(init, d)
                        d.abandonTransfer()
                    }
                    Drop.NO_ANSWER_60S -> d.abandonTransfer()
                    Drop.DROP_AT_START -> {
                        d.stop()
                        d = VaultDevice.load(config(store, transferDropped = phone::onDrop), secrets)!!
                        d.abandonTransfer()
                    }
                    Drop.SETTLEMENT -> {
                        hostile.answer(init, d)
                        d.abandonTransfer(onlyStartedAt = d.transferInPending!!.startedAt)
                    }
                    Drop.MAILBOX_GONE -> d.abandonTransfer(onlyStartedAt = d.transferInPending!!.startedAt)
                    Drop.REJECTED -> {
                        hostile.answer(init, d)
                        d.handle(hostile.seal("device.pair.rejected", "{}"))
                    }
                }
                assertNull("$kind: dropped", d.transferInPending)
                assertEquals("$kind: the attested key named once", listOf(listOf("att-1")), phone.drops.toList())
                assertEquals("$kind: after the drop's save", listOf("secret", "drop:saved"), phone.events.toList())
                assertFalse("$kind: nothing left to delete", d.droppedTransferPending)
                assertFalse("$kind: and so saved", VaultDevice.load(config(store), secrets)!!.droppedTransferPending)
                val real = FakeVault()
                d.scan(real, phone, "att-2")
                val again = real.secretIn(nextDeposit().second)
                assertFalse("$kind: the real vault gets a secret the first QR's never saw", sent.contentEquals(again))
                d.stop()
            }
        }
    }

    /**
     * A scan whose `hs.init` deposit failed is not a drop (no transfer was recorded): the device asks for no delete. The
     * app makes a new key at the next scan anyway (`newTransferPhoneKey`); with the old reuse the key would stay the same.
     */
    @Test
    fun aFailedDepositIsNotADrop() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), appSecrets())
            val v = FakeVault()
            val link = transferLink(v, Ulid.new())
            val key = run {
                refuseDeposits = "denied"
                assertTrue(runCatching { d.startTransfer(link, RecordingAttester(), attestedKey = { "att-1" }) { phone.secret() } }.isFailure)
                refuseDeposits = null
                phone.key!!.copyOf()
            }
            // The retry: the old phone's code again (the claim was taken by the first try).
            d.scan(v, phone, "att-2")
            v.secretIn(nextDeposit().second)
            assertArrayEquals("the same key: the same secret", key, phone.key)
            assertTrue("no drop", phone.drops.isEmpty())
        }
    }

    /** A paired transfer keeps everything: no drop, a cancel or a rejection afterwards, never calls the app's delete. */
    @Test
    fun aPairedTransfersKeysAreNeverDeleted() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), appSecrets())
            val v = FakeVault()
            d.scan(v, phone, "att-1")
            v.answer(nextDeposit().second, d)
            d.handle(v.transferPaired(d))
            assertEquals("dev-2", d.deviceId)
            d.abandonTransfer()
            d.abandonTransfer(onlyStartedAt = d.transferInPending!!.startedAt)
            d.handle(v.seal("device.pair.rejected", "{}"))
            d.finishTransferIn()
            assertTrue(phone.drops.isEmpty())
            assertEquals(listOf("secret"), phone.events.toList())
            assertNotNull(phone.key)
            assertFalse(d.droppedTransferPending)
        }
    }

    /**
     * The process dies right after the drop's save, before the app's delete (simulated by a hook that throws). The drop's
     * record was saved with it: the restarted device runs the delete before the next scan computes any secret, and the
     * secret is new.
     */
    @Test
    fun aCrashBetweenTheDropAndTheDeleteIsStillSafe() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = appSecrets()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), secrets)
            val hostile = FakeVault()
            d.scan(hostile, phone, "att-1")
            val sent = hostile.secretIn(nextDeposit().second)
            phone.failWith = "throw"
            d.abandonTransfer() // the drop goes through; the throw does not escape it
            assertNull(d.transferInPending)
            assertNotNull("the key is still there", phone.key)
            d.stop() // killed
            phone.failWith = null
            val again = VaultDevice.load(config(store, transferDropped = phone::onDrop), secrets)!!
            assertTrue("the drop's record survived the kill", again.droppedTransferPending)
            again.settleTransferKeysAtStart() // as VaultManager does once the device is loaded
            assertFalse(again.droppedTransferPending)
            val real = FakeVault()
            again.scan(real, phone, "att-2")
            assertFalse(sent.contentEquals(real.secretIn(nextDeposit().second)))
            // At start: the drop's record runs again, then the sweep (no transfer, no device id) finds nothing more.
            assertEquals(listOf("secret", "drop:saved", "drop:saved", "sweep", "secret"), phone.events.toList())
            assertEquals(listOf(listOf("att-1"), emptyList()), phone.drops.toList())
            assertFalse(again.droppedTransferPending)
        }
    }

    /**
     * The app's delete keeps failing: it is tried again at the next scan BEFORE that scan's key is made, and then let go,
     * so that no later settle (a message, a start) can delete the key whose secret the new `hs.init` carries. (The app's
     * new key per scan is what keeps the dropped secret from coming back here.)
     */
    @Test
    fun aDeleteThatDoesNotHoldNeverReachesTheNextScansKey() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), appSecrets())
            d.scan(FakeVault(), phone, "att-1")
            nextDeposit()
            phone.failWith = "false"
            d.abandonTransfer()
            assertTrue(d.droppedTransferPending)
            val v = FakeVault()
            d.scan(v, phone, "att-2")
            val init = nextDeposit().second
            assertEquals("tried before the new key, then let go", listOf("secret", "drop:saved", "drop:saved", "secret"), phone.events.toList())
            assertFalse(d.droppedTransferPending)
            phone.failWith = null
            v.answer(init, d) // a message handled, and a start: neither asks for a delete any more
            d.settleTransferKeysAtStart()
            assertEquals(listOf("secret", "drop:saved", "drop:saved", "secret"), phone.events.toList())
            assertTrue(phone.drops.isEmpty())
            assertNotNull("the new transfer's key is kept", phone.key)
        }
    }

    /**
     * The start-up sweep ([VaultDevice.settleTransferKeysAtStart]): with no device id and no transfer record, the app is
     * asked to delete an orphaned epoch-1 transfer key (no attested key named); never while a transfer is live or once
     * paired.
     */
    @Test
    fun theStartUpSweepRunsOnlyWithNoTransferAndNoDeviceId() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), appSecrets())
            phone.secret() // a key from a build before this fix, or a deposit that failed
            d.settleTransferKeysAtStart()
            assertEquals(listOf(emptyList<String>()), phone.drops.toList())
            assertNull(phone.key)
            val v = FakeVault()
            d.scan(v, phone, "att-1")
            val init = nextDeposit().second
            d.settleTransferKeysAtStart()
            assertEquals("a live transfer keeps its key", 1, phone.drops.size)
            v.answer(init, d)
            d.handle(v.transferPaired(d))
            d.finishTransferIn()
            d.settleTransferKeysAtStart()
            assertEquals("a paired device keeps its key", 1, phone.drops.size)
            assertNotNull(phone.key)
        }
    }

    /**
     * The race with a new scan: the app's delete runs under the device's lock, as the new scan's secret does. While a
     * drop's delete is in progress, a new scan waits, and its secret is computed from a new key.
     */
    @Test
    fun aNewScanWaitsForADropsDelete() = runBlocking<Unit> {
        withTimeout(60_000) {
            raceADropWithANewScan(byMessage = false)
            raceADropWithANewScan(byMessage = true)
        }
    }

    private suspend fun raceADropWithANewScan(byMessage: Boolean) = kotlinx.coroutines.coroutineScope {
        val store = InMemoryDeviceStateStore()
        val phone = PhoneKeyStandIn(store)
        val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), appSecrets())
        val hostile = FakeVault()
        d.scan(hostile, phone, "att-1")
        val init = nextDeposit().second
        val sent = hostile.secretIn(init)
        // The rejection is the collector's drop (as the vault's end of a transfer will be): it too holds the lock.
        val rejected = if (byMessage) { hostile.answer(init, d); hostile.seal("device.pair.rejected", "{}") } else null
        val gate = java.util.concurrent.CountDownLatch(1)
        phone.gate = gate
        val drop = async(Dispatchers.IO) { if (rejected != null) d.handle(rejected) else d.abandonTransfer() }
        assertTrue(phone.entered.tryAcquire(10, TimeUnit.SECONDS))
        val real = FakeVault()
        val scan = async(Dispatchers.IO) { d.scan(real, phone, "att-2") }
        kotlinx.coroutines.delay(500)
        assertEquals("the scan's secret waits for the delete", 1, phone.events.count { it == "secret" })
        assertFalse(scan.isCompleted)
        gate.countDown()
        drop.await()
        scan.await()
        assertEquals(listOf("secret", "drop:saved", "secret"), phone.events.toList())
        assertFalse(sent.contentEquals(real.secretIn(nextDeposit().second)))
        assertNotNull("the new scan's key is never deleted", phone.key)
        d.stop()
    }

    /** A scan over a pending transfer drops it as any other drop: its attested key and secret go before the new secret. */
    @Test
    fun aScanThatReplacesAPendingTransferDropsItFirst() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), appSecrets())
            val hostile = FakeVault()
            d.scan(hostile, phone, "att-1")
            val sent = hostile.secretIn(nextDeposit().second)
            val real = FakeVault()
            d.scan(real, phone, "att-2")
            assertFalse(sent.contentEquals(real.secretIn(nextDeposit().second)))
            assertEquals(listOf(listOf("att-1")), phone.drops.toList())
            assertEquals(listOf("secret", "drop:saved", "secret"), phone.events.toList())
        }
    }

    /**
     * (owner decision a, GC #6474; vettid.org#558) The open transfer knows its own code (the same relay `r` and claim id
     * `c`), also after a restart, so that the app refuses a re-scan of it before the claim fetch and any drop; another
     * code is not its own.
     */
    @Test
    fun theOpenTransferKnowsItsOwnCodeAcrossARestart() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = appSecrets()
            val v = FakeVault()
            // All made before the scan: the fixture numbers claim ids by the claims it still holds (a real one is random).
            val link = transferLink(v, Ulid.new())
            val sameVault = transferLink(v, Ulid.new())
            val otherVault = transferLink(FakeVault(), Ulid.new())
            val d = VaultDevice.create(config(store), secrets)
            d.startTransfer(link, RecordingAttester())
            nextDeposit()
            assertTrue("its own code", d.isOpenTransferCode(link))
            assertFalse("another code of the same vault", d.isOpenTransferCode(sameVault))
            assertFalse("another vault's code", d.isOpenTransferCode(otherVault))
            assertFalse("not a code", d.isOpenTransferCode("not a link"))
            d.stop()
            val reloaded = VaultDevice.load(config(store), secrets)!!
            assertTrue("its own code after a restart", reloaded.isOpenTransferCode(link))
            reloaded.stop()
        }
    }

    /**
     * (The re-checks of #334, item 1) A forget whose store cannot be cleared throws (so the manager stops the scan before any
     * key goes), and the file still holds the open transfer, which knows its own code after a reload.
     */
    @Test
    fun aForgetThatCannotClearTheStoreThrowsAndKeepsTheTransfer() = runBlocking<Unit> {
        withTimeout(30_000) {
            val inner = InMemoryDeviceStateStore()
            val store = object : DeviceStateStore {
                override fun load() = inner.load()
                override fun save(state: ByteArray) = inner.save(state)
                override fun clear() = throw java.io.IOException("could not delete")
            }
            val secrets = appSecrets()
            val d = VaultDevice.create(config(store), secrets)
            val link = transferLink(FakeVault(), Ulid.new())
            d.startTransfer(link, RecordingAttester())
            nextDeposit()
            assertTrue("the forget throws", runCatching { d.forget() }.isFailure)
            val reloaded = VaultDevice.load(config(inner), secrets)!!
            assertNotNull("the file still holds the open transfer", reloaded.transferInPending)
            assertTrue("and knows its own code", reloaded.isOpenTransferCode(link))
            reloaded.stop()
        }
    }

    /** The start-up sweep skipped (the phone holds a vault, review of #334 item 3): no orphan delete is asked for. */
    @Test
    fun theStartUpSweepCanBeSkipped() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), appSecrets())
            d.settleTransferKeysAtStart(sweep = false)
            assertTrue("nothing asked", phone.drops.isEmpty())
            d.settleTransferKeysAtStart()
            assertEquals("the sweep when allowed", 1, phone.drops.size)
            d.stop()
        }
    }

    /**
     * (0.88.3 §11.14.10 rule 5) A scan is open from its claim fetch: its code is stored before the fetch, so the same code
     * is refused while the fetch runs; a fetch that fails ends the scan at once and leaves no code behind (the same code
     * can be scanned again), and a code stored by a scan that a restart cut off is gone after the load.
     */
    @Test
    fun aScanIsOpenFromItsClaimFetchAndAFailedFetchLeavesNoCode() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = appSecrets()
            val d = VaultDevice.create(config(store), secrets)
            val v = FakeVault()
            val link = transferLink(v, Ulid.new())
            val q = InviteQr.parseLink(link)
            claims.remove(q.claimId) // the claim is gone: the fetch answers 404
            assertTrue("the fetch fails", runCatching { d.startTransfer(link, RecordingAttester()) }.isFailure)
            assertFalse("no code left behind", d.isOpenTransferCode(link))
            assertNull("nothing recorded", d.transferInPending)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            // A scan cut off between its code and its record: the load forgets the code.
            val saved = String(store.load()!!).replace("\"scanCode\":null", "\"scanCode\":{\"relay\":\"${q.relay}\",\"claim\":\"${q.claimId}\"}")
            store.save(saved.toByteArray())
            d.stop()
            val reloaded = VaultDevice.load(config(store), secrets)!!
            assertFalse("a scan the process's end cut off holds no code", reloaded.isOpenTransferCode(link))
            reloaded.stop()
        }
    }

    /**
     * iOS #233's review (Medium, GC #6473), not repeated here: a scan that replaces an open transfer whose drop cannot be
     * SAVED stops before anything changes. No new secret is made, nothing is deposited, the file still holds the open
     * transfer (its start unchanged), and this device saves and sends nothing more, so the next session loads the open
     * transfer and the old phone's approval of it still finds this phone's key.
     */
    @Test
    fun aDropThatCannotBeSavedStopsTheScanBeforeAnythingChanges() = runBlocking<Unit> {
        withTimeout(30_000) {
            val inner = InMemoryDeviceStateStore()
            var fail = false
            var saves = 0
            val store = object : DeviceStateStore {
                override fun load() = inner.load()
                override fun save(state: ByteArray) {
                    // The scan's first write (its code, before the claim fetch) goes through; the drop's write fails.
                    if (fail && ++saves > 1) throw java.io.IOException("no space left")
                    inner.save(state)
                }
                override fun clear() = inner.clear()
            }
            val phone = PhoneKeyStandIn(inner)
            val secrets = appSecrets()
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), secrets)
            val first = transferLink(FakeVault(), Ulid.new())
            d.startTransfer(first, RecordingAttester(), attestedKey = { "att-1" }) { phone.secret() }
            nextDeposit()
            val started = d.transferInPending!!.startedAt
            fail = true
            assertTrue("the scan fails", runCatching { d.scan(FakeVault(), phone, "att-2") }.isFailure)
            assertNull("nothing deposited", deposits.poll(500, TimeUnit.MILLISECONDS))
            assertEquals("no new secret, no drop", listOf("secret"), phone.events.toList())
            fail = false
            assertTrue("this device saves and sends nothing more", runCatching { d.scan(FakeVault(), phone, "att-3") }.isFailure)
            assertNull("still nothing deposited", deposits.poll(500, TimeUnit.MILLISECONDS))
            val reloaded = VaultDevice.load(config(inner), secrets)!!
            assertEquals("the file still holds the open transfer", started, reloaded.transferInPending?.startedAt)
            assertTrue("and its own code, refused if scanned again", reloaded.isOpenTransferCode(first))
            reloaded.stop()
        }
    }

    /**
     * (The blind reviews of #334, Fable L3) A scan whose hs.init is not sent (here its attestation fails, after the bundle
     * was opened) leaves the device as it was: no vault pinned in memory or in the file the scan's end saves.
     */
    @Test
    fun aScanWhoseHsInitIsNotSentLeavesNoVaultPinned() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = appSecrets()
            val d = VaultDevice.create(config(store), secrets)
            val failing = object : com.vettid.core.altchan.Attester {
                override fun attest(challenge: ByteArray): com.vettid.core.crypto.altchan.DeviceAttest =
                    throw java.io.IOException("keystore busy")

                override fun assert(message: ByteArray): com.vettid.core.crypto.altchan.DeviceAssertion = error("not used")
            }
            val link = transferLink(FakeVault(), Ulid.new())
            assertTrue("the scan fails", runCatching { d.startTransfer(link, failing) }.isFailure)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertFalse("no vault pinned", d.hasVault)
            assertFalse("no code left behind", d.isOpenTransferCode(link))
            d.stop()
            val reloaded = VaultDevice.load(config(store), secrets)!!
            assertFalse("nor in the file", reloaded.hasVault)
            reloaded.stop()
        }
    }

    /**
     * (The re-check of fd8f055d, Low-3; the review of c58c8fc3, L4) A scan whose hs.init deposit the relay refuses leaves
     * the device as it was: no vault pinned and the standing token's expiry unchanged (the hs.init's token moved it before
     * the deposit), in memory and in the file; and while the scan was under way it counted as open.
     */
    @Test
    fun aScanWhoseDepositIsRefusedLeavesTheTokenExpiryAsItWas() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = appSecrets()
            val d = VaultDevice.create(config(store), secrets)
            val before = d.issuedTokenExpMs
            refuseDeposits = "forbidden"
            val link = transferLink(FakeVault(), Ulid.new())
            var openDuring = false
            val probe = object : com.vettid.core.altchan.Attester {
                private val real = RecordingAttester()
                override fun attest(challenge: ByteArray): com.vettid.core.crypto.altchan.DeviceAttest {
                    openDuring = d.transferScanOpen // asked under the scan's lock, after its claim fetch
                    return real.attest(challenge)
                }

                override fun assert(message: ByteArray): com.vettid.core.crypto.altchan.DeviceAssertion = error("not used")
            }
            assertTrue("the scan fails", runCatching { d.startTransfer(link, probe) }.isFailure)
            assertTrue("the relay was asked", refused.get() > 0)
            assertTrue("open while under way", openDuring)
            assertFalse("not open after it ended", d.transferScanOpen)
            assertEquals("the expiry as it was", before, d.issuedTokenExpMs)
            assertFalse("no vault pinned", d.hasVault)
            d.stop()
            val reloaded = VaultDevice.load(config(store), secrets)!!
            assertEquals("nor in the file", before, reloaded.issuedTokenExpMs)
            assertFalse(reloaded.hasVault)
            reloaded.stop()
        }
    }

    /**
     * (The blind reviews of #335, Opus M1) A drop whose save fails (here the member's Cancel, [VaultDevice.abandonTransfer])
     * leaves the file holding the open transfer: the device stops, and a later forget is still guarded
     * ([VaultDevice.forgetIfTransferOpen] forgets it alone, so a store that cannot be cleared stops it), whatever memory says.
     */
    @Test
    fun aDropWhoseSaveFailsStillGuardsTheForget() = runBlocking<Unit> {
        withTimeout(30_000) {
            val inner = InMemoryDeviceStateStore()
            var failSave = false
            var failClear = false
            val store = object : DeviceStateStore {
                override fun load() = inner.load()
                override fun save(state: ByteArray) {
                    if (failSave) throw java.io.IOException("no space left")
                    inner.save(state)
                }
                override fun clear() {
                    if (failClear) throw java.io.IOException("read-only")
                    inner.clear()
                }
            }
            val secrets = appSecrets()
            val d = VaultDevice.create(config(store), secrets)
            val link = transferLink(FakeVault(), Ulid.new())
            d.startTransfer(link, RecordingAttester())
            nextDeposit()
            val started = d.transferInPending!!.startedAt
            failSave = true
            assertTrue("the drop fails", runCatching { d.abandonTransfer() }.isFailure)
            failClear = true
            assertTrue("the forget is guarded and stops", runCatching { d.forgetIfTransferOpen() }.isFailure)
            val reloaded = VaultDevice.load(config(inner), secrets)!!
            assertEquals("the file still holds the open transfer", started, reloaded.transferInPending?.startedAt)
            reloaded.stop()
        }
    }

    /**
     * (#335's re-check) A device stopped by a drop it could not save says so ([VaultDevice.stopped], so the app drops it
     * through the guard before a new scan) and never collects again (Fable L5: its handle would ack every message unread).
     */
    @Test
    fun aDeviceStoppedByAnUnsavedDropSaysSoAndNeverCollects() = runBlocking<Unit> {
        withTimeout(30_000) {
            val inner = InMemoryDeviceStateStore()
            var failSave = false
            val store = object : DeviceStateStore {
                override fun load() = inner.load()
                override fun save(state: ByteArray) {
                    if (failSave) throw java.io.IOException("no space left")
                    inner.save(state)
                }
                override fun clear() = inner.clear()
            }
            val d = VaultDevice.create(config(store), appSecrets())
            d.startTransfer(transferLink(FakeVault(), Ulid.new()), RecordingAttester())
            nextDeposit()
            assertFalse(d.stopped)
            failSave = true
            assertTrue("the drop fails", runCatching { d.abandonTransfer() }.isFailure)
            assertTrue("stopped", d.stopped)
            val job = d.start(this)
            assertTrue("no collection started", job.isCompleted)
        }
    }

    /** (#335, Opus Low-1) A forgotten device's one-off collects (the settlement's, the deadline's) take and ack nothing. */
    @Test
    fun aForgottenDevicesCollectsAckNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            queued.add(v.transferPaired(d))
            d.forget()
            assertEquals(0, d.collectOnce())
            assertEquals(0, d.pollOnce())
            assertNull("nothing acked", acked.poll(300, TimeUnit.MILLISECONDS))
            assertEquals("still waiting on the relay", 1, queued.size)
        }
    }

    /** (The blind reviews of #335, Fable L1) The guard is decided under the device's lock: nothing open, nothing forgotten. */
    @Test
    fun forgetIfTransferOpenForgetsOnlyAnOpenTransfer() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = appSecrets()
            val idle = VaultDevice.create(config(store), secrets)
            val before = store.load()?.toList()
            assertFalse("nothing open: left as it is", idle.forgetIfTransferOpen())
            assertEquals("the file is kept", before, store.load()?.toList())
            idle.stop()
            val d = VaultDevice.create(config(store), secrets)
            d.startTransfer(transferLink(FakeVault(), Ulid.new()), RecordingAttester())
            nextDeposit()
            assertTrue("an open transfer: forgotten", d.forgetIfTransferOpen())
            assertNull("the file is gone", store.load())
        }
    }

    /**
     * The scan of a different code before minute 10, after a restart: the open transfer reloaded from the file is dropped
     * first (its attested key named once), and the new vault gets a secret the first code's vault never saw.
     */
    @Test
    fun aScanAfterARestartThatReplacesAnOpenTransferDropsItFirst() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = appSecrets()
            val phone = PhoneKeyStandIn(store)
            val d = VaultDevice.create(config(store, transferDropped = phone::onDrop), secrets)
            val hostile = FakeVault()
            d.scan(hostile, phone, "att-1")
            val sent = hostile.secretIn(nextDeposit().second)
            d.stop()
            val reloaded = VaultDevice.load(config(store, transferDropped = phone::onDrop), secrets)!!
            val real = FakeVault()
            reloaded.scan(real, phone, "att-2")
            assertFalse(sent.contentEquals(real.secretIn(nextDeposit().second)))
            assertEquals(listOf(listOf("att-1")), phone.drops.toList())
            reloaded.stop()
        }
    }

    /**
     * (review M2) A rejection that arrived while the settlement collected is still in the device's inbox after the
     * handler dropped the handshake: the wait that follows (`awaitTransfer`) ends with [PairingRejectedException].
     */
    @Test
    fun aRejectionHandledBeforeTheWaitStillEndsItAsRejected() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            d.handle(v.seal("device.pair.rejected", "{}"))
            assertNull(d.transferInPending)
            assertTrue(
                runCatching { d.awaitTransfer(java.time.Duration.ofMillis(50)) }.exceptionOrNull() is PairingRejectedException,
            )
        }
    }

    /**
     * (recheck) A collect returns [m1, device.paired] and m1's ack is refused: the batch is still handled, so the
     * device.paired is applied (the unacked m1 comes again after its lease and is dropped as seen).
     */
    @Test
    fun aFailedAckDoesNotStopTheRestOfTheBatch() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            batchSize = 2
            refuseAck = true
            queued.add(v.seal("test.noop", "{}"))
            queued.add(v.transferPaired(d))
            assertEquals(2, d.collectOnce())
            assertTrue("the device.paired behind the unacked message was applied", d.transferInPending!!.paired)
            assertEquals("dev-2", d.deviceId)
            refuseAck = false
            batchSize = 1
            serveMailbox = false
        }
    }

    /**
     * The collector's in-flight request cut by a stop (a reconnect, a restart) is counted ([VaultDevice.collectorCuts]) for the
     * transfer's settlement window; a stop with no request out is not.
     */
    @Test
    fun stoppingTheCollectionWithARequestOutIsACut() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.stop() // nothing running
            assertEquals(0L, d.collectorCuts)
            leaseGate = java.util.concurrent.CountDownLatch(1)
            queued.add(v.transferPaired(d))
            d.start(scope)
            while (queued.isNotEmpty()) kotlinx.coroutines.delay(10) // the collection's request is out, holding it
            assertNotNull(d.collectRequestSince)
            d.stop()
            while (d.collectorCuts == 0L) kotlinx.coroutines.delay(10) // counted by the cancelled round
            kotlinx.coroutines.delay(300)
            assertEquals("exactly once", 1L, d.collectorCuts)
            leaseGate!!.countDown()
            scope.cancel()
            leaseGate = null
            serveMailbox = false
        }
    }

    /**
     * The collector's request that fails with an I/O error that is not a relay status (a lost response) may have been handed
     * a message and is counted as a cut; a request answered with a relay status is not.
     */
    @Test
    fun aCollectorRequestLostToAnIoErrorIsACutAStatusIsNot() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            // A status (403): terminal for the collector, nothing handed out: no cut.
            refuseCollect = RelayException.TOKEN_REVOKED
            d.start(scope)
            while (d.collecting) kotlinx.coroutines.delay(10)
            assertEquals("a relay status is not a cut", 0L, d.collectorCuts)
            refuseCollect = null
            // A lost response: a cut.
            dropCollect = true
            d.start(scope)
            while (d.collectorCuts == 0L) kotlinx.coroutines.delay(10)
            assertTrue(d.collectorCuts >= 1L)
            dropCollect = false
            d.stop()
            scope.cancel()
            serveMailbox = false
        }
    }

    /**
     * A batch [m1, m2] whose first ack is refused with a relay status aborts the rest of the batch: m2 (possibly the
     * device.paired) stays leased and unhandled, so the collector's request counts as lost. (A status on the request itself,
     * before any message, does not: see the test above.)
     */
    @Test
    fun aRefusedAckMidBatchLeavesTheRestLeasedAndIsACut() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            batchSize = 2
            refuseAck = true
            queued.add(v.seal("test.noop", "{}"))
            queued.add(v.transferPaired(d))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            while (d.collecting) kotlinx.coroutines.delay(10) // the refused ack ends the collection
            assertEquals(1L, d.collectorCuts)
            refuseAck = false
            batchSize = 1
            scope.cancel()
            serveMailbox = false
        }
    }

    /**
     * The collection's job cancelled (its scope ended, not [VaultDevice.stop]) with a request out is a cut too: counted
     * where the round is cancelled.
     */
    @Test
    fun theCollectionsScopeEndingWithARequestOutIsACut() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            leaseGate = java.util.concurrent.CountDownLatch(1)
            queued.add(v.transferPaired(d))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            while (queued.isNotEmpty()) kotlinx.coroutines.delay(10) // the request is out, holding the message
            assertNotNull(d.collectRequestSince)
            scope.cancel() // not stop()
            leaseGate!!.countDown()
            while (d.collectorCuts == 0L) kotlinx.coroutines.delay(10) // counted when the cancelled round unwinds
            assertEquals(1L, d.collectorCuts)
            leaseGate = null
            serveMailbox = false
        }
    }

    /**
     * Exactly one collect response is lost; the client's own retry gets `[]` and the round succeeds (the message it carried is
     * leased to the lost request). The loss is counted all the same, and the collection goes on.
     */
    @Test
    fun aLostCollectResponseHiddenByTheRetryIsStillACut() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            dropNextCollect.set(true)
            d.start(scope)
            while (d.collectorCuts == 0L) kotlinx.coroutines.delay(10)
            assertTrue(d.collectorCuts >= 1L)
            assertTrue("the retry succeeded: still collecting", d.collecting)
            scope.cancel()
            serveMailbox = false
        }
    }

    /**
     * The age of the collection's in-flight request is on the elapsed clock (which runs through a suspend), not on
     * `System.nanoTime()` (which does not): after a deep sleep the request still reads as old, so the settlement keeps waiting
     * for its lease.
     */
    @Test
    fun theCollectorRequestsAgeCountsAcrossASuspend() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            leaseGate = java.util.concurrent.CountDownLatch(1)
            queued.add(v.transferPaired(d))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            while (queued.isNotEmpty()) kotlinx.coroutines.delay(10) // the request is out
            assertNotNull(d.collectRequestSince)
            val before = elapsed
            elapsed += 60_000 // a deep sleep: the elapsed clock jumps, nanoTime barely moves
            val age = d.collectLastSendAgeMs
            assertTrue("age counts the suspend: $age", age != null && age >= 60_000)
            elapsed = before
            leaseGate!!.countDown()
            scope.cancel()
            leaseGate = null
            serveMailbox = false
        }
    }

    /**
     * (#307 follow-up 3) After stop() and start(), the stopped collection's round ends late (its `finally` runs after the new
     * round went out): it must not clear the new round's request ([VaultDevice.collectRequestSince]) or count as the new
     * collection's round ending, or the settlement would stop waiting for a round that may hold the device.paired. The old
     * collection runs on a thread held busy until the new round is out, so its end comes last.
     */
    @Test
    fun aStoppedCollectionsRoundEndingLateDoesNotClearTheNewRound() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            leaseGate = java.util.concurrent.CountDownLatch(1)
            val oldThread = java.util.concurrent.Executors.newSingleThreadExecutor()
            val oldScope = CoroutineScope(SupervisorJob() + oldThread.asCoroutineDispatcher())
            val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            queued.add(v.seal("test.noop", "{}"))
            val old = d.start(oldScope)
            while (queued.isNotEmpty()) kotlinx.coroutines.delay(10) // the old round is out, holding a message
            assertNotNull(d.collectRequestSince)
            val busy = java.util.concurrent.CountDownLatch(1)
            val held = java.util.concurrent.CountDownLatch(1)
            oldThread.execute {
                held.countDown()
                busy.await(10, TimeUnit.SECONDS)
            }
            held.await(10, TimeUnit.SECONDS)
            d.stop() // the old round's end is queued behind the busy thread
            queued.add(v.seal("test.noop", "{}"))
            d.start(newScope)
            while (queued.isNotEmpty()) kotlinx.coroutines.delay(10) // the new round is out, holding a message
            assertNotNull(d.collectRequestSince)
            busy.countDown()
            old.join() // the old round's finally ran: onRequest(false), late
            assertNotNull("the new round is still out", d.collectRequestSince)
            assertNull(
                "the settlement still waits for the new round",
                kotlinx.coroutines.withTimeoutOrNull(300) { d.awaitCollectorRound() },
            )
            leaseGate!!.countDown()
            d.stop()
            newScope.cancel()
            oldScope.cancel()
            oldThread.shutdown()
            leaseGate = null
            serveMailbox = false
        }
    }

    /**
     * (#307 review F3) A round's end writes [VaultDevice.collectRequestSince] under the monitor stop() and start() hold, so no
     * stop() and start() can come between its collection-number check and its write. While the test holds that monitor, a
     * round that is out and fails (a lost response, then the client's retries) cannot clear the request.
     */
    @Test
    fun aRoundsEndWritesTheRequestUnderTheDevicesMonitor() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            dropCollect = true
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            var checked = false
            while (!checked) {
                while (d.collectRequestSince == null) kotlinx.coroutines.delay(5)
                synchronized(d) {
                    if (d.collectRequestSince != null) {
                        Thread.sleep(3_000) // the round fails meanwhile (lost response and retries): its end waits for us
                        assertNotNull("written under the device's monitor", d.collectRequestSince)
                        checked = true
                    }
                }
            }
            dropCollect = false
            d.stop()
            scope.cancel()
            serveMailbox = false
        }
    }

    /**
     * (Call A) Each cut is described for the settlement: its number (as [VaultDevice.collectorCuts] counts it), how long ago
     * its request was written and its long-poll wait (the relay may still hand it a message up to the wait after the send).
     * The collector's request written at 1 s (elapsed clock) is lost: at 4 s it was written 3 s ago, with a 25 s wait.
     */
    @Test
    fun aCutIsDescribedByItsRequestsSendPlusWait() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            elapsed = 1_000
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            dropNextCollect.set(true)
            d.start(scope)
            while (d.collectorCuts == 0L) kotlinx.coroutines.delay(10)
            elapsed = 4_000
            assertEquals(CollectorCut(1L, 3_000L, RelayClient.DEFAULT_WAIT_S * 1_000), d.collectCutsMs.first())
            scope.cancel()
            elapsed = 0
            serveMailbox = false
        }
    }

    /** (R2) The collection keeps a short history of its send times, not only the latest: rounds that ended stay in it. */
    @Test
    fun theCollectorKeepsAHistoryOfItsSendTimes() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            v.answerTransfer(d)
            serveMailbox = true
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.start(scope)
            while (d.collectSendsMs.size < 3) kotlinx.coroutines.delay(20)
            elapsed += 1_000
            assertEquals("oldest first", d.collectSendsMs.map { it.first }.sorted().reversed(), d.collectSendsMs.map { it.first })
            assertTrue(d.collectSendsMs.all { it.first >= 1_000 && it.second > 0 })
            scope.cancel()
            serveMailbox = false
        }
    }

    /** 0.10.5: device.pair.rejected ends the new phone's wait; it can scan a new code afterwards. */
    @Test
    fun aRejectedTransferEndsTheWait() = runBlocking<Unit> {
        withTimeout(30_000) {
            val v = FakeVault()
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            val p = PendingInit.open(nextDeposit().second, { k -> if (k == v.kem.publicKey.kid) v.kem else null }, Instant.now())
            val (r, env) = p.respond(ResponderConfig(identity = v.ik, token = v.tokenFor(d), policy = Policy.VAULT_TO_DEVICE, collectSender = d.relayAddr.pk()))
            d.handle(v.msg(env))
            v.keyring.activate(r.handleFin(nextDeposit().second, d.relayAddr.pk(), Instant.now()).epoch, Instant.now())
            val waiting = async(Dispatchers.IO) { runCatching { d.awaitTransfer(java.time.Duration.ofSeconds(10)) } }
            d.handle(v.seal("device.pair.rejected", "{}"))
            assertTrue(waiting.await().exceptionOrNull() is PairingRejectedException)
            assertNull(d.pairingSas.value)
            assertNull(d.deviceId)
            d.abandonTransfer()
            assertTrue(!d.hasVault)
            // A new code works.
            d.startTransfer(transferLink(v, Ulid.new()), RecordingAttester())
            assertEquals(v.mailbox, nextDeposit().first)
        }
    }

    /**
     * STAGING-TIME-SCALE §4 item 4: a transfer bundle whose time scale this build does not accept is refused before the
     * app is asked for anything and before an hs.init is sent; a staging build takes 24 and hands it on.
     */
    @Test
    fun aTransferBundlesTimeScaleIsCheckedBeforeAnythingIsSent() = runBlocking<Unit> {
        val v = FakeVault()
        val prod = VaultDevice.create(config(InMemoryDeviceStateStore(), trust = com.vettid.core.altchan.AltTrust(emptyList(), emptyList(), releaseLog = null)), DeviceSecrets.generate())
        val e = assertThrows(com.vettid.core.altchan.AltRefusedException::class.java) {
            runBlocking { prod.startTransfer(transferLink(v, Ulid.new(), timeScale = 24), RecordingAttester()) { error("asked") } }
        }
        assertEquals(com.vettid.core.altchan.AltRefusedException.Reason.TIME_SCALE, e.reason)
        assertNull(deposits.poll(200, TimeUnit.MILLISECONDS))
        assertTrue(!prod.hasVault)
        val staging = com.vettid.core.altchan.AltTrust(emptyList(), emptyList(), com.vettid.core.altchan.AltTrust.STAGING_SCALES, releaseLog = null)
        val d = VaultDevice.create(config(InMemoryDeviceStateStore(), trust = staging), DeviceSecrets.generate())
        var seen: Long? = null
        d.startTransfer(transferLink(v, Ulid.new(), timeScale = 24), RecordingAttester()) { t ->
            seen = t.timeScale
            null
        }
        assertEquals(24L, seen)
        assertEquals(v.mailbox, nextDeposit().first)
    }

    @Test
    fun onlyAnUnexpiredAppTransferCodeIsUsed() = runBlocking<Unit> {
        val v = FakeVault()
        val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
        assertThrows(NotATransferCodeException::class.java) { runBlocking { d.startTransfer("not a link", RecordingAttester()) } }
        val desktop = transferLink(v, Ulid.new(), InviteKind.DESKTOP)
        assertThrows(NotATransferCodeException::class.java) { runBlocking { d.startTransfer(desktop, RecordingAttester()) } }
        val expired = transferLink(v, Ulid.new(), exp = Instant.now().minusSeconds(5))
        val e = assertThrows(NotATransferCodeException::class.java) { runBlocking { d.startTransfer(expired, RecordingAttester()) } }
        assertTrue(e.expired)
        assertNull(deposits.poll(200, TimeUnit.MILLISECONDS))
    }

    /** Fills the device's credential (one blob, an empty UTK pool), as [credentialOperationsSealToUtksAndKeepTheBlob]. */
    private suspend fun CoroutineScope.withCredential(d: VaultDevice, v: FakeVault, api: VaultApi) {
        val utk = KemPrivateKey.generate()
        val create = async(Dispatchers.IO) { api.credentialCreate("password one") }
        val get = v.open(nextDeposit().second)
        val utkJson = """{"utk_id":"00112233445566aa","ek":"${Base64s.encodeStd(utk.publicKey.bytes())}","expires_at":"2099-01-01T00:00:00.000Z"}"""
        d.handle(v.seal(get.type, """{"utks":[$utkJson]}""", re = get.id, status = Inner.STATUS_OK))
        val cr = v.open(nextDeposit().second)
        d.handle(v.seal(cr.type, """{"credential":"QkxPQg==","version":1,"key":"k","utks":[]}""", re = cr.id, status = Inner.STATUS_OK))
        val ack = v.open(nextDeposit().second)
        d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
        create.await()
    }

    /**
     * VAULT-MESSAGING 0.27.0 §6.7.1 step 3, §11.7.1: `device.transfer.pending` brings the new app's signer class and
     * `signer_changed`; an approval without `signer` is answered `signer_unconfirmed`. (0.52.0, ANDROID-PLAN 0.1.58)
     * Its UTK is spent all the same: the retry, which names the class, is sealed to a fresh one.
     */
    @Test
    fun aTransferApprovalNamesTheSignerAndAnUnconfirmedOneSpendsItsUtk() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            withCredential(d, v, api)
            val pending = async(Dispatchers.Unconfined, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                api.awaitTransferPending("t-1", java.time.Duration.ofSeconds(5))
            }
            d.handle(v.seal("device.transfer.pending", """{"transfer_id":"t-1","name":"Pixel 10","sas":"123456","signer":"google_play","signer_changed":true}"""))
            assertEquals(TransferPending("t-1", "Pixel 10", "123456", "google_play", true), pending.await())

            // An approval as a build from before 0.27.0 sends it: no `signer`.
            val utk = KemPrivateKey.generate()
            val first = async(Dispatchers.IO) { runCatching { api.transferApprove("t-1", "246802", "password one") } }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            val utkJson = """{"utk_id":"00112233445566cc","ek":"${Base64s.encodeStd(utk.publicKey.bytes())}","expires_at":"2099-01-01T00:00:00.000Z"}"""
            d.handle(v.seal(get.type, """{"utks":[$utkJson]}""", re = get.id, status = Inner.STATUS_OK))
            val a1 = v.open(nextDeposit().second)
            assertEquals("device.transfer.approve", a1.type)
            val b1 = StrictJson.parseObject(a1.body)
            assertEquals("t-1", b1.string("transfer_id"))
            assertEquals("00112233445566cc", b1.string("utk_id"))
            assertTrue("signer" !in b1.members)
            d.handle(
                v.msg(
                    v.keyring.current()!!.seal(
                        Inner(id = Ulid.new(), type = a1.type, ts = Instant.now(), re = a1.id, status = Inner.STATUS_ERROR,
                            error = com.vettid.core.crypto.envelope.InnerError("signer_unconfirmed")),
                    ),
                ),
            )
            val e = first.await().exceptionOrNull() as VaultOpException
            assertEquals("signer_unconfirmed", e.code)
            // The UTK is spent: it never goes back to the pool.
            assertEquals(0, d.utkCount)

            // The retry, with the member's confirmation: a fresh UTK (the pool is empty: credential.utk.get), and the class.
            val second = async(Dispatchers.IO) { api.transferApprove("t-1", "246802", "password one", signer = "google_play") }
            val get2 = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get2.type)
            val utk2 = KemPrivateKey.generate()
            d.handle(v.seal(get2.type, """{"utks":[${utkEntry("00112233445566dd", utk2)}]}""", re = get2.id, status = Inner.STATUS_OK))
            val a2 = v.open(nextDeposit().second)
            assertEquals("device.transfer.approve", a2.type)
            val b2 = StrictJson.parseObject(a2.body)
            assertEquals("00112233445566dd", b2.string("utk_id"))
            assertEquals("google_play", b2.string("signer"))
            assertEquals("t-1", b2.string("transfer_id"))
            val payload = StrictJson.parseObject(
                com.vettid.core.crypto.credential.CredentialSeal.openPayload(utk2, v.vaultId, "00112233445566dd", a2.type, a2.id, b2.base64("sealed")),
            )
            assertEquals("246802", payload.string("pin"))
            assertEquals("password one", payload.string("password"))
            assertTrue("signer" !in payload.members) // an outer member, as transfer_id
            d.handle(v.seal(a2.type, "{}", re = a2.id, status = Inner.STATUS_OK))
            second.await()
            assertEquals(0, d.utkCount)
        }
    }

    private fun utkEntry(id: String, k: KemPrivateKey = KemPrivateKey.generate()) =
        """{"utk_id":"$id","ek":"${Base64s.encodeStd(k.publicKey.bytes())}","expires_at":"2099-01-01T00:00:00.000Z"}"""

    /** [n] UTKs with distinct ids from [first] (hex, 16 digits). */
    private fun utksJson(n: Int, first: Long = 0x1000) = (0 until n).joinToString(",", "[", "]") { utkEntry("%016x".format(first + it)) }

    private suspend fun refuse(d: VaultDevice, v: FakeVault, req: Inner, code: String) = d.handle(
        v.msg(
            v.keyring.current()!!.seal(
                Inner(id = Ulid.new(), type = req.type, ts = Instant.now(), re = req.id, status = Inner.STATUS_ERROR,
                    error = com.vettid.core.crypto.envelope.InnerError(code)),
            ),
        ),
    )

    /**
     * VAULT-MESSAGING 0.52.0 §3.5.4, ANDROID-PLAN 0.1.58 point 1: a UTK is spent when it is sent. After each refusal the
     * pool is one UTK smaller and the next attempt presents another `utk_id`.
     */
    @Test
    fun aRefusalSpendsTheUtkAndTheNextAttemptTakesAnother() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            withCredential(d, v, api)
            val codes = listOf(
                "forbidden", "credential_required", "owner_check_required", "credential_frozen", "rotation_required", "signer_unconfirmed",
            )
            val first = async(Dispatchers.IO) { runCatching { api.transferApprove("t-1", "246802", "password one") } }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            d.handle(v.seal(get.type, """{"utks":${utksJson(codes.size)}}""", re = get.id, status = Inner.STATUS_OK))
            val seen = mutableSetOf<String>()
            var pending = first
            codes.forEachIndexed { i, code ->
                val a = v.open(nextDeposit().second)
                assertEquals("device.transfer.approve", a.type)
                assertTrue(seen.add(StrictJson.parseObject(a.body).string("utk_id")))
                refuse(d, v, a, code)
                assertEquals(code, (pending.await().exceptionOrNull() as VaultOpException).code)
                assertEquals(code, codes.size - i - 1, d.utkCount)
                if (i < codes.size - 1) {
                    pending = async(Dispatchers.IO) { runCatching { api.transferApprove("t-1", "246802", "password one") } }
                }
            }
            assertEquals(codes.size, seen.size)
        }
    }

    /** ANDROID-PLAN 0.1.58 point 1: a retransmission of the same request (the same inner id) carries the same UTK. */
    @Test
    fun aRetransmissionCarriesTheSameUtk() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofSeconds(1))
            val api = VaultApi(d)
            withCredential(d, v, api)
            val approve = async(Dispatchers.IO) { api.transferApprove("t-1", "246802", "password one") }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":${utksJson(2)}}""", re = get.id, status = Inner.STATUS_OK))
            val a1 = v.open(nextDeposit().second)
            // No answer: the same request goes again after the timeout.
            val a2 = v.open(nextDeposit().second)
            assertEquals(a1.id, a2.id)
            assertEquals(StrictJson.parseObject(a1.body).string("utk_id"), StrictJson.parseObject(a2.body).string("utk_id"))
            d.handle(v.seal(a2.type, "{}", re = a2.id, status = Inner.STATUS_OK))
            approve.await()
            assertEquals(1, d.utkCount)
        }
    }

    /**
     * ANDROID-PLAN 0.1.58 point 2: `credential.utk.get` returns no UTK while the pool is empty: exactly one
     * `{"resync": true}`, and the pool keeps the 20 UTKs it returns (one of them presented at once).
     */
    @Test
    fun anEmptyPoolOnBothSidesResyncsOnce() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            withCredential(d, v, api)
            val approve = async(Dispatchers.IO) { api.transferApprove("t-1", "246802", "password one") }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            assertFalse(StrictJson.parseObject(get.body).has("resync"))
            d.handle(v.seal(get.type, """{"utks":[]}""", re = get.id, status = Inner.STATUS_OK))
            val resync = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", resync.type)
            assertTrue(StrictJson.parseObject(resync.body).bool("resync"))
            d.handle(v.seal(resync.type, """{"utks":${utksJson(20)}}""", re = resync.id, status = Inner.STATUS_OK))
            val a = v.open(nextDeposit().second)
            assertEquals("device.transfer.approve", a.type)
            assertEquals("%016x".format(0x1000), StrictJson.parseObject(a.body).string("utk_id"))
            d.handle(v.seal(a.type, "{}", re = a.id, status = Inner.STATUS_OK))
            approve.await()
            assertEquals(19, d.utkCount)
        }
    }

    /** A resync answered `too_soon`, or with an empty list again: no second resync; the code is thrown. */
    @Test
    fun aFailedResyncIsNotRepeated() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            withCredential(d, v, api)
            for (answer in listOf("too_soon", "empty")) {
                val approve = async(Dispatchers.IO) { runCatching { api.transferApprove("t-1", "246802", "password one") } }
                val get = v.open(nextDeposit().second)
                d.handle(v.seal(get.type, """{"utks":[]}""", re = get.id, status = Inner.STATUS_OK))
                val resync = v.open(nextDeposit().second)
                assertTrue(StrictJson.parseObject(resync.body).bool("resync"))
                if (answer == "too_soon") {
                    refuse(d, v, resync, "too_soon")
                } else {
                    d.handle(v.seal(resync.type, """{"utks":[]}""", re = resync.id, status = Inner.STATUS_OK))
                }
                val e = approve.await().exceptionOrNull() as VaultOpException
                assertEquals("credential.utk.get", e.type)
                assertEquals(if (answer == "too_soon") "too_soon" else "utk_empty", e.code)
                // Nothing more was sent for that request.
                assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
                assertEquals(0, d.utkCount)
            }
        }
    }

    /** UTKs left in the pool: the request presents one of them; no `credential.utk.get`, no resync. */
    @Test
    fun aPoolThatStillHoldsUtksIsNotResynced() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            withCredential(d, v, api)
            val first = async(Dispatchers.IO) { api.transferApprove("t-1", "246802", "password one") }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":${utksJson(2)}}""", re = get.id, status = Inner.STATUS_OK))
            val a1 = v.open(nextDeposit().second)
            d.handle(v.seal(a1.type, "{}", re = a1.id, status = Inner.STATUS_OK))
            first.await()
            val second = async(Dispatchers.IO) { api.transferApprove("t-1", "246802", "password one") }
            val a2 = v.open(nextDeposit().second)
            assertEquals("device.transfer.approve", a2.type)
            d.handle(v.seal(a2.type, "{}", re = a2.id, status = Inner.STATUS_OK))
            second.await()
            assertEquals(0, d.utkCount)
        }
    }

    /** A pending from a vault before 0.27.0, or for an app without a signer, has neither member. */
    @Test
    fun aTransferPendingWithoutSignerMembersIsUnchanged() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            for ((body, expected) in listOf(
                """{"transfer_id":"t-2","name":"Old","sas":"654321"}""" to TransferPending("t-2", "Old", "654321", null, false),
                """{"transfer_id":"t-2","name":"Old","sas":"654321","signer":"vettid","signer_changed":false}""" to
                    TransferPending("t-2", "Old", "654321", "vettid", false),
                // Not a boolean: not a confirmation the app may skip silently, but nothing it can act on either.
                """{"transfer_id":"t-2","name":"Old","sas":"654321","signer":"vettid","signer_changed":"true"}""" to
                    TransferPending("t-2", "Old", "654321", "vettid", false),
            )) {
                val pending = async(Dispatchers.Unconfined, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    api.awaitTransferPending("t-2", java.time.Duration.ofSeconds(5))
                }
                d.handle(v.seal("device.transfer.pending", body))
                assertEquals(expected, pending.await())
            }
        }
    }

    /** A test attester with a "Keystore" chain: [attest] makes a new one, [chain] returns it (§11.7.1). */
    private class ChainAttester : com.vettid.core.altchan.Attester {
        private val pair: java.security.KeyPair = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        var kept: List<ByteArray>? = null
        var generation = 0

        override fun attest(challenge: ByteArray): com.vettid.core.crypto.altchan.DeviceAttest {
            generation++
            kept = listOf(ByteArray(600) { generation.toByte() }, ByteArray(500) { 0x7f })
            return com.vettid.core.crypto.altchan.DeviceAttest.android(kept!!)
        }

        override fun assert(message: ByteArray): com.vettid.core.crypto.altchan.DeviceAssertion =
            com.vettid.core.crypto.altchan.DeviceAssertion.android(
                java.security.Signature.getInstance("SHA256withECDSA").run {
                    initSign(pair.private)
                    update(message)
                    sign()
                },
            )

        override fun chain(): List<ByteArray>? = kept
    }

    /**
     * VAULT-MESSAGING 0.27.0 §11.7.1: every unlock carries the device key's chain while the vault has not shown this
     * app a signer in `device.list`; it stops once it has (kept across a restart), and starts again after a new
     * attestation (a new key) and after an unlock answered `signer_refused`.
     */
    /**
     * (VAULT-MESSAGING §11.14.9 step 2) An unlock built and then not posted (its PIN may no longer be the one the vault
     * expects) leaves nothing behind: the standing token's issue goes back to what it was, kept across a restart, and no
     * pending unlock remains; but a token minted since the build (the vault's refresh) keeps its expiry, also from 0.
     */
    @Test
    @Suppress("LongMethod")
    fun aDiscardedUnlockLeavesNothingRecorded() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val pcr0 = "a3".repeat(48)
            val etk = KemPrivateKey.generate()
            val pair = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val entry = JsonBuilder().uint("release", 3).string("pcr0", pcr0).string("pcr1", "13".repeat(48)).string("pcr2", "23".repeat(48))
                .string("seal_key", "arn:aws:kms:us-east-1:111122223333:key/test").string("status", "active")
                .string("published_at", "2026-10-01T00:00:00Z").string("notes", "https://vettid.org/releases/3").build()
            val doc = JsonBuilder().uint("v", 1).uint("serial", 7).string("issued_at", "2026-10-01T00:00:00Z").raw("releases", "[$entry]").bytes()
            val der = java.security.Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private)
                update(com.vettid.core.attestation.manifest.ReleaseManifest.LABEL.toByteArray())
                update(0)
                update(doc)
                sign()
            }
            val raw = org.bouncycastle.asn1.ASN1Sequence.getInstance(der).let { seq ->
                seq.map { org.bouncycastle.util.BigIntegers.asUnsignedByteArray(32, (it as org.bouncycastle.asn1.ASN1Integer).value) }.reduce { a, b -> a + b }
            }
            val key = com.vettid.core.attestation.manifest.ManifestKey(pair.public.encoded)
            val served = JsonBuilder().string("manifest", Base64s.encodeStd(doc)).base64("sig", raw).string("key_id", key.keyId).bytes()
            val manifest = com.vettid.core.attestation.manifest.ManifestVerifier(listOf(key), null).verify(served)
            val enclave = com.vettid.core.attestation.VerifiedEnclave(
                com.vettid.core.crypto.altchan.Descriptor.parse(
                    com.vettid.core.crypto.altchan.Descriptor.marshal("inst-a", etk.publicKey, pcr0, Instant.now().plusSeconds(3600)),
                ),
                com.vettid.core.attestation.nitro.Measurements(pcr0, "13".repeat(48), "23".repeat(48)),
                manifest.byPcr0(pcr0)!!,
            )
            val att = ChainAttester().apply { attest(ByteArray(32)) }

            val options = com.vettid.core.altchan.UnlockOptions()
            val before = d.issuedTokenExpMs
            // (Release L) A vault.status asked for before this unlock was built, answered after it: its unlock_id names
            // the opening before and is not applied (second review of #190, F1).
            val id = "00112233445566778899aabbccddeeff"
            d.noteUnlockId(id, d.openingMark())
            assertEquals(id, d.unlockId)
            val markBefore = d.openingMark()
            val b = d.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)
            assertNull("building an unlock ends the name it knew", d.unlockId)
            d.noteUnlockId(id, markBefore)
            assertNull("a late answer from the opening before is not taken", d.unlockId)
            d.noteUnlockId(id, d.openingMark())
            assertEquals("one asked for since is", id, d.unlockId)
            // Defect 2 of the iOS mirror's review: the dead name is forgotten, and only if it is still the one held.
            d.forgetUnlockId("ffeeddccbbaa99887766554433221100")
            assertEquals("another name is left", id, d.unlockId)
            val m2 = d.openingMark()
            d.forgetUnlockId(id)
            assertNull(d.unlockId)
            d.noteUnlockId(id, m2)
            assertNull("an answer in flight is not applied after the name was forgotten", d.unlockId)
            d.noteUnlockId(id, d.openingMark())
            assertTrue("the build issued a standing token", d.issuedTokenExpMs != before)
            d.discardUnlock(b)
            assertEquals(before, d.issuedTokenExpMs)
            assertEquals(before, VaultDevice.load(config(store), secrets)!!.issuedTokenExpMs)
            val e = runCatching { d.openUnlockResult(ByteArray(8)) }.exceptionOrNull()
            assertTrue("$e", e is VaultStateException && e.message!!.contains("no pending unlock"))
            // A newer token minted between the build and the discard (the vault's relay.token.refresh) reached the vault:
            // its expiry stays.
            val b2 = d.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)
            val built = d.issuedTokenExpMs
            kotlinx.coroutines.delay(20)
            d.handle(v.seal("relay.token.refresh", "{}"))
            val minted = d.issuedTokenExpMs
            assertTrue("a newer token was minted", minted > built)
            d.discardUnlock(b2)
            assertEquals(minted, d.issuedTokenExpMs)
            assertEquals(minted, VaultDevice.load(config(store), secrets)!!.issuedTokenExpMs)

            // The case where restoring would harm: no standing token issued yet (0: maintain() never re-issues then).
            val zeroStore = InMemoryDeviceStateStore()
            zeroStore.save(String(store.load()!!).replace(Regex("\"issuedExpMs\":[0-9]+"), "\"issuedExpMs\":0").toByteArray())
            val z = VaultDevice.load(config(zeroStore), secrets)!!
            assertEquals(0L, z.issuedTokenExpMs)
            // Discarded with nothing minted since: back to 0.
            z.discardUnlock(z.prepareUnlock("guid-1", "246802", enclave, manifest, att, options))
            assertEquals(0L, z.issuedTokenExpMs)
            // A refresh's mint in between: kept, not put back to 0.
            val b3 = z.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)
            kotlinx.coroutines.delay(20)
            z.handle(v.seal("relay.token.refresh", "{}"))
            val zMinted = z.issuedTokenExpMs
            assertTrue(zMinted > 0)
            z.discardUnlock(b3)
            assertEquals(zMinted, z.issuedTokenExpMs)
        }
    }

    @Test
    fun unlocksCarryTheChainUntilTheVaultShowsASigner() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, _) = pairedDevice(this, store, secrets)
            val pcr0 = "a3".repeat(48)
            val etk = KemPrivateKey.generate()
            val pair = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val entry = JsonBuilder().uint("release", 3).string("pcr0", pcr0).string("pcr1", "13".repeat(48)).string("pcr2", "23".repeat(48))
                .string("seal_key", "arn:aws:kms:us-east-1:111122223333:key/test").string("status", "active")
                .string("published_at", "2026-10-01T00:00:00Z").string("notes", "https://vettid.org/releases/3").build()
            val doc = JsonBuilder().uint("v", 1).uint("serial", 7).string("issued_at", "2026-10-01T00:00:00Z").raw("releases", "[$entry]").bytes()
            val der = java.security.Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private)
                update(com.vettid.core.attestation.manifest.ReleaseManifest.LABEL.toByteArray())
                update(0)
                update(doc)
                sign()
            }
            val raw = org.bouncycastle.asn1.ASN1Sequence.getInstance(der).let { seq ->
                seq.map { org.bouncycastle.util.BigIntegers.asUnsignedByteArray(32, (it as org.bouncycastle.asn1.ASN1Integer).value) }.reduce { a, b -> a + b }
            }
            val key = com.vettid.core.attestation.manifest.ManifestKey(pair.public.encoded)
            val served = JsonBuilder().string("manifest", Base64s.encodeStd(doc)).base64("sig", raw).string("key_id", key.keyId).bytes()
            val manifest = com.vettid.core.attestation.manifest.ManifestVerifier(listOf(key), null).verify(served)
            val enclave = com.vettid.core.attestation.VerifiedEnclave(
                com.vettid.core.crypto.altchan.Descriptor.parse(
                    com.vettid.core.crypto.altchan.Descriptor.marshal("inst-a", etk.publicKey, pcr0, Instant.now().plusSeconds(3600)),
                ),
                com.vettid.core.attestation.nitro.Measurements(pcr0, "13".repeat(48), "23".repeat(48)),
                manifest.byPcr0(pcr0)!!,
            )
            val att = ChainAttester().apply { attest(ByteArray(32)) }

            fun chainOf(dev: VaultDevice, b: com.vettid.core.altchan.BuiltUnlock): List<String>? {
                assertNotNull(dev)
                val (padded, _) = Envelope.openSealed(Envelope.parse(b.request.envelope()), etk)
                val inner = Inner.parse(com.vettid.core.crypto.envelope.Padding.unpadFixed(padded, com.vettid.core.crypto.envelope.Padding.ALT_CHANNEL_REQUEST), Mode.SEALED)
                val a = StrictJson.parseObject(inner.body).obj("device_assertion")
                return if (a.members.containsKey("chain")) a.array("chain").map { (it as com.vettid.core.crypto.json.JsonString).value } else null
            }
            val options = com.vettid.core.altchan.UnlockOptions()
            val sent = att.kept!!.map { Base64s.encodeStd(it) }

            // A vault enrolled before 0.27.0 (or whose device.list this app has not read): the chain, every time.
            assertTrue(!d.signerSeen)
            assertEquals(sent, chainOf(d, d.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)))
            assertEquals(sent, chainOf(d, d.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)))
            // device.list showed no signer: nothing changes.
            d.markSignerSeen(false)
            assertEquals(sent, chainOf(d, d.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)))
            // device.list showed the signer: no chain any more, also after a restart.
            d.markSignerSeen(true)
            assertNull(chainOf(d, d.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)))
            d.stop()
            val again = VaultDevice.load(config(store), secrets)!!
            assertTrue(again.signerSeen)
            assertNull(chainOf(again, again.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)))
            // The entry lost its signer (a vault restored to an older state): the chain again.
            again.markSignerSeen(false)
            assertEquals(sent, chainOf(again, again.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)))
            // An unlock answered signer_refused (a host may have served a header from before the binding): the chain
            // goes out again although device.list had shown a signer, also after a restart; a wrong PIN changes nothing.
            fun result(b: com.vettid.core.altchan.BuiltUnlock, body: String): ByteArray {
                val inner = Inner(id = Ulid.new(), type = "vault.unlock.result", ts = Instant.now(), re = b.request.requestId, status = Inner.STATUS_OK, body = body.toByteArray())
                val padded = com.vettid.core.crypto.envelope.Padding.padFixed(inner.marshal(Mode.SEALED), com.vettid.core.crypto.envelope.Padding.ALT_CHANNEL)
                return Envelope.sealSealed(again.kemKey, Kid.ANONYMOUS, padded).first
            }
            again.markSignerSeen(true)
            val wrongPin = again.prepareUnlock("guid-1", "111111", enclave, manifest, att, options)
            assertNull(chainOf(again, wrongPin))
            assertEquals("bad_pin", again.openUnlockResult(result(wrongPin, """{"ok":false,"code":"bad_pin","header_seq":5,"retry_after":30}""")).code)
            assertTrue(again.signerSeen)
            val refusedUnlock = again.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)
            assertNull(chainOf(again, refusedUnlock))
            // As the vault writes it (retry_after 0), and as the spec shows it (no retry_after).
            val refused = again.openUnlockResult(result(refusedUnlock, """{"ok":false,"code":"signer_refused","header_seq":6,"retry_after":0}"""))
            assertEquals("signer_refused", refused.code)
            assertEquals(0L, refused.retryAfterSeconds)
            assertTrue(!again.signerSeen)
            assertEquals(sent, chainOf(again, again.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)))
            val third = VaultDevice.load(config(store), secrets)!!
            assertTrue(!third.signerSeen)
            val retry = third.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)
            assertEquals(sent, chainOf(third, retry))
            assertEquals("signer_refused", third.openUnlockResult(result(retry, """{"ok":false,"code":"signer_refused","header_seq":6}""")).code)
            assertTrue(!third.signerSeen)
            // A new attestation is a new key: whatever was seen before no longer counts, and the new chain goes out.
            again.markSignerSeen(true)
            again.prepareEnroll("guid-1", "246802", enclave, manifest, att)
            assertTrue(!again.signerSeen)
            assertEquals(2, att.generation)
            assertEquals(att.kept!!.map { Base64s.encodeStd(it) }, chainOf(again, again.prepareUnlock("guid-1", "246802", enclave, manifest, att, options)))
        }
    }

    // --- calls (§10.10; CALLS-PLAN C1) ---

    /** The other member of a call: a device, its vault, and the bodies they would produce. */
    private class CallPeer {
        val device = Ed25519PrivateKey.generate()
        val vault = Ed25519PrivateKey.generate()

        /** The connection's identity as the app shows it (§10.8): what a call is checked against. */
        val pinned: String = com.vettid.core.crypto.IkFingerprint.format(vault.publicKey)

        /** The vouched signatures of a share, with `peer_ik` as this app's own vault adds it. */
        fun vouched(b: JsonBuilder, m: ByteArray, voucher: Ed25519PrivateKey = vault, peerIk: ByteArray = vault.publicKey): JsonBuilder =
            b.base64("device_ik", device.publicKey).base64("device_sig", CallWire.signShare(device, m))
                .base64("vault_sig", voucher.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(device.publicKey, m))).base64("peer_ik", peerIk)
    }

    private val sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"

    private fun FakeVault.ice(b: JsonBuilder, callId: String, exp: Instant = Instant.now().plusSeconds(21_600)): JsonBuilder {
        val cfg = CallWire.marshalIce(CallWire.IceConfig(callId, Instant.ofEpochSecond(exp.epochSecond), emptyList()))
        return b.base64("ice_config", cfg).base64("ice_sig", ik.sign(CallWire.LABEL_ICE, cfg))
    }

    private fun ts(t: Instant) = com.vettid.core.crypto.envelope.Timestamps.formatMillis(t)

    // --- calls, form 2 (C2; VAULT-MESSAGING 0.88.16 "Call forms", "Key confirmation") ---

    /** A form 2 answer body from [peer]'s device: signed over m2 with [p], `confirm` from the bound k_call. */
    private fun form2Answer(
        peer: CallPeer,
        callId: String,
        ek: ByteArray,
        p: CallWire.Parties,
        offered: List<Int> = listOf(1),
        chosen: Int = 1,
        signedParties: CallWire.Parties = p,
        confirmParties: CallWire.Parties = p,
        peerIk: ByteArray = peer.vault.publicKey,
    ): String {
        val a = CallWire.answer2(ek, callId, confirmParties)
        val confirm = CallWire.confirm(CallWire.confirmKey(a.kCall, callId), chosen, offered, callId, confirmParties)
        val m2 = CallWire.answerMessage2(callId, chosen, offered, signedParties, a.enc)
        return peer.vouched(
            JsonBuilder().string("call_id", callId).string("sdp", sdp).base64("enc", a.enc)
                .raw("suite", chosen.toString()).raw("offered", "[" + offered.joinToString(",") + "]").base64("confirm", confirm),
            m2, peer.vault, peerIk,
        ).build()
    }

    /**
     * Placing a form 2 call: the start carries form 1 and form 2 (`suites`, `ek_sig2` over m2 naming this vault and
     * the connection's) and `keepalive`; the answer is used only in form 2's terms, `confirm` checked before any key,
     * and the keys come from the bound k_call.
     */
    @Test
    fun placingAFormTwoCall() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val api = VaultApi(d)
            val peer = CallPeer()
            val starting = async(Dispatchers.IO) { api.callStart("conn-1", sdp, MediaSuite.entries, peerIk = peer.vault.publicKey) }
            val req = v.open(nextDeposit().second)
            val b = StrictJson.parseObject(req.body)
            val callId = b.string("call_id")
            val ek = b.base64("ek", 1216)
            val p = CallWire.Parties(v.ik.publicKey, peer.vault.publicKey)
            assertEquals("form 1 still offers suite 1 only (rule 3)", listOf(1L), b.array("suites").map { it.asUint(1, 65535) })
            assertTrue(com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, CallWire.offerMessage2(callId, "audio", listOf(1), p, ek), b.base64("ek_sig2", 64)))
            assertTrue(com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, CallWire.shareMessage("offer", callId, "audio", ek), b.base64("ek_sig", 64)))
            assertEquals(true, b.bool("keepalive"))
            val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            d.handle(v.seal("call.start", v.ice(JsonBuilder().string("call_id", callId).string("exp", ts(exp)), callId).build(), re = req.id, status = Inner.STATUS_OK))
            val call = starting.await()
            assertTrue(call.formTwo)

            val other = CallPeer()
            val third = Ed25519PrivateKey.generate().publicKey
            val bad = listOf(
                // the answering side named another caller or callee (a call passed on)
                form2Answer(peer, callId, ek, p, signedParties = CallWire.Parties(third, peer.vault.publicKey), confirmParties = CallWire.Parties(third, peer.vault.publicKey)),
                form2Answer(peer, callId, ek, p, signedParties = CallWire.Parties(v.ik.publicKey, third), confirmParties = CallWire.Parties(v.ik.publicKey, third)),
                // signed right, but confirm over other parties (a relay that re-signed)
                form2Answer(peer, callId, ek, p, confirmParties = CallWire.Parties(third, peer.vault.publicKey)),
                // offered changed (another list than sent), or a suite not offered
                form2Answer(peer, callId, ek, p, offered = listOf(2, 1)),
                form2Answer(peer, callId, ek, p, chosen = 2, offered = listOf(1)),
                // another vault, consistent in itself
                form2Answer(other, callId, ek, CallWire.Parties(v.ik.publicKey, other.vault.publicKey), peerIk = other.vault.publicKey),
            )
            for (x in bad) {
                d.handle(v.seal("call.answer", x))
                val ev = d.awaitEvent("call.answer")
                assertThrows(CallMessageException::class.java) { api.callAccept(call, ev, peer.pinned) }
            }
            // Part of form 2, or a confirm that is not 32 bytes: not used either.
            val good = form2Answer(peer, callId, ek, p)
            val partials = listOf(
                good.replace(Regex(""","confirm":"[^"]*""""), ""),
                good.replace(Regex(""","suite":1"""), ""),
                good.replace(Regex(""""confirm":"[^"]*""""), "\"confirm\":\"" + com.vettid.core.crypto.Base64s.encodeStd(ByteArray(31)) + "\""),
            )
            for (x in partials) {
                assertTrue(x != good)
                d.handle(v.seal("call.answer", x))
                val ev = d.awaitEvent("call.answer")
                assertThrows(CallMessageException::class.java) { api.callAccept(call, ev, peer.pinned) }
            }
            // The connection's key changed after the offer: the details now show the new key, and an answer under it
            // (signed over the parties as fixed at the offer) names another callee than this device named: refused.
            val rotated = CallPeer()
            val fixedA = CallWire.answer2(ek, callId, p)
            val rotatedBody = JsonBuilder().string("call_id", callId).string("sdp", sdp).base64("enc", fixedA.enc).raw("suite", "1").raw("offered", "[1]")
                .base64("confirm", CallWire.confirm(CallWire.confirmKey(fixedA.kCall, callId), 1, listOf(1), callId, p))
            val rm2 = CallWire.answerMessage2(callId, 1, listOf(1), p, fixedA.enc)
            val rotatedAnswer = rotatedBody.base64("device_ik", rotated.device.publicKey).base64("device_sig", CallWire.signShare(rotated.device, rm2))
                .base64("vault_sig", rotated.vault.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(rotated.device.publicKey, rm2)))
                .base64("peer_ik", rotated.vault.publicKey).build()
            d.handle(v.seal("call.answer", rotatedAnswer))
            val rev = d.awaitEvent("call.answer")
            assertThrows(CallMessageException::class.java) { api.callAccept(call, rev, rotated.pinned) }
            // The right one: the keys are those of the bound k_call.
            val a = CallWire.answer2(ek, callId, p)
            val confirm = CallWire.confirm(CallWire.confirmKey(a.kCall, callId), 1, listOf(1), callId, p)
            val body = peer.vouched(
                JsonBuilder().string("call_id", callId).string("sdp", sdp).base64("enc", a.enc).raw("suite", "1").raw("offered", "[1]").base64("confirm", confirm),
                CallWire.answerMessage2(callId, 1, listOf(1), p, a.enc),
            ).build()
            d.handle(v.seal("call.answer", body))
            val accepted = api.callAccept(call, d.awaitEvent("call.answer"), peer.pinned)
            val n = CallMedia.Negotiated(MediaSuite.AES_128_GCM, listOf(1))
            assertTrue(accepted.keys.send().contentEquals(CallMedia.directionKey(a.kCall, n, CallMedia.DIRECTION_CALLER, callId)))
            assertTrue(accepted.keys.receive().contentEquals(CallMedia.directionKey(a.kCall, n, CallMedia.DIRECTION_CALLEE, callId)))
            accepted.keys.destroy()
        }
    }

    /**
     * (Test builds only, CALLS-PLAN §13.4 step 8) The signalling faults: a start with `suitesAfterSigning` sends a
     * `suites` list that `ek_sig2` does not sign (still a valid list, so only the signature refuses it); an answer with
     * `wrongConfirm` sends a `confirm` the caller's check refuses. Outside a call-test build either is refused before
     * anything is signed or sent.
     */
    @OptIn(MadeByCallApi::class)
    @Test
    fun theSignallingFaultsBreakOnlyTheirRuleAndOnlyInATestBuild() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val api = VaultApi(d)
            val peer = CallPeer()
            // Not a test build: refused before any deposit.
            for (f in listOf(CallShareFaults(suitesAfterSigning = true), CallShareFaults(wrongConfirm = true))) {
                assertThrows("$f", IllegalStateException::class.java) {
                    runBlocking { api.callStart("conn-1", sdp, MediaSuite.entries, peerIk = peer.vault.publicKey, faults = f) }
                }
            }
            assertEquals("nothing deposited", null, deposits.poll(300, TimeUnit.MILLISECONDS))
            // A test build, but a form 1 call: the fault would do nothing, so it is refused, not ignored.
            assertThrows(IllegalStateException::class.java) {
                runBlocking { api.callStart("conn-1", sdp, MediaSuite.entries, faults = CallShareFaults(suitesAfterSigning = true), testBuild = true) }
            }
            val form1 = IncomingCall(
                Ulid.new(), "conn-1", "audio", sdp, Instant.now().plusSeconds(45), java.time.Duration.ofSeconds(45),
                CallWire.IceConfig(Ulid.new(), Instant.now().plusSeconds(600), emptyList()),
                CallMedia.Negotiated(MediaSuite.AES_128_GCM, listOf(1)), CallWire.newOfferKey().publicKey.bytes(),
            )
            assertThrows(IllegalStateException::class.java) {
                runBlocking { api.callAnswer(form1, sdp, faults = CallShareFaults(wrongConfirm = true), testBuild = true) }
            }
            assertEquals("nothing deposited", null, deposits.poll(300, TimeUnit.MILLISECONDS))

            // suitesAfterSigning: the list sent is not the list signed.
            val starting = async(Dispatchers.IO) {
                runCatching {
                    api.callStart("conn-1", sdp, MediaSuite.entries, peerIk = peer.vault.publicKey, faults = CallShareFaults(suitesAfterSigning = true), testBuild = true)
                }
            }
            val req = v.open(nextDeposit().second)
            val b = StrictJson.parseObject(req.body)
            val callId = b.string("call_id")
            val ek = b.base64("ek", 1216)
            val p = CallWire.Parties(v.ik.publicKey, peer.vault.publicKey)
            val sent = b.array("suites").map { it.asUint(1, 65535).toInt() }
            assertEquals(listOf(1, 2), sent)
            val sig2 = b.base64("ek_sig2", 64)
            assertTrue("ek_sig2 still signs the offered list", com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, CallWire.offerMessage2(callId, "audio", listOf(1), p, ek), sig2))
            assertTrue("and not the list sent", !com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, CallWire.offerMessage2(callId, "audio", sent, p, ek), sig2))
            d.handle(v.msg(v.keyring.current()!!.seal(Inner(id = Ulid.new(), type = req.type, ts = Instant.now(), re = req.id, status = Inner.STATUS_ERROR, error = com.vettid.core.crypto.envelope.InnerError("bad_request")))))
            assertEquals("bad_request", (starting.await().exceptionOrNull() as? VaultOpException)?.code)

            // wrongConfirm: the answer is otherwise right, and the caller's check of confirm refuses it.
            val inCallId = Ulid.new()
            val offerKey = CallWire.newOfferKey()
            val inEk = offerKey.publicKey.bytes()
            val ip = CallWire.Parties(peer.vault.publicKey, v.ik.publicKey)
            val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val m2 = CallWire.offerMessage2(inCallId, "audio", listOf(1), ip, inEk)
            val offer = peer.vouched(
                v.ice(JsonBuilder().string("call_id", inCallId).string("connection_id", "conn-1").string("media", "audio")
                    .string("sdp", CallMedia.sdpWithOffer(sdp, listOf(1))).base64("ek", inEk).string("exp", ts(exp)), inCallId),
                CallWire.shareMessage("offer", inCallId, "audio", inEk),
            ).raw("suites", "[1]").base64("device_sig2", CallWire.signShare(peer.device, m2))
                .base64("vault_sig2", peer.vault.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(peer.device.publicKey, m2))).build()
            d.handle(v.seal("call.offer", offer))
            val call = api.callIncoming(d.awaitEvent("call.offer"), peer.pinned)
            assertThrows(IllegalStateException::class.java) { runBlocking { api.callAnswer(call, sdp, faults = CallShareFaults(wrongConfirm = true)) } }
            assertEquals("nothing deposited", null, deposits.poll(300, TimeUnit.MILLISECONDS))
            val keys = async(Dispatchers.IO) { api.callAnswer(call, sdp, keepalive = true, faults = CallShareFaults(wrongConfirm = true), testBuild = true) }
            val ans = StrictJson.parseObject(v.open(nextDeposit().second).body)
            keys.await().destroy()
            val enc = ans.base64("enc", 1120)
            assertTrue("enc_sig is right", com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, CallWire.answerMessage2(inCallId, 1, listOf(1), ip, enc), ans.base64("enc_sig", 64)))
            val kCall = CallWire.accept2(offerKey, enc, inCallId, ip)
            assertTrue("confirm is refused", !CallWire.verifyConfirm(CallWire.confirmKey(kCall, inCallId), 1, listOf(1), inCallId, ip, ans.base64("confirm", 32)))
        }
    }

    /**
     * Answering a form 2 offer: every form it carries is checked (part of form 2 refused), the choice is from the signed
     * list, and the answer is in form 2: `suite`, `offered`, `confirm`, `enc_sig` over m2, no VettID SDP attribute.
     */
    @Test
    fun answeringAFormTwoCall() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val api = VaultApi(d)
            val peer = CallPeer()
            val callId = Ulid.new()
            val offerKey = CallWire.newOfferKey()
            val ek = offerKey.publicKey.bytes()
            val p = CallWire.Parties(peer.vault.publicKey, v.ik.publicKey)
            val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            fun offer(signed: List<Int> = listOf(1), sigParties: CallWire.Parties = p, withSig2: Boolean = true, withV2: Boolean = true): String {
                val m1 = CallWire.shareMessage("offer", callId, "audio", ek)
                val m2 = CallWire.offerMessage2(callId, "audio", signed, sigParties, ek)
                var b = peer.vouched(
                    v.ice(JsonBuilder().string("call_id", callId).string("connection_id", "conn-1").string("media", "audio")
                        .string("sdp", CallMedia.sdpWithOffer(sdp, listOf(1))).base64("ek", ek).string("exp", ts(exp)), callId),
                    m1,
                ).raw("suites", "[" + signed.joinToString(",") + "]")
                if (withSig2) b = b.base64("device_sig2", CallWire.signShare(peer.device, m2))
                if (withV2) b = b.base64("vault_sig2", peer.vault.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(peer.device.publicKey, m2)))
                return b.build()
            }
            val third = Ed25519PrivateKey.generate().publicKey
            for (x in listOf(
                offer(withSig2 = false), offer(withV2 = false), // part of form 2
                offer(sigParties = CallWire.Parties(third, v.ik.publicKey)), // signed as another caller's call
                offer(sigParties = CallWire.Parties(peer.vault.publicKey, third)), // signed for another callee (passed on)
            )) {
                d.handle(v.seal("call.offer", x))
                val ev = d.awaitEvent("call.offer")
                assertThrows(CallMessageException::class.java) { api.callIncoming(ev, peer.pinned) }
            }
            for (raw in listOf("[0]", "[1,1]", "[\"1\"]", "[1.0]", "null", "[]", "[1e0]")) {
                val x = offer().replace("\"suites\":[1]", "\"suites\":$raw")
                d.handle(v.seal("call.offer", x))
                val ev = d.awaitEvent("call.offer")
                assertThrows(raw, CallMessageException::class.java) { api.callIncoming(ev, peer.pinned) }
            }
            d.handle(v.seal("call.offer", offer()))
            val call = api.callIncoming(d.awaitEvent("call.offer"), peer.pinned)
            assertTrue(call.formTwo)
            assertEquals(sdp, call.sdp)

            val keys = async(Dispatchers.IO) { api.callAnswer(call, sdp, keepalive = true) }
            val sent = v.open(nextDeposit().second)
            assertEquals("call.answer", sent.type)
            val k = keys.await()
            val b = StrictJson.parseObject(sent.body)
            assertEquals("no VettID attribute in a form 2 answer's SDP", sdp, b.string("sdp"))
            assertEquals(1L, b.uint("suite", 1, 65535))
            assertEquals(listOf(1L), b.array("offered").map { it.asUint(1, 65535) })
            assertEquals(true, b.bool("keepalive"))
            val enc = b.base64("enc", 1120)
            assertTrue(com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, CallWire.answerMessage2(callId, 1, listOf(1), p, enc), b.base64("enc_sig", 64)))
            // The caller's side derives the same bound k_call and its confirm verifies.
            val kCall = CallWire.accept2(offerKey, enc, callId, p)
            assertTrue(CallWire.verifyConfirm(CallWire.confirmKey(kCall, callId), 1, listOf(1), callId, p, b.base64("confirm", 32)))
            val n = CallMedia.Negotiated(MediaSuite.AES_128_GCM, listOf(1))
            assertTrue(k.send().contentEquals(CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLEE, callId)))
            k.destroy()
        }
    }

    /** An outgoing call: `call.start` is deposited once with a signed share, the answer is verified, and both devices hold the same two keys. */
    @Test
    fun placingACallAndTakingTheAnswer() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val api = VaultApi(d)
            val peer = CallPeer()

            // An engine that can do suites 2 and 1: form 1 offers suite 1 only (VAULT-MESSAGING "Call forms", rule 3).
            val starting = async(Dispatchers.IO) { api.callStart("conn-1", sdp, MediaSuite.entries) }
            val req = v.open(nextDeposit().second)
            assertEquals("call.start", req.type)
            assertNull(req.exp)
            assertEquals("never in the outbox", 0, savedState(store).outbox.size)
            val b = StrictJson.parseObject(req.body)
            val callId = b.string("call_id")
            assertTrue(Ulid.isValid(callId))
            assertEquals("conn-1", b.string("connection_id"))
            assertEquals("audio", b.string("media"))
            assertEquals(listOf(1), CallMedia.offeredIn(b.string("sdp")))
            val ek = b.base64("ek", 1216)
            assertTrue(com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, CallWire.shareMessage("offer", callId, "audio", ek), b.base64("ek_sig", 64)))
            val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            d.handle(v.seal("call.start", v.ice(JsonBuilder().string("call_id", callId).string("exp", ts(exp)), callId).build(), re = req.id, status = Inner.STATUS_OK))
            val call = starting.await()
            assertEquals(callId, call.callId)
            assertEquals(exp, call.exp)
            assertTrue(call.ice.servers.isEmpty())

            // The callee's device answers: enc, its choice of suite in the SDP, the vouched share.
            val a = CallWire.answer(ek, callId)
            val expected = CallMedia.Negotiated(MediaSuite.AES_128_GCM, listOf(1))
            val fromCaller = CallMedia.directionKey(a.kCall, expected, CallMedia.DIRECTION_CALLER, callId)
            val fromCallee = CallMedia.directionKey(a.kCall, expected, CallMedia.DIRECTION_CALLEE, callId)
            val m = CallWire.shareMessage("answer", callId, "", a.enc)
            val other = CallPeer()
            fun answer(
                sdpAnswer: String = CallMedia.sdpWithChoice(sdp, MediaSuite.AES_128_GCM),
                enc: ByteArray = a.enc,
                voucher: Ed25519PrivateKey = peer.vault,
                peerIk: ByteArray = peer.vault.publicKey,
            ) = peer.vouched(JsonBuilder().string("call_id", callId).string("sdp", sdpAnswer).base64("enc", enc), m, voucher, peerIk).build()

            // Review F8: the device's signature is good, but the vouch is another vault's; or the whole answer is
            // another vault's, consistent in itself, with its own `peer_ik`: not the connection the member called.
            for (bad in listOf(answer(voucher = other.vault), answer(voucher = other.vault, peerIk = other.vault.publicKey))) {
                d.handle(v.seal("call.answer", bad))
                val ev = d.awaitEvent("call.answer")
                assertThrows(CallMessageException::class.java) { api.callAccept(call, ev, peer.pinned) }
            }
            // And the right answer checked against another connection's identity, or against none.
            d.handle(v.seal("call.answer", answer()))
            val right = d.awaitEvent("call.answer")
            assertThrows(CallMessageException::class.java) { api.callAccept(call, right, other.pinned) }
            assertThrows(CallMessageException::class.java) { api.callAccept(call, right, "") }

            // A share that was swapped on the way, an answer without the suite, a suite that was not offered: unusable.
            // And an answer with a second media section: its audio would play outside the frame encryption (review F1).
            val twoSections = CallMedia.sdpWithChoice(sdp + "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n", MediaSuite.AES_128_GCM)
            for (bad in listOf(answer(enc = CallWire.answer(ek, callId).enc), answer(sdpAnswer = sdp), answer(sdpAnswer = CallMedia.sdpWithChoice(sdp, MediaSuite.AES_256_GCM)), answer(sdpAnswer = twoSections))) {
                d.handle(v.seal("call.answer", bad))
                val ev = d.awaitEvent("call.answer")
                assertThrows(CallMessageException::class.java) { api.callAccept(call, ev, peer.pinned) }
            }
            // A form 2 answer to this form 1 offer: refused, however well signed.
            d.handle(v.seal("call.answer", form2Answer(peer, callId, ek, CallWire.Parties(v.ik.publicKey, peer.vault.publicKey))))
            val f2ev = d.awaitEvent("call.answer")
            assertThrows(CallMessageException::class.java) { api.callAccept(call, f2ev, peer.pinned) }
            d.handle(v.seal("call.answer", answer()))
            val accepted = api.callAccept(call, d.awaitEvent("call.answer"), peer.pinned)
            assertEquals("the media stack gets the SDP without VettID's attribute", sdp, accepted.sdp)
            assertEquals(MediaSuite.AES_128_GCM, accepted.keys.suite)
            assertTrue(accepted.keys.send().contentEquals(fromCaller))
            assertTrue(accepted.keys.receive().contentEquals(fromCallee))
            assertTrue("no key in a log line", !accepted.keys.toString().contains(com.vettid.core.crypto.Bytes.hex(fromCaller)))
            accepted.keys.destroy()
            assertThrows(IllegalStateException::class.java) { accepted.keys.send() }
            // The ephemeral key is gone with the answer.
            assertThrows(com.vettid.core.crypto.CryptoException::class.java) { call.key().seed() }

            // A refusal is the vault's code.
            val refused = async(Dispatchers.IO) { runCatching { api.callStart("conn-1", sdp) } }
            val r2 = v.open(nextDeposit().second)
            d.handle(v.msg(v.keyring.current()!!.seal(Inner(id = Ulid.new(), type = r2.type, ts = Instant.now(), re = r2.id, status = Inner.STATUS_ERROR, error = com.vettid.core.crypto.envelope.InnerError("busy")))))
            assertEquals("busy", (refused.await().exceptionOrNull() as VaultOpException).code)

            // An ICE configuration signed by anyone but this device's vault, or for another call, is refused.
            assertNull("the vault refused: there is no call to end", deposits.poll(300, TimeUnit.MILLISECONDS))
            val forged = async(Dispatchers.IO) { runCatching { api.callStart("conn-1", sdp) } }
            val r3 = v.open(nextDeposit().second)
            val id3 = StrictJson.parseObject(r3.body).string("call_id")
            val cfg = CallWire.marshalIce(CallWire.IceConfig(id3, Instant.ofEpochSecond(Instant.now().epochSecond + 600), listOf(CallWire.IceServer(listOf("turn:evil.example:3478"), "u", "p"))))
            d.handle(v.seal("call.start", JsonBuilder().string("call_id", id3).string("exp", ts(exp)).base64("ice_config", cfg).base64("ice_sig", peer.vault.sign(CallWire.LABEL_ICE, cfg)).build(), re = r3.id, status = Inner.STATUS_OK))
            assertTrue(forged.await().exceptionOrNull() is CallMessageException)
            // The vault did place that call: it is rung off, or the other phone would ring for 45 s for nobody (review F3).
            val rungOff = v.open(nextDeposit().second)
            assertEquals("call.end", rungOff.type)
            assertEquals("""{"call_id":"$id3","reason":"hangup"}""", String(rungOff.body))

            // The device's own SDP is held to the same shape.
            assertTrue(runCatching { api.callStart("conn-1", sdp + "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n") }.exceptionOrNull() is CallMessageException)
            // Guard: a form 1 `call.start` never offers anything but [1]. An engine of suite 2 alone has nothing
            // form 1 may offer: refused before anything leaves.
            assertTrue(runCatching { api.callStart("conn-1", sdp, listOf(MediaSuite.AES_256_GCM)) }.exceptionOrNull() is CallMessageException)
            assertNull("nothing left the phone", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** An incoming call: the offer is checked before it may ring; the answer carries a signed share and the keys match the caller's. */
    @Suppress("LongMethod")
    @Test
    fun takingAnOfferAndAnsweringIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val api = VaultApi(d)
            val peer = CallPeer()
            val callId = Ulid.new()
            val offerKey = CallWire.newOfferKey()
            val ek = offerKey.publicKey.bytes()
            val m = CallWire.shareMessage("offer", callId, "audio", ek)
            val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            fun offer(
                offerSdp: String = CallMedia.sdpWithOffer(sdp, listOf(1)),
                share: ByteArray = ek,
                at: Instant = exp,
                iceExp: Instant = Instant.now().plusSeconds(21_600),
                signed: ByteArray = m,
                voucher: Ed25519PrivateKey = peer.vault,
                peerIk: ByteArray = peer.vault.publicKey,
            ) = peer.vouched(
                v.ice(JsonBuilder().string("call_id", callId).string("connection_id", "conn-1").string("media", "audio").string("sdp", offerSdp).base64("ek", share).string("exp", ts(at)), callId, iceExp),
                signed,
                voucher,
                peerIk,
            ).build()
            val other = CallPeer()

            val bad = listOf(
                offer(share = CallWire.newOfferKey().publicKey.bytes()), // a swapped key
                offer(signed = CallWire.shareMessage("offer", callId, "video", ek)), // signed for another media
                offer(voucher = other.vault), // review F8: a good device signature, another vault's vouch
                offer(voucher = other.vault, peerIk = other.vault.publicKey), // another vault's offer, consistent in itself
                offer(offerSdp = CallMedia.sdpWithOffer(sdp, listOf(2))), // no suite this device can do: refused before it rings
                offer(offerSdp = sdp), // no media suites
                offer(offerSdp = CallMedia.sdpWithOffer(sdp + "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n", listOf(1))), // a second audio section (F1)
                offer(offerSdp = CallMedia.sdpWithOffer(sdp + "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n", listOf(1))), // a data channel
                offer(offerSdp = CallMedia.sdpWithOffer(sdp.replace("opus/48000/2", "PCMU/8000"), listOf(1))), // not Opus
                offer(at = Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)), // expired
                offer(at = Instant.now().plusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)), // too far ahead
                offer(iceExp = Instant.now().minusSeconds(5)), // an expired ICE configuration
            )
            for (b in bad) {
                d.handle(v.seal("call.offer", b))
                val ev = d.awaitEvent("call.offer")
                assertThrows(b.take(60), CallMessageException::class.java) { api.callIncoming(ev, peer.pinned) }
            }
            // A good offer checked against another connection's identity, or against none, does not ring either.
            d.handle(v.seal("call.offer", offer()))
            val good = d.awaitEvent("call.offer")
            assertThrows(CallMessageException::class.java) { api.callIncoming(good, other.pinned) }
            assertThrows(CallMessageException::class.java) { api.callIncoming(good, "") }
            // A device that can do suites 2 and 1 answers a form 1 `2 1` offer with 1, fixed before it rings, and
            // does not ring for a form 1 offer of suite 2 alone (VAULT-MESSAGING "Call forms", rule 1).
            d.handle(v.seal("call.offer", offer(offerSdp = CallMedia.sdpWithOffer(sdp, listOf(2, 1)))))
            val two = api.callIncoming(d.awaitEvent("call.offer"), peer.pinned, MediaSuite.entries)
            assertEquals(CallMedia.Negotiated(MediaSuite.AES_128_GCM, listOf(2, 1)), two.negotiated)
            d.handle(v.seal("call.offer", offer(offerSdp = CallMedia.sdpWithOffer(sdp, listOf(2)))))
            val onlyTwo = d.awaitEvent("call.offer")
            assertThrows(CallMessageException::class.java) { api.callIncoming(onlyTwo, peer.pinned, MediaSuite.entries) }

            d.handle(v.seal("call.offer", offer()))
            val call = api.callIncoming(d.awaitEvent("call.offer"), peer.pinned)
            assertTrue("rings for the offer's lifetime by the vault's clock", call.ringFor.seconds in 44..45)
            assertEquals(callId, call.callId)
            assertEquals("conn-1", call.connectionId)
            assertEquals(exp, call.exp)
            assertEquals(sdp, call.sdp)
            assertEquals(listOf(1), call.offered)

            api.callRinging(callId)
            val ringing = v.open(nextDeposit().second)
            assertEquals("call.ringing", ringing.type)
            assertTrue("ephemeral", ringing.exp!!.isAfter(Instant.now()) && ringing.exp!!.isBefore(Instant.now().plusSeconds(31)))

            val keys = api.callAnswer(call, sdp)
            val ans = v.open(nextDeposit().second)
            assertEquals("call.answer", ans.type)
            assertEquals(0, savedState(store).outbox.size)
            val b = StrictJson.parseObject(ans.body)
            assertEquals(callId, b.string("call_id"))
            // Form 1, keepalive not asked for: neither form 2's members nor keepalive.
            for (k in listOf("keepalive", "suite", "offered", "confirm")) assertFalse(k, String(ans.body).contains("\"$k\""))
            val enc = b.base64("enc", 1120)
            assertTrue(com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, CallWire.shareMessage("answer", callId, "", enc), b.base64("enc_sig", 64)))
            val n = CallMedia.chosenIn(b.string("sdp"), listOf(1))
            val kCall = CallWire.accept(offerKey, enc, callId)
            assertTrue(keys.send().contentEquals(CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLEE, callId)))
            assertTrue(keys.receive().contentEquals(CallMedia.directionKey(kCall, n, CallMedia.DIRECTION_CALLER, callId)))

            // Candidates: batched by the caller of callIce, at most 16 a message, ephemeral.
            api.callIce(callId, listOf(CallCandidate("candidate:1 1 udp 2122260223 192.0.2.1 50000 typ host", "0", 0), CallCandidate("candidate:2 1 udp 1 192.0.2.2 50001 typ host")))
            val ice = v.open(nextDeposit().second)
            assertEquals("call.ice", ice.type)
            assertNotNull(ice.exp)
            assertEquals("""{"call_id":"$callId","candidates":[{"candidate":"candidate:1 1 udp 2122260223 192.0.2.1 50000 typ host","sdp_mid":"0","sdp_mline_index":0},{"candidate":"candidate:2 1 udp 1 192.0.2.2 50001 typ host"}]}""", String(ice.body))
            assertThrows(CallMessageException::class.java) { runBlocking { api.callIce(callId, emptyList()) } }
            assertThrows(CallMessageException::class.java) { runBlocking { api.callIce(callId, List(17) { CallCandidate("c") }) } }
            assertThrows(CallMessageException::class.java) { runBlocking { api.callIce(callId, listOf(CallCandidate("c".repeat(1025)))) } }

            // The other side's candidates and the end of the call, as events.
            val got = async { api.callEvents.take(3).toList() }
            kotlinx.coroutines.yield()
            kotlinx.coroutines.delay(100)
            d.handle(v.seal("call.ice", """{"call_id":"$callId","candidates":[{"candidate":"candidate:9","sdp_mid":"0","sdp_mline_index":0}]}"""))
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m9","direction":"in","text":"not a call","sent_at":"x"}"""))
            d.handle(v.seal("call.ringing", """{"call_id":"$callId"}"""))
            d.handle(v.seal("call.end", """{"call_id":"$callId","reason":"hangup"}"""))
            // One flow, in the vault's order.
            assertEquals(
                listOf(CallEvent.Ice(CallIce(callId, listOf(CallCandidate("candidate:9", "0", 0)))), CallEvent.Ringing(callId), CallEvent.Ended(callId, "hangup")),
                got.await(),
            )
        }
    }

    /**
     * Call signalling is deposited once: a relay failure reaches the caller and nothing is kept for a later flush
     * (a `call.start` sent again after a restart would ring for a call nobody is in). `call.end` is durable, so a
     * hang-up still frees the vault. A `call.start` without an answer is deposited once, not three times.
     */
    @Test
    fun callSignallingIsNeverSentAgainButAHangUpIs() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val api = VaultApi(d)
            val callId = Ulid.new()
            refuseStatus = 503
            refuseDeposits = "unavailable"
            assertTrue(runCatching { api.callRinging(callId) }.exceptionOrNull() is RelayException)
            assertTrue(runCatching { api.callStart("conn-1", sdp) }.exceptionOrNull() is RelayException)
            // The relay's answers were lost, as far as the app knows: `call.start` is not kept, but a hang-up for
            // its call is (review F3).
            assertEquals(listOf("call.end"), savedState(store).outbox.map { it.type })
            assertTrue(runCatching { api.callEnd(callId, CallReason.HANGUP) }.exceptionOrNull() is RelayException)
            assertEquals(2, savedState(store).outbox.size)
            refuseDeposits = null
            d.flushOutbox()
            val ends = listOf(v.open(nextDeposit().second), v.open(nextDeposit().second))
            assertTrue(ends.all { it.type == "call.end" && it.exp == null })
            assertEquals("""{"call_id":"$callId","reason":"hangup"}""", String(ends[1].body))
            assertNull("only the hang-ups were sent again", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertThrows(IllegalArgumentException::class.java) { runBlocking { api.callEnd(callId, "bored") } }
            // (VAULT-MESSAGING 0.100.26) not_encrypted is a reason the app may send.
            api.callEnd(callId, CallReason.NOT_ENCRYPTED)
            assertEquals("""{"call_id":"$callId","reason":"not_encrypted"}""", String(v.open(nextDeposit().second).body))

            // No answer: one deposit.
            val e = runCatching { d.requestOnce("call.start", timeout = java.time.Duration.ofMillis(300)) }.exceptionOrNull()
            assertTrue(e is VaultStateException)
            assertEquals("call.start", v.open(nextDeposit().second).type)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))

            // `callStart` without an answer: the call may exist in the vault, so its hang-up follows (review F3).
            val unanswered = runCatching { api.callStart("conn-1", sdp, timeout = java.time.Duration.ofMillis(300)) }.exceptionOrNull()
            assertTrue(unanswered is VaultStateException)
            val started = v.open(nextDeposit().second)
            assertEquals("call.start", started.type)
            val after = v.open(nextDeposit().second)
            assertEquals("call.end", after.type)
            assertEquals("""{"call_id":"${StrictJson.parseObject(started.body).string("call_id")}","reason":"hangup"}""", String(after.body))

            // call.list, and the answer of a vault release without calls.
            val list = async(Dispatchers.IO) { api.callList(10) }
            val req = v.open(nextDeposit().second)
            assertEquals("""{"limit":10}""", String(req.body))
            d.handle(v.seal("call.list", """{"calls":[{"call_id":"$callId","connection_id":"conn-1","direction":"in","media":"audio","state":"ended","reason":"timeout","started_at":"2026-10-12T10:00:00.000Z","ended_at":"2026-10-12T10:00:45.000Z"}]}""", re = req.id, status = Inner.STATUS_OK))
            assertEquals(listOf(CallRecord(callId, "conn-1", "in", "audio", "ended", "timeout", "2026-10-12T10:00:00.000Z", null, "2026-10-12T10:00:45.000Z")), list.await().calls)
        }
    }

    /**
     * (VAULT-MESSAGING 0.97.0 §10.10 "Placing a call") With no answer, `call.start` is sent again with the same inner id
     * at each resend time (10 s and 20 s; scaled down here), never through the outbox, and given up at the timeout (30 s)
     * with its hang-up; the call id is told before the first send. An answer to a re-sent copy is taken, a later one
     * matches nothing; a cached copy marked `withheld: true` (STUN only) is kept as the call.
     */
    @Test
    fun callStartIsSentAgainWithTheSameIdThenGivenUp() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val api = VaultApi(d)
            val resend = listOf(java.time.Duration.ofMillis(400), java.time.Duration.ofMillis(800))
            val told = mutableListOf<String>()
            // The phone's monotonic clock, running with real time for the re-send times.
            val ticker = launch(Dispatchers.IO) {
                val base = System.nanoTime()
                while (isActive) {
                    elapsed = (System.nanoTime() - base) / 1_000_000
                    delay(5)
                }
            }

            // No answer: three copies of one request, then the hang-up for its call.
            val unanswered = async(Dispatchers.IO) {
                runCatching {
                    api.callStart("conn-1", sdp, timeout = java.time.Duration.ofMillis(1_200), resendAfter = resend, onCallId = { told += it })
                }.exceptionOrNull()
            }
            val times = mutableListOf<Long>()
            val copies = List(3) { v.open(nextDeposit().second).also { times += System.nanoTime() / 1_000_000 } }
            val gaps = times.map { it - times[0] }
            assertTrue(copies.all { it.type == "call.start" })
            assertTrue("copies at about 400 and 800 ms: $gaps", gaps[1] in 300L..650L && gaps[2] in 700L..1_050L)
            assertEquals("the same request each time", 1, copies.map { it.id }.toSet().size)
            assertEquals(1, copies.map { String(it.body) }.toSet().size)
            assertTrue("never in the outbox", savedState(store).outbox.none { it.type == "call.start" })
            assertTrue(unanswered.await() is VaultStateException)
            val callId = StrictJson.parseObject(copies[0].body).string("call_id")
            assertEquals(listOf(callId), told)
            val end = v.open(nextDeposit().second)
            assertEquals("call.end", end.type)
            assertEquals("""{"call_id":"$callId","reason":"hangup"}""", String(end.body))
            assertNull("nothing more", deposits.poll(300, TimeUnit.MILLISECONDS))

            // No copy goes again once the call is no longer wanted, or while the gate holds sends back.
            for (case in listOf("unwanted", "gate")) {
                var wanted = true
                val gone = async(Dispatchers.IO) {
                    runCatching {
                        api.callStart("conn-1", sdp, timeout = java.time.Duration.ofMillis(1_200), resendAfter = resend, stillWanted = { wanted })
                    }.exceptionOrNull()
                }
                assertEquals(case, "call.start", v.open(nextDeposit().second).type)
                if (case == "unwanted") wanted = false else d.sendGate = VaultDevice.SendGate { it == "call.end" }
                val began = System.nanoTime()
                val e = gone.await()
                assertTrue(case, e is VaultStateException)
                if (case == "unwanted") {
                    // The wait ends at once; the hang-up goes all the same (a second one, after the caller's, is ignored).
                    assertEquals(VaultDevice.CODE_NOT_WANTED, (e as VaultStateException).code)
                    assertTrue("ended at once", (System.nanoTime() - began) / 1_000_000 < 700)
                }
                assertEquals("$case: the hang-up alone", "call.end", v.open(nextDeposit().second).type)
                assertNull(case, deposits.poll(300, TimeUnit.MILLISECONDS))
                d.sendGate = VaultDevice.SendGate { true }
            }

            // Answered after the first re-send, with the cached copy (withheld, STUN only): the call is kept.
            val starting = async(Dispatchers.IO) {
                api.callStart("conn-1", sdp, timeout = java.time.Duration.ofSeconds(5), resendAfter = listOf(java.time.Duration.ofMillis(400)))
            }
            val first = v.open(nextDeposit().second)
            val again = v.open(nextDeposit().second)
            assertEquals(first.id, again.id)
            val id2 = StrictJson.parseObject(first.body).string("call_id")
            val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            // A copy marked withheld that carries a TURN entry all the same: the entry is not used.
            val servers = listOf(CallWire.IceServer(listOf("stun:stun.example:3478")), CallWire.IceServer(listOf("turn:turn.example:3478"), "u", "c"))
            fun withTurn(id: String, withheld: Boolean): String {
                val cfg = CallWire.marshalIce(CallWire.IceConfig(id, Instant.ofEpochSecond(Instant.now().plusSeconds(21_600).epochSecond), servers))
                val b = JsonBuilder().string("call_id", id).string("exp", ts(exp)).base64("ice_config", cfg).base64("ice_sig", v.ik.sign(CallWire.LABEL_ICE, cfg))
                return (if (withheld) b.bool("withheld", true) else b).build()
            }
            val copy = withTurn(id2, true)
            d.handle(v.seal("call.start", copy, re = first.id, status = Inner.STATUS_OK))
            val call = starting.await()
            assertEquals(id2, call.callId)
            assertEquals("the STUN entry alone", listOf(servers[0]), call.ice.servers)

            // The live answer keeps its TURN entry.
            val live = async(Dispatchers.IO) { api.callStart("conn-1", sdp, timeout = java.time.Duration.ofSeconds(5), resendAfter = emptyList()) }
            val lr = v.open(nextDeposit().second)
            val id3 = StrictJson.parseObject(lr.body).string("call_id")
            d.handle(v.seal("call.start", withTurn(id3, false), re = lr.id, status = Inner.STATUS_OK))
            assertEquals(servers, live.await().ice.servers)
            // A second answer to the same request matches nothing: no failure, nothing sent.
            d.handle(v.seal("call.start", copy, re = first.id, status = Inner.STATUS_OK))
            assertNull(deposits.poll(600, TimeUnit.MILLISECONDS))
            ticker.cancel()
        }
    }

    /**
     * (0.97.0, the review of #454) A slow first deposit: resend times that passed while it was made are skipped (no copies
     * back to back), and the answer is still waited for a moment after it, so a request that has just landed is not given
     * up. A first deposit not done by the timeout is no answer.
     */
    @Test
    fun aSlowFirstCallStartIsNeitherRepeatedAtOnceNorGivenUpAtOnce() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val ticker = launch(Dispatchers.IO) {
                val base = System.nanoTime()
                while (isActive) {
                    elapsed = (System.nanoTime() - base) / 1_000_000
                    delay(5)
                }
            }
            val resend = listOf(java.time.Duration.ofMillis(400), java.time.Duration.ofMillis(800))
            val body = buildJsonObject { put("x", 1) }

            // Made in about 1,000 ms of 1,200: no re-send, and an answer 300 ms later is still taken.
            depositGate = java.util.concurrent.CountDownLatch(1)
            val slow = async(Dispatchers.IO) {
                runCatching {
                    d.requestOnceRetried("call.start", body, resend, java.time.Duration.ofMillis(1_200), minAnswerWait = java.time.Duration.ofMillis(600))
                }
            }
            delay(1_000)
            depositGate!!.countDown()
            depositGate = null
            val req = v.open(nextDeposit().second)
            delay(300)
            d.handle(v.seal("call.start", "{}", re = req.id, status = Inner.STATUS_OK))
            assertTrue("the answer after a slow first deposit: ${slow.await()}", slow.await().isSuccess)
            assertNull("no copy back to back", deposits.poll(300, TimeUnit.MILLISECONDS))

            // Made in about 1,000 ms of 1,200 and never answered: no re-send, and given up after the short wait (about
            // 1,600 ms from the start), never 1,200 ms after the first deposit.
            depositGate = java.util.concurrent.CountDownLatch(1)
            val began = System.nanoTime()
            val unanswered = async(Dispatchers.IO) {
                runCatching {
                    d.requestOnceRetried("call.start", body, resend, java.time.Duration.ofMillis(1_200), minAnswerWait = java.time.Duration.ofMillis(600))
                }
            }
            delay(1_000)
            depositGate!!.countDown()
            depositGate = null
            v.open(nextDeposit().second)
            assertTrue(unanswered.await().exceptionOrNull() is VaultStateException)
            val took = (System.nanoTime() - began) / 1_000_000
            assertTrue("given up at about 1,600 ms: $took", took in 1_450L..1_950L)
            assertNull("no re-send", deposits.poll(100, TimeUnit.MILLISECONDS))

            // Not made by the timeout: no answer.
            depositGate = java.util.concurrent.CountDownLatch(1)
            val stuck = async(Dispatchers.IO) {
                runCatching { d.requestOnceRetried("call.start", body, resend, java.time.Duration.ofMillis(1_000), minAnswerWait = java.time.Duration.ZERO) }
            }
            val e = withTimeout(3_000) { stuck.await() }.exceptionOrNull()
            assertTrue("no answer: $e", e is VaultStateException)
            depositGate!!.countDown()
            depositGate = null
            ticker.cancel()
        }
    }

    /**
     * (0.97.0, the rechecks of #454 and #455) The re-sends: a slow one makes the next, passed meanwhile, be skipped; one
     * held past the timeout does not hold the end; and nothing goes for a request no longer wanted before its first send.
     */
    @Test
    fun callStartReSendsAreBoundedAndSkippedWhenLateOrUnwanted() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val ticker = launch(Dispatchers.IO) {
                val base = System.nanoTime()
                while (isActive) {
                    elapsed = (System.nanoTime() - base) / 1_000_000
                    delay(5)
                }
            }
            val resend = listOf(java.time.Duration.ofMillis(400), java.time.Duration.ofMillis(800))
            val body = buildJsonObject { put("x", 1) }
            // A slow re-send: the next re-send time, passed while it was being made, is skipped (no copies back to back).
            val second = async(Dispatchers.IO) {
                runCatching {
                    d.requestOnceRetried("call.start", body, resend, java.time.Duration.ofMillis(2_000), minAnswerWait = java.time.Duration.ZERO)
                }
            }
            v.open(nextDeposit().second)
            depositGate = java.util.concurrent.CountDownLatch(1) // the re-send at 400 ms waits
            delay(1_000)
            depositGate!!.countDown()
            depositGate = null
            v.open(nextDeposit().second)
            assertNull("the 800 ms copy is skipped", deposits.poll(700, TimeUnit.MILLISECONDS))
            assertTrue(second.await().exceptionOrNull() is VaultStateException)

            // A re-send held past the timeout does not hold the end: given up at about 1,000 ms.
            val held = async(Dispatchers.IO) {
                runCatching {
                    d.requestOnceRetried(
                        "call.start", body, listOf(java.time.Duration.ofMillis(300)), java.time.Duration.ofMillis(1_000),
                        minAnswerWait = java.time.Duration.ZERO,
                    )
                }
            }
            v.open(nextDeposit().second)
            val t1 = System.nanoTime()
            depositGate = java.util.concurrent.CountDownLatch(1)
            assertTrue(withTimeout(5_000) { held.await() }.exceptionOrNull() is VaultStateException)
            val after = (System.nanoTime() - t1) / 1_000_000
            depositGate!!.countDown()
            depositGate = null
            assertTrue("bounded by the timeout: $after", after < 1_400)
            deposits.poll(500, TimeUnit.MILLISECONDS) // the held copy, let go

            // Not wanted before the first send (a hang-up just after the call id was told): nothing is sent.
            val never = runCatching {
                d.requestOnceRetried("call.start", body, resend, java.time.Duration.ofMillis(1_200), stillWanted = { false })
            }.exceptionOrNull()
            assertEquals(VaultDevice.CODE_NOT_SENT, (never as? VaultStateException)?.code)
            assertTrue(never!!.nothingSent)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))

            ticker.cancel()
        }
    }

    /**
     * (0.97.0) A refusal to a request deposited more than once says so (`resent`): it may answer a later copy, so it is
     * no proof of what the first did. A refusal of the one copy sent does not.
     */
    @Test
    fun aRefusalAfterAReSendIsMarkedResent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val ticker = launch(Dispatchers.IO) {
                val base = System.nanoTime()
                while (isActive) {
                    elapsed = (System.nanoTime() - base) / 1_000_000
                    delay(5)
                }
            }
            val body = buildJsonObject { put("x", 1) }
            for (resend in listOf(false, true)) {
                val op = async(Dispatchers.IO) {
                    runCatching {
                        d.opOnceRetried("call.start", body, listOf(java.time.Duration.ofMillis(300)), java.time.Duration.ofSeconds(5))
                    }.exceptionOrNull()
                }
                val req = v.open(nextDeposit().second)
                if (resend) assertEquals(req.id, v.open(nextDeposit().second).id)
                val refusal = Inner(
                    id = Ulid.new(), type = req.type, ts = Instant.now(), re = req.id, status = Inner.STATUS_ERROR,
                    error = com.vettid.core.crypto.envelope.InnerError("busy"),
                )
                d.handle(v.msg(v.keyring.current()!!.seal(refusal)))
                val e = op.await()
                assertTrue("$e", e is VaultOpException && e.code == "busy")
                assertEquals("resent: $resend", resend, (e as VaultOpException).resent)
            }
            ticker.cancel()
        }
    }

    /**
     * (0.97.0, the race of #454's recheck) A hang-up or a lock handled between the call id told and the first send (the
     * machine's `wanted` turns false, or the lock gate closes): no `call.start` goes, and `callStart` sends no hang-up,
     * since there is no call to end. The failure says nothing was sent.
     */
    @Test
    fun aLockBetweenTheCallIdAndTheFirstSendSendsNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, _) = pairedDevice(this, store)
            val api = VaultApi(d)
            for (case in listOf("unwanted", "gate")) {
                var wanted = true
                val e = runCatching {
                    api.callStart(
                        "conn-1", sdp, timeout = java.time.Duration.ofMillis(1_200),
                        resendAfter = listOf(java.time.Duration.ofMillis(400)),
                        onCallId = { if (case == "unwanted") wanted = false else d.sendGate = VaultDevice.SendGate { false } },
                        stillWanted = { wanted },
                    )
                }.exceptionOrNull()
                assertTrue("$case: $e", e is VaultStateException && e.nothingSent)
                if (case == "gate") assertTrue(e!!.heldByLockGate)
                assertNull("$case: neither the start nor a hang-up", deposits.poll(600, TimeUnit.MILLISECONDS))
                d.sendGate = VaultDevice.SendGate { true }
                assertTrue("$case: nothing in the outbox", savedState(store).outbox.none { it.type == "call.end" })
            }
        }
    }

    /**
     * (#19721 b′) A request whose deposit went out and got no answer tells [VaultDevice.onNoAnswer] its type (the vault may
     * have gone away); one the lock gate held (nothing sent) does not.
     */
    @Test
    fun anUnansweredRequestIsToldAndAHeldOneIsNot() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val told = java.util.Collections.synchronizedList(mutableListOf<String>())
            d.onNoAnswer = { told += it }
            val e = runCatching { d.requestOnce("vault.status", timeout = java.time.Duration.ofMillis(300)) }.exceptionOrNull()
            assertTrue("$e", e is VaultStateException)
            v.open(nextDeposit().second) // it went out
            assertEquals(listOf("vault.status"), told.toList())

            d.sendGate = VaultDevice.SendGate { false }
            val held = runCatching { d.requestOnce("vault.status", timeout = java.time.Duration.ofMillis(300)) }.exceptionOrNull()
            assertTrue("$held", held != null && held.heldByLockGate)
            assertEquals("a held send is not told", listOf("vault.status"), told.toList())
            d.sendGate = VaultDevice.SendGate { true }

            // A deposit the relay refuses is a relay failure, not a vault that did not answer.
            refuseStatus = 503
            refuseDeposits = "unavailable"
            val refused = runCatching { d.requestOnce("vault.status", timeout = java.time.Duration.ofMillis(300)) }.exceptionOrNull()
            refuseDeposits = null
            assertTrue("$refused", refused != null && refused !is VaultStateException)
            assertEquals("a refused deposit is not told", listOf("vault.status"), told.toList())

            // A request with the app's retries: told once, after the last copy went unanswered.
            val retried = runCatching { d.request("device.list", timeout = java.time.Duration.ofMillis(300)) }.exceptionOrNull()
            assertTrue("$retried", retried is VaultStateException)
            assertEquals(listOf("vault.status", "device.list"), told.toList())

            // A request under an id of its own (a credential operation's path), after its retries: told too.
            val withId = runCatching {
                d.requestWithId(d.newId(), "credential.version", buildJsonObject {}, timeout = java.time.Duration.ofMillis(300))
            }.exceptionOrNull()
            assertTrue("$withId", withId is VaultStateException)
            assertEquals(listOf("vault.status", "device.list", "credential.version"), told.toList())
        }
    }

    /**
     * (#19721 step 4) Each fresh message from the vault is told ([VaultDevice.onHeard]): an answer and an event alike; one
     * that does not open, a redelivered copy and a stale one are not.
     */
    @Test
    fun eachMessageFromTheVaultIsToldAndOneThatDoesNotOpenIsNot() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            var heard = 0
            d.onHeard = { heard++ }
            runCatching { d.handle(v.msg("not a sealed message".toByteArray())) }
            assertEquals("a message that does not open", 0, heard)
            d.handle(v.seal("device.pair.rejected", "{}"))
            assertEquals("an event", 1, heard)
            val asking = async(Dispatchers.IO) { runCatching { d.requestOnce("vault.status", timeout = java.time.Duration.ofSeconds(5)) } }
            val req = v.open(nextDeposit().second)
            d.handle(v.seal("vault.status", "{}", re = req.id, status = Inner.STATUS_OK))
            assertTrue(asking.await().isSuccess)
            assertEquals("an answer", 2, heard)

            // A redelivered copy (the same inner id under a new relay message) and a stale message say nothing of the vault now.
            val id = Ulid.new()
            d.handle(v.seal("device.pair.rejected", "{}", id = id))
            assertEquals(3, heard)
            d.handle(v.seal("device.pair.rejected", "{}", id = id))
            assertEquals("a redelivered copy", 3, heard)
            val expired = Inner(
                id = Ulid.new(), type = "device.pair.rejected", ts = Instant.now().minusSeconds(120),
                exp = Instant.now().minusSeconds(60), body = "{}".toByteArray(),
            )
            runCatching { d.handle(v.msg(v.keyring.current()!!.seal(expired))) }
            assertEquals("an expired message", 3, heard)

            // An event left on the relay by a hold is not told; its redelivery after the hold is, once.
            d.holdEvents()
            val held = v.seal("message.new", """{"connection_id":"c1","message_id":"m9","direction":"in","text":"held","sent_at":"x"}""")
            runCatching { d.handle(held) }
            assertEquals("an event the hold leaves for later", 3, heard)
            d.endHold(deliver = true)
            d.handle(held)
            assertEquals("its redelivery after the hold", 4, heard)
        }
    }

    /**
     * A lock must never land late (the member may have opened the vault again): it is deposited once, with an
     * `exp`, never from the outbox; and one that an earlier version of the app left in the outbox is dropped.
     */
    @Test
    fun aLockIsSentOnceWithAnExpiryAndNeverFromTheOutbox() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val api = VaultApi(d)
            val locking = async(Dispatchers.IO) { runCatching { api.lock(timeout = java.time.Duration.ofSeconds(5)) } }
            val req = v.open(nextDeposit().second)
            assertEquals("vault.lock", req.type)
            val exp = req.exp!!
            assertTrue(exp.isAfter(Instant.now().plusSeconds(20)) && exp.isBefore(Instant.now().plusSeconds(31)))
            assertEquals(0, savedState(store).outbox.size)
            d.handle(v.seal("vault.lock", "{}", re = req.id, status = Inner.STATUS_OK))
            assertTrue(locking.await().isSuccess)

            // The relay cannot be reached: the lock fails now and nothing is kept to be sent later.
            refuseStatus = 503
            refuseDeposits = "unavailable"
            assertTrue(runCatching { api.lock(timeout = java.time.Duration.ofMillis(500)) }.isFailure)
            assertEquals(0, savedState(store).outbox.size)
            // What an earlier version left there (it sent locks through the outbox) is dropped, and only that.
            runCatching { d.send("vault.lock") }
            runCatching { d.send("message.send", buildJsonObject { put("text", "hi") }) }
            assertEquals(listOf("vault.lock", "message.send"), savedState(store).outbox.map { it.type })
            assertEquals(1, d.dropFromOutbox("vault.lock"))
            assertEquals(listOf("message.send"), savedState(store).outbox.map { it.type })
            refuseDeposits = null
            d.flushOutbox()
            assertEquals("message.send", v.open(nextDeposit().second).type)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * (VAULT-MESSAGING 0.29.0 §10.2 "Locks", release L) A bound lock names its unlock; `stale_lock` is its own error;
     * the device's current unlock is what `vault.status` last said (absent or of another form: none).
     */
    @Test
    fun aBoundLockNamesTheUnlockAndTheStatusSaysWhichIsCurrent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            assertNull("nothing learned yet", d.unlockId)
            val id = "00112233445566778899aabbccddeeff"
            val status = async(Dispatchers.IO) { api.status() }
            val sreq = v.open(nextDeposit().second)
            d.handle(v.seal("vault.status", """{"vault_id":"${v.vaultId}","unlock_id":"$id"}""", re = sreq.id, status = Inner.STATUS_OK))
            status.await()
            assertEquals(id, d.unlockId)

            val locking = async(Dispatchers.IO) { runCatching { api.lock(timeout = java.time.Duration.ofSeconds(5), unlockId = id) } }
            val req = v.open(nextDeposit().second)
            assertEquals("vault.lock", req.type)
            assertEquals(id, VaultJson.str(VaultJson.parseObject(req.body), "unlock_id"))
            assertTrue("at most 60 s", req.exp!!.isBefore(Instant.now().plusSeconds(61)))
            refuse(d, v, req, VaultApi.CODE_STALE_LOCK)
            val e = locking.await().exceptionOrNull() as VaultOpException
            assertEquals(VaultApi.CODE_STALE_LOCK, e.code)

            // A vault before L (or a malformed value): no current unlock.
            for (body in listOf("""{"vault_id":"${v.vaultId}"}""", """{"vault_id":"${v.vaultId}","unlock_id":""}""")) {
                val again = async(Dispatchers.IO) { api.status() }
                val r = v.open(nextDeposit().second)
                d.handle(v.seal("vault.status", body, re = r.id, status = Inner.STATUS_OK))
                again.await()
                assertNull(body, d.unlockId)
            }
        }
    }

    // --- A6 audit N2: a request that failed is not delivered later ---

    /**
     * (A6 audit N2) A request whose deposit failed in transport fails for its caller, and nothing of it is kept: no later
     * flush, and no flush after a restart, delivers it (the member was told it failed; a second `message.send` would be
     * a second message, a late `pin.change` a change made behind the member's back).
     */
    @Test
    fun aRequestThatFailedInTransportIsNeverDeliveredLater() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            refuseStatus = 503
            refuseDeposits = "unavailable"
            val e = runCatching { d.op("message.send", buildJsonObject { put("text", "hi") }) }.exceptionOrNull()
            assertTrue(e is RelayException && e.retryable)
            val exp = Instant.now().plusSeconds(60)
            val c = runCatching { d.requestWithId(Ulid.new(), "pin.change", buildJsonObject { put("x", 1) }, exp = exp) }.exceptionOrNull()
            assertTrue(c is RelayException)
            assertEquals("nothing of a failed request is stored", 0, savedState(store).outbox.size)
            refuseDeposits = null
            d.flushOutbox()
            assertNull("the next flush sends nothing", deposits.poll(300, TimeUnit.MILLISECONDS))
            // A restart (a new process) and its flush send nothing either.
            d.stop()
            val again = VaultDevice.load(config(store), secrets)!!
            again.flushOutbox()
            assertNull("nor the first flush after a restart", deposits.poll(300, TimeUnit.MILLISECONDS))
            // The same request asked again is one deposit, answered once.
            val r = async(Dispatchers.IO) { again.op("message.send", buildJsonObject { put("text", "hi") }) }
            val m = v.open(nextDeposit().second)
            assertEquals("message.send", m.type)
            again.handle(v.seal("message.send", """{"message_id":"m1"}""", re = m.id, status = Inner.STATUS_OK))
            assertEquals("m1", VaultJson.str(r.await(), "message_id"))
            again.flushOutbox()
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * (A6 audit N2) The process ends while a request's deposit is in progress (or the request is waiting for its answer):
     * the stored state holds no copy of it, so the next start delivers nothing the member never saw succeed.
     */
    @Test
    fun aRequestInProgressIsNotStoredForAfterAKill() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(400))
            val before = depositsStarted.get()
            depositGate = java.util.concurrent.CountDownLatch(1)
            val sending = async(Dispatchers.IO) { runCatching { d.op("vault.delete", buildJsonObject { put("x", 1) }) } }
            while (depositsStarted.get() == before) kotlinx.coroutines.delay(10)
            // Killed here: what is stored is what the next process starts from.
            assertEquals("not in the stored outbox during the deposit", 0, savedState(store).outbox.size)
            depositGate!!.countDown()
            depositGate = null
            assertEquals("vault.delete", v.open(nextDeposit().second).type)
            assertEquals("not stored while the answer is awaited", 0, savedState(store).outbox.size)
            assertTrue("no answer: failed", sending.await().isFailure)
            // Its two application retries reused the inner id (§8.6); none is stored.
            v.open(nextDeposit().second)
            v.open(nextDeposit().second)
            assertEquals(0, savedState(store).outbox.size)
        }
    }

    /**
     * (A6 audit N2) A state of an app version that queued requests in the outbox: at the first load every entry that is
     * not fire-and-forget is dropped unsent, the token renewals and hang-ups are kept for the flush, and a credential
     * operation that was never sent stays unsettled as one just sent would.
     */
    @Test
    fun requestsQueuedByAnEarlierVersionAreDroppedAtLoad() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            d.stop()
            val st = savedState(store)
            assertTrue("a device made by this version needs no migration", st.requestsOutOfOutbox)
            val legacyCheck = Ulid.new()
            for ((id, type) in listOf(Ulid.new() to "message.send", legacyCheck to VaultApi.TYPE_OWNER_CHECK, Ulid.new() to "pin.change",
                Ulid.new() to "call.end", Ulid.new() to "relay.token.issued", Ulid.new() to "vault.lock")) {
                st.outbox.add(OutboxEntry(id, type, v.relayUrl, v.mailbox, "tok", "ZW52"))
            }
            st.unsettled[legacyCheck] = VaultDevice.LEGACY_UNSENT
            st.requestsOutOfOutbox = false
            store.save(stateJson.encodeToString(DeviceState.serializer(), st).toByteArray())
            val again = VaultDevice.load(config(store), secrets)!!
            again.markSignerSeen(!again.signerSeen) // any save writes the loaded state
            val after = savedState(store)
            assertEquals(listOf("call.end", "relay.token.issued"), after.outbox.map { it.type })
            assertTrue(after.requestsOutOfOutbox)
            val until = after.unsettled[legacyCheck]!!
            assertTrue("unsettled for the legacy window, not forever", until < VaultDevice.LEGACY_UNSENT && until > System.currentTimeMillis())
            assertFalse(again.credentialSettled())
        }
    }

    // --- a lost answer to a PIN or password change (VAULT-MESSAGING 0.44.0 §11.14.9) ---

    private fun utkJson(id: String, utk: KemPrivateKey) =
        """{"utk_id":"$id","ek":"${Base64s.encodeStd(utk.publicKey.bytes())}","expires_at":"2099-01-01T00:00:00.000Z"}"""

    /**
     * (0.47.0 §11.14.9 step 1) The `credential.version` a change or a renew asks first, under the credential lock, once
     * every earlier request is settled; answered [version] (null: answered without one).
     */
    private suspend fun answerVersion(d: VaultDevice, v: FakeVault, version: Long?, ts: Instant = Instant.now(), key: String? = null) {
        val q = v.open(nextDeposit().second)
        assertEquals("credential.version", q.type)
        val k = key?.let { ""","key":"$it"""" } ?: ""
        val body = if (version == null) """{"exists":false}""" else """{"exists":true,"version":$version$k}"""
        d.handle(v.msg(v.keyring.current()!!.seal(Inner(id = Ulid.new(), type = q.type, ts = ts, re = q.id, status = Inner.STATUS_OK, body = body.toByteArray()))))
    }

    private fun FakeVault.error(re: String, type: String, code: String): RelayMessage = msg(
        keyring.current()!!.seal(
            Inner(id = Ulid.new(), type = type, ts = Instant.now(), re = re, status = Inner.STATUS_ERROR,
                error = com.vettid.core.crypto.envelope.InnerError(code)),
        ),
    )

    /**
     * §11.14.9 steps 1–3: the marker (type, inner id, blob version, exp; no secret) is stored before anything is sent;
     * the request carries an exp 10 minutes after the vault's clock and is sent three times with the same inner id and
     * body, never through the outbox; no answer is [ChangeUnansweredException] with the kept request; a resend is the
     * same request again, and the vault's cached answer settles it (the new blob kept and acked).
     */
    @Test
    fun aLostChangeIsKeptAndResentAsTheSameRequestUntilItsAnswerSettlesIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(400))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val utk = KemPrivateKey.generate()
            val markers = mutableListOf<ChangeMarker>()
            val depositsAtMarker = mutableListOf<Int>()
            val change = async(Dispatchers.IO) {
                runCatching {
                    api.credentialChangePassword("old password", "new password!", "975310") { m ->
                        markers.add(m)
                        depositsAtMarker.add(deposits.size)
                    }
                }
            }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c1", utk)}]}""", re = get.id, status = Inner.STATUS_OK))
            val sends = (1..3).map { v.open(nextDeposit().second) }
            val e = change.await().exceptionOrNull() as ChangeUnansweredException
            val m = markers.single()
            assertEquals("stored before the first send", listOf(0), depositsAtMarker)
            assertEquals(ChangeTypes.PASSWORD_CHANGE, m.type)
            assertEquals(3L, m.sentVersion)
            assertEquals(m, e.kept.marker)
            val ahead = java.time.Duration.between(Instant.now(), m.exp)
            assertTrue("exp 10 minutes ahead: $ahead", ahead > java.time.Duration.ofMinutes(9) && ahead <= java.time.Duration.ofMinutes(10))
            for (r in sends) {
                assertEquals(m.innerId, r.id)
                assertEquals(m.type, r.type)
                assertEquals(m.exp, r.exp)
                org.junit.Assert.assertArrayEquals(sends[0].body, r.body)
            }
            // The payload is the one typed, sealed once: the same secrets, never re-typed.
            val payload = StrictJson.parseObject(
                com.vettid.core.crypto.credential.CredentialSeal.openPayload(
                    utk, v.vaultId, "00112233445566c1", m.type, m.innerId, StrictJson.parseObject(sends[0].body).base64("sealed"),
                ),
            )
            assertEquals("old password", payload.string("password"))
            assertTrue("never written to the phone's storage", savedState(store).outbox.none { it.type == m.type })

            // The resend: the same id and body once more; the vault answers from its cache.
            val again = async(Dispatchers.IO) { api.changeResend(e.kept) }
            val r = v.open(nextDeposit().second)
            assertEquals(m.innerId, r.id)
            org.junit.Assert.assertArrayEquals(sends[0].body, r.body)
            d.handle(v.seal(r.type, """{"credential":"TkVX","version":4,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            val answer = again.await()
            assertNotNull(answer)
            val settle = async(Dispatchers.IO) { api.changeSettle(e.kept, answer!!) }
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            settle.await()
            assertEquals(4L, d.credentialVersion)
            assertEquals("TkVX", d.credentialBlob())
        }
    }

    /** §11.14.9 step 4: an answer that comes after the sends gave up is not lost: the next check takes it, unsent. */
    @Test
    fun aLateAnswerToALostChangeIsTakenWithoutSendingAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val change = async(Dispatchers.IO) {
                runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) }
            }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c2", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val first = (1..3).map { v.open(nextDeposit().second) }.first()
            assertEquals(ChangeTypes.PIN_CHANGE, first.type)
            val e = change.await().exceptionOrNull() as ChangeUnansweredException
            // The vault's answer to the first send arrives late.
            d.handle(v.seal(first.type, """{"credential":"TkVX","version":4,"utks":[],"epoch_advanced":true}""", re = first.id, status = Inner.STATUS_OK))
            val answer = api.changeResend(e.kept)
            assertNotNull(answer)
            assertNull("nothing sent again", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * (#252 review, `pin.change`) A cached answer to a resent change must not roll the credential back: the change applied (3 to 4),
     * another credential operation then moved the credential to 5, and the late answer carries 4. Storing it would present version
     * 4 at the next operation, which the vault freezes as a clone. The UTKs are kept; the blob and its acknowledgement are not.
     */
    @Test
    fun aCachedChangeAnswerNeverRollsTheCredentialBack() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val change = async(Dispatchers.IO) {
                runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) }
            }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c7", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            (1..3).map { v.open(nextDeposit().second) }
            val e = change.await().exceptionOrNull() as ChangeUnansweredException
            // Another operation moved the credential on meanwhile.
            d.keepCredential("TkVXNQ==", 5)
            val again = async(Dispatchers.IO) { api.changeResend(e.kept) }
            val r = v.open(nextDeposit().second)
            val fresh = utkJson("00112233445566c8", KemPrivateKey.generate())
            d.handle(v.seal(r.type, """{"credential":"TkVXNA==","version":4,"utks":[$fresh]}""", re = r.id, status = Inner.STATUS_OK))
            api.changeSettle(e.kept, again.await()!!)
            assertEquals(5L, d.credentialVersion)
            assertEquals("TkVXNQ==", d.credentialBlob())
            assertEquals("the UTKs are kept", 1, d.utkCount)
            assertNull("no acknowledgement of an older blob", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** Runs a pin change whose answers are all lost at version 3 under [key]; returns what is needed to settle a late answer. */
    private suspend fun CoroutineScope.lostPinChange(d: VaultDevice, v: FakeVault, api: VaultApi, key: String?, utkId: String): KeptChange {
        d.keepCredential("QkxPQg==", 3, key)
        val change = async(Dispatchers.IO) { runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) } }
        answerVersion(d, v, 3)
        val get = v.open(nextDeposit().second)
        d.handle(v.seal(get.type, """{"utks":[${utkJson(utkId, KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
        (1..3).map { v.open(nextDeposit().second) }
        return (change.await().exceptionOrNull() as ChangeUnansweredException).kept
    }

    /**
     * (#253 review N1) A reset restarts the version under a new key: sent at version 3 under key A, reset to key B, then brought
     * back to version 3 by other operations, a late answer (version 4, the old lineage's blob) must not be kept. UTKs are.
     */
    @Test
    fun aLateAnswerAfterAResetIsNotKeptEvenAtTheSentVersion() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val kept = lostPinChange(d, v, api, "a2V5LUE=", "00112233445566f1")
            d.keepCredential("UkVTRVQ=", 1, "a2V5LUI=")
            d.keepCredential("QkxPQjM=", 3, "a2V5LUI=")
            val again = async(Dispatchers.IO) { api.changeResend(kept) }
            val r = v.open(nextDeposit().second)
            val fresh = utkJson("00112233445566f2", KemPrivateKey.generate())
            d.handle(v.seal(r.type, """{"credential":"T0xE","version":4,"utks":[$fresh]}""", re = r.id, status = Inner.STATUS_OK))
            api.changeSettle(kept, again.await()!!)
            assertEquals(3L, d.credentialVersion)
            assertEquals("QkxPQjM=", d.credentialBlob())
            assertEquals("a2V5LUI=", d.credentialKey)
            assertEquals("the UTKs are kept", 1, d.utkCount)
            assertNull("no acknowledgement of an old-lineage blob", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** The late answer is refused when the sent key and/or the post-reset key are unknown (null): the held blob differs. */
    @Test
    fun aLateAnswerAfterAResetIsNotKeptWhenKeysAreUnknown() = runBlocking<Unit> {
        for ((sentKey, newKey) in listOf(null to "a2V5LUI=", "a2V5LUE=" to null, null to null)) {
            withTimeout(30_000) {
                val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
                val api = VaultApi(d) { true }
                val kept = lostPinChange(d, v, api, sentKey, "00112233445566f7")
                d.keepCredential("UkVTRVQ=", 1, newKey)
                d.keepCredential("QkxPQjM=", 3, newKey)
                val again = async(Dispatchers.IO) { api.changeResend(kept) }
                val r = v.open(nextDeposit().second)
                d.handle(v.seal(r.type, """{"credential":"T0xE","version":4,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
                api.changeSettle(kept, again.await()!!)
                assertEquals("QkxPQjM=", d.credentialBlob())
                assertEquals(3L, d.credentialVersion)
                assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            }
        }
    }

    /** The `wallet.sign` way ([CredentialOps.credOpKept], resendKept, settleKept): a reset in between, the cached answer is not kept. */
    @Test
    fun aCachedWalletSignAnswerAfterAResetIsNotKept() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566e3", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            (1..3).map { v.open(nextDeposit().second) }
            val e = sign.await().exceptionOrNull() as ChangeUnansweredException
            d.keepCredential("UkVTRVQ=", 1, "a2V5LUI=")
            d.keepCredential("QkxPQjM=", 3, "a2V5LUI=")
            val again = async(Dispatchers.IO) { api.walletSignResend(e.kept) }
            val r = v.open(nextDeposit().second)
            d.handle(v.seal(r.type, """{"txid":"ab","tx":"0200","credential":"T0xE","credential_version":4,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            assertEquals("0200", VaultJson.str(again.await()!!, "tx"))
            assertEquals(3L, d.credentialVersion)
            assertEquals("QkxPQjM=", d.credentialBlob())
            assertNull("no acknowledgement", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * (#255 lead review 1) `wallet.sign` answered `stale_credential`: [CredentialOps.settleKept] fetches with the unlocked fetch
     * under the lock it holds (a locking fetch would hang here), then the sign goes out once more as a new request.
     */
    @Test
    fun aStaleWalletSignFetchesThenSignsOnceMoreAsANewRequest() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(2_000))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            val utks = listOf("00112233445566a1", "00112233445566a2").joinToString(",") { utkJson(it, KemPrivateKey.generate()) }
            d.handle(v.seal(get.type, """{"utks":[$utks]}""", re = get.id, status = Inner.STATUS_OK))
            val first = v.open(nextDeposit().second)
            assertEquals("wallet.sign", first.type)
            d.handle(v.error(first.id, first.type, "stale_credential"))
            val fetch = v.open(nextDeposit().second)
            assertEquals("credential.get", fetch.type)
            d.handle(v.seal(fetch.type, """{"credential":"TkVX","version":5,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            val second = v.open(nextDeposit().second)
            assertEquals("wallet.sign", second.type)
            org.junit.Assert.assertNotEquals("a new request", first.id, second.id)
            d.handle(v.seal(second.type, """{"txid":"ab","tx":"0200","credential":"TkVXNg==","credential_version":6,"utks":[]}""", re = second.id, status = Inner.STATUS_OK))
            val ack2 = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack2.type)
            d.handle(v.seal(ack2.type, "{}", re = ack2.id, status = Inner.STATUS_OK))
            assertEquals("0200", VaultJson.str(sign.await().getOrThrow(), "tx"))
            assertEquals(6L, d.credentialVersion)
        }
    }

    /** (#255 lead review 1) A resent `wallet.sign` answered `stale_credential` fetches the blob and throws: never signed again here. */
    @Test
    fun aStaleAnswerToAResentWalletSignFetchesAndThrows() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566a3", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            (1..3).map { v.open(nextDeposit().second) }
            val e = sign.await().exceptionOrNull() as ChangeUnansweredException
            val again = async(Dispatchers.IO) { runCatching { api.walletSignResend(e.kept) } }
            val r = v.open(nextDeposit().second)
            assertEquals("wallet.sign", r.type)
            d.handle(v.error(r.id, r.type, "stale_credential"))
            val fetch = v.open(nextDeposit().second)
            assertEquals("credential.get", fetch.type)
            d.handle(v.seal(fetch.type, """{"credential":"TkVX","version":5,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            assertEquals("stale_credential", (again.await().exceptionOrNull() as VaultOpException).code)
            assertEquals(5L, d.credentialVersion)
            assertNull("no wallet.sign sent again", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** (#255 lead review 3) The same blob, but an answer at or below the sent version (or with none): not kept, not acknowledged. */
    @Test
    fun aLateAnswerNotAboveTheSentVersionIsNotKept() = runBlocking<Unit> {
        for ((i, answer) in listOf(
            """{"credential":"TkVX","version":3,"utks":[]}""",
            """{"credential":"TkVX","version":2,"utks":[]}""",
            """{"credential":"TkVX","utks":[]}""",
        ).withIndex()) {
            withTimeout(30_000) {
                val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
                val api = VaultApi(d) { true }
                val kept = lostPinChange(d, v, api, "a2V5LUE=", "00112233445566b$i")
                val again = async(Dispatchers.IO) { api.changeResend(kept) }
                val r = v.open(nextDeposit().second)
                d.handle(v.seal(r.type, answer, re = r.id, status = Inner.STATUS_OK))
                runCatching { api.changeSettle(kept, again.await()!!) }
                assertEquals(answer, 3L, d.credentialVersion)
                assertEquals(answer, "QkxPQg==", d.credentialBlob())
                assertNull("$answer: no acknowledgement", deposits.poll(300, TimeUnit.MILLISECONDS))
            }
        }
    }

    /** The same blob (any key state) still keeps the late answer's. */
    @Test
    fun aLateAnswerForTheSameBlobIsKeptWhateverTheKeyState() = runBlocking<Unit> {
        for (key in listOf("a2V5LUE=", null)) {
            withTimeout(30_000) {
                val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
                val api = VaultApi(d) { true }
                val kept = lostPinChange(d, v, api, key, "00112233445566f3")
                val again = async(Dispatchers.IO) { api.changeResend(kept) }
                val r = v.open(nextDeposit().second)
                d.handle(v.seal(r.type, """{"credential":"TkVX","version":4,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
                val settle = async(Dispatchers.IO) { api.changeSettle(kept, again.await()!!) }
                val ack = v.open(nextDeposit().second)
                d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
                settle.await()
                assertEquals(4L, d.credentialVersion)
                assertEquals("TkVX", d.credentialBlob())
            }
        }
    }

    /** (N2) `credentialFetch` waits for the credential lock, so a settle's check and write cannot interleave with it. */
    @Test
    fun credentialFetchWaitsForTheCredentialLock() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3, "a2V5LUE=")
            d.credentialLock.lock()
            val fetch = async(Dispatchers.IO) { api.credentialFetch() }
            assertNull("nothing is sent while the lock is held", deposits.poll(500, TimeUnit.MILLISECONDS))
            assertTrue(fetch.isActive)
            d.credentialLock.unlock()
            val get = v.open(nextDeposit().second)
            assertEquals("credential.get", get.type)
            d.handle(v.seal(get.type, """{"credential":"TkVX","version":4,"utks":[]}""", re = get.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            fetch.await()
            assertEquals(4L, d.credentialVersion)
        }
    }

    /** (#253 review N2) The version check and the write of an ok answer happen under the credential lock. */
    @Test
    fun settlingAnOkAnswerWaitsForTheCredentialLock() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val kept = lostPinChange(d, v, api, "a2V5LUE=", "00112233445566f4")
            val again = async(Dispatchers.IO) { api.changeResend(kept) }
            val r = v.open(nextDeposit().second)
            d.handle(v.seal(r.type, """{"credential":"TkVX","version":4,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            val answer = again.await()!!
            d.credentialLock.lock()
            val settle = async(Dispatchers.IO) { api.changeSettle(kept, answer) }
            assertNull("nothing is written while another operation holds the lock", deposits.poll(500, TimeUnit.MILLISECONDS))
            assertEquals(3L, d.credentialVersion)
            assertTrue(settle.isActive)
            d.credentialLock.unlock()
            val ack = v.open(nextDeposit().second)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            settle.await()
            assertEquals(4L, d.credentialVersion)
        }
    }

    /** (#253 review nit) A resent answer carrying the same UTK again does not add it twice. */
    @Test
    fun keepUtksDoesNotAddTheSameUtkTwice() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            val u = UtkRecord("00112233445566f5", "AAAA", Long.MAX_VALUE)
            d.keepUtks(listOf(u, u))
            d.keepUtks(listOf(u, UtkRecord("00112233445566f6", "BBBB", Long.MAX_VALUE)))
            assertEquals(2, d.utkCount)
        }
    }

    /** A `credential.reset` at [version] under [key] whose answers are all lost; returns its kept request. */
    private suspend fun CoroutineScope.lostReset(
        d: VaultDevice,
        v: FakeVault,
        api: VaultApi,
        version: Long,
        key: String?,
        utkId: String,
        markers: MutableList<ChangeMarker> = mutableListOf(),
    ): KeptChange {
        d.keepCredential("QkxPQg==", version, key)
        val reset = async(Dispatchers.IO) {
            runCatching { api.credentialResetHolder("975310", "old password", "new password!") { markers.add(it) } }
        }
        answerVersion(d, v, version, key = key)
        val get = v.open(nextDeposit().second)
        assertEquals("credential.utk.get", get.type)
        d.handle(v.seal(get.type, """{"utks":[${utkJson(utkId, KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
        (1..3).map { v.open(nextDeposit().second) }
        return (reset.await().exceptionOrNull() as ChangeUnansweredException).kept
    }

    /**
     * (0.48.0 "A lost answer to `credential.reset`" step 1) A reset is stored as a marker (type, inner id, blob version, exp
     * and the held key of the `credential.version` answer) before it is sent, and kept for resends; the marker holds no secret.
     */
    @Test
    fun aResetIsStoredWithTheHeldKeyAndKeptForResends() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val markers = mutableListOf<ChangeMarker>()
            val kept = lostReset(d, v, api, 3, "key-one", "00112233445569a1", markers)
            val m = markers.single()
            assertEquals(ChangeTypes.RESET, m.type)
            assertEquals(3L, m.sentVersion)
            assertEquals("the vault's key, as the version answer named it", "key-one", m.heldKey)
            assertEquals(m, kept.marker)
            assertFalse("no secret in the marker", m.toString().contains("975310") || m.toString().contains("password"))
        }
    }

    /** An answer to `credential.version` without a `key` stops a reset with nothing sent (the "earlier request" text). */
    @Test
    fun aResetWhoseVersionAnswerHasNoKeyIsNotSent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3, "key-one")
            var marked = false
            val reset = async(Dispatchers.IO) {
                runCatching { api.credentialResetHolder("975310", "old password", "new password!") { marked = true } }
            }
            answerVersion(d, v, 3)
            assertTrue(reset.await().exceptionOrNull() is CredentialUnsettledException)
            assertFalse("no marker", marked)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * A reset from a held blob of version 1: the cached answer (version 1 under a new key) is kept although its version is not
     * above the one sent; it is acknowledged and the next operation carries the new blob. The UTKs are kept.
     */
    @Test
    fun aCachedResetAnswerFromVersionOneIsKeptAndTheNextOperationCarriesItsBlob() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val kept = lostReset(d, v, api, 1, "key-one", "00112233445569a2")
            val again = async(Dispatchers.IO) { api.changeResend(kept) }
            val r = v.open(nextDeposit().second)
            assertEquals(ChangeTypes.RESET, r.type)
            assertEquals(kept.innerId, r.id)
            val fresh = utkJson("00112233445569a3", KemPrivateKey.generate())
            d.handle(v.seal(r.type, """{"credential":"TkVX","version":1,"key":"key-two","utks":[$fresh]}""", re = r.id, status = Inner.STATUS_OK))
            val settle = async(Dispatchers.IO) { api.changeSettle(kept, again.await()!!) }
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            settle.await()
            assertEquals("TkVX", d.credentialBlob())
            assertEquals("key-two", d.credentialKey)
            assertEquals(1L, d.credentialVersion)
            assertEquals("the UTK is kept", 1, d.utkCount)
            // The next operation is sent with the fetched blob.
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "new password!") } }
            val sent = v.open(nextDeposit().second)
            assertEquals("TkVX", StrictJson.parseObject(sent.body).string("credential"))
            check.cancel()
        }
    }

    /**
     * The plan's first test at the vault layer, as the resolver drives it: a reset whose answers were dropped and that applied is
     * decided by `credential.version` (the new key, version 1: no alarm), the latest blob is fetched (`credential.get`,
     * `credential.ack`), and the next owner check is sent with the fetched blob.
     */
    @Test
    fun aDroppedResetThatAppliedIsDecidedByTheNewKeyAndTheNextOwnerCheckCarriesTheFetchedBlob() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            lostReset(d, v, api, 3, "key-one", "00112233445569b1")
            val ask = async(Dispatchers.IO) { api.credentialVersionAt() }
            answerVersion(d, v, 1, key = "key-two")
            val (info, _) = ask.await()
            assertEquals("key-two", info.key)
            assertEquals(1L, info.version)
            assertNull(info.alarm)
            val fetch = async(Dispatchers.IO) { api.credentialFetch() }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.get", get.type)
            d.handle(v.seal(get.type, """{"credential":"TkVXMQ==","version":1,"utks":[]}""", re = get.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            fetch.await()
            assertEquals(1L, d.credentialVersion)
            assertEquals("TkVXMQ==", d.credentialBlob())
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "new password!") } }
            val utkGet = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", utkGet.type)
            d.handle(v.seal(utkGet.type, """{"utks":[${utkJson("00112233445569b2", KemPrivateKey.generate())}]}""", re = utkGet.id, status = Inner.STATUS_OK))
            val sent = v.open(nextDeposit().second)
            assertEquals("TkVXMQ==", StrictJson.parseObject(sent.body).string("credential"))
            check.cancel()
        }
    }

    /** A store whose next save fails once (a full disk, a Keystore error). */
    private class FlakyStore : DeviceStateStore {
        private val inner = InMemoryDeviceStateStore()

        @Volatile
        var failNext = false

        /** Saves to let through before [failNext] takes effect. */
        @Volatile
        var passFirst = 0

        override fun load(): ByteArray? = inner.load()

        override fun save(state: ByteArray) {
            if (failNext) {
                if (passFirst > 0) {
                    passFirst--
                } else {
                    failNext = false
                    throw java.io.IOException("disk full")
                }
            }
            inner.save(state)
        }

        override fun clear() = inner.clear()
    }

    /**
     * (#256 review M1) A reset's answer that cannot be stored (the UTKs, the blob) is not reported as made: the phone would hold a
     * blob of the destroyed lineage and the next operation would raise the clone alarm. The reset stays unresolved
     * ([ChangeUnansweredException]), nothing is acknowledged, and the resolver's fetch then keeps the new blob.
     */
    @Test
    fun aResetAnswerThatCannotBeStoredIsNotReportedAsMadeAndTheFetchKeepsTheNewBlob() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = FlakyStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val kept = lostReset(d, v, api, 3, "key-one", "00112233445569c1")
            val again = async(Dispatchers.IO) { api.changeResend(kept) }
            val r = v.open(nextDeposit().second)
            d.handle(v.seal(r.type, """{"credential":"TkVX","version":1,"key":"key-two","utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            val answer = again.await()!!
            store.failNext = true
            val e = runCatching { api.changeSettle(kept, answer) }.exceptionOrNull()
            assertTrue("not reported as made: $e", e is ChangeUnansweredException)
            assertEquals("the old blob is still held", "QkxPQg==", d.credentialBlob())
            assertNull("nothing acknowledged", deposits.poll(300, TimeUnit.MILLISECONDS))
            // The resolver decides it by credential.version (the new key) and fetches the latest blob.
            val ask = async(Dispatchers.IO) { api.credentialVersionAt() }
            answerVersion(d, v, 1, key = "key-two")
            assertEquals("key-two", ask.await().first.key)
            val fetch = async(Dispatchers.IO) { api.credentialFetch() }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.get", get.type)
            d.handle(v.seal(get.type, """{"credential":"TkVX","version":1,"utks":[]}""", re = get.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            fetch.await()
            assertEquals("TkVX", d.credentialBlob())
            assertEquals(1L, d.credentialVersion)
        }
    }

    /**
     * (#256 lead recheck) The UTKs are saved, then the blob's own save fails: the held copy is put back (memory never runs ahead
     * of the disk), so the reset is not reported as made and the old blob is still held, on disk and in memory.
     */
    @Test
    fun aResetAnswerWhoseBlobSaveFailsAfterTheUtksIsNotReportedAsMade() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = FlakyStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val kept = lostReset(d, v, api, 3, "key-one", "00112233445569c4")
            val again = async(Dispatchers.IO) { api.changeResend(kept) }
            val r = v.open(nextDeposit().second)
            val utk = utkJson("00112233445569c5", KemPrivateKey.generate())
            d.handle(v.seal(r.type, """{"credential":"TkVX","version":1,"key":"key-two","utks":[$utk]}""", re = r.id, status = Inner.STATUS_OK))
            val answer = again.await()!!
            store.passFirst = 1
            store.failNext = true
            val e = runCatching { api.changeSettle(kept, answer) }.exceptionOrNull()
            assertTrue("not reported as made: $e", e is ChangeUnansweredException)
            assertFalse("the UTKs' save went through first", store.failNext)
            assertEquals("the old blob is still held", "QkxPQg==", d.credentialBlob())
            assertEquals(3L, d.credentialVersion)
            assertNull("nothing acknowledged", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * The same failure for a PIN change is not a clone: the change applied (N to N+1), the held blob is the vault's current - 1,
     * and the next operation is answered `stale_credential` and fetches. It stays reported as applied (its confirmation is the
     * phone's epoch, not the blob).
     */
    @Test
    fun aPinChangeAnswerThatCannotBeStoredStaysApplied() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = FlakyStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val kept = lostPinChange(d, v, api, "a2V5LUE=", "00112233445569c2")
            val again = async(Dispatchers.IO) { api.changeResend(kept) }
            val r = v.open(nextDeposit().second)
            d.handle(v.seal(r.type, """{"credential":"TkVX","version":4,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            val answer = again.await()!!
            store.failNext = true
            api.changeSettle(kept, answer)
            assertEquals("QkxPQg==", d.credentialBlob())
            assertEquals(3L, d.credentialVersion)
        }
    }

    /** A reset's answer without a `key` does not keep the old lineage's key with the new blob (a reset replaces the key). */
    @Test
    fun aResetAnswerWithoutAKeyDoesNotKeepTheOldKey() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val kept = lostReset(d, v, api, 3, "key-one", "00112233445569b3")
            val again = async(Dispatchers.IO) { api.changeResend(kept) }
            val r = v.open(nextDeposit().second)
            d.handle(v.seal(r.type, """{"credential":"TkVX","version":1,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            val settle = async(Dispatchers.IO) { api.changeSettle(kept, again.await()!!) }
            val ack = v.open(nextDeposit().second)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            settle.await()
            assertEquals("TkVX", d.credentialBlob())
            assertNull(d.credentialKey)
        }
    }

    /** A reset's refusal (`bad_password`) is a refusal as for any change: thrown as it is, the marker's job to clear. */
    @Test
    fun aRefusedCachedResetAnswerIsThrown() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            val kept = lostReset(d, v, api, 3, "key-one", "00112233445569a4")
            val again = async(Dispatchers.IO) { api.changeResend(kept) }
            val r = v.open(nextDeposit().second)
            d.handle(v.error(r.id, r.type, "bad_password"))
            val e = runCatching { api.changeSettle(kept, again.await()!!) }.exceptionOrNull() as VaultOpException
            assertEquals("bad_password", e.code)
            assertEquals("QkxPQg==", d.credentialBlob())
        }
    }

    /** The gate refuses an owner check and a `wallet.sign` at once while a reset is unresolved: nothing is sent. */
    @Test
    fun aGateRefusesOtherCredentialOperationsWithNothingSent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            lostReset(d, v, api, 3, "key-one", "00112233445569a5")
            api.setCredentialGate { _ -> throw VaultStateException("reset undecided") }
            assertTrue(runCatching { api.ownerCheck("975310", "old password") }.exceptionOrNull() is VaultStateException)
            assertTrue(runCatching { api.walletSign(signWallet, signPsbt, "old password".toCharArray()) }.exceptionOrNull() is VaultStateException)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    private val signWallet = "01HXZ3N5Q8R2T4V6W9Y0B1C2D3"
    private val signPsbtBytes = ByteArray(300) { (it * 7).toByte() }
    private val signPsbt = java.util.Base64.getEncoder().encodeToString(signPsbtBytes)

    /**
     * W2-1 (ANDROID-PLAN §4 "Sending" step 5; VAULT-MESSAGING §10.18): `wallet.sign` is one credential operation whose lost answer
     * is retried as **the same request**. The sealed body is built once: three sends with one inner id and one body, a resend
     * after "no answer" with the same id and body again (the vault answers from its cache, so a spending limit counts it once),
     * never a second UTK request or a new id; the cached answer settles it and the new credential is kept and acknowledged.
     * The sealed payload is `{password, item_id, payload_sha256}` over the PSBT's decoded bytes, and no `broadcast` member.
     */
    @Test
    fun aLostWalletSignIsResentAsTheSameRequestAndNeverBuiltAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(400))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val utk = KemPrivateKey.generate()
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566d1", utk)}]}""", re = get.id, status = Inner.STATUS_OK))
            val sends = (1..3).map { v.open(nextDeposit().second) }
            val e = sign.await().exceptionOrNull() as ChangeUnansweredException
            assertEquals("wallet.sign", e.kept.type)
            val id = sends[0].id
            for (r in sends) {
                assertEquals("one inner id for every send", id, r.id)
                assertEquals("wallet.sign", r.type)
                org.junit.Assert.assertArrayEquals(sends[0].body, r.body)
            }
            val outer = StrictJson.parseObject(sends[0].body)
            assertEquals(signWallet, outer.string("wallet_id"))
            assertEquals(signPsbt, outer.string("psbt"))
            assertNull("the vault never broadcasts", outer["broadcast"])
            val sealed = StrictJson.parseObject(
                com.vettid.core.crypto.credential.CredentialSeal.openPayload(utk, v.vaultId, "00112233445566d1", "wallet.sign", id, outer.base64("sealed")),
            )
            assertEquals(setOf("password", "item_id", "payload_sha256"), sealed.members.keys)
            assertEquals("password one", sealed.string("password"))
            assertEquals(signWallet, sealed.string("item_id"))
            // The hash of the decoded PSBT, not of the base64 text.
            assertEquals(
                Base64s.encodeStd(java.security.MessageDigest.getInstance("SHA-256").digest(signPsbtBytes)),
                sealed.string("payload_sha256"),
            )
            org.junit.Assert.assertNotEquals(
                Base64s.encodeStd(java.security.MessageDigest.getInstance("SHA-256").digest(signPsbt.toByteArray())),
                sealed.string("payload_sha256"),
            )

            val again = async(Dispatchers.IO) { api.walletSignResend(e.kept) }
            val r = v.open(nextDeposit().second)
            assertEquals("the same inner id", id, r.id)
            assertEquals("wallet.sign", r.type)
            org.junit.Assert.assertArrayEquals("the same body", sends[0].body, r.body)
            d.handle(v.seal(r.type, """{"txid":"ab","tx":"0200","credential":"TkVX","credential_version":4,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            val answer = again.await()!!
            assertEquals("0200", VaultJson.str(answer, "tx"))
            assertEquals(4L, d.credentialVersion)
            assertEquals("TkVX", d.credentialBlob())
            assertNull("nothing else was sent: no new UTK, no new id", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** An answer to the first send that comes late is taken by the resend without sending anything. */
    @Test
    fun aLateWalletSignAnswerIsTakenWithoutSendingAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566d2", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val first = (1..3).map { v.open(nextDeposit().second) }.first()
            val e = sign.await().exceptionOrNull() as ChangeUnansweredException
            d.handle(v.seal(first.type, """{"txid":"ab","tx":"0200","credential":"TkVX","credential_version":4,"utks":[]}""", re = first.id, status = Inner.STATUS_OK))
            val resent = async(Dispatchers.IO) { api.walletSignResend(e.kept) }
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            assertEquals("0200", VaultJson.str(resent.await()!!, "tx"))
            assertNull("the same request was not sent a fourth time", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * A cached answer to a resent `wallet.sign` must not roll the credential back: the sign applied (3 to 4), another credential
     * operation then moved the credential to 5, and the late answer carries 4. Storing it would present version 4 at the next
     * operation, which the vault freezes as a clone. The UTKs are kept; the blob and its acknowledgement are not.
     */
    @Test
    fun aCachedWalletSignAnswerNeverRollsTheCredentialBack() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566e1", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            (1..3).map { v.open(nextDeposit().second) }
            val e = sign.await().exceptionOrNull() as ChangeUnansweredException
            // Another operation moved the credential on meanwhile.
            d.keepCredential("TkVXNQ==", 5)
            val again = async(Dispatchers.IO) { api.walletSignResend(e.kept) }
            val r = v.open(nextDeposit().second)
            val fresh = utkJson("00112233445566e2", KemPrivateKey.generate())
            d.handle(v.seal(r.type, """{"txid":"ab","tx":"0200","credential":"TkVXNA==","credential_version":4,"utks":[$fresh]}""", re = r.id, status = Inner.STATUS_OK))
            assertEquals("0200", VaultJson.str(again.await()!!, "tx"))
            assertEquals(5L, d.credentialVersion)
            assertEquals("TkVXNQ==", d.credentialBlob())
            assertEquals("the UTKs are kept", 1, d.utkCount)
            assertNull("no acknowledgement of an older blob", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** The blob is kept only while the credential held is still the one the request was sent at: a moved credential keeps its own. */
    @Test
    fun aWalletSignAnswerHigherThanAMovedCredentialStillDoesNotReplaceIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566e4", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            (1..3).map { v.open(nextDeposit().second) }
            val e = sign.await().exceptionOrNull() as ChangeUnansweredException
            // A reset (or another operation) moved the credential to 5; the answer's 6 is higher still, but not this credential's.
            d.keepCredential("TkVXNQ==", 5)
            val again = async(Dispatchers.IO) { api.walletSignResend(e.kept) }
            val r = v.open(nextDeposit().second)
            d.handle(v.seal(r.type, """{"txid":"ab","tx":"0200","credential":"TkVXNg==","credential_version":6,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            assertEquals("0200", VaultJson.str(again.await()!!, "tx"))
            assertEquals(5L, d.credentialVersion)
            assertEquals("TkVXNQ==", d.credentialBlob())
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** `onSending` says the request is about to go out; a failure before it (here the change gate) never calls it. */
    @Test
    fun walletSignSaysWhenTheRequestIsAboutToGoOut() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            api.setCredentialGate { _ -> throw VaultStateException("change undecided") }
            var sending = false
            assertTrue(runCatching { api.walletSign(signWallet, signPsbt, "pw".toCharArray()) { sending = true } }.exceptionOrNull() is VaultStateException)
            assertFalse(sending)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * An unanswered `wallet.sign` is outstanding across a restart (the mark is durable) and is decided by `credential.version`: at
     * the version it was sent at it may still apply; past it, it applied or never will, and the hold ends.
     */
    @Test
    fun anUnansweredWalletSignHoldsAcrossARestartUntilTheCredentialVersionDecidesIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566e3", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            (1..3).map { v.open(nextDeposit().second) }
            assertTrue(sign.await().exceptionOrNull() is ChangeUnansweredException)
            // The mark is on disk: a new process still holds the wallet.
            assertEquals(SignMark(signWallet, 3), savedState(store).unsettledSigns.values.single())
            val restarted = VaultDevice.load(config(store), secrets)!!
            assertEquals(setOf(signWallet), restarted.unsettledSigns())
            // The live device asks the vault: still at the sent version, so it may still apply.
            val still = async(Dispatchers.IO) { api.walletSignsOutstanding() }
            answerVersion(d, v, 3)
            assertEquals(setOf(signWallet), still.await())
            // The credential moved past it: applied (or never will), settled, the hold ends.
            val past = async(Dispatchers.IO) { api.walletSignsOutstanding() }
            answerVersion(d, v, 4)
            assertEquals(emptySet<String>(), past.await())
            assertTrue(savedState(store).unsettledSigns.isEmpty())
            assertEquals(emptySet<String>(), VaultDevice.load(config(store), secrets)!!.unsettledSigns())
        }
    }

    /** `cap_exceeded` (checked before the password is tried) is thrown as the vault's error with its body; nothing is kept to resend. */
    @Test
    fun aRefusedWalletSignThrowsTheVaultsErrorWithItsBody() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566d3", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val req = v.open(nextDeposit().second)
            d.handle(
                v.msg(
                    v.keyring.current()!!.seal(
                        Inner(
                            id = Ulid.new(), type = req.type, ts = Instant.now(), re = req.id, status = Inner.STATUS_ERROR,
                            error = com.vettid.core.crypto.envelope.InnerError("cap_exceeded", "per_tx"),
                            body = """{"reason":"per_tx","limit_sats":500}""".toByteArray(),
                        ),
                    ),
                ),
            )
            val e = sign.await().exceptionOrNull() as VaultOpException
            assertEquals("cap_exceeded", e.code)
            assertEquals("per_tx", e.detail)
            assertEquals("per_tx", VaultJson.str(e.body!!, "reason"))
            assertTrue("a refusal settles the operation", d.credentialSettled())
        }
    }

    /**
     * §11.14.9 step 4: `stale_credential` to a change is never retried with the typed secrets (it would spend an attempt
     * with what may be the old PIN): the latest blob is fetched and the refusal thrown, and nothing else is sent.
     */
    @Test
    fun aStaleCredentialToAChangeIsNotRetriedWithTheTypedSecrets() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val change = async(Dispatchers.IO) {
                runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) }
            }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c3", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val pc = v.open(nextDeposit().second)
            assertEquals(ChangeTypes.PIN_CHANGE, pc.type)
            d.handle(v.error(pc.id, pc.type, "stale_credential"))
            val fetch = v.open(nextDeposit().second)
            assertEquals("credential.get", fetch.type)
            d.handle(v.seal(fetch.type, """{"credential":"TkVX","version":5,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            assertEquals("stale_credential", (change.await().exceptionOrNull() as VaultOpException).code)
            assertNull("no second pin.change", deposits.poll(500, TimeUnit.MILLISECONDS))
            assertEquals(5L, d.credentialVersion)
        }
    }

    /** §11.14.9 step 1: a marker that cannot be stored stops the change before anything is sent; the UTK goes back. */
    @Test
    fun aMarkerThatCannotBeStoredStopsTheChangeBeforeTheSend() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val change = async(Dispatchers.IO) {
                runCatching { api.credentialChangePassword("old password", "new password!", "975310") { throw java.io.IOException("not stored") } }
            }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c4", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            assertEquals("not stored", change.await().exceptionOrNull()?.message)
            assertNull("nothing sent", deposits.poll(500, TimeUnit.MILLISECONDS))
            assertEquals(1, d.utkCount)
        }
    }

    /**
     * §11.14.9 step 2: while a change is unresolved the gate refuses every other credential operation before anything is
     * sent (an owner check, another change of secret, a sealed operation), and lets them through once it is decided.
     */
    @Test
    fun theGateStopsEveryOtherCredentialOperationBeforeItIsSent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            var undecided = true
            api.setCredentialGate { _ -> if (undecided) throw VaultStateException("change undecided") }
            assertTrue(runCatching { api.ownerCheck("975310", "password one") }.exceptionOrNull() is VaultStateException)
            assertTrue(runCatching { api.secretRenew("975310", "password one", ByteArray(32)) }.exceptionOrNull() is VaultStateException)
            assertTrue(runCatching { api.credentialUnlock("password one") }.exceptionOrNull() is VaultStateException)
            assertTrue(runCatching { api.credentialCreate("password one") }.exceptionOrNull() is VaultStateException)
            assertNull("nothing sent, not even a UTK request", deposits.poll(300, TimeUnit.MILLISECONDS))
            undecided = false
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "password one") } }
            assertEquals("credential.utk.get", v.open(nextDeposit().second).type)
            check.cancel()
        }
    }

    /**
     * §11.14.9 step 2 (and §10.18, 0.56.0): `wallet.caps.raise` is a credential operation, so while a change (a `credential.reset`
     * included) is unresolved the same gate refuses it with nothing sent, and lets it through once the change is decided.
     */
    @Test
    fun theGateStopsWalletCapsRaiseBeforeItIsSent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            var undecided = true
            api.setCredentialGate { _ -> if (undecided) throw VaultStateException("change undecided") }
            val wallet = "01HXZ3N5Q8R2T4V6W9Y0B1C2D3"
            assertTrue(runCatching { api.walletCapsRaise(wallet, 3, null, 2_000_000, "123456".toCharArray(), "password one".toCharArray()) }.exceptionOrNull() is VaultStateException)
            assertNull("nothing sent, not even a UTK request", deposits.poll(300, TimeUnit.MILLISECONDS))
            undecided = false
            val raise = async(Dispatchers.IO) { runCatching { api.walletCapsRaise(wallet, 3, null, 2_000_000, "123456".toCharArray(), "password one".toCharArray()) } }
            assertEquals("credential.utk.get", v.open(nextDeposit().second).type)
            raise.cancel()
        }
    }

    /** How long a test waits after seeing a deposit for the device to note the send ([VaultDevice.beginOpening]). */
    private val sentNotedMs = 300L

    /** An answer (or, with [re] null, an event) from the vault stamped [ts], with inner id [id]. */
    private fun FakeVault.sealAt(type: String, ts: Instant, re: String? = null, id: String = Ulid.new()): RelayMessage =
        msg(keyring.current()!!.seal(Inner(id = id, type = type, ts = ts, re = re, status = re?.let { Inner.STATUS_OK }, body = "{}".toByteArray())))

    /**
     * (Rule 3, ANDROID-PLAN 0.1.134) The opening's moment on the vault's clock comes only from the first answer to a request
     * this device first sent after [VaultDevice.beginOpening]: the answer's `ts` less the monotonic time from the opening to
     * its arrival. Not an event, not an answer to a request sent before the opening, not a retry under an id the request
     * already had, not a copy delivered again, and only once.
     */
    @Test
    fun theOpeningsMomentIsTheFirstAnswerToARequestOfThisOpening() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val vaultAt = Instant.now().plusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val told = java.util.concurrent.CopyOnWriteArrayList<Instant>()
            val before = async(Dispatchers.IO) { d.request("vault.status") }
            val old = v.open(nextDeposit().second)
            elapsed = 1_000
            d.beginOpening { told += it }
            // An event (the mailbox's backlog), and the answer to a request sent before the opening: neither counts.
            d.handle(v.sealAt("feed.event", vaultAt.minusSeconds(120)))
            d.handle(v.sealAt("vault.status", vaultAt.minusSeconds(90), re = old.id))
            before.await()
            // A retry under the id the request already had (the member's retry of the same request) does not either.
            val retry = async(Dispatchers.IO) { d.request("vault.status", innerId = old.id) }
            assertEquals(old.id, v.open(nextDeposit().second).id)
            d.handle(v.sealAt("vault.status", vaultAt.minusSeconds(80), re = old.id))
            retry.await()
            assertTrue("nothing told yet: $told", told.isEmpty())
            // The first answer to a request first sent 1 s after the opening, arriving 3 s after it: the vault stamped it in
            // between, and the later bound (its first send) is taken.
            elapsed = 2_000
            val fresh = async(Dispatchers.IO) { d.request("vault.status") }
            val req = v.open(nextDeposit().second)
            Thread.sleep(sentNotedMs) // the send is noted once its deposit returned
            elapsed = 4_000
            val answerId = Ulid.new()
            d.handle(v.sealAt("vault.status", vaultAt, re = req.id, id = answerId))
            fresh.await()
            assertEquals(listOf(vaultAt.minusMillis(1_000)), told.toList())
            // Once: the same answer delivered again, and the next answer of the opening, tell nothing more.
            d.handle(v.sealAt("vault.status", vaultAt.plusSeconds(5), re = req.id, id = answerId))
            val next = async(Dispatchers.IO) { d.request("vault.status") }
            d.handle(v.sealAt("vault.status", vaultAt.plusSeconds(10), re = v.open(nextDeposit().second).id))
            next.await()
            assertEquals(1, told.size)
        }
    }

    /**
     * (Rule 3) The mark is taken from the request's first send, and only from an answer that comes within a few seconds of
     * it: a late one (a lost first copy answered on a re-send, or a slow network) could carry a `ts` that much later, so it
     * gives no mark and the opening waits for the next. A request made by [VaultDevice.requestOnce] or
     * [VaultDevice.requestWithId] (a credential operation, its id fresh) counts as well; a kept change re-sent
     * ([VaultDevice.sendKept]) never does.
     */
    @Test
    fun theMarkIsFromTheFirstSendAndEveryFreshRequestCounts() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val at = Instant.now().plusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val told = java.util.concurrent.CopyOnWriteArrayList<Instant>()
            elapsed = 10_000
            // A kept change: its answer never marks.
            val k = KeptChange("pin.change", d.newId(), buildJsonObject { put("x", 1) }, d.vaultNow().plusSeconds(600), 1)
            d.beginOpening { told += it }
            val kept = async(Dispatchers.IO) { d.sendKept(k, 1, java.time.Duration.ofSeconds(5)) }
            assertEquals(k.innerId, v.open(nextDeposit().second).id)
            d.handle(v.sealAt("pin.change", at.minusSeconds(5), re = k.innerId))
            kept.await()
            d.dropKept(k)
            assertTrue("a kept change: $told", told.isEmpty())
            // requestOnce, sent 1 s after the opening; its answer arrives 60 s later: too late to be used.
            elapsed = 11_000
            val once = async(Dispatchers.IO) { d.requestOnce("vault.status", timeout = java.time.Duration.ofSeconds(5)) }
            val req = v.open(nextDeposit().second)
            Thread.sleep(sentNotedMs)
            elapsed = 71_000
            d.handle(v.sealAt("vault.status", at, re = req.id))
            once.await()
            assertTrue("a late answer: $told", told.isEmpty())
            // The next one, answered 2 s after its send (72 s after the opening).
            elapsed = 72_000
            val again = async(Dispatchers.IO) { d.requestOnce("vault.status") }
            val req2 = v.open(nextDeposit().second)
            Thread.sleep(sentNotedMs)
            elapsed = 74_000
            d.handle(v.sealAt("vault.status", at.plusSeconds(73), re = req2.id))
            again.await()
            assertEquals(listOf(at.plusSeconds(73).minusMillis(62_000)), told.toList())
            // requestWithId, in the next opening.
            told.clear()
            elapsed = 100_000
            d.beginOpening { told += it }
            val id = d.newId()
            val withId = async(Dispatchers.IO) { d.requestWithId(id, "credential.version", buildJsonObject { }) }
            assertEquals(id, v.open(nextDeposit().second).id)
            d.handle(v.sealAt("credential.version", at.plusSeconds(100), re = id))
            withId.await()
            assertEquals(listOf(at.plusSeconds(100)), told.toList())
        }
    }

    /**
     * (Rule 3) An answer that comes after its request stopped waiting does not count (a late collection cannot pull the mark
     * back unbounded), and a later opening replaces an earlier one: a request of the earlier one tells nobody.
     */
    @Test
    fun aLateAnswerOrOneOfAnEarlierOpeningGivesNoMark() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(200))
            val at = Instant.now().plusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val first = java.util.concurrent.CopyOnWriteArrayList<Instant>()
            val second = java.util.concurrent.CopyOnWriteArrayList<Instant>()
            d.beginOpening { first += it }
            // No answer in time: the request gives up (its three sends), and its answer comes after.
            val gaveUp = async(Dispatchers.IO) { runCatching { d.request("vault.status") } }
            val late = v.open(nextDeposit().second)
            repeat(2) { nextDeposit() }
            assertTrue(gaveUp.await().isFailure)
            d.handle(v.sealAt("vault.status", at, re = late.id))
            assertTrue("a late answer: $first", first.isEmpty())
            // A request of this opening, then a new opening before its answer.
            val pendingOne = async(Dispatchers.IO) { runCatching { d.request("vault.status") } }
            val earlier = v.open(nextDeposit().second)
            d.beginOpening { second += it }
            d.handle(v.sealAt("vault.status", at.plusSeconds(1), re = earlier.id))
            pendingOne.await()
            assertTrue("the earlier opening's request: $first $second", first.isEmpty() && second.isEmpty())
            val now = async(Dispatchers.IO) { d.request("vault.status") }
            d.handle(v.sealAt("vault.status", at.plusSeconds(2), re = v.open(nextDeposit().second).id))
            now.await()
            assertTrue(first.isEmpty())
            assertEquals(listOf(at.plusSeconds(2)), second.toList())
        }
    }

    /**
     * §11.14.9 step 1: the vault's clock as last seen is the newest answer's `ts` carried forward on the phone's monotonic
     * clock; `credential.version` comes with its answer's `ts`.
     */
    @Test
    fun theVaultClockIsTheNewestAnswerCarriedForward() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            val ahead = Instant.now().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val asked = async(Dispatchers.IO) { api.credentialVersionAt() }
            val req = v.open(nextDeposit().second)
            assertEquals("credential.version", req.type)
            d.handle(v.msg(v.keyring.current()!!.seal(Inner(id = Ulid.new(), type = req.type, ts = ahead, re = req.id, status = Inner.STATUS_OK, body = """{"exists":true,"version":4}""".toByteArray()))))
            val (info, ts) = asked.await()
            assertEquals(4L, info.version)
            assertEquals(ahead, ts)
            assertEquals(ahead, d.vaultNow())
            elapsed += 30_000
            assertEquals(ahead.plusSeconds(30), d.vaultNow())
            // An older message delivered late does not move it back.
            d.handle(v.seal("feed.event", """{"id":"f1"}"""))
            assertEquals(ahead.plusSeconds(30), d.vaultNow())
        }
    }

    /**
     * §11.14.9 (M1): every credential operation carries an exp and stays unsettled until it is answered; while one may
     * still reach the vault no PIN or password change is sent (nothing at all goes out), so that "version + 1" can only
     * be the change's. Its answer, also one that comes after its wait ended, settles it.
     */
    @Test
    fun noChangeIsSentWhileAnEarlierCredentialOperationIsUnsettled() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "password one") } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c5", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val sends = (1..3).map { v.open(nextDeposit().second) }
            assertEquals(VaultApi.TYPE_OWNER_CHECK, sends[0].type)
            assertNotNull("a credential operation carries an exp", sends[0].exp)
            assertTrue(check.await().isFailure) // no answer
            assertEquals(setOf(sends[0].id), savedState(store).unsettled.keys)
            val change = runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) }
            assertTrue(change.exceptionOrNull() is CredentialUnsettledException)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            // The owner check's answer comes late: settled.
            d.handle(v.seal(sends[0].type, """{"credential":"TkVX","version":4,"utks":[]}""", re = sends[0].id, status = Inner.STATUS_OK))
            assertTrue(savedState(store).unsettled.isEmpty())
            assertTrue(d.credentialSettled())
        }
    }

    /** §11.14.9 (M1): an unanswered request is settled once the vault's own clock is more than a minute past its exp. */
    @Test
    fun anUnansweredRequestIsSettledOnlyByTheVaultsClock() {
        val exp = 1_000_000L
        val m = mutableMapOf("a" to exp, "b" to exp + 120_000)
        assertFalse("no vault ts seen yet", VaultDevice.pruneSettled(m, null))
        assertFalse(VaultDevice.pruneSettled(m, exp + 60_000))
        assertEquals(2, m.size)
        assertTrue(VaultDevice.pruneSettled(m, exp + 60_001))
        assertEquals(setOf("b"), m.keys)
    }

    /** (0.45.0 step 5, N1) A renew tells the caller what it carries before it is sent; a refusal to store sends nothing. */
    @Test
    fun aRenewIsReportedBeforeItIsSent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val seen = mutableListOf<SentRequest>()
            val depositsAtReport = mutableListOf<Int>()
            val answered = mutableListOf<String>()
            val renew = async(Dispatchers.IO) {
                runCatching {
                    api.secretRenew("975310", "password one", ByteArray(32) { 5 }, onSending = { r ->
                        seen += r
                        depositsAtReport += deposits.size
                    }, onAnswered = { answered += it })
                }
            }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c6", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val req = v.open(nextDeposit().second)
            assertEquals("vault.secret.renew", req.type)
            assertEquals(listOf(0), depositsAtReport)
            assertEquals(req.id, seen.single().innerId)
            assertEquals(3L, seen.single().sentVersion)
            assertEquals(req.exp, seen.single().exp)
            d.handle(v.seal(req.type, """{"credential":"TkVX","version":4,"utks":[]}""", re = req.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("said before the ack (Q1)", listOf(req.id), answered)
            d.handle(v.error(ack.id, ack.type, "bad_request"))
            assertTrue("the ack refused", renew.await().isFailure)
            assertEquals(listOf(req.id), answered)
            // Not stored: nothing sent, the UTK back in the pool.
            val refused = async(Dispatchers.IO) {
                runCatching { api.secretRenew("975310", "password one", ByteArray(32) { 5 }, onSending = { throw java.io.IOException("not stored") }) }
            }
            answerVersion(d, v, 4)
            val get2 = v.open(nextDeposit().second)
            d.handle(v.seal(get2.type, """{"utks":[${utkJson("00112233445566c7", KemPrivateKey.generate())}]}""", re = get2.id, status = Inner.STATUS_OK))
            assertEquals("not stored", refused.await().exceptionOrNull()?.message)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(1, d.utkCount)
            assertTrue(d.credentialSettled())
        }
    }

    /**
     * (N3) In a quiet session, once every unsettled request should have expired by the phone's estimate, one request
     * that is not a credential operation (`credential.version`) asks the vault for a stamped time.
     */
    @Test
    fun aQuietSessionAsksTheVaultForItsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "password one") } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c8", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            repeat(3) { v.open(nextDeposit().second) }
            assertTrue(check.await().isFailure)
            elapsed += 12 * 60_000L // past exp + 1 min by the estimate; no vault message since
            val waited = async(Dispatchers.IO) { d.awaitCredentialSettled() }
            val probe = v.open(nextDeposit().second)
            assertEquals("credential.version", probe.type)
            assertFalse("unanswered here: still unsettled after the wait", waited.await())
        }
    }

    /**
     * (M1) A state from an app version before 0.45.0: what its outbox holds counts as unsettled (it may be a credential
     * operation without an exp) until it is answered.
     */
    @Test
    fun anOutboxOfAnEarlierVersionIsUnsettledUntilAnswered() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            d.stop()
            val st = savedState(store)
            val legacyId = Ulid.new()
            st.outbox.add(OutboxEntry(legacyId, VaultApi.TYPE_OWNER_CHECK, v.relayUrl, v.mailbox, "tok", "ZW52"))
            st.outboxTracked = false
            store.save(stateJson.encodeToString(DeviceState.serializer(), st).toByteArray())
            val again = VaultDevice.load(config(store), secrets)!!
            assertFalse(again.credentialSettled())
            again.handle(v.seal(VaultApi.TYPE_OWNER_CHECK, "{}", re = legacyId, status = Inner.STATUS_OK))
            assertTrue(again.credentialSettled())
        }
    }

    /** (P3) A deposit refused for good does not drop a tracked request: an earlier copy may have reached the vault. */
    @Test
    fun aRefusedDepositKeepsATrackedRequestUnsettled() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "password one") } }
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566c9", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val first = v.open(nextDeposit().second) // accepted
            refuseDeposits = "token_revoked" // the resends are refused for good
            assertTrue(check.await().isFailure)
            refuseDeposits = null
            assertTrue("still unsettled", savedState(store).unsettled.containsKey(first.id))
            assertFalse(d.credentialSettled())
        }
    }

    /**
     * (Q1, R1) A renew answered `stale_credential` whose blob fetch is refused: its own answer was never `ok`, and its
     * refusal is reported under its id before the fetch. (0.47.0) The renew's own refusal is what is thrown, and it is
     * not retried: no second renew is sent.
     */
    @Test
    fun aStaleRenewWithARefusedFetchIsNotAnswered() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val answered = mutableListOf<String>()
            val refused = mutableListOf<Pair<String, String>>()
            val renew = async(Dispatchers.IO) {
                runCatching {
                    api.secretRenew(
                        "975310", "password one", ByteArray(32) { 5 }, onSending = {}, onAnswered = { answered += it },
                        onRefused = { id, code -> refused += id to code },
                    )
                }
            }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566ca", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val req = v.open(nextDeposit().second)
            d.handle(v.error(req.id, req.type, "stale_credential"))
            val fetch = v.open(nextDeposit().second)
            assertEquals("credential.get", fetch.type)
            assertEquals("reported before the fetch", listOf(req.id to "stale_credential"), refused)
            d.handle(v.error(fetch.id, fetch.type, "busy"))
            val e = renew.await().exceptionOrNull() as VaultOpException
            assertEquals("vault.secret.renew", e.type)
            assertEquals("stale_credential", e.code)
            assertTrue(answered.isEmpty())
            assertNull("no second renew", deposits.poll(500, TimeUnit.MILLISECONDS))
        }
    }

    // --- (VAULT-MESSAGING 0.47.0 §11.14.9 step 1, ANDROID-PLAN 0.1.48) sent with the vault's current blob ---

    /** The outer `credential` (the blob) a request carried. */
    private fun blobOf(r: Inner): String = StrictJson.parseObject(r.body).string("credential")

    /**
     * The versions agree: the change goes with the held blob and carries its version; `credential.version` is asked
     * before the UTK, the marker and anything of the change.
     */
    @Test
    fun aChangeGoesWithTheHeldBlobWhenTheVersionsAgree() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val markers = mutableListOf<ChangeMarker>()
            val change = async(Dispatchers.IO) {
                runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) { markers += it } }
            }
            answerVersion(d, v, 3)
            assertTrue("no marker before the check's answer", markers.isEmpty())
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566d1", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val pc = v.open(nextDeposit().second)
            assertEquals(ChangeTypes.PIN_CHANGE, pc.type)
            assertEquals("QkxPQg==", blobOf(pc))
            assertEquals(3L, markers.single().sentVersion)
            d.handle(v.seal(pc.type, """{"credential":"TkVX","version":4,"utks":[],"epoch_advanced":true}""", re = pc.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            assertTrue(change.await().isSuccess)
            assertEquals(4L, d.credentialVersion)
        }
    }

    /**
     * An owner check, a name change and a `credential.unlock` whose answers are lost (each applied: 3 → 6). Once they are
     * settled by the vault's clock, a PIN change asks `credential.version` (6), fetches the blob (6), and goes with it:
     * its marker carries 6, so "version + 1" can only be the change, and a version of 6 after its `exp` is "not
     * applied", never the earlier operations read as the change.
     */
    @Test
    fun afterLostAnswersAChangeGoesWithTheRefreshedBlob() = runBlocking<Unit> {
        withTimeout(60_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(800))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "password one") } }
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            val utks = (1..3).joinToString(",") { utkJson("00112233445566e$it", KemPrivateKey.generate()) }
            d.handle(v.seal(get.type, """{"utks":[$utks]}""", re = get.id, status = Inner.STATUS_OK))
            val lost = mutableListOf<String>()
            repeat(3) { lost += v.open(nextDeposit().second).type }
            assertTrue(check.await().isFailure)
            val name = async(Dispatchers.IO) { runCatching { api.accountNameSet("975310", "password one", "Ada", "Lovelace") } }
            repeat(3) { lost += v.open(nextDeposit().second).type }
            assertTrue(name.await().isFailure)
            val unlock = async(Dispatchers.IO) { runCatching { api.credentialUnlock("password one") } }
            repeat(3) { lost += v.open(nextDeposit().second).type }
            assertTrue(unlock.await().isFailure)
            assertEquals(listOf(VaultApi.TYPE_OWNER_CHECK, VaultApi.TYPE_ACCOUNT_NAME_SET, "credential.unlock"), lost.distinct())
            assertFalse(d.credentialSettled())

            // 12 minutes on: every lost request is past its exp; the vault's stamped time settles them.
            clockAheadMs = 12 * 60_000L
            elapsed += 12 * 60_000L
            val markers = mutableListOf<ChangeMarker>()
            val change = async(Dispatchers.IO) {
                runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) { markers += it } }
            }
            answerVersion(d, v, 6, ts = Instant.now().plusMillis(clockAheadMs)) // the probe for a vault time
            answerVersion(d, v, 6, ts = Instant.now().plusMillis(clockAheadMs)) // the check before the change
            val fetch = v.open(nextDeposit().second)
            assertEquals("credential.get", fetch.type)
            assertTrue("nothing stored before the blob is current", markers.isEmpty())
            d.handle(v.seal(fetch.type, """{"credential":"U0lY","version":6,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            val get2 = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get2.type)
            d.handle(v.seal(get2.type, """{"utks":[${utkJson("00112233445566e4", KemPrivateKey.generate())}]}""", re = get2.id, status = Inner.STATUS_OK))
            val sends = (1..3).map { v.open(nextDeposit().second) }
            assertEquals(ChangeTypes.PIN_CHANGE, sends[0].type)
            assertEquals("U0lY", blobOf(sends[0]))
            val m = markers.single()
            assertEquals(6L, m.sentVersion)
            val e = change.await().exceptionOrNull() as ChangeUnansweredException
            assertEquals(m, e.kept.marker)
        }
    }

    /**
     * The versions differ and the blob cannot be made current: a fetch that is refused, one that gives another version,
     * or a `credential.version` answered without a version. Each refuses the change with nothing of it sent, no UTK
     * taken and no marker stored.
     */
    @Test
    fun aBlobThatCannotBeMadeCurrentRefusesTheChange() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val markers = mutableListOf<ChangeMarker>()
            suspend fun attempt(answer: suspend () -> Unit) {
                val change = async(Dispatchers.IO) {
                    runCatching { api.credentialChangePassword("old password", "new password!", "975310") { markers += it } }
                }
                answer()
                assertTrue(change.await().exceptionOrNull() is CredentialUnsettledException)
                assertNull("nothing of the change sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            }
            // The fetch refused.
            attempt {
                answerVersion(d, v, 5)
                val fetch = v.open(nextDeposit().second)
                assertEquals("credential.get", fetch.type)
                d.handle(v.error(fetch.id, fetch.type, "busy"))
            }
            assertEquals(3L, d.credentialVersion)
            // The fetch gives another version than the vault said.
            attempt {
                answerVersion(d, v, 5)
                val fetch = v.open(nextDeposit().second)
                d.handle(v.seal(fetch.type, """{"credential":"Rk9VUg==","version":4,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
                val ack = v.open(nextDeposit().second)
                d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            }
            assertEquals("the fetched blob is kept", 4L, d.credentialVersion)
            // No version in the answer (no credential): not the held one; the fetch cannot make it current.
            attempt {
                answerVersion(d, v, null)
                val fetch = v.open(nextDeposit().second)
                d.handle(v.error(fetch.id, fetch.type, "not_found"))
            }
            // An error answer to credential.version carries no version either.
            attempt {
                val q = v.open(nextDeposit().second)
                assertEquals("credential.version", q.type)
                d.handle(v.error(q.id, q.type, "busy"))
                val fetch = v.open(nextDeposit().second)
                d.handle(v.seal(fetch.type, """{"credential":"Rk9VUg==","version":4,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
                val ack = v.open(nextDeposit().second)
                d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            }
            assertTrue(markers.isEmpty())
            assertEquals("no UTK taken", 0, d.utkCount)
            assertTrue(d.credentialSettled())
        }
    }

    /** No answer to `credential.version`: the change is refused with nothing sent (its no-answer failure, as it is). */
    @Test
    fun noAnswerToTheVersionRefusesTheChange() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            var marked = false
            val change = async(Dispatchers.IO) {
                runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) { marked = true } }
            }
            repeat(3) { assertEquals("credential.version", v.open(nextDeposit().second).type) }
            val e = change.await().exceptionOrNull()
            assertTrue("$e", e is VaultStateException && e.message!!.contains("no response"))
            assertFalse(marked)
            assertNull("nothing else sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(0, d.utkCount)
        }
    }

    /**
     * A renew follows the same rule: the version differs, the blob is fetched, and the renew goes with it, reported
     * (stored) only after the check with the refreshed version. A blob that cannot be made current, or an earlier
     * request that is not settled, sends nothing and stores nothing.
     */
    @Test
    fun aRenewGoesWithTheVaultsCurrentBlobOrNotAtAll() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val seen = mutableListOf<SentRequest>()
            val renew = async(Dispatchers.IO) {
                runCatching { api.secretRenew("975310", "password one", ByteArray(32) { 5 }, onSending = { seen += it }) }
            }
            answerVersion(d, v, 4)
            val fetch = v.open(nextDeposit().second)
            assertEquals("credential.get", fetch.type)
            d.handle(v.seal(fetch.type, """{"credential":"Rk9VUg==","version":4,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            assertTrue(seen.isEmpty())
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566f1", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val req = v.open(nextDeposit().second)
            assertEquals("vault.secret.renew", req.type)
            assertEquals("Rk9VUg==", blobOf(req))
            assertEquals(4L, seen.single().sentVersion)
            d.handle(v.seal(req.type, """{"credential":"RklWRQ==","version":5,"utks":[]}""", re = req.id, status = Inner.STATUS_OK))
            val ack2 = v.open(nextDeposit().second)
            d.handle(v.seal(ack2.type, "{}", re = ack2.id, status = Inner.STATUS_OK))
            assertTrue(renew.await().isSuccess)

            // The fetch refused: nothing stored, nothing sent.
            val refused = async(Dispatchers.IO) {
                runCatching { api.secretRenew("975310", "password one", ByteArray(32) { 5 }, onSending = { seen += it }) }
            }
            answerVersion(d, v, 6)
            val f2 = v.open(nextDeposit().second)
            d.handle(v.error(f2.id, f2.type, "busy"))
            assertTrue(refused.await().exceptionOrNull() is CredentialUnsettledException)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(1, seen.size)

            // An earlier credential request that may still reach the vault: refused before anything, not even the check.
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "password one") } }
            val get3 = v.open(nextDeposit().second)
            d.handle(v.seal(get3.type, """{"utks":[${utkJson("00112233445566f2", KemPrivateKey.generate())}]}""", re = get3.id, status = Inner.STATUS_OK))
            repeat(3) { v.open(nextDeposit().second) }
            assertTrue(check.await().isFailure)
            val unsettled = runCatching { api.secretRenew("975310", "password one", ByteArray(32) { 5 }, onSending = { seen += it }) }
            assertTrue(unsettled.exceptionOrNull() is CredentialUnsettledException)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(1, seen.size)
        }
    }

    /**
     * A renew's own refusal decides it, whatever the code: reported under its id, never retried; `stale_credential`
     * fetches the latest blob (the other refusals do not), and is thrown as the renew's refusal.
     */
    @Test
    fun aRenewsOwnRefusalIsNeverRetried() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            var n = 0
            for (code in listOf("stale_credential", "bad_pin", "bad_password", "backoff", "device_secret")) {
                val refusals = mutableListOf<Pair<String, String>>()
                val answered = mutableListOf<String>()
                val renew = async(Dispatchers.IO) {
                    runCatching {
                        api.secretRenew(
                            "975310", "password one", ByteArray(32) { 5 }, onSending = {}, onAnswered = { answered += it },
                            onRefused = { id, c -> refusals += id to c },
                        )
                    }
                }
                answerVersion(d, v, d.credentialVersion)
                val get = v.open(nextDeposit().second)
                assertEquals("credential.utk.get", get.type)
                d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445567%02d".format(n++), KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
                val req = v.open(nextDeposit().second)
                assertEquals("vault.secret.renew", req.type)
                d.handle(v.error(req.id, req.type, code))
                if (code == "stale_credential") {
                    val fetch = v.open(nextDeposit().second)
                    assertEquals("credential.get", fetch.type)
                    d.handle(v.seal(fetch.type, """{"credential":"Rk9VUg==","version":4,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
                    val ack = v.open(nextDeposit().second)
                    d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
                }
                val e = renew.await().exceptionOrNull() as VaultOpException
                assertEquals("vault.secret.renew", e.type)
                assertEquals(code, e.code)
                assertEquals(listOf(req.id to code), refusals)
                assertTrue(answered.isEmpty())
                assertNull("$code: no retry, no fetch", deposits.poll(300, TimeUnit.MILLISECONDS))
            }
            assertEquals(4L, d.credentialVersion)
            assertTrue(d.credentialSettled())
        }
    }

    /**
     * §11.14.9 step 2: a renew started while a PIN change holds the credential lock for its check waits for the lock;
     * once the change has stored its marker and gone out, the gate asked again inside the lock refuses the renew, and
     * nothing of it is sent (it would carry the PIN the change replaces).
     */
    @Test
    fun aRenewQueuedBehindAChangeSendsNothingOnceTheChangeHasGoneOut() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            var marker: ChangeMarker? = null
            var gateAsked = 0
            api.setCredentialGate { _ ->
                gateAsked++
                if (marker != null) throw VaultStateException("change undecided")
            }
            val change = async(Dispatchers.IO) {
                runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) { marker = it } }
            }
            val q = v.open(nextDeposit().second)
            assertEquals("credential.version", q.type)
            // The change holds the lock for its check: the renew passes the gate at once and waits for the lock.
            var reported = false
            val renew = async(Dispatchers.IO) {
                runCatching { api.secretRenew("975310", "password one", ByteArray(32) { 5 }, onSending = { reported = true }) }
            }
            kotlinx.coroutines.delay(300)
            assertEquals("the renew passed the gate before the lock", 1, gateAsked)
            d.handle(v.seal(q.type, """{"exists":true,"version":3}""", re = q.id, status = Inner.STATUS_OK))
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445568a1", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val sends = (1..3).map { v.open(nextDeposit().second) }
            assertTrue(sends.all { it.type == ChangeTypes.PIN_CHANGE })
            assertTrue(renew.await().exceptionOrNull() is VaultStateException)
            assertFalse("nothing of the renew stored", reported)
            assertTrue(change.await().exceptionOrNull() is ChangeUnansweredException)
            assertNull("nothing of the renew sent, not even its check", deposits.poll(500, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * §11.14.9 step 2, without a gate (or once the change is decided before the waiting operation gets the lock): an
     * operation that waited for the lock while a change went out is refused all the same, with nothing sent, because
     * its typed secrets may be the ones the change replaced. Shown for a renew and an owner check.
     */
    @Test
    fun anOperationThatWaitedWhileAChangeWentOutIsRefused() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val change = async(Dispatchers.IO) {
                runCatching { api.credentialChangePassword("old password", "new password!", "975310") }
            }
            val q = v.open(nextDeposit().second)
            assertEquals("credential.version", q.type)
            val renew = async(Dispatchers.IO) { runCatching { api.secretRenew("975310", "old password", ByteArray(32) { 5 }) } }
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "old password") } }
            kotlinx.coroutines.delay(300)
            d.handle(v.seal(q.type, """{"exists":true,"version":3}""", re = q.id, status = Inner.STATUS_OK))
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445568b1", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val pc = v.open(nextDeposit().second)
            assertEquals(ChangeTypes.PASSWORD_CHANGE, pc.type)
            // The change applied and is answered at once: decided, no marker left to gate on.
            d.handle(v.seal(pc.type, """{"credential":"TkVX","version":4,"utks":[]}""", re = pc.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            assertTrue(change.await().isSuccess)
            assertTrue(renew.await().exceptionOrNull() is CredentialUnsettledException)
            assertTrue(check.await().exceptionOrNull() is CredentialUnsettledException)
            assertNull("neither the renew nor the owner check sent", deposits.poll(500, TimeUnit.MILLISECONDS))
            // Typed again afterwards, an operation goes as usual.
            val again = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "new password!") } }
            assertEquals("credential.utk.get", v.open(nextDeposit().second).type)
            again.cancel()
        }
    }

    /**
     * (VAULT-MESSAGING 0.48.0 §11.14.9 step 2) A `credential.reset` counts as a secret sent, as it goes out and again once
     * it ended: an owner check that read the count before the reset went out, and one that read it while the reset was
     * out, are both refused with nothing sent once the reset is answered. The first by the count at the first bump; the second
     * only by the count's second bump, because the reset sends outside the lock and the gate (here a gate that opens once the
     * reset ended) is what lets it through. Typed again afterwards, an operation goes as usual.
     */
    @Test
    fun anOperationQueuedBehindAResetIsRefused() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3, "key-one")
            val gen = api.credentialGeneration
            val reset = async(Dispatchers.IO) { runCatching { api.credentialResetHolder("975310", "old password", "new password!") } }
            answerVersion(d, v, 3, key = "key-one")
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            // Read before the reset goes out (it holds the lock, waiting for its UTK).
            val before = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "old password") } }
            kotlinx.coroutines.delay(200)
            assertEquals(gen, api.credentialGeneration)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445568d1", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val req = v.open(nextDeposit().second)
            assertEquals("credential.reset", req.type)
            assertEquals("counted as it went out", gen + 1, api.credentialGeneration)
            // Read while the reset is out; the gate (which refuses it while the reset is unresolved) lets it through only once
            // the reset ended, as in the race between its read of the count and the decision.
            val ended = kotlinx.coroutines.CompletableDeferred<Unit>()
            api.setCredentialGate { ended.await() }
            val during = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "old password") } }
            kotlinx.coroutines.delay(200)
            d.handle(v.seal(req.type, """{"credential":"TkVX","version":1,"key":"key-two","utks":[]}""", re = req.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            assertTrue(reset.await().isSuccess)
            assertEquals("counted again once it ended", gen + 2, api.credentialGeneration)
            ended.complete(Unit)
            assertTrue(before.await().exceptionOrNull() is CredentialUnsettledException)
            assertTrue(during.await().exceptionOrNull() is CredentialUnsettledException)
            assertNull("neither owner check sent", deposits.poll(500, TimeUnit.MILLISECONDS))
            assertEquals("key-two", d.credentialKey)
            val again = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "new password!") } }
            assertEquals("credential.utk.get", v.open(nextDeposit().second).type)
            again.cancel()
        }
    }

    /**
     * A reset that is refused, or gets no answer, also ended: an operation queued behind it is refused with nothing sent.
     * A reset stopped before it went out (no UTK) counts nothing.
     */
    @Test
    fun aResetThatEndedWithoutOkStillRefusesWhatWaitedBehindIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(800))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3, "key-one")
            val gen = api.credentialGeneration
            // Refused: counted out and back.
            val reset = async(Dispatchers.IO) { runCatching { api.credentialResetHolder("975310", "old password", "new password!") } }
            answerVersion(d, v, 3, key = "key-one")
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445568e1", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val req = v.open(nextDeposit().second)
            assertEquals("credential.reset", req.type)
            // Read while the reset is out; the gate lets it through only once the reset ended.
            val ended = kotlinx.coroutines.CompletableDeferred<Unit>()
            api.setCredentialGate { ended.await() }
            val waiting = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "old password") } }
            kotlinx.coroutines.delay(100)
            d.handle(v.error(req.id, req.type, "bad_password"))
            assertEquals("bad_password", (reset.await().exceptionOrNull() as VaultOpException).code)
            ended.complete(Unit)
            assertTrue(waiting.await().exceptionOrNull() is CredentialUnsettledException)
            assertEquals(gen + 2, api.credentialGeneration)
            assertNull("the owner check not sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            // Unanswered: counted out and back as well.
            val lost = async(Dispatchers.IO) { runCatching { api.credentialResetHolder("975310", "old password", "new password!") } }
            answerVersion(d, v, 3, key = "key-one")
            val get2 = v.open(nextDeposit().second)
            d.handle(v.seal(get2.type, """{"utks":[${utkJson("00112233445568e2", KemPrivateKey.generate())}]}""", re = get2.id, status = Inner.STATUS_OK))
            val sends = (1..3).map { v.open(nextDeposit().second) }
            assertTrue(sends.all { it.type == "credential.reset" })
            val unanswered = lost.await().exceptionOrNull() as ChangeUnansweredException
            assertEquals(gen + 4, api.credentialGeneration)
            // Decided elsewhere (the resolver): its kept request is forgotten, so the next reset is not held back by it.
            d.dropKept(unanswered.kept)
            // Stopped before it went out (the UTK fetch refused): nothing counted.
            val stopped = async(Dispatchers.IO) { runCatching { api.credentialResetHolder("975310", "old password", "new password!") } }
            answerVersion(d, v, 3, key = "key-one")
            val get3 = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get3.type)
            d.handle(v.error(get3.id, get3.type, "busy"))
            assertTrue(stopped.await().isFailure)
            assertEquals(gen + 4, api.credentialGeneration)
        }
    }

    /**
     * (The PIN change's own reads) The caller reads [credentialGeneration] before it reads the phone's epoch; a renew
     * that goes out after that read refuses the change under the lock with nothing sent.
     */
    @Test
    fun aChangeIsRefusedWhenARenewWentOutAfterItsCallerRead() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val gen = api.credentialGeneration
            val renew = async(Dispatchers.IO) { runCatching { api.secretRenew("975310", "password one", ByteArray(32) { 5 }) } }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445568c1", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            val req = v.open(nextDeposit().second)
            assertEquals("vault.secret.renew", req.type)
            d.handle(v.seal(req.type, """{"credential":"TkVX","version":4,"utks":[]}""", re = req.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            assertTrue(renew.await().isSuccess)
            assertEquals(gen + 1, api.credentialGeneration)
            var marked = false
            val change = runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }, since = gen) { marked = true } }
            assertTrue(change.exceptionOrNull() is CredentialUnsettledException)
            assertFalse(marked)
            assertNull("nothing sent, not even the check", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** A renew whose `credential.version` gets no answer: nothing stored, nothing sent. */
    @Test
    fun noAnswerToTheVersionRefusesTheRenew() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            var reported = false
            val renew = async(Dispatchers.IO) {
                runCatching { api.secretRenew("975310", "password one", ByteArray(32) { 5 }, onSending = { reported = true }) }
            }
            repeat(3) { assertEquals("credential.version", v.open(nextDeposit().second).type) }
            val e = renew.await().exceptionOrNull()
            assertTrue("$e", e is VaultStateException && e.message!!.contains("no response"))
            assertFalse(reported)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(0, d.utkCount)
        }
    }

    /** A `credential.get` that gets no answer inside the check: refused as a failed fetch, nothing of the change sent. */
    @Test
    fun aFetchWithoutAnAnswerRefusesTheChange() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            var marked = false
            val change = async(Dispatchers.IO) {
                runCatching { api.credentialChangePassword("old password", "new password!", "975310") { marked = true } }
            }
            answerVersion(d, v, 5)
            repeat(3) { assertEquals("credential.get", v.open(nextDeposit().second).type) }
            val e = change.await().exceptionOrNull()
            assertTrue("$e", e is CredentialUnsettledException && e.cause is VaultStateException)
            assertFalse(marked)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(3L, d.credentialVersion)
            assertEquals(0, d.utkCount)
        }
    }

    /** A password change through the refreshed blob, end to end: checked, fetched, sent with it, answered, kept. */
    @Test
    fun aPasswordChangeGoesWithTheRefreshedBlobEndToEnd() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val markers = mutableListOf<ChangeMarker>()
            val utk = KemPrivateKey.generate()
            val change = async(Dispatchers.IO) {
                runCatching { api.credentialChangePassword("old password", "new password!", "975310") { markers += it } }
            }
            answerVersion(d, v, 4)
            val fetch = v.open(nextDeposit().second)
            assertEquals("credential.get", fetch.type)
            d.handle(v.seal(fetch.type, """{"credential":"Rk9VUg==","version":4,"utks":[]}""", re = fetch.id, status = Inner.STATUS_OK))
            val ack = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack.type)
            d.handle(v.seal(ack.type, "{}", re = ack.id, status = Inner.STATUS_OK))
            val get = v.open(nextDeposit().second)
            assertEquals("credential.utk.get", get.type)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445568d1", utk)}]}""", re = get.id, status = Inner.STATUS_OK))
            val pc = v.open(nextDeposit().second)
            assertEquals(ChangeTypes.PASSWORD_CHANGE, pc.type)
            assertEquals("Rk9VUg==", blobOf(pc))
            assertEquals(4L, markers.single().sentVersion)
            val payload = StrictJson.parseObject(
                com.vettid.core.crypto.credential.CredentialSeal.openPayload(
                    utk, v.vaultId, "00112233445568d1", pc.type, pc.id, StrictJson.parseObject(pc.body).base64("sealed"),
                ),
            )
            assertEquals("old password", payload.string("password"))
            assertEquals("new password!", payload.string("new_password"))
            d.handle(v.seal(pc.type, """{"credential":"RklWRQ==","version":5,"utks":[]}""", re = pc.id, status = Inner.STATUS_OK))
            val ack2 = v.open(nextDeposit().second)
            assertEquals("credential.ack", ack2.type)
            d.handle(v.seal(ack2.type, "{}", re = ack2.id, status = Inner.STATUS_OK))
            assertTrue(change.await().isSuccess)
            assertEquals(5L, d.credentialVersion)
            assertEquals("RklWRQ==", d.credentialBlob())
            assertTrue(d.credentialSettled())
        }
    }

    // --- (vettid.org #358, §3.5.9) the holder's superseded blob during a clone alarm ---

    /** Answers the next deposit, which must be [type], with [body]. */
    private suspend fun answer(d: VaultDevice, v: FakeVault, type: String, body: String): Inner {
        val r = v.open(nextDeposit().second)
        assertEquals(type, r.type)
        d.handle(v.seal(r.type, body, re = r.id, status = Inner.STATUS_OK))
        return r
    }

    private val alarmJson = """"alarm":{"alarm_id":"01JALARM","state":"rotation_required","at":"2026-10-19T10:00:00Z"}"""

    /**
     * The stuck alarm: the holder holds v7, the vault is at v1 under another key with an alarm open. Before the rotation
     * `credential.version` shows the held blob superseded: the latest blob is fetched, kept and acknowledged, the UTKs
     * topped up, and the rotation goes with the fetched blob and succeeds.
     */
    @Test
    fun aRotationDuringAnAlarmGoesWithTheVaultsBlob() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            d.keepCredential("U0VWRU4=", 7, "a2V5LW9uZQ==")
            val rotate = async(Dispatchers.IO) { runCatching { api.credentialRotate("password one", alarmOpen = true) } }
            answer(d, v, "credential.version", """{"exists":true,"version":1,"key":"a2V5LXR3bw==",$alarmJson}""")
            answer(d, v, "credential.get", """{"credential":"T05F","version":1}""")
            answer(d, v, "credential.ack", "{}")
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569a1", KemPrivateKey.generate())}]}""")
            assertEquals("a2V5LXR3bw==", d.credentialKey)
            val r = v.open(nextDeposit().second)
            assertEquals("credential.rotate", r.type)
            assertEquals("T05F", blobOf(r))
            d.handle(v.seal(r.type, """{"credential":"VFdP","version":2,"key":"a2V5LXRocmVl","utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            answer(d, v, "credential.ack", "{}")
            assertTrue(rotate.await().isSuccess)
            assertEquals(2L, d.credentialVersion)
            assertEquals("a2V5LXRocmVl", d.credentialKey)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * Without the alarm known (no check first): a rotation answered `rotation_required` checks the version, fetches the
     * vault's blob and is retried once with it; a second refusal is thrown, with no third try and no further fetch.
     */
    @Test
    fun aRefusedRotationIsRetriedOnceWithTheFetchedBlob() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            d.keepCredential("U0VWRU4=", 7)
            val rotate = async(Dispatchers.IO) { runCatching { api.credentialRotate("password one") } }
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569b1", KemPrivateKey.generate())}]}""")
            val first = v.open(nextDeposit().second)
            assertEquals("credential.rotate", first.type)
            assertEquals("U0VWRU4=", blobOf(first))
            d.handle(v.error(first.id, first.type, "rotation_required"))
            answer(d, v, "credential.version", """{"exists":true,"version":1,"key":"a2V5LXR3bw==",$alarmJson}""")
            answer(d, v, "credential.get", """{"credential":"T05F","version":1}""")
            answer(d, v, "credential.ack", "{}")
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569b2", KemPrivateKey.generate())}]}""")
            val second = v.open(nextDeposit().second)
            assertEquals("credential.rotate", second.type)
            assertEquals("T05F", blobOf(second))
            d.handle(v.error(second.id, second.type, "credential_frozen"))
            val e = rotate.await().exceptionOrNull() as VaultOpException
            assertEquals("credential_frozen", e.code)
            assertNull("no third rotation, no further check", deposits.poll(500, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * The held blob is the vault's (same version and key): nothing is fetched before the rotation, and a
     * `rotation_required` then is thrown as it is, without a retry.
     */
    @Test
    fun nothingIsFetchedWhenTheBlobIsTheVaults() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            d.keepCredential("U0VWRU4=", 7, "a2V5LW9uZQ==")
            val rotate = async(Dispatchers.IO) { runCatching { api.credentialRotate("password one", alarmOpen = true) } }
            answer(d, v, "credential.version", """{"exists":true,"version":7,"key":"a2V5LW9uZQ==",$alarmJson}""")
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569c1", KemPrivateKey.generate())}]}""")
            val r = v.open(nextDeposit().second)
            assertEquals("credential.rotate", r.type)
            assertEquals("U0VWRU4=", blobOf(r))
            d.handle(v.error(r.id, r.type, "rotation_required"))
            answer(d, v, "credential.version", """{"exists":true,"version":7,"key":"a2V5LW9uZQ==",$alarmJson}""")
            assertEquals("rotation_required", (rotate.await().exceptionOrNull() as VaultOpException).code)
            assertNull("no fetch, no retry", deposits.poll(500, TimeUnit.MILLISECONDS))
        }
    }

    /** Collects [VaultDevice.credentialKeyChanges] from now on (Unconfined: subscribed before this returns). */
    private fun collectKeyChanges(d: VaultDevice): MutableList<String?> {
        val seen = java.util.Collections.synchronizedList(mutableListOf<String?>())
        keyCollectors.launch { d.credentialKeyChanges.collect { seen.add(it) } }
        return seen
    }

    /** Vault status's Credential key row (ANDROID-PLAN 0.1.119): a credential kept with a key says so, once, and a keep without one says nothing. */
    @Test
    fun aKeptCredentialWithAKeyEmitsItOnce() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            val seen = collectKeyChanges(d)
            d.keepCredential("QkxPQg==", 3, "key-one")
            assertEquals(listOf<String?>("key-one"), seen.toList())
            d.keepCredential("QkxPQjQ=", 4) // no key given: nothing to say
            assertEquals(listOf<String?>("key-one"), seen.toList())
        }
    }

    /** A key-keeping keep (the same key held) says nothing; a different key is said. */
    @Test
    fun onlyAKeyThatDiffersFromTheHeldOneIsEmitted() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            d.keepCredential("QkxPQg==", 3, "key-one")
            val seen = collectKeyChanges(d)
            d.keepCredential("QkxPQjQ=", 4, "key-one") // an ordinary operation: same key
            d.keepCredential("QkxPQjU=", 5, d.credentialKey) // what `keep(sameKey = true)` passes
            assertTrue("nothing for the same key: ${seen.toList()}", seen.isEmpty())
            d.keepCredential("QkxPQjY=", 1, "key-two")
            assertEquals(listOf<String?>("key-two"), seen.toList())
        }
    }

    /**
     * (GC #6816 review) A fetched credential (`credential.get`, also the fetch after a lost change decided as applied) names
     * the key Vault status shows: a different key is emitted, none is emitted as "not known" (null), and the same key says
     * nothing.
     */
    @Test
    fun aFetchedCredentialEmitsADifferentKeyOrNoneButNotTheSame() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            d.keepCredential("QkxPQg==", 3, "key-one")
            val seen = collectKeyChanges(d)
            suspend fun fetch(body: String) {
                val f = async(Dispatchers.IO) { api.credentialFetch() }
                answer(d, v, "credential.get", body)
                answer(d, v, "credential.ack", "{}")
                f.await()
            }
            fetch("""{"credential":"QkxPQjQ=","version":4,"key":"key-one"}""")
            assertTrue("the same key: nothing, ${seen.toList()}", seen.isEmpty())
            fetch("""{"credential":"QkxPQjE=","version":1,"key":"key-two"}""")
            assertEquals(listOf<String?>("key-two"), seen.toList())
            fetch("""{"credential":"QkxPQjI=","version":2}""")
            assertEquals(listOf<String?>("key-two", null), seen.toList())
        }
    }

    @Test
    fun aKeepThatCannotBeSavedEmitsNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = FlakyStore()
            val (d, _) = pairedDevice(this, store)
            d.keepCredential("QkxPQg==", 3, "key-one")
            val seen = collectKeyChanges(d)
            store.failNext = true
            assertThrows(java.io.IOException::class.java) { runBlocking { d.keepCredential("TkVX", 4, "key-two") } }
            assertTrue(seen.isEmpty())
            assertEquals("key-one", d.credentialKey)
        }
    }

    /** A cached answer that [CredentialOps] strips of its blob (the credential moved on) keeps no blob, so it names no key either. */
    @Test
    fun aLateAnswerThatIsNotKeptEmitsNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            val change = async(Dispatchers.IO) { runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) } }
            answerVersion(d, v, 3)
            val get = v.open(nextDeposit().second)
            d.handle(v.seal(get.type, """{"utks":[${utkJson("00112233445566d7", KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
            (1..3).map { v.open(nextDeposit().second) }
            val e = change.await().exceptionOrNull() as ChangeUnansweredException
            d.keepCredential("TkVXNQ==", 5, "key-five")
            val seen = collectKeyChanges(d)
            val again = async(Dispatchers.IO) { api.changeResend(e.kept) }
            val r = v.open(nextDeposit().second)
            d.handle(v.seal(r.type, """{"credential":"TkVXNA==","version":4,"key":"key-four","utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            api.changeSettle(e.kept, again.await()!!)
            assertEquals("TkVXNQ==", d.credentialBlob())
            assertEquals("key-five", d.credentialKey)
            assertTrue("nothing emitted: ${seen.toList()}", seen.isEmpty())
        }
    }

    private suspend fun CoroutineScope.rotateAndWatchKeys(answerKey: String): List<String?> {
        val (d, v) = pairedDevice(this)
        val api = VaultApi(d)
        d.keepCredential("U0VWRU4=", 7, "a2V5LW9uZQ==")
        val seen = collectKeyChanges(d)
        val rotate = async(Dispatchers.IO) { runCatching { api.credentialRotate("password one") } }
        var r = v.open(nextDeposit().second)
        while (r.type != "credential.rotate") {
            val body = if (r.type == "credential.version") {
                """{"exists":true,"version":7,"key":"a2V5LW9uZQ=="}"""
            } else {
                assertEquals("credential.utk.get", r.type)
                """{"utks":[${utkJson("00112233445569d1", KemPrivateKey.generate())}]}"""
            }
            d.handle(v.seal(r.type, body, re = r.id, status = Inner.STATUS_OK))
            r = v.open(nextDeposit().second)
        }
        d.handle(v.seal(r.type, """{"credential":"VFdP","version":8,$answerKey"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
        answer(d, v, "credential.ack", "{}")
        assertTrue(rotate.await().isSuccess)
        return seen.toList()
    }

    /** A rotation's answer names the new key: emitted. */
    @Test
    fun aRotateAnswerEmitsItsKey() = runBlocking<Unit> {
        withTimeout(30_000) { assertEquals(listOf<String?>("a2V5LXRocmVl"), rotateAndWatchKeys(""""key":"a2V5LXRocmVl",""")) }
    }

    /** One that names none replaced the credential all the same: "key unknown" (null), never silence. */
    @Test
    fun aRotateAnswerWithoutAKeySaysTheKeyIsUnknown() = runBlocking<Unit> {
        withTimeout(30_000) { assertEquals(listOf<String?>(null), rotateAndWatchKeys("")) }
    }

    /** A reset's answer without a `key` (it replaces the key) says so as well. */
    @Test
    fun aResetAnswerWithoutAKeySaysTheKeyIsUnknownToo() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3, "key-one")
            val seen = collectKeyChanges(d)
            val reset = async(Dispatchers.IO) { runCatching { api.credentialResetHolder("975310", "old password", "new password!") } }
            answerVersion(d, v, 3, key = "key-one")
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569d9", KemPrivateKey.generate())}]}""")
            val req = v.open(nextDeposit().second)
            assertEquals("credential.reset", req.type)
            d.handle(v.seal(req.type, """{"credential":"TkVX","version":1,"utks":[]}""", re = req.id, status = Inner.STATUS_OK))
            answer(d, v, "credential.ack", "{}")
            assertTrue(reset.await().isSuccess)
            assertEquals(listOf<String?>(null), seen.toList())
        }
    }

    /**
     * The same version under another credential key (a reset starts again at 1) is not the held blob: fetched, and the
     * key the vault named is kept with it. Also for a change's check (0.47.0), where it only adds a refresh.
     */
    @Test
    fun theSameVersionUnderAnotherKeyIsFetched() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("T0xE", 1, "a2V5LW9uZQ==")
            val markers = mutableListOf<ChangeMarker>()
            val change = async(Dispatchers.IO) {
                runCatching { api.credentialChangePassword("old password", "new password!", "975310") { markers += it } }
            }
            answer(d, v, "credential.version", """{"exists":true,"version":1,"key":"a2V5LXR3bw=="}""")
            answer(d, v, "credential.get", """{"credential":"TkVX","version":1}""")
            answer(d, v, "credential.ack", "{}")
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569d1", KemPrivateKey.generate())}]}""")
            assertEquals("the key the vault named, kept after the fetch", "a2V5LXR3bw==", d.credentialKey)
            val sends = (1..3).map { v.open(nextDeposit().second) }
            assertEquals(ChangeTypes.PASSWORD_CHANGE, sends[0].type)
            assertEquals("TkVX", blobOf(sends[0]))
            assertEquals(1L, markers.single().sentVersion)
            assertTrue(change.await().exceptionOrNull() is ChangeUnansweredException)
        }
    }

    /** A held blob whose key is not known: the version alone decides, as before; nothing fetched when it matches. */
    @Test
    fun anUnknownHeldKeyLeavesTheVersionToDecide() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            d.keepCredential("U0VWRU4=", 7)
            assertNull(d.credentialKey)
            val rotate = async(Dispatchers.IO) { runCatching { api.credentialRotate("password one", alarmOpen = true) } }
            answer(d, v, "credential.version", """{"exists":true,"version":7,"key":"a2V5LXR3bw==",$alarmJson}""")
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569e1", KemPrivateKey.generate())}]}""")
            val r = v.open(nextDeposit().second)
            assertEquals("credential.rotate", r.type)
            assertEquals("the held blob, nothing fetched", "U0VWRU4=", blobOf(r))
            d.handle(v.seal(r.type, """{"credential":"RUlHSFQ=","version":8,"key":"a2V5LXRocmVl","utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            answer(d, v, "credential.ack", "{}")
            assertTrue(rotate.await().isSuccess)
            assertEquals("a2V5LXRocmVl", d.credentialKey)
        }
    }

    /** (0.47.0) No credential on this phone: a change is refused before anything is asked or sent. */
    @Test
    fun noCredentialRefusesAChangeBeforeAnything() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this)
            val api = VaultApi(d) { true }
            var marked = false
            val e = runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) { marked = true } }.exceptionOrNull()
            assertTrue("$e", e is VaultStateException && e.message!!.contains("no credential"))
            assertFalse(marked)
            assertNull("nothing asked, nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** `stale_credential` to the rotation: the blob fetched and the rotation retried once with it. */
    @Test
    fun aStaleRotationIsRetriedOnceWithTheFetchedBlob() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            d.keepCredential("U0VWRU4=", 7)
            val rotate = async(Dispatchers.IO) { runCatching { api.credentialRotate("password one") } }
            val utks = listOf("00112233445569f1", "00112233445569f2").joinToString(",") { utkJson(it, KemPrivateKey.generate()) }
            answer(d, v, "credential.utk.get", """{"utks":[$utks]}""")
            val first = v.open(nextDeposit().second)
            d.handle(v.error(first.id, first.type, "stale_credential"))
            answer(d, v, "credential.get", """{"credential":"RUlHSFQ=","version":8}""")
            answer(d, v, "credential.ack", "{}")
            val second = v.open(nextDeposit().second)
            assertEquals("credential.rotate", second.type)
            assertEquals("RUlHSFQ=", blobOf(second))
            d.handle(v.seal(second.type, """{"credential":"TklORQ==","version":9,"key":"a2V5LXRocmVl","utks":[]}""", re = second.id, status = Inner.STATUS_OK))
            answer(d, v, "credential.ack", "{}")
            assertTrue(rotate.await().isSuccess)
            assertEquals(9L, d.credentialVersion)
        }
    }

    /**
     * A fetch that fails is never what the member is told, and nothing is retried with it. Before the rotation (an alarm
     * open): the vault has no blob for the holder (`not_found`), so the rotation goes with the held blob; its
     * `rotation_required` gets the check again, the fetch is refused again (`credential_frozen`), and the rotation's own
     * refusal is thrown, with no second rotation.
     */
    @Test
    fun aFailedFetchLeavesTheRotationsOwnAnswer() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            d.keepCredential("U0VWRU4=", 7, "a2V5LW9uZQ==")
            val rotate = async(Dispatchers.IO) { runCatching { api.credentialRotate("password one", alarmOpen = true) } }
            answer(d, v, "credential.version", """{"exists":true,"version":1,"key":"a2V5LXR3bw==",$alarmJson}""")
            val get = v.open(nextDeposit().second)
            assertEquals("credential.get", get.type)
            d.handle(v.error(get.id, get.type, "not_found"))
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569a7", KemPrivateKey.generate())}]}""")
            val r = v.open(nextDeposit().second)
            assertEquals("credential.rotate", r.type)
            assertEquals("U0VWRU4=", blobOf(r))
            d.handle(v.error(r.id, r.type, "rotation_required"))
            answer(d, v, "credential.version", """{"exists":true,"version":1,"key":"a2V5LXR3bw==",$alarmJson}""")
            val get2 = v.open(nextDeposit().second)
            assertEquals("credential.get", get2.type)
            d.handle(v.error(get2.id, get2.type, "credential_frozen"))
            val e = rotate.await().exceptionOrNull() as VaultOpException
            assertEquals("credential.rotate", e.type)
            assertEquals("rotation_required", e.code)
            assertNull("no retry", deposits.poll(500, TimeUnit.MILLISECONDS))
            assertEquals(7L, d.credentialVersion)
        }
    }

    /** A refusal that is not about the blob (`bad_password`) is thrown at once: no check, no fetch, no retry. */
    @Test
    fun aBadPasswordRotationIsNotRetried() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            d.keepCredential("U0VWRU4=", 7)
            val rotate = async(Dispatchers.IO) { runCatching { api.credentialRotate("wrong password") } }
            answer(d, v, "credential.utk.get", """{"utks":[${utkJson("00112233445569a8", KemPrivateKey.generate())}]}""")
            val r = v.open(nextDeposit().second)
            d.handle(v.error(r.id, r.type, "bad_password"))
            assertEquals("bad_password", (rotate.await().exceptionOrNull() as VaultOpException).code)
            assertNull(deposits.poll(500, TimeUnit.MILLISECONDS))
        }
    }

    /**
     * The held key survives operations that do not replace it (an owner check, a change's settle), and is not known
     * after a fetch whose version is not the one the vault named.
     */
    @Test
    fun theHeldKeyFollowsWhatTheAnswersSay() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("VEhSRUU=", 3, "a2V5LW9uZQ==")
            // An owner check: a new blob, the same key.
            val check = async(Dispatchers.IO) { runCatching { api.ownerCheck("975310", "password one") } }
            val utks = (1..2).joinToString(",") { utkJson("0011223344556ab$it", KemPrivateKey.generate()) }
            answer(d, v, "credential.utk.get", """{"utks":[$utks]}""")
            answer(d, v, VaultApi.TYPE_OWNER_CHECK, """{"credential":"Rk9VUg==","version":4,"utks":[]}""")
            answer(d, v, "credential.ack", "{}")
            assertTrue(check.await().isSuccess)
            assertEquals(4L, d.credentialVersion)
            assertEquals("a2V5LW9uZQ==", d.credentialKey)
            // A change's settle (its answer): the same key.
            val change = async(Dispatchers.IO) { runCatching { api.pinChange("975310", "135792", "password one", ByteArray(32) { 7 }) } }
            answer(d, v, "credential.version", """{"exists":true,"version":4,"key":"a2V5LW9uZQ=="}""")
            val pc = v.open(nextDeposit().second)
            assertEquals(ChangeTypes.PIN_CHANGE, pc.type)
            d.handle(v.seal(pc.type, """{"credential":"RklWRQ==","version":5,"utks":[],"epoch_advanced":true}""", re = pc.id, status = Inner.STATUS_OK))
            answer(d, v, "credential.ack", "{}")
            assertTrue(change.await().isSuccess)
            assertEquals(5L, d.credentialVersion)
            assertEquals("a2V5LW9uZQ==", d.credentialKey)
            // A fetch whose version is not the vault's: the key is not known, and nothing is sent.
            val second = async(Dispatchers.IO) {
                runCatching { api.credentialChangePassword("old password", "new password!", "975310") }
            }
            answer(d, v, "credential.version", """{"exists":true,"version":7,"key":"a2V5LXR3bw=="}""")
            answer(d, v, "credential.get", """{"credential":"U0lY","version":6}""")
            answer(d, v, "credential.ack", "{}")
            assertTrue(second.await().exceptionOrNull() is CredentialUnsettledException)
            assertEquals(6L, d.credentialVersion)
            assertNull(d.credentialKey)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** Whether the relay saw [msgId] acked within a few seconds (other acks may come first). */
    private fun ackedSoon(msgId: String): Boolean {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < until) {
            if (acked.poll(100, TimeUnit.MILLISECONDS) == msgId) return true
        }
        return false
    }

    /** Takes the device's next request, checks its [type], and queues the vault's answer in the device's own mailbox. */
    private fun answerByMailbox(v: FakeVault, type: String, body: String): Inner {
        val req = v.open(nextDeposit().second)
        assertEquals(type, req.type)
        queued.add(v.seal(type, body, re = req.id, status = Inner.STATUS_OK))
        return req
    }

    /**
     * The unlock's owner check on a phone whose notification service closed the relay while the vault was locked: with the
     * collection stopped, the answer waits in the mailbox unread and the request ends with "no response" after its
     * retries (the 90 s on a phone). Started for the window before the app opens, with the events held back, the same
     * request is answered at once. A message from the vault meanwhile is not handed on, not acked and not seen: it stays
     * on the relay and is handled in full when the relay delivers it again after the open.
     */
    @Test
    fun requestsBeforeTheOpenAreAnsweredWhileTheEventsAreHeld() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(800))
            val api = VaultApi(d)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            serveMailbox = true
            d.start(scope)
            d.stop() // the relay paused while locked
            val status = """{"vault_id":"${v.vaultId}","state_seq":5,"owner_check":{"state":"due","failures":0,"hold":false}}"""
            val stalled = async(Dispatchers.IO) { runCatching { api.status() } }
            answerByMailbox(v, "vault.status", status)
            assertTrue(stalled.await().exceptionOrNull() is VaultStateException)
            // Its two resends (same id) are not the next request; its answer is still in the mailbox, drained below.
            deposits.clear()

            // The window: events held, the collection started.
            d.holdEvents()
            assertTrue(d.holdingEvents)
            val message = v.seal("message.new", """{"connection_id":"c1","message_id":"m9","direction":"in","text":"held","sent_at":"x"}""")
            queued.add(message)
            d.start(scope)
            val read = async(Dispatchers.IO) { api.status() }
            answerByMailbox(v, "vault.status", status)
            assertEquals("due", read.await().ownerCheck!!.state)
            // Nothing of the vault's events reached the app meanwhile, and the message was not acked.
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { d.awaitEvent("message.new", java.time.Duration.ofMillis(500)) }
            }
            assertFalse(acked.contains(message.msgId))
            // The app opened: nothing was kept in memory for it.
            assertEquals(emptyList<VaultMessage>(), d.endHold(deliver = true))
            assertFalse(d.holdingEvents)
            assertEquals(1, d.leftOnRelay)
            // The relay delivers it again (after its visibility timeout): handled now, and acked.
            queued.add(message)
            assertEquals("held", VaultJson.str(d.awaitEvent("message.new", java.time.Duration.ofSeconds(5)).body, "text"))
            assertTrue(ackedSoon(message.msgId))
            d.stop()
            serveMailbox = false
            scope.cancel()
        }
    }

    /**
     * Release R's cancel: the owner check (UTKs, the check, its ack) answered over the collection the window started; the
     * phone stayed locked (a lock came meanwhile). The held state event goes back to the caller and to nobody else; the
     * feed item stayed on the relay and arrives, in full, at the next delivery (the phone's next open).
     */
    @Test
    fun anOwnerCheckInTheWindowIsAnsweredAndAPhoneThatStaysLockedLosesNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val api = VaultApi(d)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            d.keepCredential("QkxPQg==", 3)
            serveMailbox = true
            d.holdEvents()
            d.holdEvents() // nested: only the last end decides
            d.start(scope)
            val seen = java.util.Collections.synchronizedList(mutableListOf<VaultMessage>())
            val watcher = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { d.events.collect { seen += it } }
            val feed = v.seal("feed.event", """{"item_id":"f1","kind":"message.received","seq":1}""")
            queued.add(feed)
            queued.add(v.seal("vault.locking", """{"reason":"member"}"""))
            val check = async(Dispatchers.IO) { api.ownerCheck("975310", "password one") }
            val utk = KemPrivateKey.generate()
            answerByMailbox(
                v, "credential.utk.get",
                """{"utks":[{"utk_id":"00112233445566cc","ek":"${Base64s.encodeStd(utk.publicKey.bytes())}","expires_at":"2099-01-01T00:00:00.000Z"}]}""",
            )
            answerByMailbox(
                v, VaultApi.TYPE_OWNER_CHECK,
                """{"credential":"TkVX","version":4,"utks":[],"deadline":"2026-10-21T00:00:00.000Z","interval_seconds":86400,"hold":false}""",
            )
            answerByMailbox(v, "credential.ack", "{}")
            assertEquals("2026-10-21T00:00:00.000Z", check.await().deadline)
            assertEquals(4L, d.credentialVersion)
            assertEquals(emptyList<VaultMessage>(), d.endHold(deliver = false)) // the inner end: still held
            assertTrue(d.holdingEvents)
            val back = d.endHold(deliver = false)
            assertEquals(listOf("vault.locking"), back.map { it.type })
            assertFalse(d.holdingEvents)
            assertFalse(acked.contains(feed.msgId))
            assertEquals(emptyList<VaultMessage>(), seen.toList())
            // The relay delivers the feed item again: handed on and acked like any event.
            queued.add(feed)
            assertEquals("f1", VaultJson.str(d.awaitEvent("feed.event", java.time.Duration.ofSeconds(5)).body, "item_id"))
            assertTrue(ackedSoon(feed.msgId))
            watcher.cancel()
            d.stop()
            serveMailbox = false
            scope.cancel()
        }
    }

    /**
     * The hold keeps at most the events flow's buffer of state events, and never evicts one: beyond it they too stay on the
     * relay (redelivered later), and every event that is not a state event stays there from the first.
     */
    @Test
    fun aHoldNeverEvictsAStateEvent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            d.holdEvents()
            val kept = (1..256).map { i -> v.seal("vault.held", """{"deadline":"2026-10-21T00:00:00.000Z","n":$i}""") }
            kept.forEach { d.handle(it) }
            assertThrows(LeaveUnacked::class.java) { runBlocking { d.handle(v.seal("device.unlinked", """{"reason":"replaced"}""")) } }
            assertThrows(LeaveUnacked::class.java) { runBlocking { d.handle(v.seal("sync.event", """{"kind":"feed.updated"}""")) } }
            val back = d.endHold(deliver = false)
            assertEquals(256, back.size)
            assertEquals((1..256).map { "$it" }, back.map { VaultJson.long(it.body, "n").toString() })
            assertEquals(2, d.leftOnRelay)
        }
    }

    @Test
    fun deviceStateJsonRoundTrips() {
        val s = DeviceState("app", "phone", "https://relay.vettid.test", vaultId = "v", outbox = mutableListOf(OutboxEntry("i", "t", "u", "m", "tok", "ZW52")))
        val b = stateJson.encodeToString(DeviceState.serializer(), s)
        assertEquals(s, stateJson.decodeFromString(DeviceState.serializer(), b))
        val api = buildJsonObject { put("x", JsonPrimitive(1)) }
        assertEquals("{\"x\":1}", String(VaultJson.bytes(api)))
    }

    /**
     * Before an erase (a wipe, a vault's deletion, a start-over): [VaultDevice.forget] takes the device's lock, so it waits
     * for a send in progress; after it, a request that was waiting for the lock saves nothing (no state file written back
     * after the erase) and sends nothing, and neither does anything collected or flushed later (found while porting to iOS).
     */
    @Test
    fun aForgottenDeviceSavesAndSendsNothingMore() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val before = depositsStarted.get()
            depositGate = java.util.concurrent.CountDownLatch(1)
            val inFlight = async(Dispatchers.IO) { d.send("vault.status") }
            while (depositsStarted.get() == before) kotlinx.coroutines.delay(10)
            val forgetting = async(Dispatchers.IO) { d.forget() }
            kotlinx.coroutines.delay(200)
            assertFalse("the forget waits for the send in progress", forgetting.isCompleted)
            // Waiting for the lock behind the forget: it runs after it.
            val late = async(Dispatchers.IO) { runCatching { d.send("vault.status") } }
            val lateSave = async(Dispatchers.IO) { runCatching { d.markSignerSeen(!d.signerSeen) } }
            kotlinx.coroutines.delay(200)
            depositGate!!.countDown()
            inFlight.await()
            assertEquals("vault.status", v.open(nextDeposit().second).type)
            forgetting.await()
            assertTrue(late.await().exceptionOrNull() is VaultStateException)
            assertTrue("a save after the forget is refused", lateSave.await().exceptionOrNull() is VaultStateException)
            assertNull("nothing saved after the forget", store.load())
            // Nothing collected or flushed later is kept or sent.
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m9","direction":"in","text":"late","sent_at":"x"}"""))
            d.flushOutbox()
            assertTrue(runCatching { d.sendOnce("call.ice") }.exceptionOrNull() is VaultStateException)
            assertNull(store.load())
            assertNull("no deposit after the forget", deposits.poll(300, TimeUnit.MILLISECONDS))
            depositGate = null
        }
    }

    // --- activation on confirmation, the device's responder half (VAULT-MESSAGING 0.87.0–0.88.1 §6.3.1) ---
    //
    // The fake vault stays on its old epoch after a rekey, as a release-29 vault keeps its pending epoch until `hs.confirm`
    // arrives; the device's deposits are opened with the rekey's epoch. Mirrors vettid-ios #238 `ConfirmTests`,
    // vettid-vault `client/reconfirm_test.go` and, where it applies to a device, `vault/r29_device_test.go`.

    private class Rekeyed(
        val d: VaultDevice,
        val v: FakeVault,
        val old: com.vettid.core.crypto.session.Epoch,
        val new: com.vettid.core.crypto.session.Epoch,
        val store: DeviceStateStore,
        val secrets: DeviceSecrets,
    )

    /** The phone's clock (moved by [clockAheadMs]); the vault's messages are stamped by it, as a vault in step. */
    private fun deviceNow(): Instant = Instant.now(phoneClock)

    private fun ahead(d: java.time.Duration) {
        clockAheadMs += d.toMillis()
    }

    /** [d] passes, on the phone's wall clock and its monotonic one. */
    private fun passes(d: java.time.Duration) {
        ahead(d)
        elapsed += d.toMillis()
    }

    private fun message(text: String = "hi", at: Instant = deviceNow()) = Inner(
        id = Ulid.new(), type = "message.new", ts = at,
        body = """{"connection_id":"c1","message_id":"m1","direction":"in","text":"$text","sent_at":"x"}""".toByteArray(),
    )

    /** The vault's rekey of [d] under its epoch [under] (the vault's current one by default), stamped by the phone's clock. */
    private fun FakeVault.rekeyInit(
        d: VaultDevice,
        under: com.vettid.core.crypto.session.Epoch = keyring.current()!!,
        at: Instant = deviceNow(),
        relay: com.vettid.core.crypto.session.RelayAddr = principal().relay,
    ) = Initiator.create(
        InitiatorConfig(
            purpose = Purpose.REKEY, ctx = "", identity = ik, staticKem = kem.publicKey, relay = relay,
            responderIk = d.identityKey, responderEk = null, responderRelayKey = d.relayAddr.pk(), current = under,
            policy = Policy.VAULT_TO_DEVICE, now = at,
        ),
    )

    /**
     * The next deposit of [type] the device made under [epoch] (the vault's side of it), skipping the others (a token
     * renewal, a deposit under another epoch); null when none comes within [ms].
     */
    private fun depositOf(epoch: com.vettid.core.crypto.session.Epoch, type: String, ms: Long = 10_000): Inner? {
        val until = System.currentTimeMillis() + ms
        while (true) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) return null
            val raw = deposits.poll(left, TimeUnit.MILLISECONDS)?.second ?: return null
            val inner = runCatching { epoch.open(Envelope.parse(raw)) }.getOrNull()
            if (inner?.type == type) return inner
        }
    }

    private fun take(epoch: com.vettid.core.crypto.session.Epoch, type: String): Inner = depositOf(epoch, type) ?: error("no $type")

    private fun noConfirm(epoch: com.vettid.core.crypto.session.Epoch, ms: Long = 500) =
        assertNull("no hs.confirm", depositOf(epoch, "hs.confirm", ms))

    /** A paired device that answered the vault's rekey and got its `hs.fin`; the confirmation and `device.features` are taken. */
    private suspend fun rekeyed(
        scope: CoroutineScope,
        store: DeviceStateStore = InMemoryDeviceStateStore(),
        secrets: DeviceSecrets = DeviceSecrets.generate(),
    ): Rekeyed {
        val (d, v) = pairedDevice(scope, store, secrets)
        val old = v.keyring.current()!!
        val ini = v.rekeyInit(d)
        d.handle(v.msg(ini.envelope()))
        val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
        assertEquals("hs.resp carries the list too", listOf("approval_document", "hs_confirm"), res.inner.features)
        d.handle(v.msg(res.fin))
        expectConfirm(res.epoch)
        return Rekeyed(d, v, old, res.epoch, store, secrets)
    }

    // --- the vault's identity rotation (§3.4, §3.4.1 S8 and "A device or agent and its vault's links") ---

    /** One of the vault's identities: its `ik` and KEM key. */
    private class VaultKeys(val ik: Ed25519PrivateKey = Ed25519PrivateKey.generate(), val kem: KemPrivateKey = KemPrivateKey.generate())

    private fun link(from: VaultKeys, to: VaultKeys) = Rotation.create(from.ik, to.ik, to.kem.publicKey)

    /** The vault's rekey as [keys], with [links] in `rotations`, under its current epoch. */
    private fun FakeVault.rekeyAs(
        d: VaultDevice,
        keys: VaultKeys,
        links: List<Rotation>,
        kem: KemPrivateKey = keys.kem,
        under: com.vettid.core.crypto.session.Epoch = keyring.current()!!,
        at: Instant = deviceNow(),
        relay: com.vettid.core.crypto.session.RelayAddr = principal().relay,
    ) = Initiator.create(
        InitiatorConfig(
            purpose = Purpose.REKEY, ctx = "", identity = keys.ik, staticKem = kem.publicKey, relay = relay,
            responderIk = d.identityKey, responderEk = null, responderRelayKey = d.relayAddr.pk(), current = under,
            policy = Policy.VAULT_TO_DEVICE, now = at, rotations = links,
        ),
    )

    private fun FakeVault.rotateNotice(links: List<Rotation>, withLinks: Boolean = true, at: Instant = deviceNow()): RelayMessage {
        val body = JsonBuilder().raw("rotation", links.last().marshal())
            .apply { if (withLinks) raw("rotations", JsonBuilder.array(links.map { it.marshal() })) }.build()
        val inner = Inner(id = Ulid.new(), type = "identity.rotate", ts = at, body = body.toByteArray())
        return msg(keyring.current()!!.seal(inner))
    }

    /** The device answers [ini] and takes its `hs.fin`: the session is renewed. */
    private suspend fun renews(d: VaultDevice, v: FakeVault, ini: Initiator) {
        d.handle(v.msg(ini.envelope()))
        val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
        d.handle(v.msg(res.fin))
        assertArrayEquals("renewed", res.epoch.id, d.currentEpochId)
        expectConfirm(res.epoch)
        v.keyring.activate(res.epoch, deviceNow())
    }

    private suspend fun refuses(what: String, d: VaultDevice, v: FakeVault, ini: Initiator, ik: ByteArray) {
        val epoch = d.currentEpochId
        d.handle(v.msg(ini.envelope()))
        assertNull(what, deposits.poll(300, TimeUnit.MILLISECONDS))
        assertArrayEquals(what, ik, d.vaultIdentityKey())
        assertArrayEquals(what, epoch, d.currentEpochId)
    }

    /** The `identity.rotate` was lost: the rekey's links bring the new keys, and the session is renewed, twice. */
    @Test
    fun aRekeyWithTheVaultsLinksIsAnsweredAndFollowed() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val (k0, k1, k2) = listOf(VaultKeys(v.ik, v.kem), VaultKeys(), VaultKeys())
            renews(d, v, v.rekeyAs(d, k1, listOf(link(k0, k1))))
            assertArrayEquals(k1.ik.publicKey, d.vaultIdentityKey())
            // Two rotations later in one: the first link was followed before.
            renews(d, v, v.rekeyAs(d, k2, listOf(link(k0, k1), link(k1, k2))))
            assertArrayEquals(k2.ik.publicKey, d.vaultIdentityKey())
            // Every link followed before, and none at all.
            renews(d, v, v.rekeyAs(d, k2, listOf(link(k0, k1), link(k1, k2))))
            renews(d, v, v.rekeyAs(d, k2, emptyList()))
            assertArrayEquals(k2.ik.publicKey, d.vaultIdentityKey())
        }
    }

    /**
     * vettid-vault's `rekey_rotations.json` through the app itself: each case's links and keys in a rekey of a live session.
     * (Its bytes are fixed to another session's keys: `:core:crypto` checks them, `RekeyRotationsVectorsTest`.)
     */
    @Test
    fun theSharedRekeyCasesAreAnsweredOrRefusedAsTheFileSays() = runBlocking<Unit> {
        withTimeout(60_000) {
            val dir = java.io.File("../crypto/src/test/resources/vectors")
            val file = StrictJson.parseObject(java.io.File(dir, "rekey_rotations.json").readBytes())
            val vault = StrictJson.parseObject(java.io.File(dir, "keys.json").readBytes()).obj("vault")
            fun seeded(hex: String) = com.vettid.core.crypto.Bytes.unhex(hex)
            val k0 = VaultKeys(
                Ed25519PrivateKey.fromSeed(seeded(vault.string("ik_seed_hex"))), KemPrivateKey.fromSeed(seeded(vault.string("kem_seed_hex"))),
            )
            // The file's key i: its ik seed is 31 x 0xe0 and i, its KEM seed 31 x 0xe1 and i.
            fun seed(b: Int, i: Int) = ByteArray(31) { b.toByte() } + i.toByte()
            val all = listOf(k0) +
                (1..4).map { VaultKeys(Ed25519PrivateKey.fromSeed(seed(0xe0, it)), KemPrivateKey.fromSeed(seed(0xe1, it))) }
            val cases = file.array("cases").map { it.asObject() }.filter { it.string("name").startsWith("init_") }
            assertEquals(9, cases.size)
            for (c in cases) {
                val name = c.string("name")
                fun links(k: String) = c.optArray(k)?.map { Rotation.parse(it.asObject()) }.orEmpty()
                val (d, v) = pairedDevice(this, v = FakeVault(k0.ik, k0.kem))
                val known = links("responder_known")
                if (known.isNotEmpty()) d.handle(v.rotateNotice(known))
                val stored = Base64s.decodeStd(c.string("responder_stored_vault_ik_b64"))
                assertArrayEquals(name, stored, d.vaultIdentityKey())
                val from = StrictJson.parseObject(c.string("hs_init_body").toByteArray()).obj("from")
                val keys = all.single { Base64s.encodeStd(it.ik.publicKey) == from.string("ik") }
                val kem = all.single { Base64s.encodeStd(it.kem.publicKey.bytes()) == from.string("kem") }.kem
                val ini = v.rekeyAs(d, keys, links("init_rotations"), kem)
                if (c.bool("valid")) {
                    renews(d, v, ini)
                    assertArrayEquals(name, Base64s.decodeStd(c.string("final_ik_b64")), d.vaultIdentityKey())
                } else {
                    refuses(name, d, v, ini, stored)
                }
            }
        }
    }

    /** The ordinary order: `identity.rotate` first (as release 28 sent it, and with `rotations`), then the rekey with the same links. */
    @Test
    fun aRekeyAfterTheRotationsNoticeIsAnswered() = runBlocking<Unit> {
        withTimeout(30_000) {
            for (withLinks in listOf(false, true)) {
                val (d, v) = pairedDevice(this)
                val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
                d.handle(v.rotateNotice(listOf(link(k0, k1)), withLinks))
                assertArrayEquals(k1.ik.publicKey, d.vaultIdentityKey())
                d.handle(v.rotateNotice(listOf(link(k0, k1)), withLinks)) // again: nothing changes
                renews(d, v, v.rekeyAs(d, k1, listOf(link(k0, k1))))
                assertArrayEquals(k1.ik.publicKey, d.vaultIdentityKey())
            }
        }
    }

    /** An `identity.rotate` lost before another: the second carries both links. */
    @Test
    fun aNoticeCarriesTheLinksOfALostOne() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val (k0, k1, k2) = listOf(VaultKeys(v.ik, v.kem), VaultKeys(), VaultKeys())
            d.handle(v.rotateNotice(listOf(link(k1, k2)))) // a gap: refused
            assertArrayEquals(v.ik.publicKey, d.vaultIdentityKey())
            val body = JsonBuilder().raw("rotation", link(k0, k1).marshal())
                .raw("rotations", JsonBuilder.array(listOf(link(k0, k1), link(k1, k2)).map { it.marshal() })).build()
            d.handle(v.seal("identity.rotate", body)) // `rotation` is not the last of them
            assertArrayEquals(v.ik.publicKey, d.vaultIdentityKey())
            d.handle(v.rotateNotice(listOf(link(k0, k1), link(k1, k2))))
            assertArrayEquals(k2.ik.publicKey, d.vaultIdentityKey())
        }
    }

    /** Links that do not lead from the followed key to the rekey's: refused, not answered, and no key moves. */
    @Test
    fun aRekeyWhoseLinksDoNotVerifyMovesNoKey() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val (k0, k1, k2) = listOf(VaultKeys(v.ik, v.kem), VaultKeys(), VaultKeys())
            val other = VaultKeys()
            val old = k0.ik.publicKey
            refuses("no links", d, v, v.rekeyAs(d, k1, emptyList()), old)
            refuses("another start", d, v, v.rekeyAs(d, k1, listOf(link(other, k1))), old)
            refuses("a gap", d, v, v.rekeyAs(d, k2, listOf(link(k0, k1), link(other, k2))), old)
            refuses("another end", d, v, v.rekeyAs(d, k2, listOf(link(k0, k1))), old)
            refuses("another kem", d, v, v.rekeyAs(d, k1, listOf(link(k0, k1)), kem = other.kem), old)
            val l = link(k0, k1)
            val forged = Rotation.parse(StrictJson.parseObject(l.marshal().replace(Base64s.encodeStd(k1.kem.publicKey.bytes()), Base64s.encodeStd(other.kem.publicKey.bytes())).toByteArray()))
            refuses("a changed link", d, v, v.rekeyAs(d, k1, listOf(forged), kem = other.kem), old)
            // And the honest one still goes.
            renews(d, v, v.rekeyAs(d, k1, listOf(l)))
            // Every link followed before: the KEM key must still be the one held.
            refuses("another kem, all followed", d, v, v.rekeyAs(d, k1, listOf(l), kem = other.kem), k1.ik.publicKey)
            // The key it left does not come back, with its links or without.
            refuses("the old key", d, v, v.rekeyAs(d, k0, emptyList()), k1.ik.publicKey)
            refuses("a second successor", d, v, v.rekeyAs(d, k2, listOf(link(k0, k2))), k1.ik.publicKey)
            // Also not by a new link, after a restart: the record of the keys left is stored.
            val again = VaultDevice.load(config(store), secrets)!!
            val next = link(k1, k2)
            again.handle(v.rotateNotice(listOf(l, next)))
            assertArrayEquals(k2.ik.publicKey, again.vaultIdentityKey())
            refuses("back by a new link", again, v, v.rekeyAs(again, k0, listOf(l, next, link(k2, k0))), k2.ik.publicKey)
            again.handle(v.rotateNotice(listOf(link(k2, k0))))
            assertArrayEquals("nor by a notice", k2.ik.publicKey, again.vaultIdentityKey())
            refuses("links that end at a key left", again, v, v.rekeyAs(again, k2, listOf(l), kem = k1.kem), k2.ik.publicKey)
            assertEquals("the KEM key moves too", Base64s.encodeStd(k2.kem.publicKey.bytes()), savedState(store).vault!!.kem)
            // There and back in one message. (Its links stay seen, so this device is its own.)
            val (d2, v2) = pairedDevice(this)
            val first = VaultKeys(v2.ik, v2.kem)
            refuses("back again", d2, v2, v2.rekeyAs(d2, first, listOf(link(first, k1), link(k1, first))), v2.ik.publicKey)
        }
    }

    /**
     * An answer given under the old `ik` ends when the vault's `ik` moves, by a notice or by a rekey's links, also when the
     * device restarts in between: an old copy of the vault cannot finish it.
     */
    @Test
    fun anAnswerUnderTheOldKeyEndsWhenTheVaultsKeyMoves() = runBlocking<Unit> {
        withTimeout(60_000) {
            for (byRekey in listOf(false, true)) for (restart in listOf(false, true)) {
                val what = "byRekey=$byRekey restart=$restart"
                val store = InMemoryDeviceStateStore()
                val secrets = DeviceSecrets.generate()
                var (d, v) = pairedDevice(this, store, secrets)
                val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
                val copy = v.rekeyAs(d, k0, emptyList())
                d.handle(v.msg(copy.envelope()))
                val res = copy.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
                val epoch = d.currentEpochId
                val honest = v.rekeyAs(d, k1, listOf(link(k0, k1)))
                d.handle(if (byRekey) v.msg(honest.envelope()) else v.rotateNotice(listOf(link(k0, k1))))
                assertArrayEquals(what, k1.ik.publicKey, d.vaultIdentityKey())
                if (restart) d = VaultDevice.load(config(store), secrets)!!
                assertArrayEquals(what, k1.ik.publicKey, d.vaultIdentityKey())
                d.handle(v.msg(res.fin))
                assertArrayEquals("$what: the copy's hs.fin", epoch, d.currentEpochId)
                if (byRekey) {
                    // The answer whose hs.init made the change stays, and is finished.
                    val own = honest.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
                    d.handle(v.msg(own.fin))
                    assertArrayEquals(what, own.epoch.id, d.currentEpochId)
                    expectConfirm(own.epoch)
                }
            }
        }
    }

    /** A state an earlier version wrote: the vault's `ik` had moved, and an answer pinned to the one before it was kept. */
    @Test
    fun anAnswerKeptUnderAnOldKeyByAnEarlierVersionEndsAtLoad() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val copy = v.rekeyAs(d, VaultKeys(v.ik, v.kem), emptyList())
            d.handle(v.msg(copy.envelope()))
            val res = copy.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            val saved = savedState(store)
            assertEquals(1, saved.vault!!.awaiting.size)
            saved.vault!!.ik = Base64s.encodeStd(VaultKeys().ik.publicKey)
            store.save(stateJson.encodeToString(DeviceState.serializer(), saved).toByteArray())
            val again = VaultDevice.load(config(store), secrets)!!
            val epoch = again.currentEpochId
            again.handle(v.msg(res.fin))
            assertArrayEquals(epoch, again.currentEpochId)
        }
    }

    /** An answer under the old `ik` that never reached the relay is not sent once the vault's key moved, nor after a restart. */
    @Test
    fun anUnsentAnswerUnderTheOldKeyIsNeverSent() = runBlocking<Unit> {
        withTimeout(60_000) {
            for (restart in listOf(false, true)) {
                val store = InMemoryDeviceStateStore()
                val secrets = DeviceSecrets.generate()
                var (d, v) = pairedDevice(this, store, secrets)
                val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
                val old = v.rekeyAs(d, k0, emptyList()).envelope()
                refuseDeposits = "unavailable"
                refuseStatus = 503
                runCatching { d.handle(v.msg(old)) }
                refuseDeposits = null
                refuseStatus = 403
                assertEquals(1, savedState(store).vault!!.awaiting.size)
                d.handle(v.rotateNotice(listOf(link(k0, k1))))
                assertEquals("ended in the same write", 0, savedState(store).vault!!.awaiting.size)
                if (restart) d = VaultDevice.load(config(store), secrets)!!
                d.tickConfirm()
                d.handle(v.msg(old)) // deposited again by the vault
                noHandshakeAnswer(v.keyring.current()!!)
                renews(d, v, v.rekeyAs(d, k1, listOf(link(k0, k1))))
            }
        }
    }

    /** A save that fails at the answer: nothing goes out, and the `hs.init`, delivered again, is answered with the new keys. */
    @Test
    fun aRekeyWithLinksWhoseSaveFailedIsAnsweredAtItsRedelivery() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            val ini = v.rekeyAs(d, k1, listOf(link(k0, k1)))
            store.fail = true
            assertTrue(runCatching { d.handle(v.msg(ini.envelope())) }.isFailure)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            store.fail = false
            renews(d, v, ini)
            assertArrayEquals(k1.ik.publicKey, d.vaultIdentityKey())
        }
    }

    /** The vault fell back to the confirmed epoch and rotated: its rekey under that epoch carries the links and is answered. */
    @Test
    fun aRekeyWithLinksUnderTheConfirmedEpochIsAnswered() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            val (k0, k1) = listOf(VaultKeys(r.v.ik, r.v.kem), VaultKeys())
            val ini = r.v.rekeyAs(r.d, k1, listOf(link(k0, k1)), under = r.old)
            r.d.handle(r.v.msg(ini.envelope()))
            val resp = nextDeposit().second
            take(r.new, "hs.confirm")
            val res = ini.handleResp(resp, r.d.relayAddr.pk(), deviceNow())
            r.d.handle(r.v.msg(res.fin))
            assertArrayEquals(res.epoch.id, r.d.currentEpochId)
            assertArrayEquals(k1.ik.publicKey, r.d.vaultIdentityKey())
        }
    }

    /**
     * §3.4.1 rule C: two new keys for one of the vault's keys. The first stays, the second is refused, whatever message brings
     * it, and the member is told across a restart until they replaced the keys.
     */
    @Test
    fun aSecondSuccessorIsRefusedAndTheMemberTold() = runBlocking<Unit> {
        withTimeout(30_000) {
            for (byRekey in listOf(false, true)) {
                val store = InMemoryDeviceStateStore()
                val secrets = DeviceSecrets.generate()
                val (d, v) = pairedDevice(this, store, secrets)
                val (k0, k1, k2) = listOf(VaultKeys(v.ik, v.kem), VaultKeys(), VaultKeys())
                d.handle(v.rotateNotice(listOf(link(k0, k1))))
                d.handle(v.rotateNotice(listOf(link(k0, k1)))) // a late copy is no conflict
                assertEquals(VaultDevice.VaultKeys.FINE, d.vaultKeys.value)
                if (byRekey) {
                    refuses("second", d, v, v.rekeyAs(d, k2, listOf(link(k0, k2))), k1.ik.publicKey)
                } else {
                    d.handle(v.rotateNotice(listOf(link(k0, k2))))
                }
                assertArrayEquals(k1.ik.publicKey, d.vaultIdentityKey())
                assertEquals(VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
                d.stop()
                val again = VaultDevice.load(config(store), secrets)!!
                assertEquals("after a restart", VaultDevice.VaultKeys.CONFLICT, again.vaultKeys.value)
                // The vault with the first key still renews the session; that alone ends no warning.
                renews(again, v, v.rekeyAs(again, k1, listOf(link(k0, k1))))
                assertEquals(VaultDevice.VaultKeys.CONFLICT, again.vaultKeys.value)
                again.replacementSending()
                val k3 = VaultKeys()
                again.handle(v.rotateNotice(listOf(link(k1, k3))))
                assertEquals(VaultDevice.VaultKeys.FINE, again.vaultKeys.value)
                assertNull(savedState(store).vault!!.conflictMs)
                // The same one again, late, is refused and brings nothing back; another one is said.
                again.stop()
                val third = VaultDevice.load(config(store), secrets)!!
                third.handle(v.rotateNotice(listOf(link(k0, k2))))
                assertArrayEquals(k3.ik.publicKey, third.vaultIdentityKey())
                assertEquals("said before", VaultDevice.VaultKeys.FINE, third.vaultKeys.value)
                third.handle(v.rotateNotice(listOf(link(k0, VaultKeys()))))
                assertEquals("another one", VaultDevice.VaultKeys.CONFLICT, third.vaultKeys.value)
            }
        }
    }

    /** `credential.rotate` with the UTK [utk]: the vault's request as it arrived, and the call. */
    private suspend fun CoroutineScope.rotates(d: VaultDevice, v: FakeVault, utk: String): Pair<Inner, Deferred<Result<Unit>>> {
        val call = async(Dispatchers.IO) { runCatching { VaultApi(d).credentialRotate("password one") } }
        answer(d, v, "credential.utk.get", """{"utks":[${utkJson(utk, KemPrivateKey.generate())}]}""")
        val r = v.open(nextDeposit().second)
        assertEquals("credential.rotate", r.type)
        return r to call
    }

    /**
     * A replacement ends the conflict it was asked for, no other: not one that was never sent or that the vault refused, and
     * not a conflict said while it was out. It ends once this phone follows the replacement's link, not at the `ok`.
     */
    @Test
    fun aReplacementEndsTheConflictItWasAskedFor() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            val conflict = VaultDevice.VaultKeys.CONFLICT
            d.keepCredential("U0VWRU4=", 7)
            d.handle(v.rotateNotice(listOf(link(k0, k1))))
            d.handle(v.rotateNotice(listOf(link(k0, VaultKeys()))))
            fun stands(what: String) {
                assertEquals(what, conflict, d.vaultKeys.value)
                assertNull(what, savedState(store).vault!!.conflictAsked)
            }
            val unsent = async(Dispatchers.IO) { runCatching { VaultApi(d).credentialRotate("password one") } }
            v.open(nextDeposit().second).let { d.handle(v.error(it.id, it.type, "internal")) } // no UTK, so nothing sent
            assertTrue(unsent.await().isFailure)
            stands("never sent")
            rotates(d, v, "00112233445569d1").let { (r, call) ->
                d.handle(v.error(r.id, r.type, "bad_password"))
                assertTrue(call.await().isFailure)
            }
            stands("refused")
            val done = """{"credential":"VFdP","version":8,"key":"a2V5LXRocmVl","utks":[]}"""
            rotates(d, v, "00112233445569d2").let { (r, call) ->
                assertNotNull("stored before it goes out", savedState(store).vault!!.conflictAsked)
                d.handle(v.rotateNotice(listOf(link(k0, VaultKeys()))))
                d.handle(v.seal(r.type, done, re = r.id, status = Inner.STATUS_OK))
                answer(d, v, "credential.ack", "{}")
                assertTrue(call.await().isSuccess)
            }
            val k2 = VaultKeys()
            d.handle(v.rotateNotice(listOf(link(k1, k2))))
            stands("another one said meanwhile")
            rotates(d, v, "00112233445569d3").let { (r, call) ->
                d.handle(v.seal(r.type, done.replace("8", "9"), re = r.id, status = Inner.STATUS_OK))
                v.open(nextDeposit().second).let { d.handle(v.error(it.id, it.type, "internal")) } // its ack
                call.await()
            }
            assertEquals("ok, not followed yet", conflict, d.vaultKeys.value)
            d.handle(v.rotateNotice(listOf(link(k2, VaultKeys()))))
            assertEquals("ok, its ack refused, then followed", VaultDevice.VaultKeys.FINE, d.vaultKeys.value)
            assertNull(savedState(store).vault!!.conflictMs)
        }
    }

    /**
     * With the replacement's answer lost, the conflict ends once this phone follows the vault's next link, after a restart too:
     * not at a link made before the request, and a later refusal takes nothing from the first request.
     */
    @Test
    fun aReplacementWithoutAnAnswerEndsTheConflictAtTheNextLink() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets, timeout = java.time.Duration.ofMillis(300))
            val keys = listOf(VaultKeys(v.ik, v.kem)) + List(3) { VaultKeys() }
            d.keepCredential("U0VWRU4=", 7)
            d.handle(v.rotateNotice(listOf(link(keys[0], keys[1]))))
            val early = v.rotateNotice(listOf(link(keys[1], keys[2])))
            passes(java.time.Duration.ofMinutes(5))
            d.handle(v.rotateNotice(listOf(link(keys[0], VaultKeys()))))
            assertTrue(rotates(d, v, "00112233445569e1").second.await().isFailure)
            val asked = savedState(store).vault!!.conflictAsked
            assertNotNull("no answer", asked)
            passes(java.time.Duration.ofMinutes(5))
            d.replacementRefused(d.replacementSending())
            assertEquals("another request, refused", asked, savedState(store).vault!!.conflictAsked)
            d.replacementSending() // and one more that got no answer
            assertEquals("the first one's time stays", asked, savedState(store).vault!!.conflictAsked)
            d.stop()
            val again = VaultDevice.load(config(store), secrets)!!
            again.handle(early)
            assertArrayEquals(keys[2].ik.publicKey, again.vaultIdentityKey())
            assertEquals("a link of before", VaultDevice.VaultKeys.CONFLICT, again.vaultKeys.value)
            again.handle(v.rotateNotice(listOf(link(keys[2], keys[3]))))
            assertEquals("the vault's new keys followed", VaultDevice.VaultKeys.FINE, again.vaultKeys.value)
            assertNull(savedState(store).vault!!.conflictMs)
        }
    }

    /**
     * This phone had followed the copy's key when the vault's own came: the replacement the vault carries out can't be followed,
     * so its `ok` ends no warning, and a day later the member is told that this phone can't confirm the keys.
     */
    @Test
    fun aReplacementThisPhoneCantFollowKeepsTheWarning() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val (k0, k1, copy) = listOf(VaultKeys(v.ik, v.kem), VaultKeys(), VaultKeys())
            val k2 = VaultKeys()
            d.keepCredential("U0VWRU4=", 7)
            d.handle(v.rotateNotice(listOf(link(k0, copy))))
            d.handle(v.rotateNotice(listOf(link(k0, k1))))
            refuses("a rekey of before", d, v, v.rekeyAs(d, k1, listOf(link(k0, k1))), copy.ik.publicKey)
            passes(java.time.Duration.ofDays(2))
            serveMailbox = true
            assertEquals(0, d.pollOnce())
            serveMailbox = false
            assertTrue("only asked", d.replacementSending())
            assertEquals("nothing replaced yet", VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
            d.replacementRefused(true)
            rotates(d, v, "00112233445569f1").let { (r, call) ->
                d.handle(v.seal(r.type, """{"credential":"VFdP","version":8,"key":"a2V5LXRocmVl","utks":[]}""", re = r.id, status = Inner.STATUS_OK))
                answer(d, v, "credential.ack", "{}")
                assertTrue(call.await().isSuccess)
            }
            d.handle(v.rotateNotice(listOf(link(k0, k1), link(k1, k2))))
            assertArrayEquals(copy.ik.publicKey, d.vaultIdentityKey())
            assertEquals("the day begins anew", VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
            refuses("the vault's rekey", d, v, v.rekeyAs(d, k2, listOf(link(k0, k1), link(k1, k2))), copy.ik.publicKey)
            passes(java.time.Duration.ofDays(2))
            serveMailbox = true
            assertEquals(0, d.pollOnce())
            assertEquals("replacing again can't help", VaultDevice.VaultKeys.UNCONFIRMED, d.vaultKeys.value)
        }
    }

    /** A phone 4 minutes ahead that has heard nothing of the vault since its start: the replacement's link still ends the conflict. */
    @Test
    fun aReplacementFromAPhoneWithItsClockAheadEndsTheConflict() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            d.handle(v.rotateNotice(listOf(link(k0, k1))))
            d.handle(v.rotateNotice(listOf(link(k0, VaultKeys()))))
            d.stop()
            val vaultTime = deviceNow()
            ahead(java.time.Duration.ofMinutes(4))
            val again = VaultDevice.load(config(store), secrets)!!
            again.replacementSending()
            again.handle(v.rotateNotice(listOf(link(k1, VaultKeys())), at = vaultTime))
            assertEquals(VaultDevice.VaultKeys.FINE, again.vaultKeys.value)
        }
    }

    /** A link this phone had seen before the request ends nothing when it is followed after it. */
    @Test
    fun aReplacementIsNotTheLinkSeenBeforeIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val (k0, k1, copy) = listOf(VaultKeys(v.ik, v.kem), VaultKeys(), VaultKeys())
            refuses("the copy's, only seen", d, v, v.rekeyAs(d, VaultKeys(), listOf(link(k0, copy))), k0.ik.publicKey)
            assertEquals(1, savedState(store).vault!!.seenLinks.size)
            d.handle(v.rotateNotice(listOf(link(k0, k1))))
            assertEquals(VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
            d.replacementSending()
            d.handle(v.rotateNotice(listOf(link(k0, copy))))
            assertArrayEquals("followed", copy.ik.publicKey, d.vaultIdentityKey())
            assertEquals(VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
        }
    }

    /** A rekey under the vault's own keys that is refused for something else starts no day. */
    @Test
    fun aRekeyRefusedForAnotherReasonStartsNoDay() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val elsewhere = Ed25519PrivateKey.generate().publicKey
            val relay = com.vettid.core.crypto.session.RelayAddr(v.principal().relay.url, RelayAuth.mailboxId(elsewhere), elsewhere)
            val ini = v.rekeyAs(d, VaultKeys(v.ik, v.kem), emptyList(), relay = relay)
            refuses("another relay key", d, v, ini, v.ik.publicKey)
            assertNull(savedState(store).vault!!.refusedSinceMs)
        }
    }

    /** A replacement the app lock held was never sent: the conflict isn't stored as answered by it. */
    @Test
    fun aReplacementTheLockHeldLeavesNoMark() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            d.keepCredential("U0VWRU4=", 7)
            val k0 = VaultKeys(v.ik, v.kem)
            repeat(2) { d.handle(v.rotateNotice(listOf(link(k0, VaultKeys())))) }
            d.sendGate = VaultDevice.SendGate { it != "credential.rotate" }
            val op = async(Dispatchers.IO) { runCatching { VaultApi(d).credentialRotate("password one") } }
            answerUtkGet(d, v, "00112233445569e1")
            val e = op.await().exceptionOrNull()
            assertTrue("$e", e is VaultStateException && e.heldByLockGate)
            assertNull(savedState(store).vault!!.conflictAsked)
            assertEquals(VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
        }
    }

    /** What this phone can't store about a conflict never fails a replacement that the vault carried out. */
    @Test
    fun aFailedSaveOfTheWarningFailsNoReplacement() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            val k0 = VaultKeys(v.ik, v.kem)
            repeat(2) { d.handle(v.rotateNotice(listOf(link(k0, VaultKeys())))) }
            assertEquals(VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
            store.fail = true
            d.replacementSending()
            d.replacementDone()
            d.replacementRefused(true)
        }
    }

    /** §3.4.1 rule C: a rekey under an epoch the vault left is not answered, but a second successor in it is still seen. */
    @Test
    fun aSecondSuccessorUnderAnOlderEpochIsSeen() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            val old = com.vettid.core.crypto.session.Epoch.import(v.keyring.current()!!.export())
            renews(d, v, v.rekeyAs(d, k1, listOf(link(k0, k1))))
            d.handle(v.seal("test.event", "{}")) // the vault uses the new epoch
            refuses("late", d, v, v.rekeyAs(d, k1, listOf(link(k0, k1)), under = old), k1.ik.publicKey)
            assertEquals(VaultDevice.VaultKeys.FINE, d.vaultKeys.value)
            refuses("a second successor", d, v, v.rekeyAs(d, VaultKeys(), listOf(link(k0, VaultKeys())), under = old), k1.ik.publicKey)
            assertEquals(VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
        }
    }

    /** §6.3.1 rule J: with the vault's token expired the links are followed, and the answer ends with no deposit, now or later. */
    @Test
    fun anAnswerThatCantBeDepositedEndsAtOnce() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            ahead(java.time.Duration.ofMillis(savedState(store).vault!!.tokenExpMs - deviceNow().toEpochMilli() + 1_000))
            val ini = v.rekeyAs(d, k1, listOf(link(k0, k1)))
            d.handle(v.msg(ini.envelope()))
            assertNull("no attempt", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertArrayEquals("the key moved", k1.ik.publicKey, d.vaultIdentityKey())
            assertTrue("ended", savedState(store).vault!!.awaiting.isEmpty())
            d.stop()
            val again = VaultDevice.load(config(store), secrets)!!
            again.handle(v.msg(ini.envelope())) // delivered again
            assertNull("nor later", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertArrayEquals(k1.ik.publicKey, again.vaultIdentityKey())
        }
    }

    /** §6.3.1 rule J by the vault's time: a clock 4 minutes ahead ends no answer while the vault's token is still valid. */
    @Test
    fun aClockAheadEndsNoAnswerBeforeTheTokenRunsOut() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val exp = Instant.ofEpochMilli(savedState(store).vault!!.tokenExpMs)
            ahead(java.time.Duration.between(deviceNow(), exp.plusSeconds(120)))
            d.handle(v.msg(v.rekeyAs(d, VaultKeys(v.ik, v.kem), emptyList(), at = exp.minusSeconds(120)).envelope()))
            nextDeposit()
            assertEquals(1, savedState(store).vault!!.awaiting.size)
        }
    }

    /** §3.4: with links, the rekey's KEM key must be the last link's: another one is refused, and the day starts. */
    @Test
    fun aRekeyWithAnotherKemKeyThanItsLinksStartsTheDay() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            val other = KemPrivateKey.generate()
            refuses("another KEM key", d, v, v.rekeyAs(d, k1, listOf(link(k0, k1)), kem = other), v.ik.publicKey)
            assertNotNull(savedState(store).vault!!.refusedSinceMs)
        }
    }

    /** A rekey the vault sent that can't be read can't be answered either: the day after which the member is told starts. */
    @Test
    fun aRekeyThatCantBeReadStartsTheDay() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            d.handle(v.seal("hs.init", """{"purpose":"rekey","rotations":[{}]}"""))
            assertNotNull(savedState(store).vault!!.refusedSinceMs)
            // One that opens under no session is not the vault's.
            val (d2, v2) = pairedDevice(this, store)
            d2.handle(v2.msg(v.rekeyAs(d, VaultKeys(v.ik, v.kem), emptyList()).envelope()))
            assertNull(savedState(store).vault!!.refusedSinceMs)
        }
    }

    /** A link of a refused rekey is kept as seen: another successor of its old key is then a conflict, the first is still followed. */
    @Test
    fun aLinkOfARefusedRekeyIsRemembered() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val (k0, k1, k2) = listOf(VaultKeys(v.ik, v.kem), VaultKeys(), VaultKeys())
            val first = link(k0, k1)
            refuses("another KEM key", d, v, v.rekeyAs(d, k1, listOf(first), kem = KemPrivateKey.generate()), v.ik.publicKey)
            assertEquals(listOf(first.marshal()), savedState(store).vault!!.seenLinks)
            assertEquals(VaultDevice.VaultKeys.FINE, d.vaultKeys.value)
            refuses("a second successor", d, v, v.rekeyAs(d, k2, listOf(link(k0, k2))), v.ik.publicKey)
            assertEquals(VaultDevice.VaultKeys.CONFLICT, d.vaultKeys.value)
            assertEquals(listOf(first.marshal()), savedState(store).vault!!.seenLinks)
            renews(d, v, v.rekeyAs(d, k1, listOf(first)))
            assertArrayEquals(k1.ik.publicKey, d.vaultIdentityKey())
            assertTrue("followed, so no longer only seen", savedState(store).vault!!.seenLinks.isEmpty())
        }
    }

    /** Rekeys refused for a day for the vault's keys: said once the mailbox was read to its end, and over with a renewed session. */
    @Test
    fun keysThatCantBeConfirmedForADayAreSaid() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val (k0, k1, k2) = listOf(VaultKeys(v.ik, v.kem), VaultKeys(), VaultKeys())
            serveMailbox = true
            suspend fun told() = d.also { elapsed += 400_000 }.pollOnce().let { assertEquals("an empty mailbox", 0, it) }.let { d.vaultKeys.value }
            refuses("a gap", d, v, v.rekeyAs(d, k2, listOf(link(k1, k2))), v.ik.publicKey)
            assertEquals("not yet", VaultDevice.VaultKeys.FINE, told())
            passes(java.time.Duration.ofHours(23))
            refuses("still", d, v, v.rekeyAs(d, k2, listOf(link(k1, k2))), v.ik.publicKey) // the first refusal counts
            ahead(java.time.Duration.ofHours(1))
            assertEquals("only this phone's clock says so", VaultDevice.VaultKeys.FINE, told())
            elapsed += 3_600_000
            assertEquals(VaultDevice.VaultKeys.UNCONFIRMED, told())
            // Its repair is under way: answered, but not renewed before the hs.fin; a day without one says it again.
            val links = listOf(link(k0, k1), link(k1, k2))
            val ini = v.rekeyAs(d, k2, links)
            d.handle(v.msg(ini.envelope()))
            val answer = nextDeposit().second
            assertEquals("answered", VaultDevice.VaultKeys.FINE, told())
            assertFalse("its hs.fin may come: the mailbox is read again before", savedState(store).vault!!.refusedProved)
            passes(java.time.Duration.ofHours(25))
            assertEquals("a day without its hs.fin", VaultDevice.VaultKeys.UNCONFIRMED, told())
            d.handle(v.msg(ini.handleResp(answer, d.relayAddr.pk(), deviceNow()).fin)) // more than a day late
            assertEquals("renewed", VaultDevice.VaultKeys.FINE, d.vaultKeys.value)
            assertNull(savedState(store).vault!!.refusedSinceMs)
            assertFalse("the next time is judged anew", savedState(store).vault!!.refusedProved)
        }
    }

    /**
     * Before the mailbox was read to its end nothing is said: the rekey that settles it may wait there, or be leased to a
     * request of the run before or to one without an answer. Read then with `wait=0`; said once, it stays across a restart.
     */
    @Test
    fun nothingIsSaidBeforeTheMailboxWasRead() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val (k1, k2) = listOf(VaultKeys(), VaultKeys())
            refuses("a gap", d, v, v.rekeyAs(d, k2, listOf(link(k1, k2))), v.ik.publicKey)
            d.stop()
            ahead(java.time.Duration.ofDays(2))
            val again = VaultDevice.load(config(store), secrets)!!
            refuses("again", again, v, v.rekeyAs(again, k2, listOf(link(k1, k2))), v.ik.publicKey)
            serveMailbox = true
            suspend fun reads(what: String, wait: Int, said: VaultDevice.VaultKeys = VaultDevice.VaultKeys.FINE) {
                assertEquals(what, 0, again.pollOnce())
                assertEquals(what, "$wait", lastCollectWait)
                assertEquals(what, said, again.vaultKeys.value)
            }
            reads("a request of the run before may hide one", 25)
            elapsed += 89_000 // 25 s that a request waits, 60 s of its lease, 5 s
            reads("still", 1) // no longer than until it can look
            // A collect that got no answer may have taken one with it: the wait starts again.
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            dropCollect = true
            again.start(scope)
            while (again.collectorCuts == 0L) kotlinx.coroutines.delay(10)
            again.stop()
            scope.coroutineContext[kotlinx.coroutines.Job]!!.let {
                it.cancel()
                it.join()
            }
            dropCollect = false
            elapsed += 89_000
            reads("a request without an answer may hide one", 1)
            elapsed += 1_000
            reads("read to its end", 0, VaultDevice.VaultKeys.UNCONFIRMED)
            reads("said", 25, VaultDevice.VaultKeys.UNCONFIRMED)
            again.stop()
            val third = VaultDevice.load(config(store), secrets)!!
            assertEquals("after a restart, at once", VaultDevice.VaultKeys.UNCONFIRMED, third.vaultKeys.value)
        }
    }

    /**
     * The attempt that looked at the mailbox may itself have been lost, and taken a message with it: an empty answer to its
     * retry proves nothing. Nor is anything said that could not be stored.
     */
    @Test
    fun aLookWhoseFirstAttemptWasLostProvesNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val (k1, k2) = listOf(VaultKeys(), VaultKeys())
            refuses("a gap", d, v, v.rekeyAs(d, k2, listOf(link(k1, k2))), v.ik.publicKey)
            passes(java.time.Duration.ofDays(2))
            serveMailbox = true
            dropNextCollect.set(true)
            assertEquals(0, d.pollOnce())
            assertEquals("0", lastCollectWait)
            assertEquals("its first attempt was lost", VaultDevice.VaultKeys.FINE, d.vaultKeys.value)
            elapsed += 90_000
            store.fail = true
            assertTrue(runCatching { d.pollOnce() }.isFailure)
            assertEquals("not stored", VaultDevice.VaultKeys.FINE, d.vaultKeys.value)
            store.fail = false
            assertEquals(0, d.pollOnce())
            assertEquals("looked again", "0", lastCollectWait)
            assertEquals(VaultDevice.VaultKeys.UNCONFIRMED, d.vaultKeys.value)
        }
    }

    /** A single look cut with a message handed to it: the next look proves nothing until that lease ended. */
    @Test
    fun aSingleLookThatWasCutHidesTheMailbox() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val (k1, k2) = listOf(VaultKeys(), VaultKeys())
            refuses("a gap", d, v, v.rekeyAs(d, k2, listOf(link(k1, k2))), v.ik.publicKey)
            passes(java.time.Duration.ofDays(2))
            serveMailbox = true
            val gate = java.util.concurrent.CountDownLatch(1).also { leaseGate = it }
            queued.add(v.seal("test.event", "{}"))
            val look = launch(Dispatchers.IO) { d.collectOnce() }
            while (queued.isNotEmpty()) kotlinx.coroutines.delay(10)
            look.cancel()
            look.join()
            gate.countDown()
            leaseGate = null
            assertEquals(0, d.pollOnce())
            assertEquals("cut", VaultDevice.VaultKeys.FINE, d.vaultKeys.value)
            elapsed += 90_000
            assertEquals(0, d.pollOnce())
            assertEquals(VaultDevice.VaultKeys.UNCONFIRMED, d.vaultKeys.value)
        }
    }

    /** A late rekey under the key the vault left starts no such day; one made after the vault moved does. */
    @Test
    fun aLateRekeyUnderTheOldKeyIsNotCounted() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            val moved = deviceNow()
            d.handle(v.rotateNotice(listOf(link(k0, k1)), at = moved))
            refuses("late", d, v, v.rekeyAs(d, k0, emptyList(), at = moved.minusMillis(20)), k1.ik.publicKey)
            refuses("the same millisecond", d, v, v.rekeyAs(d, k0, emptyList(), at = moved), k1.ik.publicKey)
            assertNull(savedState(store).vault!!.refusedSinceMs)
            ahead(java.time.Duration.ofSeconds(5))
            refuses("made after", d, v, v.rekeyAs(d, k0, emptyList()), k1.ik.publicKey)
            assertNotNull(savedState(store).vault!!.refusedSinceMs)
        }
    }

    /** `rotations` of an `identity.rotate` read strictly: a list, at most 32, each a statement. */
    @Test
    fun aNoticeWithMalformedLinksMovesNoKey() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            val l = link(k0, k1).marshal()
            for (bad in listOf("{}", "null", "[null]", "[{}]", "[\"x\",$l]", "\"x\"")) {
                d.handle(v.seal("identity.rotate", JsonBuilder().raw("rotation", l).raw("rotations", bad).build()))
                assertArrayEquals(bad.take(20), v.ik.publicKey, d.vaultIdentityKey())
            }
            val keys = listOf(k0) + List(33) { VaultKeys() }
            val chain = keys.zipWithNext(::link)
            d.handle(v.rotateNotice(chain)) // 33 good links
            assertArrayEquals("33 links", v.ik.publicKey, d.vaultIdentityKey())
            d.handle(v.seal("identity.rotate", JsonBuilder().raw("rotation", l).raw("rotations", "[]").build())) // empty: absent
            assertArrayEquals(k1.ik.publicKey, d.vaultIdentityKey())
        }
    }

    /** A handling cancelled before its save is not taken for seen: the same message, delivered again, is handled. */
    @Test
    fun aHandlingCancelledBeforeItsSaveIsHandledAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            var cancel = false
            val inner = InMemoryDeviceStateStore()
            val store = object : DeviceStateStore by inner {
                override fun save(state: ByteArray) {
                    if (cancel) throw kotlinx.coroutines.CancellationException("cancelled")
                    inner.save(state)
                }
            }
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val (k0, k1) = listOf(VaultKeys(v.ik, v.kem), VaultKeys())
            val notice = v.rotateNotice(listOf(link(k0, k1)))
            cancel = true
            assertTrue(runCatching { d.handle(notice) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            cancel = false
            d.handle(notice) // the same msg_id: it returns, so it is acked
            val again = VaultDevice.load(config(store), secrets)!!
            assertArrayEquals("stored before the ack", k1.ik.publicKey, again.vaultIdentityKey())
        }
    }

    /** At the most answers kept, with the clock set back: the one just made stays, and is finished. */
    @Test
    fun theNewestAnswerStaysWhenTheClockWasSetBack() = runBlocking<Unit> {
        withTimeout(60_000) {
            val (d, v) = pairedDevice(this)
            repeat(VaultDevice.MAX_AWAITING) {
                d.handle(v.msg(v.rekeyInit(d).envelope()))
                nextDeposit()
            }
            ahead(java.time.Duration.ofMinutes(-2))
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            assertArrayEquals(res.epoch.id, d.currentEpochId)
        }
    }

    private fun confirmsQueued(d: VaultDevice) = d.outboxEntries.count { it.type == "hs.confirm" }

    // --- the lock gate (ANDROID-PLAN §4 "While pending") ---

    /**
     * A shut gate (a lock pending): the rekey's `hs.resp` still goes (owner decision 2026-11-12, a) and the vault's `hs.fin`
     * is taken (the epoch is active), but what it brings (`hs.confirm`, `device.features`) waits in the outbox, through a flush and a collection start's 12-day check,
     * until the gate admits it.
     */
    @Test
    fun aShutGateHoldsWhatARekeysFinBringsButTheRekeysAnswerGoes() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { false }
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow()) // the hs.resp went
            d.handle(v.msg(res.fin))
            // The vault's hs.fin is taken at the session layer while the gate is shut: the epoch is active (else the answer
            // would wait 16 days and the vault's pending epoch its bound), and nothing else is deposited.
            assertArrayEquals("the epoch is active", res.epoch.id, d.currentEpochId)
            assertNull("held", deposits.poll(500, TimeUnit.MILLISECONDS))
            assertTrue(d.outboxEntries.any { it.type == "hs.confirm" })
            assertTrue(d.outboxEntries.any { it.type == VaultDevice.TYPE_DEVICE_FEATURES })
            d.flushOutbox()
            d.tickConfirm()
            assertNull("still held", deposits.poll(300, TimeUnit.MILLISECONDS))
            d.sendGate = VaultDevice.SendGate { true }
            d.flushOutbox()
            expectConfirm(res.epoch)
        }
    }

    /** The 12-day `hs.confirm` at a collection start is queued while the gate is shut, and deposited once it admits it. */
    @Test
    fun theTwelveDayConfirmWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(60_000) {
            val r = rekeyed(this)
            r.d.sendGate = VaultDevice.SendGate { false }
            ahead(java.time.Duration.ofDays(12).plusSeconds(60))
            r.d.tickConfirm()
            assertEquals("queued", 1, confirmsQueued(r.d))
            noConfirm(r.new)
            r.d.sendGate = VaultDevice.SendGate { true }
            r.d.flushOutbox()
            take(r.new, "hs.confirm")
        }
    }

    /** A send of another type while the gate is shut is kept in the outbox, not deposited. */
    @Test
    fun aSendOfAnotherTypeWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            d.send("relay.token.issued", buildJsonObject { put("token", "t") })
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(listOf("relay.token.issued"), d.outboxEntries.map { it.type })
            d.sendGate = VaultDevice.SendGate { true }
            d.flushOutbox()
            assertEquals("relay.token.issued", v.open(nextDeposit().second).type)
        }
    }

    /**
     * A pending `call.end` is not held behind an entry the gate holds while its mailbox waits for a quota: once the backoff
     * has ended it goes.
     */
    @Test
    fun aCallEndIsNotHeldBehindAGatedEntryInAQuotaWait() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            d.send("relay.token.issued", buildJsonObject { put("token", "t") }) // held by the gate, first in the outbox
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_MAILBOX
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }.isFailure)
            elapsed += VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            refuseDeposits = null
            refuseQuota = null
            refuseStatus = 403
            d.flushOutbox()
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
            assertEquals(listOf("relay.token.issued"), d.outboxEntries.map { it.type })
        }
    }

    /** A pending `call.end` passes a shut gate (the plan's one exception besides the lock). */
    @Test
    fun aCallEndPassesAShutGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            d.send("call.end", buildJsonObject { put("call_id", "c1") })
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
            assertTrue(d.outboxEntries.isEmpty())
        }
    }

    /**
     * A stop that comes while a flush runs wins: nothing after it is deposited and the entries stay in the outbox. The gate is
     * asked before the stop count is compared, so a stop that comes while the gate is being asked holds that entry too.
     */
    @Test
    fun aStopDuringAFlushWins() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            refuseStatus = 503
            refuseDeposits = "unavailable" // kept in the outbox
            runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }
            runCatching { d.send("call.end", buildJsonObject { put("call_id", "c2") }) }
            assertEquals(2, d.outboxEntries.size)
            refused.set(0)
            refuseDeposits = null
            var stopped = false
            d.sendGate = VaultDevice.SendGate {
                if (!stopped) {
                    stopped = true
                    d.stop() // the stop comes while the gate is asked, during the flush
                }
                true
            }
            d.flushOutbox()
            assertNull("nothing after the stop", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(2, d.outboxEntries.size)
            refuseStatus = 403
        }
    }

    /** A flush asked for before a stop (its stop count taken then) deposits nothing once it runs after the stop. */
    @Test
    fun aFlushAskedForBeforeAStopDepositsNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { false }
            d.send("call.end", buildJsonObject { put("call_id", "c1") })
            d.sendGate = VaultDevice.SendGate { true }
            val asked = d.stopCount
            d.stop()
            d.flushOutbox(asked)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(1, d.outboxEntries.size)
            d.flushOutbox(d.stopCount) // asked for after the stop
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
        }
    }

    /** A gate that shuts while a flush runs (a lock asked for meanwhile) holds the entries after it. */
    @Test
    fun aGateThatShutsMidFlushHoldsTheRest() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { false }
            d.send("call.end", buildJsonObject { put("call_id", "c1") })
            d.send("call.end", buildJsonObject { put("call_id", "c2") })
            var asks = 0
            d.sendGate = VaultDevice.SendGate { asks++ == 0 } // open for the first entry, shut after it
            d.flushOutbox()
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
            assertNull("held", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(1, d.outboxEntries.size)
        }
    }

    /**
     * A `call.end` sent while its mailbox waits for a quota takes the earlier entries of the mailbox first ([deliverInOrder]),
     * but not one the gate holds: the held `relay.token.issued` stays, the earlier `call.end` and the new one go.
     */
    @Test
    fun aCallEndSentInAQuotaWaitTakesNoGatedEarlierEntry() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            d.send("relay.token.issued", buildJsonObject { put("token", "t") }) // held, first in the outbox
            refuseDeposits = RelayException.QUOTA_EXCEEDED
            refuseStatus = 429
            refuseQuota = RelayException.QUOTA_MAILBOX
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }.isFailure)
            elapsed += VaultDevice.QUOTA_BACKOFF_MIN.toMillis()
            refuseDeposits = null
            refuseQuota = null
            refuseStatus = 403
            d.send("call.end", buildJsonObject { put("call_id", "c2") })
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
            assertEquals("""{"call_id":"c2"}""", String(v.open(nextDeposit().second).body))
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(listOf("relay.token.issued"), d.outboxEntries.map { it.type })
        }
    }

    /**
     * A send's own `call.end` is not held by a stop that comes while it is being sent (here while the gate is asked): the send
     * reports success, so its entry goes and is not kept silently.
     */
    @Test
    fun aStopDuringASendDoesNotKeepTheSendsOwnEntry() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            var stopped = false
            d.sendGate = VaultDevice.SendGate {
                if (!stopped) {
                    stopped = true
                    d.stop()
                }
                true
            }
            d.send("call.end", buildJsonObject { put("call_id", "c1") })
            assertEquals("""{"call_id":"c1"}""", String(v.open(nextDeposit().second).body))
            assertTrue(d.outboxEntries.isEmpty())
        }
    }

    /**
     * The device's own `relay.token.refresh` does not pile up while the gate holds it: with the vault's token in its refresh
     * window, several handled messages queue one, and one goes when the gate opens.
     */
    @Test
    fun anOwnRefreshDoesNotPileUpWhileHeld() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            ahead(java.time.Duration.ofDays(28)) // under 3 days left on the vault's token
            repeat(4) { d.handle(v.msg(v.keyring.current()!!.seal(message("m$it")))) }
            assertNull("held", deposits.poll(300, TimeUnit.MILLISECONDS))
            val refreshes = d.outboxEntries.filter { it.type == "relay.token.refresh" }
            assertEquals(1, refreshes.size)
            assertNull("the device's own", refreshes.single().re)
            d.sendGate = VaultDevice.SendGate { true }
            d.flushOutbox()
            val sent = generateSequence { deposits.poll(500, TimeUnit.MILLISECONDS) }.map { v.open(it.second) }.toList()
            assertEquals(1, sent.count { it.type == "relay.token.refresh" })
            assertTrue(sent.filter { it.type == "relay.token.refresh" }.all { it.re == null })
            assertTrue(d.outboxEntries.isEmpty())
        }
    }

    /**
     * The answer to the vault's `relay.token.refresh` waits while the gate is shut, and only the newest does: when the gate
     * opens, one answer goes, to the vault's latest refresh.
     */
    @Test
    fun aHeldAnswerToTheVaultsRefreshKeepsOnlyTheNewest() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            val first = Ulid.new()
            d.handle(v.seal("relay.token.refresh", "{}", id = first))
            assertNull("held", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(listOf(first), d.outboxEntries.filter { it.type == "relay.token.refresh" }.map { it.re })
            val second = Ulid.new()
            d.handle(v.seal("relay.token.refresh", "{}", id = second))
            assertNull("held", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(listOf(second), d.outboxEntries.filter { it.type == "relay.token.refresh" }.map { it.re })
            d.sendGate = VaultDevice.SendGate { true }
            d.flushOutbox()
            val ans = v.open(nextDeposit().second)
            assertEquals("relay.token.refresh" to second, ans.type to ans.re)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** An entry saved by an earlier version (no `re`) still reads, as the device's own. */
    @Test
    fun anOutboxEntryWithoutReStillReads() {
        val e = stateJson.decodeFromString(
            OutboxEntry.serializer(),
            """{"id":"i","type":"relay.token.refresh","relayUrl":"u","mailbox":"m","token":"t","envelope":"e","attempts":1}""",
        )
        assertNull(e.re)
        assertEquals(1, e.attempts)
    }

    /**
     * A re-confirmation re-queued under the held token after a `token_expired` refusal ([VaultDevice.deliverConfirm]) is
     * deposited only while the gate admits it: one that shut meanwhile holds it in the outbox.
     */
    @Test
    fun aReaddressedConfirmationWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            val before = r.d.vaultToken!!
            expiredToken = before
            refused.set(0)
            Thread.sleep(1_100) // a later exp than the held token's (whole seconds)
            val fresh = r.v.tokenFor(r.d)
            var confirmAsks = 0
            r.d.sendGate = VaultDevice.SendGate { it != "hs.confirm" || confirmAsks++ == 0 } // shuts after the first try
            r.d.handle(r.v.msg(r.old.seal(Inner(id = Ulid.new(), type = "relay.token.issued", ts = deviceNow(), body = """{"kind":"standing","token":"$fresh"}""".toByteArray()))))
            assertEquals(1, refused.get())
            noConfirm(r.new)
            assertEquals("re-queued, held", 1, confirmsQueued(r.d))
            expiredToken = null
            r.d.sendGate = VaultDevice.SendGate { true }
            r.d.flushOutbox()
            take(r.new, "hs.confirm")
        }
    }

    /**
     * A request's re-sends wait for the gate ([VaultDevice.request]): one that shut after the first send holds them, and the
     * answer to the copy already out is still taken.
     */
    @Test
    fun aRequestsResendsWaitForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore(), timeout = java.time.Duration.ofMillis(600))
            val status = async(Dispatchers.IO) { d.request("vault.status") }
            val req = v.open(nextDeposit().second)
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES } // a lock asked for after the first send
            assertNull("no re-send", deposits.poll(1_300, TimeUnit.MILLISECONDS))
            d.handle(v.seal("vault.status", "{}", re = req.id, status = Inner.STATUS_OK))
            assertEquals(req.id, status.await().inner.re)
        }
    }

    /** A request with the credential's inner id ([VaultDevice.requestWithId]): its re-sends wait for the gate too. */
    @Test
    fun aRequestWithIdsResendsWaitForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore(), timeout = java.time.Duration.ofMillis(300))
            val id = d.newId()
            val r = async(Dispatchers.IO) { runCatching { d.requestWithId(id, "pin.change", buildJsonObject { }) } }
            assertEquals(id, v.open(nextDeposit().second).id)
            d.sendGate = VaultDevice.SendGate { false }
            assertTrue("no answer", r.await().isFailure)
            assertNull("no re-send", deposits.poll(200, TimeUnit.MILLISECONDS))
        }
    }

    /** A lock-time request ([VaultDevice.LockTimeSend], "Lock it now"'s status read) is re-sent while the gate is shut. */
    @Test
    fun aLockTimeRequestIsResentWhileTheGateIsShut() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore(), timeout = java.time.Duration.ofMillis(400))
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            val status = async(Dispatchers.IO + VaultDevice.LockTimeSend) { d.request("vault.status") }
            val first = v.open(nextDeposit().second)
            val again = v.open(nextDeposit().second)
            assertEquals("the same request", first.id, again.id)
            d.handle(v.seal("vault.status", "{}", re = first.id, status = Inner.STATUS_OK))
            status.await()
        }
    }

    /**
     * A kept change's repeats ([VaultDevice.sendKept], a PIN or password change) wait for the gate, in the same call and in
     * a later one; its answer, whenever it comes, is not lost: it is awaited until the change is dropped.
     */
    @Test
    fun aKeptChangesRepeatsWaitForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            val k = KeptChange("pin.change", d.newId(), buildJsonObject { put("x", 1) }, d.vaultNow().plusSeconds(600), 1)
            val r = async(Dispatchers.IO) { d.sendKept(k, 3, java.time.Duration.ofMillis(300)) }
            assertEquals(k.innerId, v.open(nextDeposit().second).id)
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            assertNull("no answer yet", r.await())
            assertNull("no repeat", deposits.poll(100, TimeUnit.MILLISECONDS))
            assertNull("a later call's send is a repeat too", d.sendKept(k, 1, java.time.Duration.ofMillis(200)))
            assertNull(deposits.poll(100, TimeUnit.MILLISECONDS))
            // The answer to the first send comes late: it is kept for the change.
            d.handle(v.seal("pin.change", "{}", re = k.innerId, status = Inner.STATUS_OK))
            assertEquals(k.innerId, d.sendKept(k, 1, java.time.Duration.ofMillis(200))?.inner?.re)
            assertNull(deposits.poll(100, TimeUnit.MILLISECONDS))
            d.dropKept(k)
        }
    }

    /**
     * The renewal of the vault's standing token before a transfer approval ([VaultDevice.renewIssuedToken]) waits for the
     * gate: held, nothing is minted, dropped or sent.
     */
    @Test
    fun theTokenRenewalWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            d.send("relay.token.issued", buildJsonObject { put("token", "older") }) // held in the outbox
            val issued = d.issuedTokenExpMs
            assertTrue(runCatching { d.renewIssuedToken() }.exceptionOrNull() is VaultStateException)
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals(issued, d.issuedTokenExpMs)
            assertEquals(listOf("relay.token.issued"), d.outboxEntries.map { it.type })
            d.sendGate = VaultDevice.SendGate { true }
            d.renewIssuedToken()
            assertEquals("relay.token.issued", v.open(nextDeposit().second).type)
            assertTrue(d.outboxEntries.isEmpty())
        }
    }

    private fun assertHeld(e: Throwable?) {
        assertTrue("held: $e", e is VaultStateException && e.code == VaultDevice.CODE_LOCK_PENDING)
        assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
    }

    /** (A client handed out before a lock began) A request's first send waits for the gate: nothing is sent, it fails. */
    @Test
    fun aRequestsFirstSendWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            assertHeld(runCatching { d.request("vault.status") }.exceptionOrNull())
        }
    }

    @Test
    fun aRequestWithIdsFirstSendWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            assertHeld(runCatching { d.requestWithId(d.newId(), "pin.change", buildJsonObject { }) }.exceptionOrNull())
        }
    }

    @Test
    fun aOneShotRequestWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            assertHeld(runCatching { d.requestOnce("credential.version") }.exceptionOrNull())
        }
    }

    @Test
    fun aOneShotSendWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            assertHeld(runCatching { d.sendOnce("call.ringing", buildJsonObject { put("call_id", "c1") }) }.exceptionOrNull())
        }
    }

    /** A kept change's first send waits for the gate: nothing is sent, it fails, and it is not marked sent. */
    @Test
    fun aKeptChangesFirstSendWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            val k = KeptChange("pin.change", d.newId(), buildJsonObject { put("x", 1) }, d.vaultNow().plusSeconds(600), 1)
            assertHeld(runCatching { d.sendKept(k, 3, java.time.Duration.ofMillis(200)) }.exceptionOrNull())
            assertFalse(k.sent)
            d.sendGate = VaultDevice.SendGate { true }
            val r = async(Dispatchers.IO) { d.sendKept(k, 1, java.time.Duration.ofSeconds(5)) }
            assertEquals(k.innerId, v.open(nextDeposit().second).id)
            d.handle(v.seal("pin.change", "{}", re = k.innerId, status = Inner.STATUS_OK))
            assertNotNull(r.await())
            d.dropKept(k)
        }
    }

    /** The lock's own one-shot request (`vault.lock`, marked [VaultDevice.LockTimeSend]) passes a shut gate. */
    @Test
    fun theLockPassesAShutGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            val lock = async(Dispatchers.IO + VaultDevice.LockTimeSend) { d.opOnce("vault.lock", exp = d.clockNow().plusSeconds(30)) }
            val req = v.open(nextDeposit().second)
            assertEquals("vault.lock", req.type)
            d.handle(v.seal("vault.lock", "{}", re = req.id, status = Inner.STATUS_OK))
            lock.await()
        }
    }

    /**
     * An own refresh whose deposit failed (a transient relay error) stays the one in the outbox and is tried again after the
     * next handled message, as a new one was before: once, without a second entry.
     */
    @Test
    fun aFailedOwnRefreshIsRetriedAtTheNextMessage() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, InMemoryDeviceStateStore())
            // Day 21: the token this phone issued to the vault is renewed (under 10 days left); the vault's has 9 days left.
            ahead(java.time.Duration.ofDays(21))
            d.handle(v.msg(v.keyring.current()!!.seal(message("issue"))))
            assertEquals("relay.token.issued", v.open(nextDeposit().second).type)
            ahead(java.time.Duration.ofDays(7)) // under 3 days left on the vault's token
            refuseStatus = 503
            refuseDeposits = "unavailable" // retryable: kept
            d.handle(v.msg(v.keyring.current()!!.seal(message("m0"))))
            assertEquals(1, d.outboxEntries.count { it.type == "relay.token.refresh" })
            refuseDeposits = null
            refuseStatus = 403
            deposits.clear()
            d.handle(v.msg(v.keyring.current()!!.seal(message("m1"))))
            val sent = generateSequence { deposits.poll(500, TimeUnit.MILLISECONDS) }.map { v.open(it.second) }.toList()
            assertEquals(1, sent.count { it.type == "relay.token.refresh" })
            assertEquals(0, d.outboxEntries.count { it.type == "relay.token.refresh" })
        }
    }

    /** A held answer to the vault's refresh is dropped only once the newer one is queued: a failure to queue it keeps it. */
    @Test
    fun anOlderHeldAnswerStaysWhenTheNewOneIsNotQueued() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            val first = Ulid.new()
            d.handle(v.seal("relay.token.refresh", "{}", id = first))
            assertEquals(listOf(first), d.outboxEntries.filter { it.type == "relay.token.refresh" }.map { it.re })
            store.fail = true
            runCatching { d.handle(v.seal("relay.token.refresh", "{}", id = Ulid.new())) }
            assertTrue("the older answer stays", d.outboxEntries.any { it.type == "relay.token.refresh" && it.re == first })
            store.fail = false
        }
    }

    /** The vault's answer to the device's `credential.utk.get`: one fresh UTK. */
    private suspend fun answerUtkGet(d: VaultDevice, v: FakeVault, id: String) {
        val get = v.open(nextDeposit().second)
        assertEquals("credential.utk.get", get.type)
        d.handle(v.seal(get.type, """{"utks":[${utkJson(id, KemPrivateKey.generate())}]}""", re = get.id, status = Inner.STATUS_OK))
    }

    /**
     * (ANDROID-PLAN §4 "While pending") A credential operation ([CredentialOps.sealedWith], `account.name.set`) whose first send
     * the lock gate held: nothing was sent, so it is not unsettled and its UTK is back in the pool; the failure is the gate's.
     */
    @Test
    fun aHeldCredentialOperationLeavesNothingBehind() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            d.sendGate = VaultDevice.SendGate { it != "account.name.set" } // the lock asked for after the UTK came
            val op = async(Dispatchers.IO) { runCatching { api.accountNameSet("975310", "password one", "Ada", "L") } }
            answerUtkGet(d, v, "00112233445566d1")
            val e = op.await().exceptionOrNull()
            assertTrue("$e", e is VaultStateException && e.heldByLockGate)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertTrue("not unsettled", savedState(store).unsettled.isEmpty())
            assertEquals("the UTK is back", 1, d.utkCount)
        }
    }

    /**
     * A `wallet.sign` whose first send the lock gate held: not unsettled, no [SignMark], the UTK back, nothing kept; the gate's
     * failure is thrown, not [ChangeUnansweredException]. One that goes out and gets no answer is kept and marked as before.
     */
    @Test
    fun aHeldWalletSignLeavesNothingBehind() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            d.sendGate = VaultDevice.SendGate { it != "wallet.sign" }
            val sign = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            answerUtkGet(d, v, "00112233445566d2")
            val e = sign.await().exceptionOrNull()
            assertTrue("$e", e is VaultStateException && e.heldByLockGate)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            val st = savedState(store)
            assertTrue("not unsettled", st.unsettled.isEmpty())
            assertTrue("no SignMark", st.unsettledSigns.isEmpty())
            assertEquals("the UTK is back", 1, d.utkCount)
            // As before: sent and unanswered, it is kept, unsettled and marked.
            d.sendGate = VaultDevice.SendGate { true }
            val again = async(Dispatchers.IO) { runCatching { api.walletSign(signWallet, signPsbt, "password one".toCharArray()) } }
            (1..3).map { assertEquals("wallet.sign", v.open(nextDeposit().second).type) }
            val u = again.await().exceptionOrNull()
            assertTrue("$u", u is ChangeUnansweredException && !u.heldByLockGate)
            assertEquals(setOf(signWallet), savedState(store).unsettledSigns.values.map { it.walletId }.toSet())
            assertEquals(1, savedState(store).unsettled.size)
            assertEquals("spent", 0, d.utkCount)
        }
    }

    /**
     * A PIN or password change whose first send the lock gate held: [ChangeUnansweredException] with the gate's failure as its
     * cause (the caller clears the marker), the UTK back, nothing sent.
     */
    @Test
    fun aHeldChangeGivesItsUtkBackAndSaysWhy() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            d.sendGate = VaultDevice.SendGate { it != ChangeTypes.PASSWORD_CHANGE }
            val markers = mutableListOf<ChangeMarker>()
            val change = async(Dispatchers.IO) {
                runCatching { api.credentialChangePassword("old password", "new password!", "975310") { m -> markers.add(m) } }
            }
            answerVersion(d, v, 3)
            answerUtkGet(d, v, "00112233445566d3")
            val e = change.await().exceptionOrNull()
            assertTrue("$e", e is ChangeUnansweredException && e.heldByLockGate)
            assertEquals(1, markers.size)
            assertNull("nothing sent", deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals("the UTK is back", 1, d.utkCount)
            // Its answer is no longer awaited: a late one to its id is not taken for the change.
            val kept = (e as ChangeUnansweredException).kept
            d.handle(v.seal(ChangeTypes.PASSWORD_CHANGE, "{}", re = kept.innerId, status = Inner.STATUS_OK))
            assertNull("not taken", kept.answered())
        }
    }

    /**
     * An answered credential operation whose `credential.ack` the lock gate held: it succeeded, its blob is kept, and the
     * acknowledgement is left to the next operation (nothing sent now).
     */
    @Test
    fun aHeldAckLeavesTheAnsweredOperationDone() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this, timeout = java.time.Duration.ofMillis(300))
            val api = VaultApi(d) { true }
            d.keepCredential("QkxPQg==", 3)
            d.sendGate = VaultDevice.SendGate { it != "credential.ack" } // the lock asked for while the operation was out
            val op = async(Dispatchers.IO) { runCatching { api.accountNameSet("975310", "password one", "Ada", "L") } }
            answerUtkGet(d, v, "00112233445566d4")
            val r = v.open(nextDeposit().second)
            assertEquals("account.name.set", r.type)
            val request = """{"seq":1,"first_name":"Ada","last_name":"L","state":"pending"}"""
            d.handle(v.seal(r.type, """{"request":$request,"credential":"TkVXNA==","credential_version":4,"utks":[]}""", re = r.id, status = Inner.STATUS_OK))
            assertEquals("Ada", op.await().getOrThrow().firstName)
            assertEquals("TkVXNA==", d.credentialBlob())
            assertEquals(4L, d.credentialVersion)
            assertNull("the ack waits", deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** A blob upload to the vault's mailbox waits for the gate: nothing is uploaded, the gate's failure is thrown. */
    @Test
    fun aBlobUploadWaitsForTheGate() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            val e = runCatching { d.uploadBlobToVault(ByteArray(16)) }.exceptionOrNull()
            assertTrue("$e", e is VaultStateException && e.heldByLockGate)
        }
    }

    /** The settle wait's probe (`credential.version`) held by the gate says so, rather than "unsettled". */
    @Test
    fun aHeldSettleProbeSaysLockPending() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            d.trackCredential(d.newId(), d.vaultNow().minus(java.time.Duration.ofHours(1)))
            d.sendGate = VaultDevice.SendGate { it in VaultDevice.UNGATED_TYPES }
            val e = runCatching { d.awaitCredentialSettled() }.exceptionOrNull()
            assertTrue("$e", e != null && e.heldByLockGate)
        }
    }

    /**
     * A send on a forgotten device fails (it is not kept silently as if it had been queued): one forgotten with its keys, and
     * one stopped with its keys still in memory (a drop it could not save, [VaultDevice.stopped]).
     */
    @Test
    fun aSendOnAForgottenDeviceFails() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, _) = pairedDevice(this, InMemoryDeviceStateStore())
            d.forget()
            assertTrue(runCatching { d.send("call.end", buildJsonObject { put("call_id", "c1") }) }.exceptionOrNull() is VaultStateException)
            val (stopped, _) = pairedDevice(this, InMemoryDeviceStateStore())
            // As saveDropOrStop leaves it: forgotten, its session keys still held.
            VaultDevice::class.java.getDeclaredField("forgotten").apply { isAccessible = true }.setBoolean(stopped, true)
            assertTrue(stopped.stopped)
            val e = runCatching { stopped.send("call.end", buildJsonObject { put("call_id", "c2") }) }.exceptionOrNull()
            assertTrue("$e", e is VaultStateException)
            assertTrue(stopped.outboxEntries.isEmpty())
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** A store whose saves fail while [fail] is set, and that keeps every state it saved. */
    private class RecordingFlakyStore : DeviceStateStore {
        private val inner = InMemoryDeviceStateStore()

        @Volatile
        var fail = false

        /** When set, a save throws this instead (a Keystore or provider failure, not an IOException). */
        @Volatile
        var failWith: Exception? = null
        val saved = java.util.concurrent.CopyOnWriteArrayList<DeviceState>()

        override fun load() = inner.load()

        override fun save(state: ByteArray) {
            failWith?.let { throw it }
            if (fail) throw java.io.IOException("no space left")
            inner.save(state)
            saved.add(stateJson.decodeFromString(DeviceState.serializer(), String(state)))
        }

        override fun clear() = inner.clear()
    }

    @Test
    fun theOldEpochStaysConfirmedAndAMessageUnderItConfirmsAgainOnceAMinute() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            assertEquals(r.old.ctx, savedState(r.store).vault!!.confirmed)
            assertNotNull(savedState(r.store).vault!!.confirmAtMs)
            // The vault, still on its old epoch, sends under it: hs.confirm again, under the new epoch.
            r.d.handle(r.v.msg(r.old.seal(message())))
            val again = take(r.new, "hs.confirm")
            assertEquals("{}", String(again.body))
            assertNull(again.re)
            // Within the minute, nothing more.
            r.d.handle(r.v.msg(r.old.seal(message())))
            noConfirm(r.new)
            // At +30 s, still nothing; after the minute, again.
            ahead(java.time.Duration.ofSeconds(30))
            r.d.handle(r.v.msg(r.old.seal(message())))
            noConfirm(r.new, 300)
            ahead(java.time.Duration.ofSeconds(31))
            r.d.handle(r.v.msg(r.old.seal(message())))
            take(r.new, "hs.confirm")
            assertEquals("still the old one", r.old.ctx, savedState(r.store).vault!!.confirmed)
        }
    }

    @Test
    fun aMessageUnderTheNewEpochConfirmsItAndEndsTheOld() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.handle(r.v.msg(r.new.seal(message())))
            assertNull(savedState(r.store).vault!!.confirmed)
            // The old epoch keeps its receive key (16 days) but not its rk: a message under it brings no confirmation, and a
            // rekey under it is not answered.
            ahead(java.time.Duration.ofSeconds(120))
            r.d.handle(r.v.msg(r.old.seal(message())))
            r.d.handle(r.v.msg(r.v.rekeyInit(r.d, r.old).envelope()))
            assertNull("nothing at all", deposits.poll(500, TimeUnit.MILLISECONDS))
            // Released: its rk is gone and its receive key ends 16 days on, not 48 (§6.3.1 table).
            assertEquals(false, r.d.keptEpoch(r.old.id, deviceNow())?.hasRk())
            assertNull(r.d.keptEpoch(r.old.id, deviceNow().plus(java.time.Duration.ofDays(17))))
            // The new one is confirmed: no 12-day re-send.
            ahead(java.time.Duration.ofDays(13))
            r.d.tickConfirm()
            noConfirm(r.new)
        }
    }

    @Test
    fun aRekeyUnderTheConfirmedEpochIsAnsweredAsIfCurrent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            // The vault never got hs.confirm and rekeys again from its old epoch.
            val ini = r.v.rekeyInit(r.d, r.old)
            r.d.handle(r.v.msg(ini.envelope()))
            // The answer (sealed to the initiator's ephemeral key), then the hs.init under the confirmed epoch brings
            // hs.confirm again.
            val resp = nextDeposit().second
            assertEquals(Mode.SEALED, Envelope.parse(resp).mode)
            take(r.new, "hs.confirm")
            val res = ini.handleResp(resp, r.d.relayAddr.pk(), deviceNow())
            r.d.handle(r.v.msg(res.fin))
            expectConfirm(res.epoch)
            // The confirmed epoch is still the old one: the unconfirmed one was retired, not kept.
            assertEquals(r.old.ctx, savedState(r.store).vault!!.confirmed)
            assertEquals(false, r.d.keptEpoch(r.new.id, deviceNow())?.hasRk())
            r.d.handle(r.v.msg(res.epoch.seal(message())))
            assertNull(savedState(r.store).vault!!.confirmed)
        }
    }

    @Test
    fun hsConfirmGoesAgainTwelveDaysAfterTheLastWhileUnconfirmed() = runBlocking<Unit> {
        withTimeout(60_000) {
            val r = rekeyed(this)
            refuseStatus = 503
            refuseDeposits = "unavailable" // kept in the outbox, so it can be counted
            ahead(java.time.Duration.ofDays(12).minusSeconds(60))
            r.d.tickConfirm()
            assertEquals(0, confirmsQueued(r.d))
            ahead(java.time.Duration.ofSeconds(120))
            r.d.tickConfirm()
            assertEquals(1, confirmsQueued(r.d))
            assertTrue(savedState(r.store).outbox.any { it.type == "hs.confirm" })
            // Not a second while one is still in the outbox.
            ahead(java.time.Duration.ofDays(13))
            r.d.tickConfirm()
            assertEquals(1, confirmsQueued(r.d))
            // Once confirmed, none.
            refuseDeposits = null
            r.d.flushOutbox()
            take(r.new, "hs.confirm")
            r.d.handle(r.v.msg(r.new.seal(message())))
            ahead(java.time.Duration.ofDays(30))
            r.d.tickConfirm()
            assertEquals(0, confirmsQueued(r.d))
            noConfirm(r.new)
        }
    }

    /**
     * Gap F (§3.4.1 Invariants, "The device exception"; §6.3.1 "Devices and agents"): the device keeps re-sending under an
     * epoch the vault may no longer open, past the confirmed epoch's 48 days, until it is paired again.
     */
    @Test
    fun theReSendGoesOnPastTheConfirmedEpochsKeys() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            ahead(java.time.Duration.ofDays(60))
            r.d.tickConfirm()
            take(r.new, "hs.confirm")
            assertNull("the confirmed epoch's keys are gone", r.d.keptEpoch(r.old.id, deviceNow()))
            assertEquals(r.old.ctx, savedState(r.store).vault!!.confirmed)
            ahead(java.time.Duration.ofDays(12).plusSeconds(60))
            r.d.tickConfirm()
            take(r.new, "hs.confirm")
        }
    }

    @Test
    fun theConfirmedEpochSurvivesARestart() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            // Day 20: past the 16 days a plain retirement keeps, within the confirmed epoch's 48.
            ahead(java.time.Duration.ofDays(20))
            again.handle(r.v.msg(r.old.seal(message("day 20"))))
            take(r.new, "hs.confirm")
            assertEquals("day 20", VaultJson.str(again.awaitEvent("message.new", java.time.Duration.ofSeconds(2)) { VaultJson.str(it, "text") == "day 20" }.body, "text"))
        }
    }

    @Test
    fun noSecondConfirmWhileOneIsStillInTheOutbox() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            refuseStatus = 503
            refuseDeposits = "unavailable" // retryable: the entry stays
            r.d.handle(r.v.msg(r.old.seal(message())))
            assertEquals(1, confirmsQueued(r.d))
            ahead(java.time.Duration.ofSeconds(61))
            r.d.handle(r.v.msg(r.old.seal(message())))
            assertEquals(1, confirmsQueued(r.d))
            refuseDeposits = null
        }
    }

    /** §6.3.1 "Responder": the activation and its `hs.confirm` (with `device.features`) are in the same write. */
    @Test
    fun theActivationAndItsConfirmationAreSavedTogether() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            val old = v.keyring.current()!!
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            refuseStatus = 503
            refuseDeposits = "unavailable"
            val before = store.saved.size
            d.handle(v.msg(res.fin))
            // The first write after the hs.fin holds the activation, the confirmation and its time together.
            val first = store.saved.drop(before).first()
            assertEquals(old.ctx, first.vault!!.confirmed)
            assertTrue(first.vault!!.awaiting.isEmpty())
            assertEquals(listOf("hs.confirm", "device.features"), first.outbox.map { it.type })
            assertNotNull(first.vault!!.confirmAtMs)
            assertEquals(Base64s.encodeStd(res.epoch.id), Keyring.import(Base64s.decodeStd(first.vault!!.sessions)).current()!!.ctx)
            assertEquals(listOf("hs.confirm", "device.features"), savedState(store).outbox.map { it.type })
            refuseDeposits = null
        }
    }

    /**
     * A refusal for good (`token_revoked`) takes the entry out; the next is due a minute later, not 12 days later, and not
     * at once (so never on every message).
     */
    @Test
    fun aConfirmationRefusedForGoodIsDueAgainAMinuteLater() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            refuseDeposits = RelayException.TOKEN_REVOKED
            refused.set(0)
            ahead(java.time.Duration.ofDays(12).plusSeconds(60))
            r.d.tickConfirm()
            assertEquals(1, refused.get())
            assertTrue(savedState(r.store).outbox.isEmpty())
            // Not again at once (every message would retry it), but a minute later.
            r.d.tickConfirm()
            ahead(java.time.Duration.ofSeconds(30))
            r.d.tickConfirm()
            assertEquals(1, refused.get())
            ahead(java.time.Duration.ofSeconds(31))
            r.d.tickConfirm()
            assertEquals(2, refused.get())
            refuseDeposits = null
        }
    }

    /**
     * A retryable refusal and `quota_exceeded` keep the time: the entry stays (the relay's 429 and 503), or, refused
     * otherwise, the next one goes 12 days on rather than a minute on.
     */
    @Test
    fun aRetryableRefusalOrAFullQuotaKeepsTheTime() = runBlocking<Unit> {
        withTimeout(60_000) {
            for ((code, status) in listOf(RelayException.QUOTA_EXCEEDED to 429, "unavailable" to 503)) {
                clockAheadMs = 0
                val r = rekeyed(this)
                ahead(java.time.Duration.ofDays(12).plusSeconds(60))
                refuseDeposits = code
                refuseStatus = status
                val from = deviceNow().toEpochMilli()
                r.d.tickConfirm()
                val at = savedState(r.store).vault!!.confirmAtMs!!
                assertTrue("$code $status: the time of this one", at >= from && at <= deviceNow().toEpochMilli())
                assertEquals("$code $status", status != 403, savedState(r.store).outbox.any { it.type == "hs.confirm" })
                refused.set(0)
                ahead(java.time.Duration.ofSeconds(120))
                r.d.tickConfirm()
                assertEquals("$code $status", at, savedState(r.store).vault!!.confirmAtMs)
                assertEquals("$code $status: nothing again", 0, refused.get())
                refuseDeposits = null
                refuseStatus = 403
                r.d.stop()
            }
        }
    }

    /** A refusal for good met by the outbox flush ([VaultDevice.flushOutbox]) sets the same floor: due again a minute later. */
    @Test
    fun aRefusalForGoodDuringAFlushSetsTheFloor() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            refuseStatus = 503
            refuseDeposits = "unavailable" // the confirmation a message brings stays in the outbox
            r.d.handle(r.v.msg(r.old.seal(message())))
            assertEquals(listOf("hs.confirm"), r.d.outboxEntries.map { it.type })
            refuseDeposits = RelayException.TOKEN_REVOKED
            refuseStatus = 403
            val from = deviceNow().toEpochMilli()
            r.d.flushOutbox()
            val to = deviceNow().toEpochMilli()
            assertTrue(savedState(r.store).outbox.isEmpty())
            val floor = VaultDevice.CONFIRM_RESEND.minus(VaultDevice.RECONFIRM_EVERY).toMillis()
            val at = savedState(r.store).vault!!.confirmAtMs!!
            assertTrue("the floor", at >= from - floor && at <= to - floor)
            refuseDeposits = null
        }
    }

    /** The floor never goes over the time of a newer `hs.confirm` still waiting in the outbox (a rekey's activation). */
    @Test
    fun aRefusalForGoodLeavesANewerWaitingConfirmationsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            refuseStatus = 503
            refuseDeposits = "unavailable"
            r.d.handle(r.v.msg(r.old.seal(message()))) // A, kept
            ahead(java.time.Duration.ofSeconds(5))
            val ini = r.v.rekeyInit(r.d, r.old)
            refuseDeposits = null
            r.d.handle(r.v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, r.d.relayAddr.pk(), deviceNow())
            refuseDeposits = "unavailable"
            r.d.handle(r.v.msg(res.fin)) // B and device.features, kept
            val confirms = r.d.outboxEntries.filter { it.type == "hs.confirm" }
            assertEquals(2, confirms.size)
            val bAt = r.d.confirmState.second!!
            refuseDeposits = RelayException.TOKEN_REVOKED
            refuseStatus = 403
            r.d.deliverConfirm(confirms[0])
            assertEquals("B's time stands", bAt, r.d.confirmState.second)
            assertEquals(1, r.d.outboxEntries.count { it.type == "hs.confirm" })
            r.d.deliverConfirm(confirms[1])
            val floor = VaultDevice.CONFIRM_RESEND.minus(VaultDevice.RECONFIRM_EVERY).toMillis()
            assertTrue("then the floor", r.d.confirmState.second!! <= deviceNow().toEpochMilli() - floor)
            refuseDeposits = null
        }
    }

    /**
     * A dropped pairing (`device.pair.rejected` while the pairing waits) forgets the confirmed epoch and its time, as a
     * state left from before would otherwise carry them.
     */
    @Test
    fun aDroppedPairingForgetsTheConfirmedEpoch() = runBlocking<Unit> {
        withTimeout(30_000) {
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            val v = FakeVault()
            d.handle(v.enrolled(d))
            d.awaitEnrolled(java.time.Duration.ofSeconds(1))
            val waiting = async(Dispatchers.IO) { runCatching { d.completeEnrollment(java.time.Duration.ofSeconds(10)) } }
            d.handle(v.respond(nextDeposit().second, d))
            v.fin(nextDeposit().second, d)
            d.setConfirmState(Base64s.encodeStd(ByteArray(16) { 7 }), 5)
            d.handle(v.seal("device.pair.rejected", "{}"))
            assertTrue(waiting.await().exceptionOrNull() is PairingRejectedException)
            assertEquals(null to null, d.confirmState)
        }
    }

    /**
     * A new pairing's hs.resp starts with its own epoch confirmed: a confirmed epoch and time left from before are cleared
     * (enrollment, transfer and recovery all pass there).
     */
    @Test
    fun aNewPairingClearsTheConfirmedEpoch() = runBlocking<Unit> {
        withTimeout(30_000) {
            val d = VaultDevice.create(config(InMemoryDeviceStateStore()), DeviceSecrets.generate())
            val v = FakeVault()
            d.handle(v.enrolled(d))
            d.awaitEnrolled(java.time.Duration.ofSeconds(1))
            d.setConfirmState(Base64s.encodeStd(ByteArray(16) { 7 }), 5)
            val paired = async(Dispatchers.IO) { d.completeEnrollment(java.time.Duration.ofSeconds(10)) }
            d.handle(v.respond(nextDeposit().second, d))
            assertEquals(null to null, d.confirmState)
            v.fin(nextDeposit().second, d)
            d.handle(v.seal("device.paired", """{"device_id":"dev-1","role":"app","vault_id":"${v.vaultId}"}"""))
            paired.await()
            takeFeatures(v)
        }
    }

    /** (0.88.1) The 12-day re-send when collecting starts ([VaultDevice.start]). */
    @Test
    fun aCollectionStartAfterTwelveDaysConfirmsAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            serveMailbox = true
            ahead(java.time.Duration.ofDays(12).plusSeconds(60))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            r.d.start(scope)
            take(r.new, "hs.confirm")
            r.d.stop()
            serveMailbox = false
            scope.cancel()
        }
    }

    /**
     * (0.88.1) The 12-day re-send after a handled message that neither confirms nor brings a confirmation: one under a
     * third, retired epoch.
     */
    @Test
    fun aMessageAfterTwelveDaysConfirmsAgain() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            // A second rekey under the confirmed epoch: the unconfirmed one (r.new) is retired, the old stays confirmed.
            val ini = r.v.rekeyInit(r.d, r.old)
            r.d.handle(r.v.msg(ini.envelope()))
            val resp = nextDeposit().second
            take(r.new, "hs.confirm")
            val res = ini.handleResp(resp, r.d.relayAddr.pk(), deviceNow())
            r.d.handle(r.v.msg(res.fin))
            expectConfirm(res.epoch)
            ahead(java.time.Duration.ofDays(12).plusSeconds(60))
            r.d.handle(r.v.msg(r.new.seal(message())))
            take(res.epoch, "hs.confirm")
        }
    }

    /**
     * A redelivered `hs.fin` (a new msg_id, the same inner) opens under the new epoch and confirms nothing: only a message
     * other than `hs.fin` does (§6.3.1 "Responder", "The received flag").
     */
    @Test
    fun aRedeliveredHsFinConfirmsNothing() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val old = v.keyring.current()!!
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
            d.handle(v.msg(res.fin)) // the relay's redelivery: a new msg_id, the same hs.fin
            assertEquals(old.ctx, savedState(store).vault!!.confirmed)
            // And the old epoch still brings hs.confirm: it is still the confirmed one.
            d.handle(v.msg(old.seal(message())))
            take(res.epoch, "hs.confirm")
        }
    }

    /**
     * A save that fails after the activation (review M1; departs from vettid-ios #238, which deposits them anyway): nothing
     * the handling queued is deposited, and the hs.fin is neither acked nor taken for seen. Its redelivery (the same
     * msg_id, once saves work again) is handled again: the activation is saved and confirmed once.
     */
    @Test
    fun aFailedSaveAfterTheActivationSendsNothingUntilASaveHolds() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            val old = v.keyring.current()!!
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            val fin = v.msg(res.fin)
            store.fail = true
            assertTrue(runCatching { d.handle(fin) }.isFailure)
            assertNull("nothing deposited before a save holds it", deposits.poll(500, TimeUnit.MILLISECONDS))
            d.flushOutbox() // a flush whose save fails sends nothing either
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
            assertEquals("the file still holds the old epoch", old.ctx, Keyring.import(Base64s.decodeStd(savedState(store).vault!!.sessions)).current()!!.ctx)
            store.fail = false
            d.handle(fin) // the relay's redelivery: the same msg_id
            val saved = savedState(store)
            assertEquals(res.epoch.ctx, Keyring.import(Base64s.decodeStd(saved.vault!!.sessions)).current()!!.ctx)
            assertEquals(old.ctx, saved.vault!!.confirmed)
            expectConfirm(res.epoch)
            noConfirm(res.epoch)
            assertTrue(d.outboxEntries.isEmpty())
        }
    }

    /**
     * (re-check Low-1) An answer the device sends while the activation is in memory only (a `relay.token.refresh` from the
     * vault, still on the old epoch): its save fails too, so it is not deposited by a flush until a save holds it.
     */
    @Test
    fun anAnswerQueuedWhileSavesFailWaitsForASave() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            store.fail = true
            assertTrue(runCatching { d.handle(v.msg(res.fin)) }.isFailure)
            assertTrue(runCatching { d.handle(v.seal("relay.token.refresh", "{}")) }.isFailure)
            assertTrue(d.outboxEntries.any { it.type == "relay.token.refresh" })
            d.flushOutbox()
            assertNull("nothing deposited before a save holds it", deposits.poll(500, TimeUnit.MILLISECONDS))
            store.fail = false
            d.flushOutbox()
            val answer = take(res.epoch, "relay.token.refresh")
            assertNotNull(answer.re)
        }
    }

    /**
     * (re-check Low-2) A store failure that is not an IOException (a Keystore or provider error) is a failed save as any:
     * the message is neither acked nor taken for seen, nothing is deposited, and its redelivery is handled once saves work.
     */
    @Test
    fun aStoreFailureOfAnotherKindIsAFailedSave() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val (d, v) = pairedDevice(this, store)
            val old = v.keyring.current()!!
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            val fin = v.msg(res.fin)
            serveMailbox = true
            store.failWith = java.security.ProviderException("keystore")
            queued.add(fin)
            assertTrue(runCatching { d.collectOnce() }.isFailure)
            assertTrue("not acked", acked.isEmpty())
            d.flushOutbox()
            assertNull("nothing deposited", deposits.poll(500, TimeUnit.MILLISECONDS))
            store.failWith = null
            queued.add(fin) // the relay's redelivery: the same msg_id
            assertEquals(1, d.collectOnce())
            assertEquals(fin.msgId, acked.poll(5, TimeUnit.SECONDS))
            assertEquals(old.ctx, savedState(store).vault!!.confirmed)
            expectConfirm(res.epoch)
            serveMailbox = false
        }
    }

    /** (re-check Low-2) Such a failure at a collection start's 12-day re-send does not end the collection. */
    @Test
    fun aStoreFailureAtACollectionStartDoesNotEndIt() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val r = rekeyed(this, store)
            serveMailbox = true
            ahead(java.time.Duration.ofDays(12).plusSeconds(60))
            store.failWith = IllegalStateException("keystore")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            r.d.start(scope)
            kotlinx.coroutines.delay(500)
            assertTrue("still collecting", r.d.collecting)
            assertNull(r.d.collectionEnded.value)
            noConfirm(r.new, 300)
            store.failWith = null
            r.d.stop()
            serveMailbox = false
            scope.cancel()
        }
    }

    /**
     * (blind reviews) Keys past their life leave the saved keyring at the next handled message or collection start, not at
     * the next rekey: the kept confirmed epoch after its 48 days, a released one after its 16.
     */
    @Test
    fun keysPastTheirLifeLeaveTheSavedKeyring() = runBlocking<Unit> {
        withTimeout(30_000) {
            fun saved(r: Rekeyed, id: ByteArray) =
                Keyring.import(Base64s.decodeStd(savedState(r.store).vault!!.sessions)).find(id, Instant.EPOCH)
            // Kept, then past 48 days: gone at a collection start's check.
            val kept = rekeyed(this)
            assertNotNull(saved(kept, kept.old.id))
            // Real time passes (49 days, the monotonic clock too): the vault's time, as this phone counts it, passes the life.
            ahead(java.time.Duration.ofDays(49))
            elapsed += java.time.Duration.ofDays(49).toMillis()
            kept.d.tickConfirm()
            assertNull("the kept epoch's rk and receive key are gone", saved(kept, kept.old.id))
            kept.d.stop()
            clockAheadMs = 0
            Thread.sleep(300)
            deposits.clear() // the first device's re-send
            // Released, then past 16 days: gone after the next handled message.
            val rel = rekeyed(this)
            rel.d.handle(rel.v.msg(rel.new.seal(message())))
            assertNotNull(saved(rel, rel.old.id))
            ahead(java.time.Duration.ofDays(17))
            rel.d.handle(rel.v.msg(rel.new.seal(message())))
            assertNull("the released receive key is gone", saved(rel, rel.old.id))
        }
    }

    /**
     * (Fable L1) A re-confirmation queued in the same handling as a `relay.token.issued` (the vault, still on the old
     * epoch, replaced the token) carries the token before it; refused `token_expired`, it goes again at once under the
     * new one.
     */
    @Test
    fun aConfirmationUnderAReplacedTokenGoesAgainUnderTheNewOne() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            val before = r.d.vaultToken!!
            expiredToken = before
            refused.set(0)
            Thread.sleep(1_100) // a later exp than the held token's (whole seconds)
            val fresh = r.v.tokenFor(r.d)
            r.d.handle(r.v.msg(r.old.seal(Inner(id = Ulid.new(), type = "relay.token.issued", ts = deviceNow(), body = """{"kind":"standing","token":"$fresh"}""".toByteArray()))))
            assertEquals(1, refused.get())
            assertEquals(fresh, r.d.vaultToken)
            take(r.new, "hs.confirm")
            assertTrue(r.d.outboxEntries.isEmpty())
            // Refused under the held token too: nothing more (at most once per token).
            expiredToken = fresh
            refused.set(0)
            ahead(java.time.Duration.ofSeconds(61))
            r.d.handle(r.v.msg(r.old.seal(message())))
            assertEquals(1, refused.get())
            noConfirm(r.new)
            expiredToken = null
        }
    }

    /** (Fable N1) A redelivered hs.fin of the active epoch is not published as an event. */
    @Test
    fun aRedeliveredHsFinIsNotAnEvent() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
            d.handle(v.msg(res.fin))
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { d.awaitEvent("hs.fin", java.time.Duration.ofMillis(200)) }
            }
        }
    }

    /** (Fable N2) A collection start whose 12-day check fails still flushes what the outbox holds. */
    @Test
    fun aFailedCheckAtAStartStillFlushesTheOutbox() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            refuseStatus = 503
            refuseDeposits = "unavailable"
            r.d.handle(r.v.msg(r.old.seal(message())))
            assertEquals(listOf("hs.confirm"), r.d.outboxEntries.map { it.type })
            refuseDeposits = null
            r.d.startChores(tick = { throw IllegalStateException("keystore") })
            take(r.new, "hs.confirm")
        }
    }

    /**
     * The minute counts from a confirmation actually queued: one that could not be queued (no token yet) does not hold the
     * next back.
     */
    @Test
    fun aConfirmationThatWasNotQueuedDoesNotStartTheMinute() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.dropVaultToken()
            val fresh = r.v.tokenFor(r.d)
            // The message itself brings the token, after its confirmation found none.
            r.d.handle(r.v.msg(r.old.seal(Inner(id = Ulid.new(), type = "relay.token.issued", ts = deviceNow(), body = """{"kind":"standing","token":"$fresh"}""".toByteArray()))))
            noConfirm(r.new, 300)
            r.d.handle(r.v.msg(r.old.seal(message())))
            take(r.new, "hs.confirm")
        }
    }

    /** The same failed save, then the process ends: the file has the old epoch and the responder, and the redelivered hs.fin completes it. */
    @Test
    fun aFailedSaveThenARestartActivatesAtTheRedeliveredFin() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val old = v.keyring.current()!!
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            val fin = v.msg(res.fin)
            store.fail = true
            assertTrue(runCatching { d.handle(fin) }.isFailure)
            d.stop()
            store.fail = false
            val again = VaultDevice.load(config(store), secrets)!!
            again.handle(fin)
            assertEquals(old.ctx, savedState(store).vault!!.confirmed)
            expectConfirm(res.epoch)
            noConfirm(res.epoch)
        }
    }

    /**
     * A new pairing (here the first app's handshake again) after a kept confirmed epoch: the old one loses its rk and keeps
     * its receive key 16 days, not 48 (review L1); and the minute's limit starts afresh.
     */
    @Test
    fun aNewPairingReleasesTheKeptConfirmedEpoch() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.handle(r.v.msg(r.old.seal(message()))) // a re-confirmation: the minute starts
            take(r.new, "hs.confirm")
            assertEquals(true, r.d.keptEpoch(r.old.id, deviceNow())?.hasRk())
            val paired = async(Dispatchers.IO) { r.d.completeEnrollment(java.time.Duration.ofSeconds(10)) }
            r.d.handle(r.v.respond(nextDeposit().second, r.d))
            r.v.fin(nextDeposit().second, r.d)
            r.d.handle(r.v.seal("device.paired", """{"device_id":"dev-1","role":"app","vault_id":"${r.v.vaultId}"}"""))
            paired.await()
            takeFeatures(r.v)
            assertEquals(null to null, r.d.confirmState)
            assertEquals(false, r.d.keptEpoch(r.old.id, deviceNow())?.hasRk())
            assertNull(r.d.keptEpoch(r.old.id, deviceNow().plus(java.time.Duration.ofDays(17))))
            // A rekey of the new pairing, its epoch kept: a message under it within the old minute still re-confirms.
            val e1 = r.v.keyring.current()!!
            val ini = r.v.rekeyInit(r.d)
            r.d.handle(r.v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, r.d.relayAddr.pk(), deviceNow())
            r.d.handle(r.v.msg(res.fin))
            expectConfirm(res.epoch)
            r.d.handle(r.v.msg(e1.seal(message())))
            take(res.epoch, "hs.confirm")
        }
    }

    /**
     * A wall clock that was ahead and was set back (review L2): a last `hs.confirm` stamped in the future does not hold the
     * 12-day re-send back, and a re-confirmation stamped in the future does not hold the next one back.
     */
    @Test
    fun aClockSetBackHoldsNoConfirmationBack() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            ahead(java.time.Duration.ofDays(30))
            r.d.handle(r.v.msg(r.old.seal(message())))
            take(r.new, "hs.confirm") // its time and the minute's start are 30 days ahead
            clockAheadMs = 0
            r.d.tickConfirm()
            take(r.new, "hs.confirm")
            r.d.handle(r.v.msg(r.old.seal(message())))
            take(r.new, "hs.confirm")
        }
    }

    /**
     * The refusal floor is in the same write as the refused entry's removal (review L3): no saved state is ever without
     * the hs.confirm and still with the old time.
     */
    @Test
    fun theFloorIsSavedWithTheRefusedEntrysRemoval() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val r = rekeyed(this, store)
            ahead(java.time.Duration.ofDays(12).plusSeconds(60))
            refuseDeposits = RelayException.TOKEN_REVOKED
            val before = store.saved.size
            r.d.tickConfirm()
            val floor = VaultDevice.CONFIRM_RESEND.minus(VaultDevice.RECONFIRM_EVERY).toMillis()
            val after = store.saved.drop(before)
            val queued = after.first { st -> st.outbox.any { it.type == "hs.confirm" } }
            val removal = after.first { st -> st.outbox.none { it.type == "hs.confirm" } }
            assertTrue("queued first", after.indexOf(queued) < after.indexOf(removal))
            assertTrue("the floor in the removal's own write", removal.vault!!.confirmAtMs!! <= deviceNow().toEpochMilli() - floor)
            refuseDeposits = null
        }
    }

    /** A confirmation that cannot be queued (its save fails) is not counted: the time of the last one is restored. */
    @Test
    fun aConfirmationThatCannotBeQueuedKeepsTheLastTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = RecordingFlakyStore()
            val r = rekeyed(this, store)
            val last = r.d.confirmState.second
            ahead(java.time.Duration.ofDays(12).plusSeconds(60))
            store.fail = true
            r.d.tickConfirm()
            assertEquals(last, r.d.confirmState.second)
            assertEquals(0, confirmsQueued(r.d))
            noConfirm(r.new, 300)
            store.fail = false
            r.d.tickConfirm()
            take(r.new, "hs.confirm")
        }
    }

    /**
     * A phone clock set 60 days ahead (the wall clock only: no time passed) destroys no key: the kept confirmed
     * epoch is only hidden while it reads past its 48 days, collection starts prune by the vault's time, and once the clock is
     * back a message under that epoch opens again and brings hs.confirm.
     */
    @Test
    fun aClockSetFarAheadDestroysNoKeptEpoch() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            ahead(java.time.Duration.ofDays(60))
            r.d.tickConfirm()
            r.d.tickConfirm()
            assertNotNull(
                "the kept epoch is still in the saved keyring",
                Keyring.import(Base64s.decodeStd(savedState(r.store).vault!!.sessions)).find(r.old.id, Instant.EPOCH),
            )
            clockAheadMs = 0
            // The vault's message under the kept epoch, stamped by the vault's (real) clock.
            r.d.handle(r.v.msg(r.old.seal(message("after the clock", at = Instant.now()))))
            assertEquals(
                "after the clock",
                VaultJson.str(r.d.awaitEvent("message.new", java.time.Duration.ofSeconds(2)) { VaultJson.str(it, "text") == "after the clock" }.body, "text"),
            )
            take(r.new, "hs.confirm")
        }
    }

    /**
     * After a restart nothing of the vault's time is known yet: a clock set far ahead destroys no key at a
     * collection start (nothing is destroyed before a message from the vault shows its time).
     */
    @Test
    fun aClockAheadAtARestartDestroysNoKeptEpoch() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            ahead(java.time.Duration.ofDays(60))
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            again.tickConfirm()
            assertNotNull(
                "the kept epoch is still in the saved keyring",
                Keyring.import(Base64s.decodeStd(savedState(r.store).vault!!.sessions)).find(r.old.id, Instant.EPOCH),
            )
        }
    }

    private fun keptInFile(r: Rekeyed) =
        Keyring.import(Base64s.decodeStd(savedState(r.store).vault!!.sessions)).find(r.old.id, Instant.EPOCH) != null

    /**
     * 40 days really pass, and the phone's clock reads 50: a message under the kept confirmed epoch
     * (life 48 days by the phone's count), stamped by the vault's clock, still opens (it is not hidden by the clock alone)
     * and brings hs.confirm, and handling it destroys nothing.
     */
    @Test
    fun aMessageUnderTheKeptEpochOpensWhileTheClockIsAhead() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            elapsed += java.time.Duration.ofDays(40).toMillis()
            ahead(java.time.Duration.ofDays(50))
            val vaultAt = Instant.now().plus(java.time.Duration.ofDays(40))
            r.d.handle(r.v.msg(r.old.seal(message("day 40", at = vaultAt))))
            assertEquals(
                "day 40",
                VaultJson.str(r.d.awaitEvent("message.new", java.time.Duration.ofSeconds(2)) { VaultJson.str(it, "text") == "day 40" }.body, "text"),
            )
            take(r.new, "hs.confirm")
            assertTrue("the kept epoch is still in the saved keyring", keptInFile(r))
        }
    }

    /**
     * Before the vault's time is known, an envelope addressed to a retained epoch only the clock hides that does not open
     * under that epoch's key (altered in transit) is dropped, as any envelope that does not open: not left for redelivery.
     */
    @Test
    fun anEnvelopeThatDoesNotOpenUnderAHiddenEpochIsDropped() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            ahead(java.time.Duration.ofDays(50))
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            val raw = r.old.seal(message("altered", at = Instant.now()))
            raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 1).toByte()
            val m = r.v.msg(raw)
            again.handle(m) // dropped: no LeaveUnacked
            assertNotNull("recorded as seen", savedState(r.store).seen[m.msgId])
        }
    }

    /**
     * After a restart the vault's time is not known yet: a message under the kept epoch that only the
     * phone's clock (set past the epoch's life) hides is left unacked, never dropped, and opens once the clock is back.
     */
    @Test
    fun aMessageUnderAHiddenEpochIsLeftForRedelivery() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            ahead(java.time.Duration.ofDays(50))
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            val m = r.v.msg(r.old.seal(message("hidden", at = Instant.now())))
            assertThrows(LeaveUnacked::class.java) { runBlocking { again.handle(m) } }
            assertNull("not recorded as seen", savedState(r.store).seen[m.msgId])
            clockAheadMs = 0
            again.handle(m) // the relay's redelivery
            assertEquals(
                "hidden",
                VaultJson.str(again.awaitEvent("message.new", java.time.Duration.ofSeconds(2)) { VaultJson.str(it, "text") == "hidden" }.body, "text"),
            )
        }
    }

    /**
     * After a restart with the vault's time not known, 40 days really pass and the phone's clock reads 50: a message under
     * the kept confirmed epoch (48 days by the phone's count) shows the vault's time itself, by its own authenticated ts, and
     * is handled at once. Nothing else from the vault is needed, and the clock need not come back.
     */
    @Test
    fun aMessageUnderAHiddenEpochShowsTheVaultsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            elapsed += java.time.Duration.ofDays(40).toMillis()
            ahead(java.time.Duration.ofDays(40))
            val vaultAt = deviceNow()
            ahead(java.time.Duration.ofDays(10)) // the wall clock only
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            again.handle(r.v.msg(r.old.seal(message("hidden", at = vaultAt))))
            assertEquals(
                "hidden",
                VaultJson.str(again.awaitEvent("message.new", java.time.Duration.ofSeconds(2)) { VaultJson.str(it, "text") == "hidden" }.body, "text"),
            )
            assertTrue("the kept epoch is still in the saved keyring", keptInFile(r))
        }
    }

    /**
     * After a restart, 49 days really pass: a message under the kept confirmed epoch is past its 48 days by its own ts too,
     * so it is still hidden once that ts is the keys' clock, and is left for redelivery, not handled; its redelivery finds
     * the vault's time known and the key destroyed, and drops it.
     */
    @Test
    fun aMessagePastItsEpochsLifeByItsOwnTimeIsLeftForRedelivery() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            elapsed += java.time.Duration.ofDays(49).toMillis()
            ahead(java.time.Duration.ofDays(49))
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            val m = r.v.msg(r.old.seal(message("late", at = deviceNow())))
            assertThrows(LeaveUnacked::class.java) { runBlocking { again.handle(m) } }
            assertNull("not recorded as seen", savedState(r.store).seen[m.msgId])
            again.handle(m) // the relay's redelivery: dropped, the key past its life by the vault's time
            assertFalse("the kept epoch is destroyed", keptInFile(r))
        }
    }

    /**
     * After a restart with the vault's time not known, 40 days really pass and the phone's clock reads 50: the vault's rekey
     * under the kept confirmed epoch (48 days by the phone's count) shows the vault's time itself and is answered: one
     * responder, saved, and its hs.resp deposited. (What the vault then makes of an hs.resp stamped by a clock 10 days ahead
     * is its own time check's, as for anything such a phone sends.)
     */
    @Test
    fun aRekeyUnderAHiddenConfirmedEpochIsAnswered() = runBlocking<Unit> {
        withTimeout(30_000) {
            tokenLife = java.time.Duration.ofDays(60)
            val r = rekeyed(this)
            r.d.stop()
            elapsed += java.time.Duration.ofDays(40).toMillis()
            ahead(java.time.Duration.ofDays(40))
            val vaultAt = deviceNow()
            ahead(java.time.Duration.ofDays(10)) // the wall clock only
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            val ini = r.v.rekeyInit(again, under = r.old, at = vaultAt)
            again.handle(r.v.msg(ini.envelope()))
            // Read at the phone's own clock: only the rekey's hs.resp completes the vault's handshake.
            val sent = generateSequence { deposits.poll(2, TimeUnit.SECONDS)?.second }.toList()
            assertTrue("the hs.resp is deposited", sent.any { runCatching { ini.handleResp(it, again.relayAddr.pk(), deviceNow()) }.isSuccess })
            assertEquals("one responder, saved", 1, savedState(r.store).vault!!.awaiting.size)
        }
    }

    /**
     * With the vault's time known, the phone's clock jumps 10 days ahead and a message under the current epoch releases the
     * kept one: its 16 days count from the vault's time, not the phone's, so 17 real days later it is gone.
     */
    @Test
    fun aReleaseWithTheClockAheadCountsFromTheVaultsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            val vaultAt = deviceNow()
            ahead(java.time.Duration.ofDays(10)) // the wall clock only
            runCatching { r.d.handle(r.v.msg(r.new.seal(message("under the new epoch", at = vaultAt)))) }
            clockAheadMs = 0
            elapsed += java.time.Duration.ofDays(17).toMillis()
            ahead(java.time.Duration.ofDays(17))
            runCatching { r.d.handle(r.v.msg(r.new.seal(message("later", at = deviceNow())))) }
            assertFalse("the released epoch ends 16 days after the vault's time", keptInFile(r))
        }
    }

    /**
     * A message handled, 7 real days, then the phone's clock 10 days ahead while a message arrives (its own time, the vault's,
     * still passes): the first message's mark is 17 days old by the phone's clock, but not by the vault's, so it is kept.
     * Once the clock is back the vault deposits the first message again (a new msg_id, the same inner): it is not handled
     * a second time.
     */
    @Test
    fun aClockAheadAndBackForgetsNoHandledMessage() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            val once = message("once")
            r.d.handle(r.v.msg(r.new.seal(once)))
            r.d.awaitEvent("message.new", java.time.Duration.ofSeconds(2)) { VaultJson.str(it, "text") == "once" }
            elapsed += java.time.Duration.ofDays(7).toMillis()
            ahead(java.time.Duration.ofDays(7))
            val vaultAt = deviceNow()
            ahead(java.time.Duration.ofDays(10)) // the wall clock only
            r.d.handle(r.v.msg(r.new.seal(message("between", at = vaultAt))))
            ahead(java.time.Duration.ofDays(-10)) // and back
            r.d.handle(r.v.msg(r.new.seal(once)))
            val again = runCatching {
                r.d.awaitEvent("message.new", java.time.Duration.ofSeconds(1)) { VaultJson.str(it, "text") == "once" }
            }
            assertTrue("not handled a second time", again.isFailure)
        }
    }

    /**
     * A message handled with the phone's clock 4 minutes behind (within the future skew, so it is taken; its mark would be
     * written 4 minutes early), then the clock is corrected and 16 days less 2 minutes really pass: the vault deposits it
     * again (a new msg_id, the same inner, still within its own 16 days), and it is not handled a second time.
     */
    @Test
    fun aClockBehindThenCorrectedForgetsNoHandledMessage() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            val vaultAt = deviceNow()
            ahead(java.time.Duration.ofMinutes(-4)) // the wall clock only
            val once = message("once", at = vaultAt)
            r.d.handle(r.v.msg(r.new.seal(once)))
            r.d.awaitEvent("message.new", java.time.Duration.ofSeconds(2)) { VaultJson.str(it, "text") == "once" }
            ahead(java.time.Duration.ofMinutes(4)) // corrected
            val passed = java.time.Duration.ofDays(16).minusMinutes(2)
            elapsed += passed.toMillis()
            ahead(passed)
            r.d.handle(r.v.msg(r.new.seal(message("between", at = deviceNow())))) // a later message prunes the marks
            r.d.handle(r.v.msg(r.new.seal(once)))
            val again = runCatching {
                r.d.awaitEvent("message.new", java.time.Duration.ofSeconds(1)) { VaultJson.str(it, "text") == "once" }
            }
            assertTrue("not handled a second time", again.isFailure)
        }
    }

    /**
     * With the phone's clock 60 days behind, a message under the current epoch releases the kept one:
     * its 16 days count from the vault's time, not the phone's, so once the clock is corrected it is not destroyed at once.
     */
    @Test
    fun aReleaseWithTheClockBehindKeepsItsSixteenDays() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            ahead(java.time.Duration.ofDays(-60))
            runCatching { r.d.handle(r.v.msg(r.new.seal(message("under the new epoch", at = Instant.now())))) }
            clockAheadMs = 0
            r.d.tickConfirm()
            assertTrue("the released epoch keeps its 16 days", keptInFile(r))
        }
    }

    /**
     * After a restart with the clock 10 days behind, the first message (under the current epoch)
     * releases the kept one before any vault time is known: its 16 days count from the message's own ts, so once the clock
     * is corrected and the vault's time shows, it is kept.
     */
    @Test
    fun aReleaseBeforeTheVaultsTimeIsKnownCountsFromTheMessage() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            ahead(java.time.Duration.ofDays(-10)) // within the stamp's cap (16 days + skew past the phone's time)
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            runCatching { again.handle(r.v.msg(r.new.seal(message("first", at = Instant.now())))) }
            clockAheadMs = 0
            ahead(java.time.Duration.ofDays(10)) // 10 real days pass (a release counted from the phone's time ends at 6)
            again.handle(r.v.msg(r.new.seal(message("second", at = deviceNow()))))
            assertTrue("the released epoch keeps its 16 days", keptInFile(r))
        }
    }

    /**
     * The activation's prune: the kept epoch is released (16 days), 10 real days pass, the vault
     * rekeys with the clocks in step, then the phone's clock jumps 8 days before hs.fin. The activation destroys nothing the
     * vault's time still keeps.
     */
    @Test
    fun anActivationWithTheClockJumpedAheadDestroysNoKeptEpoch() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.handle(r.v.msg(r.new.seal(message("confirms the new epoch"))))
            elapsed += java.time.Duration.ofDays(10).toMillis()
            ahead(java.time.Duration.ofDays(10))
            val at = deviceNow()
            val ini = r.v.rekeyInit(r.d, under = r.new, at = at)
            r.d.handle(r.v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, r.d.relayAddr.pk(), at)
            ahead(java.time.Duration.ofDays(8)) // the wall clock only
            r.d.handle(r.v.msg(res.fin))
            assertTrue("the released epoch is still in the saved keyring", keptInFile(r))
        }
    }

    /**
     * A rekey's verified hs.init shows the vault's time: after a restart in which 49 days really
     * passed, the kept epoch past its life goes at that rekey, with no other message.
     */
    @Test
    fun aRekeyInitShowsTheVaultsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            ahead(java.time.Duration.ofDays(49))
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            val ini = r.v.rekeyInit(again, under = r.new)
            again.handle(r.v.msg(ini.envelope()))
            assertTrue("destroyed at the rekey's hs.init", !keptInFile(r))
        }
    }

    /**
     * A rekey's verified hs.fin shows the vault's time: the vault's rekey comes a minute before the
     * kept epoch's 48 days end, the phone restarts (the hs.init's time is not kept), and its hs.fin, minutes later and past
     * the 48 days, destroys the kept epoch at the activation.
     */
    @Test
    fun aRekeyFinShowsTheVaultsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            tokenLife = java.time.Duration.ofDays(60)
            val r = rekeyed(this)
            elapsed += java.time.Duration.ofDays(48).minusMinutes(1).toMillis() // real time: both clocks move
            ahead(java.time.Duration.ofDays(48).minusMinutes(1))
            val at = deviceNow()
            val ini = r.v.rekeyInit(r.d, under = r.new, at = at)
            r.d.handle(r.v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, r.d.relayAddr.pk(), at)
            assertTrue("setup: still kept before the 48 days end", keptInFile(r))
            r.d.stop()
            ahead(java.time.Duration.ofMinutes(3))
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            again.handle(r.v.msg(res.fin))
            assertTrue("destroyed at the rekey's hs.fin", !keptInFile(r))
        }
    }

    /**
     * The plain activation (the current epoch unconfirmed, so no kept one is made
     * at it): 40 real days pass, the vault rekeys with the clocks in step, the phone's clock jumps 10 days before hs.fin, and the
     * kept confirmed epoch (life 48 days) the vault's time still keeps is not destroyed.
     */
    @Test
    fun aPlainActivationWithTheClockJumpedAheadDestroysNoKeptEpoch() = runBlocking<Unit> {
        withTimeout(30_000) {
            tokenLife = java.time.Duration.ofDays(60)
            val r = rekeyed(this)
            elapsed += java.time.Duration.ofDays(40).toMillis()
            ahead(java.time.Duration.ofDays(40))
            val at = deviceNow()
            val ini = r.v.rekeyInit(r.d, under = r.old, at = at) // under the confirmed epoch: it stays kept, nothing confirms the new one
            r.d.handle(r.v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, r.d.relayAddr.pk(), at)
            ahead(java.time.Duration.ofDays(10)) // the wall clock only
            r.d.handle(r.v.msg(res.fin))
            take(res.epoch, "hs.confirm") // activated
            assertTrue("the kept epoch is still in the saved keyring", keptInFile(r))
        }
    }

    /**
     * A key's life counts from the vault's time at activation, also with the clock behind: 4 minutes behind at hs.fin (within
     * the future skew), then corrected, the kept confirmed epoch stays until the vault's 48 days, not 4 minutes less.
     */
    @Test
    fun theKeptEpochsLifeCountsFromTheVaultsTimeWithTheClockBehind() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val old = v.keyring.current()!!
            val at = deviceNow()
            val ini = v.rekeyInit(d, at = at)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), at)
            ahead(java.time.Duration.ofMinutes(-4)) // the wall clock only, before hs.fin
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
            fun kept() = Keyring.import(Base64s.decodeStd(savedState(store).vault!!.sessions)).find(old.id, Instant.EPOCH) != null
            assertTrue("setup: the confirmed epoch is kept", kept())
            ahead(java.time.Duration.ofMinutes(4)) // corrected
            val passed = java.time.Duration.ofDays(48).minusMinutes(2)
            elapsed += passed.toMillis()
            ahead(passed)
            d.tickConfirm()
            assertTrue("kept until the vault's 48 days", kept())
            elapsed += java.time.Duration.ofMinutes(3).toMillis()
            ahead(java.time.Duration.ofMinutes(3))
            d.tickConfirm()
            assertTrue("gone after them", !kept())
        }
    }

    /**
     * A key's life counts from the vault's time at activation: with the clock 10
     * days ahead at hs.fin, the kept confirmed epoch still goes once the vault's time passes its 48 days (not 58).
     */
    @Test
    fun theKeptEpochsLifeCountsFromTheVaultsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            val old = v.keyring.current()!!
            val at = deviceNow()
            val ini = v.rekeyInit(d, at = at)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), at)
            ahead(java.time.Duration.ofDays(10)) // the wall clock only, before hs.fin
            d.handle(v.msg(res.fin))
            expectConfirm(res.epoch)
            fun kept() = Keyring.import(Base64s.decodeStd(savedState(store).vault!!.sessions)).find(old.id, Instant.EPOCH) != null
            assertTrue("setup: the confirmed epoch is kept", kept())
            clockAheadMs = 0
            elapsed += java.time.Duration.ofDays(49).toMillis()
            ahead(java.time.Duration.ofDays(49))
            d.tickConfirm()
            assertTrue("gone at the vault's 48 days", !kept())
        }
    }

    /**
     * A clock jumped 20 days ahead aborts no responder awaiting its hs.fin: not at a restart while ahead
     * (restoreAwaiting), nor when an hs.fin under it arrives meanwhile (pruneAwaiting; that hs.fin, too old by the jumped
     * clock, is dropped); once the clock is back the vault's hs.fin completes the rekey.
     */
    @Test
    fun aClockJumpAbortsNoAwaitingRekey() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val ini = v.rekeyInit(d)
            d.handle(v.msg(ini.envelope()))
            val res = ini.handleResp(nextDeposit().second, d.relayAddr.pk(), deviceNow())
            d.stop()
            ahead(java.time.Duration.ofDays(20))
            val again = VaultDevice.load(config(store), secrets)!!
            assertEquals("restored", 1, savedState(store).vault!!.awaiting.size)
            runCatching { again.handle(v.msg(res.fin)) }
            clockAheadMs = 0
            again.handle(v.msg(res.fin)) // the vault's hs.fin again
            expectConfirm(res.epoch)
        }
    }

    /**
     * A responder whose hs.fin never comes ends at HANDSHAKE_TTL by the vault's time: 17
     * real days pass and a message from the vault (its time) ends it at the prune after handling.
     */
    @Test
    fun anAwaitingRekeyEndsAtItsTtlByTheVaultsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val (d, v) = pairedDevice(this, store)
            d.handle(v.msg(v.rekeyInit(d).envelope()))
            nextDeposit() // its hs.resp; no hs.fin ever comes
            assertEquals("setup: awaiting", 1, savedState(store).vault!!.awaiting.size)
            elapsed += java.time.Duration.ofDays(17).toMillis()
            ahead(java.time.Duration.ofDays(17))
            d.handle(v.seal("message.new", """{"connection_id":"c1","message_id":"m1","direction":"in","text":"hi","sent_at":"x"}"""))
            assertTrue("ended at its 16 days", savedState(store).vault!!.awaiting.isEmpty())
        }
    }

    /**
     * A handshake's stamp moves the keys' clock only: the settlement clock of §11.14.9
     * ([VaultDevice.vaultNow]) is as on master, unchanged by a rekey hs.init stamped a day ahead of it.
     */
    @Test
    fun aHandshakeStampDoesNotMoveTheSettlementClock() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val before = d.vaultNow()
            ahead(java.time.Duration.ofDays(1)) // the wall clock only
            d.handle(v.msg(v.rekeyInit(d, at = deviceNow()).envelope()))
            assertEquals("the settlement clock is unchanged", before, d.vaultNow())
        }
    }

    /**
     * A release under a stamp far in the future is capped: its base is never later than
     * the vault's time + 16 days + skew, so the released epoch goes once real time passes that, not at the stamp's date.
     */
    @Test
    fun aReleaseUnderAFarFutureStampIsCapped() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            runCatching { r.d.handle(r.v.msg(r.new.seal(message("far ahead", at = deviceNow().plus(java.time.Duration.ofDays(100)))))) }
            elapsed += java.time.Duration.ofDays(33).toMillis()
            ahead(java.time.Duration.ofDays(33))
            r.d.handle(r.v.msg(r.new.seal(message("now"))))
            assertTrue("gone at the capped time, not the stamp's", !keptInFile(r))
        }
    }

    /**
     * A new pairing's activation (handleResp) prunes by the keys' clock: 40 real days
     * pass, the phone starts a new pairing, and its clock jumps 10 days before the vault's hs.resp arrives. The kept confirmed
     * epoch (life 48 days) the vault's time still keeps is not destroyed.
     */
    @Test
    fun aNewPairingWithTheClockJumpedAheadDestroysNoKeptEpoch() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            elapsed += java.time.Duration.ofDays(40).toMillis()
            ahead(java.time.Duration.ofDays(40))
            val at = deviceNow()
            async(Dispatchers.IO) { runCatching { r.d.completeEnrollment(java.time.Duration.ofSeconds(2)) } }
            val resp = r.v.respond(nextDeposit().second, r.d, at)
            ahead(java.time.Duration.ofDays(10)) // the wall clock only
            r.d.handle(resp)
            nextDeposit() // its hs.fin: the new pairing's epoch is active
            assertTrue("the kept epoch is still in the saved keyring", keptInFile(r))
        }
    }

    /**
     * The hs.resp's verified ts moves the keys' clock: after a restart (nothing of the
     * vault's time known), with 49 real days past, a new pairing's hs.resp shows the vault's time, and its activation destroys
     * the kept epoch past its 48 days.
     */
    @Test
    fun aNewPairingsRespShowsTheVaultsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            ahead(java.time.Duration.ofDays(49))
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            async(Dispatchers.IO) { runCatching { again.completeEnrollment(java.time.Duration.ofSeconds(2)) } }
            val resp = r.v.respond(nextDeposit().second, again, deviceNow())
            again.handle(resp)
            nextDeposit() // its hs.fin
            assertTrue("destroyed at the new pairing's activation", !keptInFile(r))
        }
    }

    /**
     * After a restart in which 49 days really passed, a message from the vault shows its time, and the
     * kept epoch past its life is destroyed.
     */
    @Test
    fun anEpochPastItsLifeGoesOnceTheVaultShowsItsTime() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            r.d.stop()
            ahead(java.time.Duration.ofDays(49))
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            again.tickConfirm()
            assertTrue("nothing destroyed before the vault's time is known", keptInFile(r))
            again.handle(r.v.msg(r.new.seal(message("now", at = deviceNow()))))
            assertTrue("destroyed once the vault's time shows its life is over", !keptInFile(r))
        }
    }

    /** The kept epoch's 48 days (§6.3.1 table): on day 47 a message under it still brings hs.confirm; on day 49 it no longer opens. */
    @Test
    fun theConfirmedEpochKeepsItsKeysFortyEightDays() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            // Real time passes (the monotonic clock too): the vault's time, as this phone counts it, keeps up.
            ahead(java.time.Duration.ofDays(47))
            elapsed += java.time.Duration.ofDays(47).toMillis()
            r.d.handle(r.v.msg(r.old.seal(message("day 47"))))
            take(r.new, "hs.confirm")
            // It opened (not only the 12-day re-send): its receive key is still kept.
            assertEquals("day 47", VaultJson.str(r.d.awaitEvent("message.new", java.time.Duration.ofSeconds(2)) { VaultJson.str(it, "text") == "day 47" }.body, "text"))
            ahead(java.time.Duration.ofDays(2))
            elapsed += java.time.Duration.ofDays(2).toMillis()
            r.d.handle(r.v.msg(r.old.seal(message("late"))))
            noConfirm(r.new)
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { r.d.awaitEvent("message.new", java.time.Duration.ofMillis(200)) { VaultJson.str(it, "text") == "late" } }
            }
        }
    }

    /** Every sealed message carries the inner `features` (§10.8 "On every message"): a request, one sent once, an outbox message. */
    @Test
    fun everyMessageToTheVaultCarriesTheFeatures() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            val once = async(Dispatchers.IO) { d.opOnce("vault.status") }
            val r1 = v.open(nextDeposit().second)
            assertEquals("vault.status" to listOf("approval_document", "hs_confirm"), r1.type to r1.features)
            d.handle(v.seal("vault.status", "{}", re = r1.id, status = Inner.STATUS_OK))
            once.await()
            val op = async(Dispatchers.IO) { d.op("vault.status") }
            val r2 = v.open(nextDeposit().second)
            assertEquals(listOf("approval_document", "hs_confirm"), r2.features)
            d.handle(v.seal("vault.status", "{}", re = r2.id, status = Inner.STATUS_OK))
            op.await()
            d.send("call.end")
            assertEquals(listOf("approval_document", "hs_confirm"), v.open(nextDeposit().second).features)
            // An answer the device sends (a token refresh's).
            d.handle(v.seal("relay.token.refresh", "{}"))
            assertEquals(listOf("approval_document", "hs_confirm"), v.open(nextDeposit().second).features)
        }
    }

    /** An hs.confirm not yet deposited is still in the outbox after a restart (an outbox type), and goes at the next flush. */
    @Test
    fun anUndeliveredConfirmationSurvivesARestart() = runBlocking<Unit> {
        withTimeout(30_000) {
            val r = rekeyed(this)
            refuseStatus = 503
            refuseDeposits = "unavailable"
            r.d.handle(r.v.msg(r.old.seal(message())))
            r.d.stop()
            val again = VaultDevice.load(config(r.store), r.secrets)!!
            assertEquals(listOf("hs.confirm"), again.outboxEntries.map { it.type })
            refuseDeposits = null
            deposits.clear()
            again.flushOutbox()
            take(r.new, "hs.confirm")
            assertTrue(again.outboxEntries.isEmpty())
        }
    }

    /** An `hs.confirm` from the vault is ignored: not an event, nothing answered, nothing confirmed by it beyond its epoch. */
    @Test
    fun anHsConfirmFromTheVaultIsIgnored() = runBlocking<Unit> {
        withTimeout(30_000) {
            val (d, v) = pairedDevice(this)
            d.handle(v.seal("hs.confirm", "{}"))
            assertThrows(kotlinx.coroutines.TimeoutCancellationException::class.java) {
                runBlocking { d.awaitEvent("hs.confirm", java.time.Duration.ofMillis(200)) }
            }
            assertNull(deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** A state stored before release 29 (no `confirmed`, no `confirmAtMs`) still reads. */
    @Test
    fun aStateWithoutTheConfirmMembersStillReads() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            d.stop()
            val json = String(store.load()!!)
            assertTrue(json.contains("\"confirmed\":null") && json.contains("\"confirmAtMs\":null"))
            store.save(json.replace(",\"confirmed\":null", "").replace(",\"confirmAtMs\":null", "").toByteArray())
            val again = VaultDevice.load(config(store), secrets)!!
            assertEquals(null to null, again.confirmState)
            val op = async(Dispatchers.IO) { again.op("vault.status") }
            val req = v.open(nextDeposit().second)
            again.handle(v.seal("vault.status", "{}", re = req.id, status = Inner.STATUS_OK))
            op.await()
        }
    }

    // --- calls, C4: call.update end to end (VAULT-MESSAGING 0.98.0 §10.10 "Changing a call") ---

    /** [peer]'s device's `call.update`, vouched by its vault, as this app's vault passes it on. */
    @Suppress("LongParameterList")
    private fun peerUpdate(
        peer: CallPeer,
        callId: String,
        seq: Int,
        role: String,
        p: CallWire.Parties,
        now: Instant = Instant.now(),
        signedSeq: Int = seq,
    ): String {
        val signed = if (role == "offer") CallWire.ROLE_UPDATE_OFFER else CallWire.ROLE_UPDATE_ANSWER
        val b = JsonBuilder().string("call_id", callId).raw("seq", seq.toString()).string("role", role).string("media", "audio").string("sdp", sdp)
        if (role == "offer") b.string("exp", ts(now.plusSeconds(30))).string("now", ts(now))
        return peer.vouched(b, CallWire.updateMessage(signed, callId, signedSeq.toLong(), "audio", p)).build()
    }

    /** The update this device sent: its fields, and `update_sig` by this device's key over the expected transcript. */
    private fun assertSentUpdate(body: com.vettid.core.crypto.json.JsonObject, secrets: DeviceSecrets, callId: String, seq: Int, role: String, signedRole: String, p: CallWire.Parties) {
        assertEquals(callId, body.string("call_id"))
        assertEquals(seq.toLong(), body.uint("seq", 1, 65_535))
        assertEquals(role, body.string("role"))
        assertEquals("audio", body.string("media"))
        val sig = body.base64("update_sig", 64)
        val mu = CallWire.updateMessage(signedRole, callId, seq.toLong(), "audio", p)
        assertTrue("update_sig over mu", com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, mu, sig))
        for (other in listOf(
            CallWire.updateMessage(signedRole, callId, seq.toLong() + 1, "audio", p),
            CallWire.updateMessage(signedRole, callId, seq.toLong(), "video", p),
            CallWire.updateMessage(if (signedRole == CallWire.ROLE_UPDATE_OFFER) CallWire.ROLE_UPDATE_ANSWER else CallWire.ROLE_UPDATE_OFFER, callId, seq.toLong(), "audio", p),
        )) {
            assertTrue("not over another seq, media or role", !com.vettid.core.crypto.Ed25519.verify(secrets.identity.publicKey, CallWire.LABEL_SHARE, other, sig))
        }
    }

    /**
     * The caller's side: the call accepted in form 2 can be updated, pinned to the device that signed the answer (not
     * the callee's vault, not this device); its update offer is signed over the update's transcript and returns the
     * vault's window; the callee's answer is checked on arrival, and one for another `seq` is refused.
     */
    @OptIn(MadeByCallApi::class)
    @Test
    fun aFormTwoCallersUpdatesEndToEnd() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val api = VaultApi(d)
            val peer = CallPeer()
            val starting = async(Dispatchers.IO) { api.callStart("conn-1", sdp, MediaSuite.entries, peerIk = peer.vault.publicKey) }
            val req = v.open(nextDeposit().second)
            val b = StrictJson.parseObject(req.body)
            val callId = b.string("call_id")
            val ek = b.base64("ek", 1216)
            val p = CallWire.Parties(v.ik.publicKey, peer.vault.publicKey)
            val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            d.handle(v.seal("call.start", v.ice(JsonBuilder().string("call_id", callId).string("exp", ts(exp)), callId).build(), re = req.id, status = Inner.STATUS_OK))
            val call = starting.await()
            d.handle(v.seal("call.answer", form2Answer(peer, callId, ek, p)))
            val accepted = api.callAccept(call, d.awaitEvent("call.answer"), peer.pinned)
            accepted.keys.destroy()

            val u = checkNotNull(accepted.updates)
            assertTrue(u.caller)
            assertTrue("pinned to the answering device", u.peerDeviceIk.contentEquals(peer.device.publicKey))
            assertTrue("not its vault", !u.peerDeviceIk.contentEquals(peer.vault.publicKey))
            assertTrue(u.peerIk.contentEquals(peer.vault.publicKey))

            // (GC #21354) This device's own SDP is checked before anything is signed: a video update with no video section
            // is refused, and nothing is deposited.
            assertThrows(CallMessageException::class.java) {
                runBlocking { api.callUpdateOffer(u, 1, "video", sdp, emptyList(), java.time.Duration.ofSeconds(10)) }
            }
            assertEquals("nothing deposited", null, deposits.poll(300, TimeUnit.MILLISECONDS))

            // This device's offer.
            val offering = async(Dispatchers.IO) { api.callUpdateOffer(u, 1, "audio", sdp, emptyList(), java.time.Duration.ofSeconds(10)) }
            val up = v.open(nextDeposit().second)
            assertEquals("call.update", up.type)
            assertSentUpdate(StrictJson.parseObject(up.body), secrets, callId, 1, "offer", CallWire.ROLE_UPDATE_OFFER, p)
            val now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            d.handle(v.seal("call.update", JsonBuilder().string("exp", ts(now.plusSeconds(30))).string("now", ts(now)).build(), re = up.id, status = Inner.STATUS_OK))
            assertEquals(java.time.Duration.ofSeconds(30), offering.await().lasts)
            // (GC #21779) This device's own update: one whose SDP does not match its media is refused, nothing deposited.
            val video = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendrecv\r\na=rtpmap:96 VP8/90000\r\n"
            val refused = assertThrows(CallMessageException::class.java) {
                runBlocking { api.callUpdateOffer(u, 2, "audio", sdp + video, emptyList(), java.time.Duration.ofSeconds(10)) }
            }
            assertEquals("call: sdp", refused.message)
            assertEquals("nothing deposited", null, deposits.poll(300, TimeUnit.MILLISECONDS))

            // The callee's answer: checked on arrival; one signed for another seq is refused.
            d.handle(v.seal("call.update", peerUpdate(peer, callId, 1, "answer", p)))
            val got = api.callUpdateIn(d.awaitEvent("call.update"), u, peer.pinned)
            assertEquals(1, got.seq)
            assertEquals("answer", got.role)
            d.handle(v.seal("call.update", peerUpdate(peer, callId, 2, "answer", p, signedSeq = 1)))
            val moved = d.awaitEvent("call.update")
            assertThrows(CallMessageException::class.java) { api.callUpdateIn(moved, u, peer.pinned) }
        }
    }

    /**
     * The callee's side: the form 2 offer can be updated, pinned to the device that signed the offer; the caller's
     * update offer is checked on arrival with its window; this device's answer is signed over the answer's transcript.
     */
    @OptIn(MadeByCallApi::class)
    @Test
    fun aFormTwoCalleesUpdatesEndToEnd() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val api = VaultApi(d)
            val peer = CallPeer()
            val callId = Ulid.new()
            val offerKey = CallWire.newOfferKey()
            val ek = offerKey.publicKey.bytes()
            val p = CallWire.Parties(peer.vault.publicKey, v.ik.publicKey)
            val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val m2 = CallWire.offerMessage2(callId, "audio", listOf(1), p, ek)
            val offer = peer.vouched(
                v.ice(JsonBuilder().string("call_id", callId).string("connection_id", "conn-1").string("media", "audio")
                    .string("sdp", CallMedia.sdpWithOffer(sdp, listOf(1))).base64("ek", ek).string("exp", ts(exp)), callId),
                CallWire.shareMessage("offer", callId, "audio", ek),
            ).raw("suites", "[1]").base64("device_sig2", CallWire.signShare(peer.device, m2))
                .base64("vault_sig2", peer.vault.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(peer.device.publicKey, m2))).build()
            d.handle(v.seal("call.offer", offer))
            val call = api.callIncoming(d.awaitEvent("call.offer"), peer.pinned)
            val u = checkNotNull(call.updates)
            assertTrue(!u.caller)
            assertTrue("pinned to the offering device", u.peerDeviceIk.contentEquals(peer.device.publicKey))
            assertTrue("not its vault", !u.peerDeviceIk.contentEquals(peer.vault.publicKey))
            assertTrue(u.peerIk.contentEquals(peer.vault.publicKey))

            // The caller's offer: checked on arrival, with its window.
            d.handle(v.seal("call.update", peerUpdate(peer, callId, 1, "offer", p)))
            val got = api.callUpdateIn(d.awaitEvent("call.update"), u, peer.pinned)
            assertEquals(java.time.Duration.ofSeconds(30), got.window?.lasts)

            // This device's answer.
            val answering = async(Dispatchers.IO) { api.callUpdateAnswer(u, 1, "audio", sdp, emptyList(), java.time.Duration.ofSeconds(10)) }
            val up = v.open(nextDeposit().second)
            assertSentUpdate(StrictJson.parseObject(up.body), secrets, callId, 1, "answer", CallWire.ROLE_UPDATE_ANSWER, p)
            d.handle(v.seal("call.update", "{}", re = up.id, status = Inner.STATUS_OK))
            answering.await()
        }
    }

    /**
     * (C4, the pair on #473) The vault client ties a call's SDP to its signed `media`: a `call.start` whose SDP does not
     * carry its media is refused before anything is signed or sent; a `call.offer` likewise before it rings; a well-formed
     * video offer rings, as a video call; and this device's own answer and update are tied the same way.
     */
    @OptIn(MadeByCallApi::class)
    @Test
    fun aCallsSdpIsTiedToItsMedia() = runBlocking<Unit> {
        withTimeout(30_000) {
            val store = InMemoryDeviceStateStore()
            val secrets = DeviceSecrets.generate()
            val (d, v) = pairedDevice(this, store, secrets)
            val api = VaultApi(d)
            val peer = CallPeer()
            val videoSection = "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendrecv\r\na=rtpmap:96 VP8/90000\r\n"
            // call.start: media video over an audio SDP, and media audio over a video SDP.
            assertThrows(CallMessageException::class.java) {
                runBlocking { api.callStart("conn-1", sdp, MediaSuite.entries, media = "video", peerIk = peer.vault.publicKey) }
            }
            assertThrows(CallMessageException::class.java) {
                runBlocking { api.callStart("conn-1", sdp + videoSection, MediaSuite.entries, media = "audio", peerIk = peer.vault.publicKey) }
            }
            assertEquals("nothing deposited", null, deposits.poll(300, TimeUnit.MILLISECONDS))
            // call.offer, each fully signed (GC #21779), so that only the tie can refuse it: the matching one rings.
            d.handle(v.seal("call.offer", v.signedOffer(peer, "audio", sdp)))
            val call = api.callIncoming(d.awaitEvent("call.offer"), peer.pinned)
            d.handle(v.seal("call.offer", v.signedOffer(peer, "audio", sdp + videoSection)))
            val mismatched = d.awaitEvent("call.offer")
            val e1 = assertThrows(CallMessageException::class.java) { runBlocking { api.callIncoming(mismatched, peer.pinned) } }
            assertEquals("an open video section under media audio", "call: sdp", e1.message)
            // A video call rings (C4 part 3 (ii)); video over an audio SDP is refused by the tie alone.
            d.handle(v.seal("call.offer", v.signedOffer(peer, "video", sdp + videoSection)))
            assertEquals("rung as a video call", "video", api.callIncoming(d.awaitEvent("call.offer"), peer.pinned).media)
            d.handle(v.seal("call.offer", v.signedOffer(peer, "video", sdp)))
            val noVideo = d.awaitEvent("call.offer")
            val e2 = assertThrows(CallMessageException::class.java) { runBlocking { api.callIncoming(noVideo, peer.pinned) } }
            assertEquals("video over an audio SDP", "call: sdp", e2.message)
            // This device's own answer (GC #21779): one whose SDP does not match the call's media is refused, nothing deposited.
            val e3 = assertThrows(CallMessageException::class.java) { runBlocking { api.callAnswer(call, sdp + videoSection) } }
            assertEquals("call: sdp", e3.message)
            assertEquals("nothing deposited", null, deposits.poll(300, TimeUnit.MILLISECONDS))
        }
    }

    /** A call.offer from [peer] to this vault, fully signed (both forms) for [media] over [sdpBody], as a ringing test sends it. */
    private fun FakeVault.signedOffer(peer: CallPeer, media: String, sdpBody: String) = run {
        val callId = Ulid.new()
        val ek = CallWire.newOfferKey().publicKey.bytes()
        val parties = CallWire.Parties(peer.vault.publicKey, ik.publicKey)
        val exp = Instant.now().plusSeconds(45).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
        val m2 = CallWire.offerMessage2(callId, media, listOf(1), parties, ek)
        peer.vouched(
            ice(JsonBuilder().string("call_id", callId).string("connection_id", "conn-1").string("media", media)
                .string("sdp", CallMedia.sdpWithOffer(sdpBody, listOf(1))).base64("ek", ek).string("exp", ts(exp)), callId),
            CallWire.shareMessage("offer", callId, media, ek),
        ).raw("suites", "[1]").base64("device_sig2", CallWire.signShare(peer.device, m2))
            .base64("vault_sig2", peer.vault.sign(CallWire.LABEL_VOUCH, CallWire.vouchMessage(peer.device.publicKey, m2))).build()
    }
}

