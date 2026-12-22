package com.vettid.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Kotlin runs a class's property initializers and `init` blocks in the order they are written. An `init` block that starts
 * work (a coroutine on a background dispatcher, a collector on `Dispatchers.Main.immediate`, a callback handed out) before
 * a property declared below it is set lets that work find the property null or zero, or see its value reset by the
 * initializer afterwards: the calls controller's ring lock did, a crash at first launch.
 *
 * So in the app's code (every source set but the tests') no property with a backing field follows an `init` block in its
 * class or object. Exempt: an `init` block made only of `check`/`require` calls (read as written: `check(start())` would
 * pass), and one right under a `// init-order:` comment that says why it must come where it is.
 *
 * Not covered: work started from a property's own initializer (a `scope.launch` or an eager `stateIn` there, as in
 * ApprovalDetailViewModel's `uiState`): it runs in the same order, and its reads are for review to judge.
 */
class InitOrderSourceTest {
    @Test
    fun noPropertyFollowsAnInitBlock() {
        val root = File("..").canonicalFile
        val dirs = listOf(File(root, "app")) + File(root, "core").listFiles().orEmpty() + File(root, "feature").listFiles().orEmpty()
        val files = dirs.flatMap { File(it, "src").listFiles().orEmpty().toList() }
            .filter { it.isDirectory && !it.name.contains("test", ignoreCase = true) }
            .flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertTrue("the source was not found from ${File(".").canonicalPath}", files.size > MIN_FILES)
        val hits = files.flatMap { f -> InitOrder.violations(f.readText()).map { "${f.relativeTo(root)}:$it" } }
        assertEquals("properties declared after an init block:\n" + hits.joinToString("\n"), emptyList<String>(), hits)
    }

    @Test
    fun theCheckSeesWhatItLooksFor() {
        val late = """
            class A(private val s: Scope, private val ok: () -> Boolean = { true }) : Base() {
                private val early = 1
                init {
                    s.launch { use(late) }
                }
                private val late = Any()
            }
        """.trimIndent()
        assertEquals(listOf("6: A.late follows the init block at line 3"), InitOrder.violations(late))

        val lazy = "class A {\n    init { start() }\n    val x by lazy { 1 }\n}\n"
        assertEquals(listOf("3: A.x follows the init block at line 2"), InitOrder.violations(lazy))

        // Braces in strings, templates, characters and comments do not move the class's body.
        val noisy = "class A {\n    // }\n    /* { */\n    val s = \"}\${ if (b) \"{\" else '}' }\"\n    init { go() }\n" +
            "    val t = 2\n}\n"
        assertEquals(listOf("6: A.t follows the init block at line 5"), InitOrder.violations(noisy))

        val clean = """
            class B(n: Int) {
                init {
                    require(n > 0) { "n" }
                    check(n < 9)
                }
                val after = n
                // init-order: before the property on purpose, it starts nothing
                init { mark() }
                val alsoAfter = 2
                val getterOnly: Int get() = after
                val typed: Int
                    get() = 3
                inner class C {
                    val c = 1
                }
                fun f() {
                    val local = 1
                }
            }
        """.trimIndent()
        assertEquals(emptyList<String>(), InitOrder.violations(clean))

        // A companion object, an anonymous object, a header continued on the next line, an annotation with a target.
        val more = "class H\n    @Inject constructor(s: S) {\n    init { go() }\n    @field:Volatile private var h = 0\n" +
            "    companion object {\n        init { go() }\n        val c = 1\n    }\n}\n" +
            "val o = object : Runnable {\n    init { go() }\n    val r = 1\n    override fun run() = Unit\n}\n"
        assertEquals(
            listOf(
                "4: H.h follows the init block at line 3",
                "7: Companion.c follows the init block at line 6",
                "12: object.r follows the init block at line 11",
            ),
            InitOrder.violations(more),
        )

        // The other shapes a declaration takes: an init's brace on the next line or an annotation before it; a modifier
        // before an annotation; `>=` with no space; a val that a later init assigns; members after `;`; a plain object.
        val shapes = "class S {\n    init\n    {\n        go()\n    }\n    private @Volatile var a = 0\n" +
            "    val b: List<Int>= listOf()\n    val c: Int\n    init { c = 1 }\n    val d = 1; val e = 2\n}\n" +
            "val p = object {\n    @Suppress(\"x\") init { go() }\n    val q = 1\n}\n"
        assertEquals(
            listOf(
                "6: S.a follows the init block at line 2",
                "7: S.b follows the init block at line 2",
                "8: S.c follows the init block at line 2",
                "10: S.d follows the init block at line 2",
                "10: S.e follows the init block at line 2",
                "14: object.q follows the init block at line 13",
            ),
            InitOrder.violations(shapes),
        )

        // An exemption gives its reason; a guard is read as written.
        val reasons = "class U {\n    // init-order:\n    init { go() }\n    val g = 1\n}\n" +
            "class V {\n    init { check(start()) }\n    val h = 1\n}\n"
        assertEquals(listOf("4: U.g follows the init block at line 3"), InitOrder.violations(reasons))

        // A nested class is judged on its own.
        val nested = "class O {\n    val o = 1\n    class N {\n        init { go() }\n        val n = 2\n    }\n}\n"
        assertEquals(listOf("5: N.n follows the init block at line 4"), InitOrder.violations(nested))
    }

    private companion object {
        const val MIN_FILES = 50
    }
}

/** The rule of [InitOrderSourceTest] over one Kotlin source text: its violations as "line: Class.property follows …". */
internal object InitOrder {
    private val HEADER = Regex("""\b(?:class|object)\s+(\w+)|\b(companion)\s+object\b|\bobject(?=\s*[:{])""")
    private val PROPERTY = Regex(
        """^(?:(?:@[\w.:]+(?:\([^)\n]*\))?|private|internal|protected|public|override|open|final|const|lateinit|abstract)\s+)*""" +
            """(?:val|var)\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(`?\w+`?)""",
    )
    private val INIT = Regex("""^(?:@[\w.:]+(?:\([^)\n]*\))?\s+)*init\s*\{""")
    private val GUARD = Regex("""\b(check|require|checkNotNull|requireNotNull)\s*\(""")
    private val NO_BODY = Regex(
        """^\s*(class|object|interface|fun|val|var|enum|sealed|data|private|internal|public|protected|abstract|open|override|""" +
            """companion|init|typealias|const|lateinit|inline|suspend|annotation|value|@|\}|$)""",
    )

    @Suppress("NestedBlockDepth", "LoopWithTooManyJumpStatements") // one pass over the body's members
    fun violations(text: String): List<String> {
        val m = mask(text)
        val lineOf = lineIndex(m)
        val original = text.lines()
        val out = mutableListOf<String>()
        for (h in HEADER.findAll(m)) {
            val open = bodyStart(m, h.range.last + 1) ?: continue
            val close = matching(m, open)
            var firstInit: Int? = null
            val starts = memberStarts(m, open, close)
            for ((n, start) in starts.withIndex()) {
                val rest = m.substring(start, minOf(close, m.indexOf('\n', start).let { if (it < 0) close else it }))
                val line = lineOf(start)
                if (INIT.containsMatchIn(m.substring(start, minOf(close, start + LOOK)))) {
                    val brace = m.indexOf('{', start)
                    val body = m.substring(brace + 1, matching(m, brace))
                    if (firstInit == null && !guardsOnly(body) && !exempt(original, line)) firstInit = line
                    continue
                }
                val p = PROPERTY.find(rest) ?: continue
                val init = firstInit ?: continue
                if (NO_FIELD.containsMatchIn(p.value)) continue
                if (hasField(m, start, starts.getOrElse(n + 1) { close })) {
                    val name = h.groupValues[1].ifEmpty { if (h.groupValues[2].isNotEmpty()) "Companion" else "object" }
                    out += "$line: $name.${p.groupValues[1]} follows the init block at line $init"
                }
            }
        }
        return out
    }

    /** [text] with strings, characters and comments blanked (line breaks kept), so that only code's braces are left. */
    fun mask(text: String): String {
        val out = text.toCharArray()
        fun blank(from: Int, to: Int) {
            for (k in from until minOf(to, out.size)) if (out[k] != '\n') out[k] = ' '
        }
        var i = 0
        while (i < text.length) {
            val end = skip(text, i)
            if (end > i) {
                blank(i, end)
                i = end
            } else {
                i++
            }
        }
        return String(out)
    }

    /** The end of the string, character or comment at [i], or [i] when none starts there. */
    @Suppress("NestedBlockDepth") // a small lexer: nested comments
    private fun skip(s: String, i: Int): Int = when {
        s.startsWith("//", i) -> s.indexOf('\n', i).let { if (it < 0) s.length else it }
        s.startsWith("/*", i) -> {
            var depth = 0
            var j = i
            while (j < s.length) {
                if (s.startsWith("/*", j)) {
                    depth++
                    j += 2
                } else if (s.startsWith("*/", j)) {
                    depth--
                    j += 2
                    if (depth == 0) break
                } else {
                    j++
                }
            }
            j
        }
        s[i] == '\'' -> {
            var j = i + 1
            while (j < s.length && s[j] != '\'') j += if (s[j] == '\\') 2 else 1
            j + 1
        }
        s[i] == '"' -> stringEnd(s, i)
        else -> i
    }

    @Suppress("NestedBlockDepth") // a small lexer: raw strings and templates
    private fun stringEnd(s: String, i: Int): Int {
        val raw = s.startsWith("\"\"\"", i)
        val quote = if (raw) "\"\"\"" else "\""
        var j = i + quote.length
        while (j < s.length) {
            when {
                !raw && s[j] == '\\' -> j += 2
                s.startsWith(quote, j) -> {
                    j += quote.length
                    if (raw) while (j < s.length && s[j] == '"') j++
                    return j
                }
                s.startsWith("\${", j) -> j = templateEnd(s, j + 2)
                else -> j++
            }
        }
        return j
    }

    /** The end of a `${…}` template whose expression starts at [i]: its braces, strings and comments taken into account. */
    private fun templateEnd(s: String, i: Int): Int {
        var depth = 1
        var j = i
        while (j < s.length) {
            val end = skip(s, j)
            if (end > j) {
                j = end
                continue
            }
            if (s[j] == '{') depth++
            if (s[j] == '}' && --depth == 0) return j + 1
            j++
        }
        return j
    }

    private fun lineIndex(m: String): (Int) -> Int {
        val starts = mutableListOf(0)
        m.forEachIndexed { k, c -> if (c == '\n') starts += k + 1 }
        return { pos -> starts.binarySearch(pos).let { if (it >= 0) it + 1 else -it - 1 } }
    }

    /** The `{` that opens the body of the class whose header ends at [from], or null for a class without a body. */
    @Suppress("NestedBlockDepth") // a small lexer: the header's brackets
    private fun bodyStart(m: String, from: Int): Int? {
        var depth = 0
        var k = from
        while (k < m.length) {
            when (m[k]) {
                '(', '[' -> depth++
                ')', ']' -> depth--
                '{' -> if (depth == 0) return k
                '}' -> if (depth == 0) return null
                '\n' -> if (depth == 0) {
                    val next = m.substring(k + 1, minOf(m.length, k + 1 + NO_BODY_LOOK))
                    if (!CONSTRUCTOR.containsMatchIn(next) && NO_BODY.containsMatchIn(next)) return null
                }
            }
            k++
        }
        return null
    }

    private fun matching(m: String, open: Int): Int {
        var depth = 0
        for (k in open until m.length) {
            if (m[k] == '{') depth++
            if (m[k] == '}' && --depth == 0) return k
        }
        return m.length
    }

    /** Where each declaration of the body between [open] and [close] starts (its first character at the body's own depth). */
    private fun memberStarts(m: String, open: Int, close: Int): List<Int> {
        val starts = mutableListOf<Int>()
        var depth = 0
        var parens = 0
        var lineStart = true
        for (k in open + 1 until close) {
            val c = m[k]
            val atTop = lineStart && depth == 0 && parens == 0
            if (atTop && !c.isWhitespace() && !continues(m, k, close)) starts += k
            when (c) {
                '{' -> depth++
                '}' -> depth--
                '(', '[' -> parens++
                ')', ']' -> parens--
            }
            // A line break or a `;` ends a declaration: what follows starts the next one.
            lineStart = c == '\n' || (c == ';' && depth == 0 && parens == 0) || (lineStart && (c == ' ' || c == '\t'))
        }
        return starts
    }

    /** Whether the line at [k] continues the declaration above it (`= …`, `.call()`, an accessor). */
    private fun continues(m: String, k: Int, close: Int): Boolean = CONTINUATION.containsMatchIn(m.substring(k, minOf(close, k + LOOK)))

    /**
     * Whether the property declared at [start] (up to [end]) has a backing field: an initializer or a delegate before any
     * accessor, or neither and no accessor (an init block assigns it).
     */
    private fun hasField(m: String, start: Int, end: Int): Boolean {
        var depth = 0
        for (k in start until end) {
            val c = m[k]
            when {
                c == '(' || c == '[' || c == '{' -> depth++
                c == ')' || c == ']' || c == '}' -> depth--
                depth != 0 -> Unit
                ACCESSOR.matchesAt(m, k) && (k == 0 || !m[k - 1].isLetterOrDigit()) -> return false
                DELEGATE.matchesAt(m, k) -> return true
                c == '=' && m.getOrNull(k + 1) != '=' && (m.getOrNull(k - 1) ?: ' ') !in "=!" -> return true
            }
        }
        return true
    }

    /** Whether an `init` block's [body] (masked) holds only `check`/`require` calls. */
    private fun guardsOnly(body: String): Boolean {
        var rest = body
        while (true) {
            val g = GUARD.find(rest) ?: break
            var end = matchingParen(rest, g.range.last)
            val lambda = Regex("""\G\s*\{""").find(rest, end)
            if (lambda != null) end = matching(rest, lambda.range.last) + 1
            rest = rest.removeRange(g.range.first, end)
        }
        return rest.isBlank()
    }

    private fun matchingParen(s: String, open: Int): Int {
        var depth = 0
        for (k in open until s.length) {
            if (s[k] == '(') depth++
            if (s[k] == ')' && --depth == 0) return k + 1
        }
        return s.length
    }

    /** Whether the comment lines right above line [line] (1-based) say `init-order:` with a reason. */
    private fun exempt(lines: List<String>, line: Int): Boolean {
        var k = line - 2
        while (k >= 0 && lines[k].trimStart().startsWith("//")) {
            if (REASON.containsMatchIn(lines[k])) return true
            k--
        }
        return false
    }

    private val REASON = Regex("""//\s*init-order:\s*\S""")
    private val NO_FIELD = Regex("""\b(const|lateinit|abstract)\s""")
    private val CONTINUATION = Regex("""^(=|\.|\?|:|by\s|get\b|set\b|private\s+set\b|internal\s+set\b|protected\s+set\b)""")
    private val ACCESSOR = Regex("""(get|set)\s*\(""")
    private val DELEGATE = Regex("""\sby\s""")
    private val CONSTRUCTOR = Regex("""^\s*(?:@\w+\s+)*(?:(?:private|internal|protected|public)\s+)?constructor\b""")
    private const val NO_BODY_LOOK = 40
    private const val LOOK = 80
}
