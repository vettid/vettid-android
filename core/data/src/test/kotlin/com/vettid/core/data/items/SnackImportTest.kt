package com.vettid.core.data.items

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Scan to add items (GC #22684): the allowlist, the bundle's strict reading and the claim request. */
class SnackImportTest {
    // ---- The allowlist: exactly one host and path, https only, or the app's own link.

    @Test
    fun acceptsOnlyTheTwoForms() {
        val c = SnackLinks.parse("https://snacks.vettid.org/claim#c1_A-z.k9_K-y")!!
        assertEquals("c1_A-z", c.claimId)
        assertEquals("k9_K-y", c.key)
        assertEquals("c1", SnackLinks.parse("vettid://add-items#c1.k1")!!.claimId)
        assertEquals("c1", SnackLinks.parse("  https://snacks.vettid.org/claim#c1.k1\n")!!.claimId)
    }

    @Test
    fun refusesEveryOtherCode() {
        listOf(
            "http://snacks.vettid.org/claim#c1.k1", // not https
            "https://snacks.vettid.org.evil.example/claim#c1.k1", // lookalike host
            "https://snacks-vettid.org/claim#c1.k1",
            "https://xsnacks.vettid.org/claim#c1.k1",
            "https://evil.example/snacks.vettid.org/claim#c1.k1",
            "https://snacks.vettid.org@evil.example/claim#c1.k1", // a user part
            "https://user@snacks.vettid.org/claim#c1.k1",
            "https://snacks.vettid.org:8443/claim#c1.k1", // a port
            "https://SNACKS.vettid.org/claim#c1.k1",
            "https://snacks.vettid.org/claims#c1.k1", // another path
            "https://snacks.vettid.org/claim/#c1.k1",
            "https://snacks.vettid.org/claim?x=1#c1.k1",
            "https://snacks.vettid.org/claim#c1", // no key
            "https://snacks.vettid.org/claim#c1.k1.k2",
            "https://snacks.vettid.org/claim#.k1",
            "https://snacks.vettid.org/claim#c1.",
            "https://snacks.vettid.org/claim#c/1.k1", // a character outside the set
            "https://snacks.vettid.org/claim#c1.k%31",
            "https://snacks.vettid.org/claim#" + "c".repeat(129) + ".k1",
            "vettid://add-items#https://snacks.vettid.org/claim#c1.k1",
            "vettid://add-itemsx#c1.k1",
            "vettid://connect#c1.k1",
            "",
        ).forEach { assertNull(it, SnackLinks.parse(it)) }
    }

    // ---- The bundle.

    private fun field(label: String = "Key", value: String = "sk-123", secret: String = "true", extra: String = "") =
        """{"label":${q(label)},"secret":$secret,"value":${q(value)}$extra}"""

    private fun item(
        name: String = "GPU key",
        category: String = "login",
        tags: String = """["snack","gpu"]""",
        fields: String = "[${field()}]",
        extra: String = "",
    ) = """{"name":${q(name)},"category":${q(category)},"tags":$tags,"fields":$fields$extra}"""

    private fun bundle(items: String = "[${item()}]", v: String = "1", from: String = "snacks.vettid.org", extra: String = "") =
        """{"v":$v,"from":${q(from)},"items":$items$extra}"""

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun parse(s: String) = SnackBundles.parse(s.toByteArray())

    @Test
    fun readsTheLeadsExample() {
        val root = item(name = "Root key", tags = """["snack","root"]""", fields = "[${field(value = "r00t")}]")
        val b = parse(bundle("[${item()},$root]"))!!
        assertEquals(listOf("GPU key", "Root key"), b.items.map { it.name })
        assertEquals(listOf("gpu", "snack"), b.items[0].tags)
        val drafts = b.drafts()!!
        assertEquals("sk-123", drafts[0].fields.single().text)
        assertEquals(FieldKinds.PASSWORD, drafts[0].fields.single().kind)
        assertEquals(Sensitivity.SECRET, drafts[0].sensitivity)
        assertEquals("r00t", drafts[1].fields.single().text)
        assertEquals("SnackBundle(2)", b.toString())
        val f = b.items[0].fields[0]
        val held = f.value()!!
        b.wipe()
        assertNull(b.drafts())
        assertNull(f.value())
        assertTrue(held.all { it == '\u0000' })
    }

    /** The owner's names carry the machine's address (GC #22688): kept whole. */
    @Test
    fun aNameWithTheMachinesAddressIsKept() {
        val name = "GPU key · snacks.vettid.org/s/aBczWMxIaG8LkEMy2akStg"
        assertEquals(name, parse(bundle("[${item(name = name)}]"))!!.items.single().name)
        assertEquals(name, parse(bundle("[${item(name = name)}]"))!!.drafts()!!.single().name)
    }

    /** Values are stored exactly: spaces at either end are kept (only names and labels must be trimmed). */
    @Test
    fun aValueKeepsItsSpaces() {
        val b = parse(bundle("[${item(fields = "[${field(value = " sk 1 ")}]")}]"))!!
        assertEquals(" sk 1 ", b.drafts()!!.single().fields.single().text)
    }

    /** A bundle refused after some fields were read: each of them is wiped. */
    @Test
    fun aRefusedBundleIsWiped() {
        val made = mutableListOf<SnackField>()
        val body = bundle("[${item()},${item(category = "not_a_category")}]").toByteArray()
        assertNull(SnackBundles.parse(body, made))
        assertTrue(made.isNotEmpty())
        assertTrue(made.all { it.value() == null })
    }

    @Test
    fun aWaitingLinkExpiresWithTheClaimAndAWipeClearsIt() {
        var now = 0L
        val inbox = SnackLinkInbox { now }
        inbox.offer("vettid://add-items#c1.k1")
        now = SnackLinkInbox.MAX_WAIT_MS
        val fresh = inbox.take()!!
        assertEquals("vettid://add-items#c1.k1", fresh.raw)
        assertEquals(false, fresh.expired)
        inbox.offer("vettid://add-items#c1.k1")
        now += SnackLinkInbox.MAX_WAIT_MS + 1
        assertEquals(true, inbox.take()!!.expired)
        assertNull(inbox.link.value)
        assertNull(inbox.take())
        inbox.offer("vettid://add-items#c1.k1")
        inbox.clear()
        assertNull(inbox.take())
    }

    @Test
    fun theLimitsHoldAtTheirEdges() {
        assertNotNull(parse(bundle("[" + List(4) { item(name = "Key $it") }.joinToString(",") + "]")))
        assertNull(parse(bundle("[" + List(5) { item(name = "Key $it") }.joinToString(",") + "]")))
        assertNull(parse(bundle("[]")))
        assertNotNull(parse(bundle("[${item(name = "n".repeat(64))}]")))
        assertNull(parse(bundle("[${item(name = "n".repeat(65))}]")))
        assertNull(parse(bundle("[${item(name = "")}]")))
        assertNotNull(parse(bundle("[${item(fields = "[${field(label = "l".repeat(64))}]")}]")))
        assertNull(parse(bundle("[${item(fields = "[${field(label = "l".repeat(65))}]")}]")))
        assertNotNull(parse(bundle("[${item(fields = "[${field(value = "v".repeat(256))}]")}]")))
        assertNull(parse(bundle("[${item(fields = "[${field(value = "v".repeat(257))}]")}]")))
        assertNull(parse(bundle("[${item(fields = "[${field(value = "")}]")}]")))
        assertNotNull(parse(bundle("[${item(fields = "[" + List(4) { field(label = "K$it") }.joinToString(",") + "]")}]")))
        assertNull(parse(bundle("[${item(fields = "[" + List(5) { field(label = "K$it") }.joinToString(",") + "]")}]")))
        assertNull(parse(bundle("[${item(fields = "[]")}]")))
        assertNull(SnackBundles.parse(ByteArray(SnackBundles.MAX_BYTES + 1) { ' '.code.toByte() }))
    }

    @Test
    fun refusesAnythingElse() {
        listOf(
            bundle(v = "2"), bundle(v = "1.0"), bundle(v = "\"1\""), bundle(from = "evil.example"),
            bundle(extra = ""","x":1"""), // extra members are refused at every level
            bundle("[${item(extra = ""","notes":"n"""")}]"),
            bundle("[${item(fields = "[${field(extra = ""","kind":"text"""")}]")}]"),
            bundle("[${item(fields = "[${field(secret = "false")}]")}]"), // secret only
            bundle("[${item(fields = "[${field(secret = "\"true\"")}]")}]"),
            bundle("[${item(category = "not_a_category")}]"),
            bundle("[${item(tags = """["@profile"]""")}]"), // a reserved tag
            bundle("[${item(tags = """["Snack","snack"]""")}]"), // two that are one
            bundle("[${item(tags = """[""]""")}]"),
            bundle("[${item(tags = """[1]""")}]"),
            bundle("[${item(tags = "\"snack\"")}]"),
            """{"v":1,"v":1,"from":"snacks.vettid.org","items":[${item()}]}""", // a duplicate member
            bundle("[${item(name = " GPU key")}]"), // untrimmed: the vault would store another name
            bundle("[${item(name = "GPU key ")}]"),
            bundle("[${item(fields = "[${field(label = "Key ")}]")}]"),
            bundle("[${item()},${item()}]"), // two items of one name: a retry could not tell them apart
            "[]", "null", "not json",
        ).forEach { assertNull(it, parse(it)) }
    }

    // ---- The claim.

    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun client() = SnackClaimClient(OkHttpClient(), server.url("/").toString().trimEnd('/'))

    private fun answer(code: Int, body: String = "", type: String = "application/json") =
        MockResponse.Builder().code(code).setHeader("Content-Type", type).body(body).build()

    @Test
    fun postsTheKeyToTheClaimsPath() = runBlocking {
        server.enqueue(answer(200, bundle()))
        val r = client().claim(SnackLinks.parse("vettid://add-items#c1.k1")!!)
        assertTrue(r is ClaimResult.Got)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/claim/c1", req.url.encodedPath)
        assertEquals("""{"k":"k1"}""", req.body?.utf8())
        assertNull(req.headers["Cookie"])
    }

    @Test
    fun answersMapToTheirResults() = runBlocking {
        val c = SnackLinks.parse("vettid://add-items#c1.k1")!!
        for (code in listOf(404, 409, 410)) {
            server.enqueue(answer(code))
            assertEquals(ClaimResult.Spent, client().claim(c))
        }
        for (code in listOf(400, 401, 403)) { // a wrong key, or any other refusal: not "already used"
            server.enqueue(answer(code))
            assertEquals(ClaimResult.Refused, client().claim(c))
        }
        for (code in listOf(429, 500, 503)) {
            server.enqueue(answer(code))
            assertEquals(ClaimResult.Network, client().claim(c))
        }
        // A redirect is never followed, even to a path on the same server that would answer a bundle.
        server.enqueue(answer(302).newBuilder().setHeader("Location", server.url("/elsewhere").toString()).build())
        server.enqueue(answer(200, bundle()))
        val before = server.requestCount
        assertEquals(ClaimResult.Refused, client().claim(c))
        assertEquals(before + 1, server.requestCount)
        assertTrue(client().claim(c) is ClaimResult.Got) // the bundle answer was left for the next request
        server.enqueue(answer(200, bundle(), "text/html"))
        assertEquals(ClaimResult.Refused, client().claim(c))
        server.enqueue(answer(200, bundle(v = "2")))
        assertEquals(ClaimResult.Refused, client().claim(c))
        server.enqueue(answer(200, " ".repeat(SnackBundles.MAX_BYTES) + bundle()))
        assertEquals(ClaimResult.Refused, client().claim(c))
        // A body without a length (chunked) is still cut at the limit.
        server.enqueue(
            MockResponse.Builder().code(200).setHeader("Content-Type", "application/json")
                .chunkedBody(" ".repeat(SnackBundles.MAX_BYTES) + bundle(), 1024).build(),
        )
        assertEquals(ClaimResult.Refused, client().claim(c))
        server.close()
        assertEquals(ClaimResult.Network, client().claim(c))
    }

    /** The claim spends the code: OkHttp never replays it (the shared client's transport retry is told NEVER by tag). */
    @Test
    fun theClaimIsNeverReplayed() {
        assertEquals(false, client().replays)
        assertEquals(false, SnackClaimClient(OkHttpClient.Builder().retryOnConnectionFailure(true).build()).replays)
    }

    @Test
    fun nothingPrintsAValue() {
        val b = parse(bundle())!!
        val all = listOf(b, b.items[0], b.items[0].fields[0], SnackLinks.parse("vettid://add-items#c1.k1")!!).joinToString()
        assertTrue(all, "sk-123" !in all && "k1" !in all && "c1" !in all)
    }
}
