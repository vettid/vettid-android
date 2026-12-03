package com.vettid.core.data.items

import com.vettid.core.crypto.json.JsonArray
import com.vettid.core.crypto.json.JsonBool
import com.vettid.core.crypto.json.JsonNumber
import com.vettid.core.crypto.json.JsonObject
import com.vettid.core.crypto.json.JsonString
import com.vettid.core.crypto.json.StrictJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.vettid.core.relay.TransportRetry
import java.io.IOException
import java.util.concurrent.TimeUnit

/*
 * Scan to add items (GC #22684, the owner's demo): a one-time claim code from snacks.vettid.org, fetched only after the
 * member's tap, read strictly, shown as a preview (names, tags, labels; never a value) and added only on the member's
 * second tap, through the ordinary item create. Nothing here is logged; the claim and the bundle print their type
 * names only.
 */

/** A claim code: its id (in the request's path) and its key (in the request's body). Prints nothing of either. */
class SnackClaim internal constructor(val claimId: String, internal val key: String) {
    override fun toString(): String = "SnackClaim"
}

/** The only codes the app accepts, exactly: no other host, scheme, port, path or user part. */
object SnackLinks {
    const val HOST = "snacks.vettid.org"
    const val ORIGIN = "https://$HOST"
    private const val WEB_PREFIX = "$ORIGIN/claim#"
    const val APP_PREFIX = "vettid://add-items#"
    private const val MAX_PART = 128
    private val PART = Regex("[A-Za-z0-9_-]{1,$MAX_PART}")

    /** Whether an opened URI is meant for scan to add (the shell hands it on; [parse] still decides). */
    fun isAddItemsUri(raw: String): Boolean = raw.startsWith("vettid://add-items")

    /**
     * The claim in [raw]: `https://snacks.vettid.org/claim#<claimId>.<k>`, or `vettid://add-items#<claimId>.<k>`; each
     * part 1 to 128 of `A-Z a-z 0-9 _ -`. Anything else is null, and nothing may be fetched for it.
     */
    fun parse(raw: String): SnackClaim? {
        val s = raw.trim(' ', '\n', '\r', '\t')
        val prefix = listOf(WEB_PREFIX, APP_PREFIX).firstOrNull { s.startsWith(it) }
        val parts = prefix?.let { s.substring(it.length).split('.') }
        return parts?.takeIf { it.size == 2 && it.all { p -> PART.matches(p) } }?.let { SnackClaim(it[0], it[1]) }
    }
}

/**
 * A secret field of an item to add: its label, and its value, held as characters so it can be wiped. Best effort: the
 * JSON reader's and the create's own copies are strings the JVM cannot wipe; they are dropped, and go with the garbage.
 */
class SnackField internal constructor(val label: String, value: CharArray) {
    private var held: CharArray? = value

    /** The value, for the create; null once wiped. */
    internal fun value(): CharArray? = held

    internal fun wipe() {
        held?.fill('\u0000')
        held = null
    }

    override fun toString(): String = "SnackField"
}

/** An item to add, as the preview shows it: name, category, tags (as the vault stores them) and its secret fields. */
class SnackItem internal constructor(val name: String, val category: String, val tags: List<String>, val fields: List<SnackField>) {
    override fun toString(): String = "SnackItem"
}

/** The items of one claim. [wipe] drops every value; after it, [drafts] is null. */
class SnackBundle internal constructor(val items: List<SnackItem>) {
    @Volatile private var wiped = false

    /** Each item as a secret item whose fields are password fields holding the exact values; null once wiped. */
    fun drafts(): List<ItemDraft>? {
        val values = items.map { i -> i.fields.map { it.value() } }
        if (wiped || values.flatten().any { it == null }) return null
        return items.mapIndexed { n, item ->
            val fields = item.fields.mapIndexed { k, f ->
                DraftField(label = f.label, kind = FieldKinds.PASSWORD, text = String(values[n][k]!!))
            }
            ItemDraft(name = item.name, category = item.category, sensitivity = Sensitivity.SECRET, tags = item.tags, fields = fields)
        }
    }

    fun wipe() {
        wiped = true
        items.forEach { i -> i.fields.forEach { it.wipe() } }
    }

    override fun toString(): String = "SnackBundle(${items.size})"
}

/**
 * The bundle as snacks.vettid.org answers a claim, read strictly (duplicate members refused):
 * `{"v":1,"from":"snacks.vettid.org","items":[{"name","category","tags":[…],"fields":[{"label","secret":true,"value"}]}]}`,
 * no other member at any level; 1 to 4 items, no two of one name; names and labels 1 to 64 characters; one of the app's categories; tags as
 * the app allows them (normalised, not reserved); 1 to 4 fields, each `secret: true` with a value of 1 to 256
 * characters; and every item one the vault would take ([ItemChecks.check]). Anything else: null, nothing added.
 */
object SnackBundles {
    const val MAX_BYTES = 16 * 1024
    const val MAX_ITEMS = 4
    const val MAX_FIELDS = 4
    const val MAX_NAME = 64
    const val MAX_LABEL = 64
    const val MAX_VALUE = 256

    /** Anything this reader refuses; caught in [parse] alone. */
    private class Refused : Exception()

    private fun need(ok: Boolean) {
        if (!ok) throw Refused()
    }

    fun parse(body: ByteArray): SnackBundle? = parse(body, mutableListOf())

    /** [made]: every field read before a refusal; each is wiped then (the tests look). */
    internal fun parse(body: ByteArray, made: MutableList<SnackField>): SnackBundle? {
        return try {
            need(body.size <= MAX_BYTES)
            val root = runCatching { StrictJson.parseObject(body) }.getOrNull()
            need(root != null && root.members.keys == setOf("v", "from", "items"))
            need((root!!["v"] as? JsonNumber)?.raw == "1")
            need((root["from"] as? JsonString)?.value == SnackLinks.HOST)
            val list = (root["items"] as? JsonArray)?.items.orEmpty()
            need(list.size in 1..MAX_ITEMS)
            val items = list.map { item(it as? JsonObject, made) }
            // One name per item: a retry after a lost answer tells the items apart by name.
            need(items.map { it.name }.distinct().size == items.size)
            SnackBundle(items)
        } catch (_: Refused) {
            made.forEach { it.wipe() }
            null
        }
    }

    private fun item(o: JsonObject?, made: MutableList<SnackField>): SnackItem {
        need(o != null && o.members.keys == setOf("name", "category", "tags", "fields"))
        val name = text(o!!["name"], MAX_NAME)
        val category = (o["category"] as? JsonString)?.value
        need(category != null && category in ItemChecks.RECOMMENDED_CATEGORIES)
        val rawTags = ((o["tags"] as? JsonArray) ?: throw Refused()).items.map { (it as? JsonString)?.value ?: throw Refused() }
        need(rawTags.none { it.isBlank() })
        val tags = ItemChecks.normalizeTags(rawTags)
        need(tags != null && tags.size == rawTags.size)
        val rawFields = (o["fields"] as? JsonArray)?.items.orEmpty()
        need(rawFields.size in 1..MAX_FIELDS)
        val fields = rawFields.map { field(it as? JsonObject).also(made::add) }
        val draft = ItemDraft(
            name = name,
            category = category!!,
            sensitivity = Sensitivity.SECRET,
            tags = tags!!,
            fields = fields.map { DraftField(label = it.label, kind = FieldKinds.PASSWORD, text = String(it.value()!!)) },
        )
        need(ItemChecks.check(draft).ok)
        return SnackItem(name, category, tags, fields)
    }

    private fun field(o: JsonObject?): SnackField {
        need(o != null && o.members.keys == setOf("label", "secret", "value"))
        val label = text(o!!["label"], MAX_LABEL)
        need((o["secret"] as? JsonBool)?.value == true)
        return SnackField(label, text(o["value"], MAX_VALUE, trimmed = false).toCharArray())
    }

    /**
     * A string of 1 to [max] characters (code points). A name or label ([trimmed]) the editor would trim is refused, so
     * the preview never shows an item the vault would not store as shown; a value is stored exactly, spaces and all.
     */
    private fun text(v: Any?, max: Int, trimmed: Boolean = true): String {
        val s = (v as? JsonString)?.value ?: throw Refused()
        need(s.codePointCount(0, s.length) in 1..max && (!trimmed || CanonicalForms.trim(s) == s))
        return s
    }
}

/** What a claim came back as. */
sealed interface ClaimResult {
    class Got(val bundle: SnackBundle) : ClaimResult {
        override fun toString(): String = "Got"
    }

    /** 404, 409 or 410: already used or expired. */
    data object Spent : ClaimResult

    /** No answer, a timeout, or a 5xx or 429: the app's network error. */
    data object Network : ClaimResult

    /** Any other answer, or a bundle that does not read: nothing is added. */
    data object Refused : ClaimResult
}

/** Claims a code (it is spent by this, whatever the answer). */
fun interface SnackClaims {
    suspend fun claim(claim: SnackClaim): ClaimResult
}

/**
 * `POST https://snacks.vettid.org/api/claim/<claimId>` with `{"k":"<k>"}`: no cookies, no cache, redirects refused,
 * no retry or replay of the request, 15 s, an answer of at most [SnackBundles.MAX_BYTES] JSON. The body's bytes are wiped
 * once read.
 */
class SnackClaimClient(base: OkHttpClient, private val origin: String = SnackLinks.ORIGIN) : SnackClaims {
    private val http = base.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        // The claim spends the code: a replayed POST would be answered 409 and lose the items.
        .retryOnConnectionFailure(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .callTimeout(TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    /** For the tests: whether OkHttp may replay the request (never). */
    internal val replays: Boolean get() = http.retryOnConnectionFailure

    override suspend fun claim(claim: SnackClaim): ClaimResult = try {
        withContext(Dispatchers.IO) { post(claim) }
    } catch (_: IOException) {
        ClaimResult.Network
    }

    private fun post(claim: SnackClaim): ClaimResult {
        // Both parts are of A-Z a-z 0-9 _ - only (SnackLinks.parse), so neither needs escaping.
        val body = "{\"k\":\"${claim.key}\"}".toRequestBody(JSON)
        val req = Request.Builder().url("$origin/api/claim/${claim.claimId}").post(body).header("Accept", "application/json")
            .tag(TransportRetry.Policy::class.java, TransportRetry.Policy.NEVER) // the shared client's retry: never (as a relay claim)
            .build()
        return http.newCall(req).execute().use { r ->
            when {
                r.code in SPENT -> ClaimResult.Spent
                r.code == TOO_MANY || r.code >= SERVER_ERROR -> ClaimResult.Network
                r.code != OK -> ClaimResult.Refused
                !json(r.body.contentType()) || r.body.contentLength() > SnackBundles.MAX_BYTES -> ClaimResult.Refused
                else -> bundle(r.body.source())
            }
        }
    }

    /** At most [SnackBundles.MAX_BYTES], read and wiped. */
    private fun bundle(src: okio.BufferedSource): ClaimResult {
        src.request(SnackBundles.MAX_BYTES.toLong() + 1)
        if (src.buffer.size > SnackBundles.MAX_BYTES) return ClaimResult.Refused
        val bytes = src.buffer.readByteArray()
        return try {
            SnackBundles.parse(bytes)?.let { ClaimResult.Got(it) } ?: ClaimResult.Refused
        } finally {
            bytes.fill(0)
        }
    }

    private fun json(t: okhttp3.MediaType?) = t != null && t.type == "application" && t.subtype == "json"

    private companion object {
        const val TIMEOUT_S = 15L
        const val OK = 200
        const val TOO_MANY = 429
        const val SERVER_ERROR = 500
        val SPENT = setOf(404, 409, 410)
        val JSON = "application/json".toMediaType()
    }
}

/**
 * A `vettid://add-items#…` link the app was opened with, waiting for the shell (memory only; a link is taken once). One
 * that waited longer than a claim lives ([MAX_WAIT_MS]) is dropped when taken; a wipe clears it ([clear]).
 */
class SnackLinkInbox(private val elapsed: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val flow = MutableStateFlow<String?>(null)
    val link: StateFlow<String?> = flow.asStateFlow()
    private var at = 0L

    @Synchronized
    fun offer(raw: String) {
        at = elapsed()
        flow.value = raw
    }

    /** A link taken from the inbox; [expired] when it waited past [MAX_WAIT_MS] (its claim has ended, nothing is sent). */
    class Taken(val raw: String, val expired: Boolean) {
        override fun toString(): String = "Taken(expired=$expired)"
    }

    /** The waiting link, taken (cleared); null when there is none. */
    @Synchronized
    fun take(): Taken? = flow.value?.let { raw ->
        flow.value = null
        Taken(raw, elapsed() - at > MAX_WAIT_MS)
    }

    @Synchronized
    fun clear() {
        flow.value = null
    }

    companion object {
        /** A claim lives 10 minutes from the session's start. */
        const val MAX_WAIT_MS = 10 * 60 * 1000L
    }
}
