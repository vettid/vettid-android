// Bodies stay on one line each.
@file:Suppress("MaxLineLength")

package com.vettid.core.data.social

import com.vettid.core.vault.VaultJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** ANDROID-PLAN 0.1.116 §4 AA5: what a held request is, and decision 18 (`item.use`'s data as text or hex). */
class HeldRequestsTest {
    private fun body(json: String) = VaultJson.parseObject(json.toByteArray())

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    /** The whole `approval.pending` for an agent's request [body], with [top] members added, read as the app reads it. */
    private fun envelope(body: String, top: String = "") =
        """{"approval_id":"a1","device_id":"d1","role":"agent","name":"Claude","type":"agent.request","body":$body,"exp":"2026-11-22T12:00:00Z"$top}"""

    private fun held(body: String, top: String = ""): HeldRequest {
        val raw = envelope(body, top)
        val strict = runCatching { com.vettid.core.crypto.json.StrictJson.parseObject(raw) }.getOrNull()
        return HeldRequests.of("agent", "agent.request", VaultJson.parseObject(raw.toByteArray())["body"] as? kotlinx.serialization.json.JsonObject, strict)
    }

    private fun use(data: String, extra: String = "") =
        """{"op":"item.use","item_id":"i1","field_id":"f1","action":"hmac-sha256","data":"$data"$extra}"""

    /**
     * Every agent op (use, reveal, catalog, run, proxy) is deny only unless the request names its device and itself and has a
     * time to end (AA8 "Fail closed"; owner a, GC #17671; the same cases as the iPhone's).
     */
    @Test
    fun anAgentRequestWithoutItsDeviceNameOrExpIsDenyOnly() {
        fun make(body: String, members: String, top: String = ""): HeldRequest {
            val raw = """{"approval_id":"a1","role":"agent","type":"agent.request","body":$body$members$top}"""
            val strict = runCatching { com.vettid.core.crypto.json.StrictJson.parseObject(raw) }.getOrNull()
            return HeldRequests.of("agent", "agent.request", VaultJson.parseObject(raw.toByteArray())["body"] as? kotlinx.serialization.json.JsonObject, strict)
        }
        val ops = mapOf(
            "use" to (use(b64("challenge".toByteArray())) to ""),
            "reveal" to ("""{"op":"item.get","item_id":"i1"}""" to ""),
            "catalog" to ("""{"op":"catalog"}""" to ""),
            "run" to (RUN to ""),
            "proxy" to (PROXY_BODY to PROXY_NOTE),
        )
        val ok = ""","device_id":"A","name":"Bot","exp":"2026-11-02T12:05:00.000Z""""
        val bad = listOf(
            ""","name":"Bot","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"","name":"Bot","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":7,"name":"Bot","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"A","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"A","name":"","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"A","name":["Bot"],"exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"A","name":"Bot"""",
            ""","device_id":"A","name":"Bot","exp":"soon"""",
            ""","device_id":"A","name":"Bot","exp":null""",
            ""","device_id":"A","name":"Bot","exp":1793000000""",
            // A name the screen cannot show: only spaces, a tab, invisible or bidi characters.
            ""","device_id":"A","name":" ","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"A","name":"\t","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"A","name":"\u200b","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"A","name":"\u202e","exp":"2026-11-02T12:05:00.000Z"""",
            ""","device_id":"A","name":"\u200b \u2060","exp":"2026-11-02T12:05:00.000Z"""",
            // A blank device_id (the vault assigns it; tested all the same).
            ""","device_id":" ","name":"Bot","exp":"2026-11-02T12:05:00.000Z"""",
        )
        for ((op, b) in ops) {
            val (body, top) = b
            assertTrue("$op with its device, name and exp", make(body, ok, top).approvable)
            for (members in bad) assertEquals("$op $members", HeldRequest.Unshown, make(body, members, top))
        }
    }

    @Test
    fun anItemUseReadsWithItsDataBytes() {
        val h = held(use(b64("challenge".toByteArray()))) as HeldRequest.ItemUse
        assertEquals("i1", h.itemId)
        assertEquals("f1", h.fieldId)
        assertEquals("challenge", String(h.data))
        assertTrue(h.approvable)
    }

    @Test
    fun anItemUseThatDoesNotReadInFullIsNeverApprovable() {
        val bad = listOf(
            use("not base64!"),
            use(""), // 0 bytes
            use(b64(ByteArray(HeldRequests.MAX_DATA + 1))),
            """{"op":"item.use","item_id":"i1","field_id":"f1","action":"sha1","data":"${b64(byteArrayOf(1))}"}""",
            """{"op":"item.use","field_id":"f1","action":"hmac-sha256","data":"${b64(byteArrayOf(1))}"}""",
            """{"op":"item.use","item_id":"i1","action":"hmac-sha256","data":"${b64(byteArrayOf(1))}"}""",
        )
        bad.forEach { assertEquals(HeldRequest.Unshown, held(it)) }
        // The largest allowed data reads.
        assertTrue(held(use(b64(ByteArray(HeldRequests.MAX_DATA)))).approvable)
    }

    @Test
    fun anItemGetNamesItsFieldsOrAllOfThem() {
        val some = held("""{"op":"item.get","item_id":"i1","fields":["f1","f2"]}""") as HeldRequest.ItemGet
        assertEquals(listOf("f1", "f2"), some.fieldIds)
        val all = held("""{"op":"item.get","item_id":"i1"}""") as HeldRequest.ItemGet
        assertNull(all.fieldIds)
        // A `fields` that is not a list of strings is not shown unseen.
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1","fields":[1]}"""))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1","fields":"f1"}"""))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get"}"""))
    }

    @Test
    fun anItemGetWithAnEmptyRepeatedOrTooLongFieldListIsDenyOnly() {
        fun get(fields: String) = held("""{"op":"item.get","item_id":"i1","fields":$fields}""")
        assertEquals(HeldRequest.Unshown, get("[]"))
        assertEquals(HeldRequest.Unshown, get("""["f1","f2","f1"]"""))
        val many = (1..65).joinToString(",", "[", "]") { "\"f$it\"" }
        assertEquals(HeldRequest.Unshown, get(many))
        val ok = (1..64).joinToString(",", "[", "]") { "\"f$it\"" }
        assertTrue(get(ok) is HeldRequest.ItemGet)
    }

    @Test
    fun theCatalogARunAndAProxyAreApprovable() {
        assertEquals(HeldRequest.Catalog, held("""{"op":"catalog"}"""))
        assertTrue(held(RUN).approvable)
        assertTrue(held(PROXY_BODY, PROXY_NOTE).approvable)
    }

    @Test
    fun anItemGetWithoutItsStrictEnvelopeIsDenyOnly() {
        assertEquals(HeldRequest.Unshown, HeldRequests.of("agent", "agent.request", body("""{"op":"item.get","item_id":"i1"}""")))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1"}""", ""","flags":["shell"]"""))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1"}""", ""","replaces":"a0""""))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1"}""", ""","proxy":{"host":"a.example.com","header":"X","prefix":""}"""))
        assertTrue("a body member is not judged for a reveal", held("""{"op":"item.get","item_id":"i1","extra":1}""") is HeldRequest.ItemGet)
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1"}""", ""","what":1"""))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1"}""", ""","previous_sha256":"$SHA2""""))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1"}""", ""","previous_path":"/x""""))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1"}""", ""","folders":{}"""))
        assertEquals(HeldRequest.Unshown, held("""{"op":"item.get","item_id":"i1","item_id":"i2"}"""))
        assertTrue(held("""{"op":"item.get","item_id":"i1"}""", ""","flags":["history"]""") is HeldRequest.ItemGet)
    }

    @Test
    fun aDesktopsStepUpAndAnythingElseAreDenyOnly() {
        assertEquals(HeldRequest.DesktopStepUp, HeldRequests.of("desktop", "item.put", body("""{"x":1}""")))
        assertEquals(HeldRequest.Unshown, HeldRequests.of("agent", "message.send", body("""{"connection_id":"c1","text":"hi"}""")))
        assertEquals(HeldRequest.Unshown, HeldRequests.of("agent", "agent.request", body("""{"op":"item.delete"}""")))
        assertEquals(HeldRequest.Unshown, HeldRequests.of("agent", "agent.request", null))
        assertEquals(HeldRequest.Unshown, HeldRequests.of(null, "agent.request", body("""{"op":"catalog"}""")))
        assertEquals(HeldRequest.Unshown, HeldRequests.of("app", "agent.request", body("""{"op":"catalog"}""")))
        listOf(HeldRequest.DesktopStepUp, HeldRequest.Unshown).forEach { assertFalse(it.approvable) }
    }

    // --- decision 18 ---

    @Test
    fun printableUtf8IsShownAsText() {
        assertEquals(DataView.Text("hello world"), DataView.of("hello world".toByteArray()))
        assertEquals(DataView.Text("line one\nline two\ttab"), DataView.of("line one\nline two\ttab".toByteArray()))
        assertEquals(DataView.Text("café 日本語 😀"), DataView.of("café 日本語 😀".toByteArray()))
    }

    @Test
    fun everythingElseIsShownAsHex() {
        assertEquals(DataView.Hex("00 01 ff"), DataView.of(byteArrayOf(0, 1, -1)))
        // Invalid UTF-8 (a lone continuation byte; an overlong form).
        assertTrue(DataView.of(byteArrayOf(0x80.toByte(), 0x41)) is DataView.Hex)
        assertTrue(DataView.of(byteArrayOf(0xC0.toByte(), 0xAF.toByte())) is DataView.Hex)
        // A control character, a NUL, an escape.
        assertTrue(DataView.of("a\u0000b".toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("a\u001bb".toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("a\rb".toByteArray()) is DataView.Hex)
        // A right-to-left override or isolate could reorder what the member reads; so could a zero-width character.
        assertTrue(DataView.of("pay ‮evil".toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("a⁦b⁩".toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("a​b".toByteArray()) is DataView.Hex)
        // Line and paragraph separators, a private-use and an unassigned code point.
        assertTrue(DataView.of("a b".toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("ab".toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("a͸b".toByteArray()) is DataView.Hex)
    }

    @Test
    fun hostileInvisibleTextIsShownAsHex() {
        val hostile = listOf(
            "ab\u115Fcd", "ab\u1160cd", "ab\u3164cd", "ab\uFFA0cd", // Hangul fillers
            "ab\u00ADcd", "ab\uFE0Fcd", "ab\uFE00cd", "ab\uDB40\uDD00cd", // variation selectors (the last is VS17)
            "ab\u034Fcd", // combining grapheme joiner
            "ab\uD83D\uDE00\uDB40\uDC41cd", // a tag character
        )
        hostile.forEach { assertTrue(it, DataView.of(it.toByteArray()) is DataView.Hex) }
    }

    @Test
    fun zalgoIsShownAsHexButOrdinaryAccentsAreText() {
        // More than 2 combining marks on one base.
        assertTrue(DataView.of("a\u0300\u0301\u0302".toByteArray()) is DataView.Hex)
        val zalgo = "z" + "\u0300\u0301\u0302\u0303\u0304\u0305"
        assertTrue(DataView.of(zalgo.toByteArray()) is DataView.Hex)
        // Two marks are fine, and the count restarts after a base.
        assertTrue(DataView.of("a\u0300\u0301 b\u0300\u0301".toByteArray()) is DataView.Text)
        assertTrue(DataView.of("e\u0301".toByteArray()) is DataView.Text)
    }

    @Test
    fun moreThanEightLinesIsShownAsHex() {
        val eight = (1..8).joinToString("\n") { "line $it" }
        assertTrue(DataView.of(eight.toByteArray()) is DataView.Text)
        val nine = (1..9).joinToString("\n") { "line $it" }
        assertTrue(DataView.of(nine.toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("\n".repeat(200).toByteArray()) is DataView.Hex)
    }

    @Test
    fun aLongTextOnOneLineIsStillText() {
        val long = "a".repeat(HeldRequests.MAX_DATA)
        assertTrue(DataView.of(long.toByteArray()) is DataView.Text)
    }

    @Test
    fun nameableNeedsTheItemAndEveryFieldInTheCache() {
        val items = listOf(
            com.vettid.core.data.items.ItemSummary(
                "i1", 1, "Bank", "other", com.vettid.core.data.items.Sensitivity.SECRET,
                fieldLabels = listOf(com.vettid.core.data.items.FieldLabel("f1", "PIN", "password")),
            ),
        )
        assertTrue(HeldRequests.nameable(HeldRequest.ItemUse("i1", "f1", byteArrayOf(1)), items))
        assertFalse(HeldRequests.nameable(HeldRequest.ItemUse("i1", "f9", byteArrayOf(1)), items))
        assertFalse(HeldRequests.nameable(HeldRequest.ItemUse("x", "f1", byteArrayOf(1)), items))
        assertTrue(HeldRequests.nameable(HeldRequest.ItemGet("i1", null), items))
        assertTrue(HeldRequests.nameable(HeldRequest.ItemGet("i1", listOf("f1")), items))
        assertFalse(HeldRequests.nameable(HeldRequest.ItemGet("i1", listOf("f1", "f9")), items))
        assertFalse(HeldRequests.nameable(HeldRequest.ItemGet("x", null), items))
        assertFalse(HeldRequests.nameable(HeldRequest.ItemGet("i1", null), emptyList()))
        assertTrue(HeldRequests.nameable(HeldRequest.Catalog, emptyList()))
        assertFalse(HeldRequests.nameable(HeldRequest.Unshown, items))
    }

    @Test
    fun nameableNeedsNamesThatCleanToSomething() {
        val items = listOf(
            com.vettid.core.data.items.ItemSummary(
                "i1", 1, "\u202E\u2066\u2069", "other", com.vettid.core.data.items.Sensitivity.SECRET,
                fieldLabels = listOf(com.vettid.core.data.items.FieldLabel("f1", "PIN", "password")),
            ),
            com.vettid.core.data.items.ItemSummary(
                "i2", 1, "Bank", "other", com.vettid.core.data.items.Sensitivity.SECRET,
                fieldLabels = listOf(
                    com.vettid.core.data.items.FieldLabel("f1", "\u0007\u200B", "password"),
                    com.vettid.core.data.items.FieldLabel("f2", "PIN", "password"),
                ),
            ),
        )
        assertFalse("an item whose name cleans to nothing", HeldRequests.nameable(HeldRequest.ItemUse("i1", "f1", byteArrayOf(1)), items))
        assertFalse(HeldRequests.nameable(HeldRequest.ItemGet("i1", null), items))
        assertFalse("a field whose label cleans to nothing", HeldRequests.nameable(HeldRequest.ItemUse("i2", "f1", byteArrayOf(1)), items))
        assertFalse(HeldRequests.nameable(HeldRequest.ItemGet("i2", listOf("f1", "f2")), items))
        assertTrue(HeldRequests.nameable(HeldRequest.ItemUse("i2", "f2", byteArrayOf(1)), items))
    }

    @Test
    fun theBrailleBlankAndLongBlankRunsAreShownAsHex() {
        assertTrue(DataView.of("a\u2800b".toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("\u2800".toByteArray()) is DataView.Hex)
        for (space in listOf(" ", "\u00A0", "\u2000", "\u200A", "\u202F", "\u205F", "\u3000", "\t")) {
            assertTrue("8 of ${space.codePointAt(0)} are text", DataView.of("a${space.repeat(8)}b".toByteArray()) is DataView.Text)
            assertTrue("9 of ${space.codePointAt(0)} are hex", DataView.of("a${space.repeat(9)}b".toByteArray()) is DataView.Hex)
        }
        // A mixed run counts together; a visible character breaks it.
        assertTrue(DataView.of("a \u00A0\u2003\t \u3000 \u202F b".toByteArray()) is DataView.Hex)
        assertTrue(DataView.of("a        b        c".toByteArray()) is DataView.Text)
    }

    @Test
    fun hexIsLowerCaseTwoDigitsAByte() {
        assertEquals("de ad be ef", DataView.hex(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())))
    }

    @Test
    fun nothingTheAgentSentIsPrinted() {
        val h = held(use(b64("SECRETISH-CHALLENGE".toByteArray())))
        assertFalse(h.toString().contains("SECRET"))
        val get = held("""{"op":"item.get","item_id":"i-private","fields":["f-private"]}""")
        assertFalse(get.toString().contains("private"))
        val r = Approval.DeviceRequest("approval.pending", "h1", "Bot-name", "agent", "agent.request", java.time.Instant.EPOCH, null, deviceId = "dev-id", held = h)
        val text = r.toString()
        assertFalse(text, text.contains("SECRET") || text.contains("Bot-name") || text.contains("dev-id") || text.contains("h1"))
    }

    // --- AA8: runs and proxies, read strictly ---

    private companion object {
        const val SHA = "1a2b3c4d5e6f7a8b1a2b3c4d5e6f7a8b1a2b3c4d5e6f7a8b1a2b3c4d5e6f7a8b"
        const val SHA2 = "9f8e7d6c5b4a39281f8e7d6c5b4a39281f8e7d6c5b4a39281f8e7d6c5b4a3928"
        const val RUN = """{"op":"item.run","item_id":"i1","field_id":"f1","program":"/usr/bin/git","sha256":"$SHA","argv":["git","push","origin"],"how":"env","name":"GH_TOKEN","env":{"GIT_DIR":"/tmp/x","A":"b"}}"""
        const val PROXY_BODY = """{"op":"item.proxy","item_id":"i1","field_id":"f1","host":"api.example.com","seconds":3600}"""
        const val BS = "\\"
        const val PROXY_NOTE = ""","proxy":{"host":"api.example.com","header":"Authorization","prefix":"Bearer "}"""
    }

    private fun run(change: (String) -> String = { it }, top: String = "") = held(change(RUN), top)

    @Test
    fun aRunReadsEveryMemberAsTheVaultSentIt() {
        val r = run(top = ""","flags":["shell","program_changed"],"previous_sha256":"$SHA2","previous_path":"/opt/git","replaces":"a0"""") as HeldRequest.ItemRun
        assertEquals("i1", r.itemId)
        assertEquals("f1", r.fieldId)
        assertEquals("/usr/bin/git", r.program)
        assertEquals(SHA, r.sha256)
        assertEquals(listOf("git", "push", "origin"), r.argv)
        assertEquals(SecretHow.ENV, r.how)
        assertEquals("GH_TOKEN", r.name)
        assertEquals("in the body's order", listOf("GIT_DIR" to "/tmp/x", "A" to "b"), r.env)
        assertEquals(setOf(RunFlag.SHELL, RunFlag.PROGRAM_CHANGED), r.flags)
        assertEquals(SHA2, r.previousSha256)
        assertEquals("/opt/git", r.previousPath)
        assertEquals("a0", r.replaces)
        assertNull(r.cwd)
        assertFalse(r.hasCwd)
        assertEquals("ItemRun", r.toString())
    }

    @Test
    fun aRunWithStdinNeedsNoNameAndACwdIsMarked() {
        val r = run({ it.replace(""""how":"env","name":"GH_TOKEN"""", """"how":"stdin","cwd":"/home/me"""") }) as HeldRequest.ItemRun
        assertEquals(SecretHow.STDIN, r.how)
        assertNull(r.name)
        assertEquals("/home/me", r.cwd)
        assertTrue("judged against the item's settings before approval", r.hasCwd)
        val f = run({ it.replace(""""how":"env"""", """"how":"file"""") }) as HeldRequest.ItemRun
        assertEquals(SecretHow.FILE, f.how)
    }

    /** ANDROID-PLAN 0.1.138 AA8 "Fail closed", one case per rule. */
    @Test
    fun aRunIsDenyOnlyForEveryFailClosedCase() {
        val cases = mapOf(
            "an unknown top-level member" to run(top = ""","later":1"""),
            "a duplicate member at the top" to run(top = ""","replaces":"a0","replaces":"a1""""),
            "a duplicate member in the body" to run({ it.replace(""""how":"env"""", """"how":"env","how":"stdin"""") }),
            "a duplicate member in env" to run({ it.replace(""""A":"b"""", """"A":"b","A":"c"""") }),
            "an unknown flag" to run(top = ""","flags":["new_flag"]"""),
            "history on a run" to run(top = ""","flags":["history"]"""),
            "a repeated flag" to run(top = ""","flags":["shell","shell"]"""),
            "flags not a list of strings" to run(top = ""","flags":[1]"""),
            "unbound with unrecorded" to run(top = ""","flags":["unbound_program","program_unrecorded"]"""),
            "unbound with changed" to run(top = ""","flags":["unbound_program","program_changed"],"previous_sha256":"$SHA2","previous_path":"/x""""),
            "unrecorded with changed" to run(top = ""","flags":["program_unrecorded","program_changed"],"previous_sha256":"$SHA2","previous_path":"/x""""),
            "no program" to run({ it.replace(""""program":"/usr/bin/git",""", "") }),
            "no sha256" to run({ it.replace(""""sha256":"$SHA",""", "") }),
            "no argv" to run({ it.replace(""""argv":["git","push","origin"],""", "") }),
            "an empty argv" to run({ it.replace("""["git","push","origin"]""", "[]") }),
            "a number in argv" to run({ it.replace("""["git","push","origin"]""", """["git",1]""") }),
            "env not an object" to run({ it.replace("""{"GIT_DIR":"/tmp/x","A":"b"}""", """["x"]""") }),
            "a number in env" to run({ it.replace(""""A":"b"""", """"A":1""") }),
            "cwd not a string" to run({ it.replace(""""how":"env"""", """"cwd":1,"how":"env"""") }),
            "an unknown how" to run({ it.replace(""""how":"env"""", """"how":"pipe"""") }),
            "no name for env" to run({ it.replace(""","name":"GH_TOKEN"""", "") }),
            "no name for file" to run({ it.replace(""""how":"env","name":"GH_TOKEN"""", """"how":"file"""") }),
            "an unknown body member" to run({ it.replace(""""how":"env"""", """"how":"env","shell":true""") }),
            "sha256 in capitals" to run({ it.replace(SHA, SHA.uppercase()) }),
            "sha256 of 63 digits" to run({ it.replace(SHA, SHA.drop(1)) }),
            "previous_sha256 not hex" to run(top = ""","flags":["program_changed"],"previous_sha256":"${SHA2.uppercase()}","previous_path":"/x""""),
            "program_changed alone" to run(top = ""","flags":["program_changed"]"""),
            "program_changed without previous_path" to run(top = ""","flags":["program_changed"],"previous_sha256":"$SHA2""""),
            "program_changed without previous_sha256" to run(top = ""","flags":["program_changed"],"previous_path":"/opt/git""""),
            "member_folder alone" to run(top = ""","flags":["member_folder"]"""),
            "member_files alone" to run(top = ""","flags":["member_files"]"""),
            "previous_* without program_changed" to run(top = ""","previous_sha256":"$SHA2","previous_path":"/x""""),
            "folders without a flag" to run(top = ""","folders":{}"""),
            "inputs without member_files" to run({ it.replace(""""how":"env"""", """"inputs":[],"how":"env"""") }),
            "output without member_files" to run({ it.replace(""""how":"env"""", """"output":{"names":["a"]},"how":"env"""") }),
            "proxy on a run" to run(top = PROXY_NOTE),
            "an empty replaces" to run(top = ""","replaces":"""""),
            "a replaces that is not a string" to run(top = ""","replaces":1"""),
            "an empty item_id" to run({ it.replace(""""item_id":"i1"""", """"item_id":""""") }),
            "an empty field_id" to run({ it.replace(""""field_id":"f1"""", """"field_id":""""") }),
        )
        cases.forEach { (why, h) -> assertEquals(why, HeldRequest.Unshown, h) }
    }

    @Test
    fun aProxyIsShownOnlyFromItsNote() {
        val p = held(PROXY_BODY, PROXY_NOTE + ""","replaces":"a0"""") as HeldRequest.ItemProxy
        assertEquals("api.example.com", p.host)
        assertEquals("Authorization", p.header)
        assertEquals("Bearer ", p.prefix)
        assertEquals(3_600, p.seconds)
        assertEquals("a0", p.replaces)
        assertEquals("ItemProxy", p.toString())
        val noSeconds = held(PROXY_BODY.replace(""","seconds":3600""", ""), PROXY_NOTE) as HeldRequest.ItemProxy
        assertEquals(900, noSeconds.seconds)
        val emptyPrefix = held(PROXY_BODY, PROXY_NOTE.replace(""""prefix":"Bearer """", """"prefix":""""")) as HeldRequest.ItemProxy
        assertEquals("", emptyPrefix.prefix)
    }

    @Test
    fun aProxyIsDenyOnlyForEveryFailClosedCase() {
        val cases = mapOf(
            "no proxy note" to held(PROXY_BODY),
            "a note member this version does not know" to held(PROXY_BODY, PROXY_NOTE.replace("}", ""","port":443}""")),
            "a note without its prefix" to held(PROXY_BODY, PROXY_NOTE.replace(""","prefix":"Bearer """", "")),
            "an IP address" to held(PROXY_BODY, PROXY_NOTE.replace("api.example.com", "10.0.0.1")),
            "a host in capitals" to held(PROXY_BODY, PROXY_NOTE.replace("api.example.com", "API.example.com")),
            "a header that is not a token" to held(PROXY_BODY, PROXY_NOTE.replace("Authorization", "Auth orization")),
            "a prefix with a control" to held(PROXY_BODY, PROXY_NOTE.replace("Bearer ", "Bearer\t")),
            "a prefix over 32" to held(PROXY_BODY, PROXY_NOTE.replace("Bearer ", "x".repeat(33))),
            "seconds under 60" to held(PROXY_BODY.replace("3600", "59"), PROXY_NOTE),
            "seconds over 3,600" to held(PROXY_BODY.replace("3600", "3601"), PROXY_NOTE),
            "seconds as a fraction" to held(PROXY_BODY.replace("3600", "900.0"), PROXY_NOTE),
            "seconds as a string" to held(PROXY_BODY.replace("3600", "\"900\""), PROXY_NOTE),
            "any flag" to held(PROXY_BODY, PROXY_NOTE + ""","flags":["shell"]"""),
            "an unknown member beside an empty flags list" to held(PROXY_BODY, PROXY_NOTE + ""","flags":[],"later":1"""),
            "previous_* on a proxy" to held(PROXY_BODY, PROXY_NOTE + ""","previous_sha256":"$SHA2","previous_path":"/x""""),
            "folders on a proxy" to held(PROXY_BODY, PROXY_NOTE + ""","folders":{}"""),
            "an unknown body member" to held(PROXY_BODY.replace("}", ""","path":"/v1"}"""), PROXY_NOTE),
            "a duplicate in the note" to held(PROXY_BODY, PROXY_NOTE.replace(""""header":"Authorization"""", """"header":"Authorization","header":"X"""")),
        )
        cases.forEach { (why, h) -> assertEquals(why, HeldRequest.Unshown, h) }
        assertTrue("an empty flags list alone is fine", held(PROXY_BODY, PROXY_NOTE + ""","flags":[]""") is HeldRequest.ItemProxy)
    }

    @Test
    fun withoutItsSourceTextARunOrProxyIsDenyOnly() {
        assertEquals(HeldRequest.Unshown, HeldRequests.of("agent", "agent.request", body(RUN)))
        assertEquals(HeldRequest.Unshown, HeldRequests.of("agent", "agent.request", body(PROXY_BODY)))
    }

    /** AA8: on an `item.use` or a `catalog`, a member that changes what approving means is deny only; another is ignored (§6.8). */
    @Test
    fun aUseOrACatalogWithAMemberThatChangesItsMeaningIsDenyOnly() {
        val u = use(b64("challenge".toByteArray()))
        val cat = """{"op":"catalog"}"""
        val meaningful = listOf(
            ""","replaces":"a0"""",
            PROXY_NOTE,
            ""","flags":["history"]""",
            ""","flags":[]""",
            ""","previous_sha256":"$SHA2"""",
            ""","previous_path":"/x"""",
            ""","folders":{}""",
        )
        for (top in meaningful) {
            assertEquals(top, HeldRequest.Unshown, held(u, top))
            assertEquals(top, HeldRequest.Unshown, held(cat, top))
        }
        assertEquals("all three on a catalog", HeldRequest.Unshown, held(cat, PROXY_NOTE + ""","replaces":"a0","flags":["shell"]"""))
        assertEquals("a duplicate data member", HeldRequest.Unshown, held(u.replace(""""action"""", """"data":"AAEC","action"""")))
        assertTrue("an unknown member is ignored", held(u, ""","later":1""") is HeldRequest.ItemUse)
        assertEquals(HeldRequest.Catalog, held(cat, ""","later":1"""))
        // Without its strict envelope: deny only.
        assertEquals(HeldRequest.Unshown, HeldRequests.of("agent", "agent.request", body(u)))
        assertEquals(HeldRequest.Unshown, HeldRequests.of("agent", "agent.request", body(cat)))
    }

    // --- AA9: a run's member folder and files, read strictly ---

    private val inFolder = ""","flags":["member_folder"],"folders":{"cwd":{"path":"/home/me/work","write":false}}"""

    private fun withCwd(cwd: String): (String) -> String = { it.replace(""""how":"env"""", """"cwd":"$cwd","how":"env"""") }

    private fun withFiles(inputs: String? = null, output: String? = null): (String) -> String = { b ->
        val extra = listOfNotNull(inputs?.let { """"inputs":$it""" }, output?.let { """"output":$it""" }).joinToString(",")
        b.replace(""""how":"env"""", """$extra,"how":"env"""")
    }

    private val oneInput = """[{"path":"/home/me/docs/report.pdf","size":2048}]"""
    private val anOutput = """{"folder":"/home/me/out/run1","names":["result.csv"]}"""
    private val outEntry = ""","output":{"path":"/home/me/out","write":true}"""

    @Test
    fun aRunInAMemberFolderReadsItsEntry() {
        val r = run(withCwd("/home/me/work/src"), inFolder) as HeldRequest.ItemRun
        assertEquals(com.vettid.core.data.devices.RunFolder("/home/me/work", write = false), r.cwdEntry)
        assertEquals("/home/me/work/src", r.cwd)
        assertFalse("judged by the approval's own entry, not the settings", r.hasCwd)
        val same = run(withCwd("/home/me/work"), inFolder) as HeldRequest.ItemRun
        assertEquals("/home/me/work", same.cwd)
    }

    @Test
    fun aRunWithFilesReadsTheInputsAndTheOutput() {
        val r = run(withFiles(oneInput, anOutput), ""","flags":["member_files"],"folders":{$outEntry}""".replace("{,", "{")) as HeldRequest.ItemRun
        assertEquals(listOf(RunInput("/home/me/docs/report.pdf", 2048)), r.inputs)
        assertEquals("report.pdf", r.inputs[0].name)
        assertEquals("/home/me/docs", r.inputs[0].folder)
        assertEquals(RunOutput("/home/me/out/run1", listOf("result.csv"), com.vettid.core.data.devices.RunFolder("/home/me/out", true)), r.output)
        assertNull(r.cwdEntry)
        // Inputs only: `folders` is {} and no output.
        val i = run(withFiles(oneInput), ""","flags":["member_files"],"folders":{}""") as HeldRequest.ItemRun
        assertEquals(1, i.inputs.size)
        assertNull(i.output)
        // An empty `inputs` is deny only (AA8 "Fail closed"), flagged or not.
        assertEquals(HeldRequest.Unshown, run(withFiles("[]")))
        assertEquals(HeldRequest.Unshown, run(withFiles("[]", anOutput), ""","flags":["member_files"],"folders":{$outEntry}""".replace("{,", "{")))
        // Both flags, a folder and files.
        val both = run(
            { withFiles(oneInput, anOutput)(withCwd("/home/me/work")(it)) },
            ""","flags":["member_folder","member_files"],"folders":{"cwd":{"path":"/home/me/work","write":false}$outEntry}""",
        ) as HeldRequest.ItemRun
        assertEquals("/home/me/work", both.cwdEntry!!.path)
        assertEquals("/home/me/out", both.output!!.entry.path)
    }

    /** ANDROID-PLAN 0.1.138 AA9: each malformed or contradicting case is deny only. */
    @Test
    fun aRunsFoldersAndFilesFailClosed() {
        val files = ""","flags":["member_files"],"folders":{$outEntry}""".replace("{,", "{")
        val cases = mapOf(
            "member_folder without cwd" to run(top = inFolder),
            "member_folder without folders" to run(withCwd("/home/me/work"), ""","flags":["member_folder"]"""),
            "member_folder without folders.cwd" to run(withCwd("/home/me/work"), ""","flags":["member_folder"],"folders":{}"""),
            "folders.cwd without member_folder" to run(withFiles(oneInput), ""","flags":["member_files"],"folders":{"cwd":{"path":"/home/me/work","write":false}}"""),
            "a cwd outside its entry" to run(withCwd("/home/me/other"), inFolder),
            "a cwd beside its entry by text prefix" to run(withCwd("/home/me/work2"), inFolder),
            "a cwd differing by case" to run(withCwd("/home/me/Work"), inFolder),
            "a cwd with a dot-dot" to run(withCwd("/home/me/work/../../etc"), inFolder),
            "a cwd with a trailing separator" to run(withCwd("/home/me/work/"), inFolder),
            "a cwd with an empty element" to run(withCwd("/home/me/work//x"), inFolder),
            "a cwd that is not absolute" to run(withCwd("${BS}${BS}home${BS}${BS}me${BS}${BS}work"), inFolder),
            "folders.cwd on a plain run" to run(top = ""","folders":{"cwd":{"path":"/home/me/work","write":false}}"""),
            "input paths over 16,384 bytes" to run(withFiles("[" + (1..5).joinToString(",") { """{"path":"/home/me/${"d".repeat(3300)}/f$it","size":1}""" } + "]"), ""","flags":["member_files"],"folders":{}"""),
            "a cwd without member_folder beside files" to run({ withFiles(oneInput)(withCwd("/home/me/work")(it)) }, ""","flags":["member_files"],"folders":{}"""),
            "an entry without write" to run(withCwd("/home/me/work"), ""","flags":["member_folder"],"folders":{"cwd":{"path":"/home/me/work"}}"""),
            "an entry with a string write" to run(withCwd("/home/me/work"), ""","flags":["member_folder"],"folders":{"cwd":{"path":"/home/me/work","write":"no"}}"""),
            "an entry at the root" to run(withCwd("/home"), ""","flags":["member_folder"],"folders":{"cwd":{"path":"/","write":false}}"""),
            "an unknown entry member" to run(withCwd("/home/me/work"), ""","flags":["member_folder"],"folders":{"cwd":{"path":"/home/me/work","write":false,"x":1}}"""),
            "an unknown folders member" to run(withCwd("/home/me/work"), ""","flags":["member_folder"],"folders":{"cwd":{"path":"/home/me/work","write":false},"x":{}}"""),
            "member_files without files" to run(top = ""","flags":["member_files"],"folders":{}"""),
            "files without member_files" to run(withFiles(oneInput), ""","folders":{}"""),
            "member_files without folders" to run(withFiles(oneInput), ""","flags":["member_files"]"""),
            "an output without folders.output" to run(withFiles(output = anOutput), ""","flags":["member_files"],"folders":{}"""),
            "folders.output without an output" to run(withFiles(oneInput), files),
            "an output entry that is read only" to run(withFiles(output = anOutput), ""","flags":["member_files"],"folders":{"output":{"path":"/home/me/out","write":false}}"""),
            "an output folder outside its entry" to run(withFiles(output = """{"folder":"/home/me/elsewhere","names":["a"]}"""), files),
            "no output names" to run(withFiles(output = """{"folder":"/home/me/out","names":[]}"""), files),
            "17 output names" to run(withFiles(output = """{"folder":"/home/me/out","names":[${(1..17).joinToString(",") { "\"f$it\"" }}]}"""), files),
            "an output name with a slash" to run(withFiles(output = """{"folder":"/home/me/out","names":["a/b"]}"""), files),
            "a reserved output name" to run(withFiles(output = """{"folder":"/home/me/out","names":["con.log"]}"""), files),
            "an output name ending in a dot" to run(withFiles(output = """{"folder":"/home/me/out","names":["a."]}"""), files),
            "the same output name twice by case" to run(withFiles(output = """{"folder":"/home/me/out","names":["A.txt","a.TXT"]}"""), files),
            "an unknown output member" to run(withFiles(output = """{"folder":"/home/me/out","names":["a"],"x":1}"""), files),
            "an input without size" to run(withFiles("""[{"path":"/home/me/a.txt"}]"""), ""","flags":["member_files"],"folders":{}"""),
            "a negative size" to run(withFiles("""[{"path":"/home/me/a.txt","size":-1}]"""), ""","flags":["member_files"],"folders":{}"""),
            "a fraction size" to run(withFiles("""[{"path":"/home/me/a.txt","size":1.5}]"""), ""","flags":["member_files"],"folders":{}"""),
            "an exponent size" to run(withFiles("""[{"path":"/home/me/a.txt","size":1e3}]"""), ""","flags":["member_files"],"folders":{}"""),
            "a file over 16 MiB" to run(withFiles("""[{"path":"/home/me/a.txt","size":16777217}]"""), ""","flags":["member_files"],"folders":{}"""),
            "over 64 MiB in all" to run(withFiles("[" + (1..5).joinToString(",") { """{"path":"/home/me/f$it","size":16777216}""" } + "]"), ""","flags":["member_files"],"folders":{}"""),
            "17 inputs" to run(withFiles("[" + (1..17).joinToString(",") { """{"path":"/home/me/f$it","size":1}""" } + "]"), ""","flags":["member_files"],"folders":{}"""),
            "a relative input" to run(withFiles("""[{"path":"me/a.txt","size":1}]"""), ""","flags":["member_files"],"folders":{}"""),
            "a reserved input name" to run(withFiles("""[{"path":"/home/me/NUL .txt","size":1}]"""), ""","flags":["member_files"],"folders":{}"""),
            "two inputs of one name" to run(withFiles("""[{"path":"/home/me/a/x.txt","size":1},{"path":"/home/me/b/X.txt","size":1}]"""), ""","flags":["member_files"],"folders":{}"""),
            "an unknown input member" to run(withFiles("""[{"path":"/home/me/a.txt","size":1,"x":1}]"""), ""","flags":["member_files"],"folders":{}"""),
            "inputs not a list" to run(withFiles("""{"path":"/home/me/a.txt","size":1}"""), ""","flags":["member_files"],"folders":{}"""),
        )
        cases.forEach { (why, h) -> assertEquals(why, HeldRequest.Unshown, h) }
    }

    /** §10.11's reserved names, judged up to the first dot, trailing spaces dropped, upper-cased rune by rune. */
    @Test
    fun reservedNames() {
        val sup1 = String(intArrayOf(0xB9), 0, 1)
        val dotless = String(intArrayOf(0x131), 0, 1)
        for (n in listOf("CON", "con", "Con.txt", "CON .txt", "nul  .log", "COM0", "lpt9.x", "COM$sup1", "conin$", "CONOUT$.txt")) {
            assertTrue(n, AgentApprovals.reserved(n))
        }
        for (n in listOf("CONSOLE", "COM10", "a.CON", " CON", "LPT", "CONIN")) assertFalse(n, AgentApprovals.reserved(n))
        assertTrue("conın$ upper-cases to CONIN$", AgentApprovals.reserved("con" + dotless + "n$"))
        assertFalse(AgentApprovals.flatName("."))
        assertFalse(AgentApprovals.flatName("a b "))
        assertFalse(AgentApprovals.flatName("x".repeat(256)))
        assertTrue(AgentApprovals.flatName("x".repeat(255)))
        assertFalse(AgentApprovals.flatName("a" + String(intArrayOf(0x202E), 0, 1)))
        assertTrue(AgentApprovals.flatName(".hidden"))
    }

    /** `\\` separates as `/` does, also in drive paths; the 16 MiB file and a root input's folder. */
    @Test
    fun separatorsSizesAndRoots() {
        val drive = run(withCwd("C:/work/x"), ""","flags":["member_folder"],"folders":{"cwd":{"path":"C:${BS}${BS}work","write":true}}""") as HeldRequest.ItemRun
        assertEquals("C:${BS}work", drive.cwdEntry!!.path)
        val back = run(withCwd("/home/me/work${BS}${BS}src"), inFolder) as HeldRequest.ItemRun
        assertEquals("/home/me/work${BS}src", back.cwd)
        assertEquals(HeldRequest.Unshown, run(withCwd("C:/other"), ""","flags":["member_folder"],"folders":{"cwd":{"path":"C:${BS}${BS}work","write":true}}"""))
        val max = run(withFiles("""[{"path":"/home/me/a.bin","size":16777216}]"""), ""","flags":["member_files"],"folders":{}""") as HeldRequest.ItemRun
        assertEquals(16_777_216L, max.inputs[0].size)
        assertEquals("/", RunInput("/a.txt", 1).folder)
        assertEquals("C:$BS", RunInput("C:${BS}a.txt", 1).folder)
        assertEquals("/home/me", RunInput("/home/me/a.txt", 1).folder)
        // A pending.list entry that differs only in its files is another request.
        val a = run(withFiles(oneInput), ""","flags":["member_files"],"folders":{}""")
        val b = run(withFiles(oneInput.replace("2048", "2049")), ""","flags":["member_files"],"folders":{}""")
        assertFalse(HeldRequests.same(a, b))
        assertTrue(HeldRequests.same(a, run(withFiles(oneInput), ""","flags":["member_files"],"folders":{}""")))
    }

    /**
     * (GC #20230) Every cap of a run's files and a proxy's length (VAULT-MESSAGING §10.11) is accepted exactly at its limit and
     * refused one over, so a `>` read as `>=` (or the reverse) is caught.
     */
    @Test
    fun eachCapIsAcceptedAtItsLimitAndRefusedOneOver() {
        val inputsOnly = ""","flags":["member_files"],"folders":{}"""
        val files = ""","flags":["member_files"],"folders":{$outEntry}""".replace("{,", "{")
        fun inputs(n: Int, size: Long = 1) = "[" + (1..n).joinToString(",") { """{"path":"/home/me/f$it","size":$size}""" } + "]"
        fun outputs(n: Int) = """{"folder":"/home/me/out","names":[${(1..n).joinToString(",") { "\"f$it\"" }}]}"""

        // 16 inputs; 17 refused.
        assertEquals(16, (run(withFiles(inputs(16)), inputsOnly) as HeldRequest.ItemRun).inputs.size)
        assertEquals(HeldRequest.Unshown, run(withFiles(inputs(17)), inputsOnly))
        // 16 output names; 17 refused.
        assertEquals(16, (run(withFiles(output = outputs(16)), files) as HeldRequest.ItemRun).output!!.names.size)
        assertEquals(HeldRequest.Unshown, run(withFiles(output = outputs(17)), files))
        // 16 MiB a file (16,777,216 bytes); one byte more refused.
        assertEquals(16_777_216L, (run(withFiles(inputs(1, 16_777_216)), inputsOnly) as HeldRequest.ItemRun).inputs[0].size)
        assertEquals(HeldRequest.Unshown, run(withFiles(inputs(1, 16_777_217)), inputsOnly))
        // 64 MiB in all (4 x 16 MiB); one byte more (a fifth file of 1 byte) refused.
        val full = (run(withFiles(inputs(4, 16_777_216)), inputsOnly) as HeldRequest.ItemRun).inputs
        assertEquals(67_108_864L, full.sumOf { it.size })
        val over = "[" + (1..4).joinToString(",") { """{"path":"/home/me/f$it","size":16777216}""" } +
            """,{"path":"/home/me/f5","size":1}]"""
        assertEquals(HeldRequest.Unshown, run(withFiles(over), inputsOnly))
        // 16,384 bytes of input paths in all (each path under its own 4,096); one byte more refused.
        fun paths(last: Int): String {
            val lens = listOf(3264, 3264, 3264, 3264, last)
            return "[" + lens.mapIndexed { i, x -> """{"path":"/home/me/${"d".repeat(x)}/f${i + 1}","size":1}""" }.joinToString(",") + "]"
        }
        val atLimit = run(withFiles(paths(3268)), inputsOnly) as HeldRequest.ItemRun
        assertEquals(16_384, atLimit.inputs.sumOf { it.path.toByteArray(Charsets.UTF_8).size })
        assertEquals(HeldRequest.Unshown, run(withFiles(paths(3269)), inputsOnly))
        // A name of 255 bytes; 256 refused (in an output, where only the name is judged).
        val name255 = "n".repeat(255)
        assertEquals(name255, (run(withFiles(output = """{"folder":"/home/me/out","names":["$name255"]}"""), files) as HeldRequest.ItemRun).output!!.names[0])
        assertEquals(HeldRequest.Unshown, run(withFiles(output = """{"folder":"/home/me/out","names":["${"n".repeat(256)}"]}"""), files))
        // A proxy's length: 60 to 3,600 seconds.
        assertEquals(60, (held(PROXY_BODY.replace("3600", "60"), PROXY_NOTE) as HeldRequest.ItemProxy).seconds)
        assertEquals(HeldRequest.Unshown, held(PROXY_BODY.replace("3600", "59"), PROXY_NOTE))
        assertEquals(3_600, (held(PROXY_BODY, PROXY_NOTE) as HeldRequest.ItemProxy).seconds)
        assertEquals(HeldRequest.Unshown, held(PROXY_BODY.replace("3600", "3601"), PROXY_NOTE))
    }

    /** (GC #20230) The lower bounds, and the byte caps counted in UTF-8 bytes, not characters. */
    @Test
    fun lowerBoundsAndBytesNotCharacters() {
        val inputsOnly = ""","flags":["member_files"],"folders":{}"""
        val files = ""","flags":["member_files"],"folders":{$outEntry}""".replace("{,", "{")
        // An empty output name is refused; an input of 0 bytes is accepted (a non-negative integer).
        assertEquals(HeldRequest.Unshown, run(withFiles(output = """{"folder":"/home/me/out","names":[""]}"""), files))
        val empty = run(withFiles("""[{"path":"/home/me/empty.txt","size":0}]"""), inputsOnly) as HeldRequest.ItemRun
        assertEquals(0L, empty.inputs[0].size)
        // A name of 255 bytes in 128 characters accepted, 256 bytes in 128 characters refused.
        val e = String(intArrayOf(0xE9), 0, 1) // two bytes in UTF-8
        val n255 = e.repeat(127) + "x"
        assertEquals(n255, (run(withFiles(output = """{"folder":"/home/me/out","names":["$n255"]}"""), files) as HeldRequest.ItemRun).output!!.names[0])
        assertEquals(HeldRequest.Unshown, run(withFiles(output = """{"folder":"/home/me/out","names":["${e.repeat(128)}"]}"""), files))
        // 16,384 bytes of input paths in about half as many characters; one byte more refused.
        fun paths(last: String) = "[" + (listOf(e.repeat(1632), e.repeat(1632), e.repeat(1632), e.repeat(1632), last))
            .mapIndexed { i, d -> """{"path":"/home/me/$d/f${i + 1}","size":1}""" }.joinToString(",") + "]"
        val atLimit = run(withFiles(paths(e.repeat(1634))), inputsOnly) as HeldRequest.ItemRun
        assertEquals(16_384, atLimit.inputs.sumOf { it.path.toByteArray(Charsets.UTF_8).size })
        assertTrue(atLimit.inputs.sumOf { it.path.length } < 16_384)
        assertEquals(HeldRequest.Unshown, run(withFiles(paths(e.repeat(1634) + "x")), inputsOnly))
    }
}
