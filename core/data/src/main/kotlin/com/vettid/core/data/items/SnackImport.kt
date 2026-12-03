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
        val fragment = when {
            s.startsWith(WEB_PREFIX) -> s.substring(WEB_PREFIX.length)
            s.startsWith(APP_PREFIX) -> s.substring(APP_PREFIX.length)
            else -> return null
        }
        val parts = fragment.split('.')
        if (parts.size != 2 || !parts.all { PART.matches(it) }) return null
        return SnackClaim(parts[0], parts[1])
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
        if (wiped) return null
        return items.map { item ->
            val fields = item.fields.map { f ->
                DraftField(label = f.label, kind = FieldKinds.PASSWORD, text = String(f.value() ?: return null))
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
 * no other member at any level; 1 to 4 items; names and labels 1 to 64 characters; one of the app's categories; tags as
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

    fun parse(body: ByteArray): SnackBundle? {
        if (body.size > MAX_BYTES) return null
        val root = runCatching { StrictJson.parseObject(body) }.getOrNull() ?: return null
        if (root.members.keys != setOf("v", "from", "items")) return null
        if ((root["v"] as? JsonNumber)?.raw != "1") return null
        if ((root["from"] as? JsonString)?.value != SnackLinks.HOST) return null
        val list = (root["items"] as? JsonArray)?.items ?: return null
        if (list.size !in 1..MAX_ITEMS) return null
        val items = mutableListOf<SnackItem>()
        for (v in list) {
            val item = item(v as? JsonObject)
            if (item == null) {
                items.forEach { i -> i.fields.forEach { it.wipe() } }
                return null
            }
            items += item
        }
        return SnackBundle(items)
    }

    private fun item(o: JsonObject?): SnackItem? {
        if (o == null || o.members.keys != setOf("name", "category", "tags", "fields")) return null
        val name = text(o["name"], MAX_NAME) ?: return null
        val category = (o["category"] as? JsonString)?.value?.takeIf { it in ItemChecks.RECOMMENDED_CATEGORIES } ?: return null
        val rawTags = (o["tags"] as? JsonArray)?.items?.map { (it as? JsonString)?.value ?: return null } ?: return null
        if (rawTags.any { it.isBlank() }) return null
        val tags = ItemChecks.normalizeTags(rawTags)?.takeIf { it.size == rawTags.size } ?: return null
        val rawFields = (o["fields"] as? JsonArray)?.items ?: return null
        if (rawFields.size !in 1..MAX_FIELDS) return null
        val fields = rawFields.map { field(it as? JsonObject) ?: return null }
        val draft = ItemDraft(
            name = name,
            category = category,
            sensitivity = Sensitivity.SECRET,
            tags = tags,
            fields = fields.map { DraftField(label = it.label, kind = FieldKinds.PASSWORD, text = String(it.value()!!)) },
        )
        if (!ItemChecks.check(draft).ok) {
            fields.forEach { it.wipe() }
            return null
        }
        return SnackItem(name, category, tags, fields)
    }

    private fun field(o: JsonObject?): SnackField? {
        if (o == null || o.members.keys != setOf("label", "secret", "value")) return null
        val label = text(o["label"], MAX_LABEL) ?: return null
        if ((o["secret"] as? JsonBool)?.value != true) return null
        val value = text(o["value"], MAX_VALUE) ?: return null
        return SnackField(label, value.toCharArray())
    }

    /**
     * A string of 1 to [max] characters (code points), as it would be sent: one the editor would trim is refused, so the
     * preview never shows an item the vault would not store as shown.
     */
    private fun text(v: Any?, max: Int): String? {
        val s = (v as? JsonString)?.value ?: return null
        val n = s.codePointCount(0, s.length)
        return s.takeIf { n in 1..max && CanonicalForms.trim(it) == it }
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
                else -> {
                    val src = r.body.source()
                    src.request(SnackBundles.MAX_BYTES.toLong() + 1)
                    if (src.buffer.size > SnackBundles.MAX_BYTES) {
                        ClaimResult.Refused
                    } else {
                        val bytes = src.buffer.readByteArray()
                        try {
                            SnackBundles.parse(bytes)?.let { ClaimResult.Got(it) } ?: ClaimResult.Refused
                        } finally {
                            bytes.fill(0)
                        }
                    }
                }
            }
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

/** A `vettid://add-items#…` link the app was opened with, waiting for the shell (memory only; a link is taken once). */
class SnackLinkInbox {
    private val flow = MutableStateFlow<String?>(null)
    val link: StateFlow<String?> = flow.asStateFlow()

    fun offer(raw: String) {
        flow.value = raw
    }

    /** The waiting link, taken (cleared). */
    fun take(): String? = flow.value.also { flow.value = null }
}
