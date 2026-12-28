package com.vettid.core.data.social

import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.vault.CredentialRepository
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.data.vault.VaultCodes
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.vaultGuard
import com.vettid.core.vault.DeviceStateStore
import com.vettid.core.vault.PendingPage
import com.vettid.core.vault.pendingList
import com.vettid.core.vault.VaultApi
import com.vettid.core.vault.devicePairReject
import com.vettid.core.vault.connectionAsksMute
import com.vettid.core.vault.connectionAsksResume
import com.vettid.core.vault.VaultJson
import com.vettid.core.vault.VaultMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Connections, messages and approvals on this device (ANDROID-PLAN §4, A4),
 * over the vault client. Lists live in memory and are re-read from the vault
 * (which keeps the history) on unlock and on its events: connections,
 * connection requests (`connection.request.list`, VAULT-MESSAGING 0.10.2),
 * grant and critical-item requests. Approvals that only arrive as events
 * (share decisions, member authentication, desktop and agent requests), the names
 * requests showed and the peers' declines are kept in memory only (owner decision
 * 2026-10-27) and dropped with the open vault; the safety codes of open requests come
 * from the request list (`sas`), so nothing about them is stored.
 *
 * [onEvent] gets every event of the vault ([com.vettid.core.data.vault.VaultManager]
 * forwards them); nothing here touches transport or crypto beyond the typed API.
 */
@Suppress("TooManyFunctions", "LargeClass")
class SocialManager internal constructor(
    private val scope: CoroutineScope,
    private val api: suspend () -> VaultApi,
    private val credential: CredentialRepository,
    /**
     * The file this class kept events, request names and declines in before 2026-10-27 (`social.bin`): nothing is
     * written to it any more (owner decision: memory only, like every other vault content); it is deleted at
     * construction, i.e. at the next start.
     */
    private val obsoleteStore: DeviceStateStore? = null,
    /**
     * The pending-asks file (`pending-asks.bin`) of builds before 2026-10-30 (the "event-only" exception, dropped because
     * `pending.list` is in release 24): nothing is written to it any more; it is deleted at construction, and a delete
     * that failed is tried again at every lock clear. Best effort: nothing reads the file, so a failure is reported to
     * [onLeftoverFailed] and never thrown (a lock must always succeed).
     */
    private val obsoletePendingStore: DeviceStateStore? = null,
    private val onLeftoverFailed: (Throwable) -> Unit = {},
    private val clock: Clock = Clock.systemUTC(),
    /**
     * Marks feed items read (ANDROID-PLAN 0.1.23): an ask decided here ([com.vettid.core.data.feed.FeedAsks], by kind
     * and `ref`), a conversation opened (its `message.received` items, by connection).
     */
    private val feedRead: (kinds: Set<String>, ref: String?, connectionId: String?) -> Unit = { _, _, _ -> },
    /**
     * (VAULT-MESSAGING 0.80.0 §10.4) One ask of a connection's asks was withdrawn by the challenger: the feed marks the
     * batch's item read when no ask of the batch is still open, else re-posts its notification with the asks left.
     */
    private val feedWithdrawn: (com.vettid.core.data.feed.WithdrawnBatch) -> Unit = {},
    /** The three vault calls that decide a device request (a seam for tests; the vault client in the app). */
    private val deviceOps: suspend () -> DeviceDecisionOps = { VaultDeviceDecisions(api()) },
    /** The vault calls behind approving a challenge and fetching its document (a seam for tests; the vault client in the app). */
    private val authOps: suspend () -> AuthDecisionOps = { VaultAuthDecisions(api()) },
    /** The member's items with their field labels (the item cache): what a held `item.use` or `item.get` is shown against. */
    private val itemCache: () -> List<com.vettid.core.data.items.ItemSummary> = { emptyList() },
    /** Whether [deviceId] is in a `device.list` that was read (not this phone's own entry): a feed-only session request needs it. */
    private val deviceListed: (String) -> Boolean = { false },
    /**
     * AA8 "Fail closed": whether a run of [itemId] with a `cwd` and no `member_folder` may be approved for [agentId], from
     * the item's settings read now: only when they read and carry `run` without `folders` (a vault that carries
     * `run.folders` never sends such a run). Anything else, a failed read included, is no.
     */
    private val runCwdAllowed: suspend (agentId: String, itemId: String) -> Boolean = { _, _ -> false },
    /** One `message.list` page, newest first, or the one [before] a position (a seam for tests; the vault client in the app). */
    private val readPage: suspend (connectionId: String, limit: Int, before: String?) -> com.vettid.core.vault.MessagePage =
        { id, limit, before -> api().messagePage(id, limit, before) },
    /** `connection.list` and `authenticate.list` (a seam for tests; the vault client in the app). */
    private val readConnections: suspend () -> ConnectionRead = { readConnectionsFrom(api()) },
    /** `connection.request.list` (a seam for tests; the vault client in the app). */
    private val readRequests: suspend () -> JsonObject = { api().requestList() },
    /** `critical-secret-use.get` (a seam for tests; the vault client in the app). */
    private val readCriticalUse: suspend (requestId: String) -> JsonObject = { id -> api().criticalUseGet(id) },
    /** `message.send` (a seam for tests; the vault client in the app). */
    private val sendMessage: suspend (connectionId: String, text: String) -> com.vettid.core.vault.SentMessage =
        { id, text -> api().messageSend(id, text) },
    /** `message.delete` of one message (a seam for tests; the vault client in the app). */
    private val deleteMessage: suspend (connectionId: String, messageId: String) -> Unit =
        { id, messageId -> api().messageDelete(id, messageId) },
    /** `message.delete` with `through` (a seam for tests; the vault client in the app). */
    private val deleteThrough: suspend (connectionId: String, through: String) -> Unit =
        { id, through -> api().conversationDelete(id, through) },
    /** A conversation was deleted; of its messages only [kept] are left (their photos in memory go). */
    private val conversationDeleted: (connectionId: String, kept: Set<String>) -> Unit = { _, _ -> },
    /** Where a background read runs (the IO dispatcher; a test passes its own so the read stays on its scheduler). */
    private val readContext: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.IO,
) : ConnectionsRepository, MessagesRepository, ApprovalsRepository {
    /** Guards [local]; held only for memory work (nothing is written to disk), so a lock's clear cannot be raced. */
    private val localLock = Any()

    /** Whether the leftover pending-asks file is still there (its delete failed); guarded by [localLock]. */
    private var leftoverPending = true

    @Suppress("TooGenericExceptionCaught") // best effort: whatever the store throws, the caller goes on
    private fun deleteLeftoverPending() = synchronized(localLock) {
        if (!leftoverPending) return@synchronized
        try {
            obsoletePendingStore?.clear()
            leftoverPending = false
        } catch (e: Exception) {
            runCatching { onLeftoverFailed(e) }
        }
    }

    private var local: Local = Local()

    private val connectionsFlow = MutableStateFlow<List<ConnectionInfo>>(emptyList())
    private val authFlow = MutableStateFlow<Map<String, AuthenticationState>>(emptyMap())
    private val messagesFlow = MutableStateFlow<Map<String, List<MessageInfo>>>(emptyMap())

    /** The connections whose newest page was read since the last clear: a row of any other is "not loaded", never "empty". */
    private val loadedFlow = MutableStateFlow<Set<String>>(emptySet())
    private val reloadFailureFlow = MutableStateFlow<VaultFailure?>(null)

    /** Bumped by every lock and clear: a read in flight across one writes nothing back (messages, loaded set, failure). */
    private val lockEpoch = java.util.concurrent.atomic.AtomicInteger()

    /** Bumped at the start of every [refreshConversations]: only the latest-started reload writes the failure state. */
    private val reloadSeq = java.util.concurrent.atomic.AtomicInteger()

    /** Bumped by a hold ([forgetPending]) and a lock: a request or approval list read across either writes nothing. */
    private val holdEpoch = java.util.concurrent.atomic.AtomicInteger()
    private val reloadsRunning = java.util.concurrent.atomic.AtomicInteger()
    private val reloadingFlow = MutableStateFlow(false)

    /** Per conversation, where its loaded history stands (§10.5.2); dropped with its messages. */
    private val pagingFlow = MutableStateFlow<Map<String, MessagePaging>>(emptyMap())
    private val pages = Mutex()

    /** Counts the deletes of each conversation: a page asked for before one is read again, never written. Under [localLock]. */
    private val deletes = mutableMapOf<String, Int>()

    /** `conversation.changed` (§10.1): the conversations being read again, and of those the ones to read once more. Under [localLock]. */
    private val rereading = mutableSetOf<String>()
    private val rereadAgain = mutableSetOf<String>()

    /** Changed while not loaded, or not read again (the read failed): the next load reads all of it. Under [localLock]. */
    private val rereadDue = mutableSetOf<String>()

    /**
     * Per conversation, the messages a later read put above one already here ([ConversationCut.movedAbove]), until they are
     * displayed or gone: not seen until then. Under [localLock]; dropped with the messages.
     */
    private val above = mutableMapOf<String, Set<String>>()

    /**
     * Per conversation, the page that starts with its [MessagePaging.nextBefore], as the vault gave it: with no message
     * between, so that when the first is deleted here the next is the oldest loaded one. Under [localLock]; dropped with them.
     */
    private val oldestPage = mutableMapOf<String, List<String>>()
    private val storedFlow = MutableStateFlow(local.events)
    private val listedFlow = MutableStateFlow<List<Approval>>(emptyList())

    /** Approvals a `pending.list` read showed otherwise than their event (AA8): deny only. Memory; cleared with the lists. */
    private val mismatchFlow = MutableStateFlow<Set<String>>(emptySet())

    /** Approvals a newer one `replaces` (§6.8 step 4): gone, also when a late copy arrives. Memory; cleared with the lists. */
    private val replacedFlow = MutableStateFlow<Set<String>>(emptySet())

    /**
     * For [a] about to be stored: null when it was itself replaced (it is not stored); else the key of the approval it
     * replaces, now remembered as gone, or "" when it replaces none. Under [localLock].
     */
    private fun takeReplaced(a: Approval): String? = when (a.key) {
        in replacedFlow.value -> null
        else -> replacedKey(a)?.also { r -> replacedFlow.update { it + r } } ?: ""
    }

    /** The approvals [entries] replace, remembered as gone (a list read). Under [localLock]. */
    private fun noteReplaced(entries: List<PendingAsks.Entry>) {
        val gone = entries.mapNotNull { e -> ApprovalParser.parse(e.type, e.body, now(), e.raw)?.let(::replacedKey) }
        if (gone.isNotEmpty()) replacedFlow.update { it + gone }
    }

    /** The key of the approval [a] replaces, if it is a run or a proxy referred again. */
    private fun replacedKey(a: Approval): String? =
        (a as? Approval.DeviceRequest)?.let { d -> d.replaces?.takeIf { it != d.id }?.let { d.copy(id = it).key } }
    private val requestsFlow = MutableStateFlow<List<Approval>>(emptyList())
    private val endsFlow = MutableStateFlow<Map<String, RequestEnd>>(emptyMap())
    private val declinesFlow = MutableStateFlow<List<PeerDecline>>(emptyList())

    /** `pending.list` (§10.4.2): the cut and the ticket of each read. */
    private val pending = PendingAsks()
    private val pendingFailureFlow = MutableStateFlow<VaultFailure?>(null)

    /** The sign-in or approval challenges this run saw withdrawn (`withdrawn: true`, 0.80.0); their screens say so. */
    private val withdrawnFlow = MutableStateFlow<Set<String>>(emptySet())

    /** Challenge keys the vault answered `not_found` for in a decision: a withdrawal flag that comes after is still theirs. */
    private val notFoundKeys = LinkedHashSet<String>()

    override val pendingReadFailure: StateFlow<VaultFailure?> = pendingFailureFlow.asStateFlow()

    /** Peer declines noted in this run, so the `failed` that accompanies one never shows it again (0.10.5). */
    private val notedDeclines = mutableSetOf<String>()
    private val nowFlow = MutableStateFlow(now())
    private var ttls: List<InviteTtl>? = null

    override val connections: StateFlow<List<ConnectionInfo>> = connectionsFlow.asStateFlow()
    override val authentication: StateFlow<Map<String, AuthenticationState>> = authFlow.asStateFlow()

    override val reloadFailure: StateFlow<VaultFailure?> = reloadFailureFlow.asStateFlow()
    override val reloading: StateFlow<Boolean> = reloadingFlow.asStateFlow()

    override val conversations: StateFlow<List<ConversationSummary>> =
        combine(connectionsFlow, messagesFlow, loadedFlow) { cs, ms, loaded -> summaries(cs, ms, loaded) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The feed items (memory only), for the asks known only from them (AA5); set by the vault manager. */
    private val feedFlow = MutableStateFlow<List<com.vettid.core.vault.FeedItem>>(emptyList())

    /** A `pending.list` was merged since the unlock: it is authoritative for sessions and approvals, so none is made from a feed item. */
    private val listReadFlow = MutableStateFlow(false)

    /**
     * The ticket of the latest `pending.list` read whose list is merged and published (0 before one). Tickets count the
     * reads begun, never the clock, so a phone clock set back or forward changes nothing.
     */
    private val pendingPublished = java.util.concurrent.atomic.AtomicLong()

    /**
     * (ANDROID-PLAN 0.1.132) A mark for [pendingListedSince]: the waiting asks are judged on a list read begun after the
     * check, so one already on its way then does not count.
     */
    internal fun pendingReadMark(): Long = pending.lastIssued

    /**
     * A `pending.list` read begun after [mark] was merged, and what it listed is published ([listedNow] has it). Not one
     * whose list a hold or a lock dropped since: only a read begun after that counts.
     */
    internal fun pendingListedSince(mark: Long): Boolean = pendingPublished.get() > maxOf(mark, pending.resetAt)

    /**
     * What each of the latest merged `pending.list` reads listed ([listedNow] taken with its merge, under [localLock]), by
     * its ticket. Memory only, emptied with the rest at a lock, the hold and a sign-out ([dropLocal]). Under [localLock].
     */
    private val mergedLists = ArrayDeque<Pair<Long, List<Approval>>>()

    /** How many merged lists are kept for [firstListedSince] (tests: none after a lock, the hold or a sign-out). */
    internal val mergedListsKept: Int get() = synchronized(localLock) { mergedLists.size }

    /**
     * (ANDROID-PLAN 0.1.134, owner decision a of 2026-11-18, item 3) The asks as the **first** `pending.list` read begun
     * after [mark] and merged left them, not as a later read has them; null while none is kept ([pendingListedSince]
     * false, or the lists dropped since). Of a read kept no longer (more than [MERGED_KEPT] merged since), the oldest one
     * kept after [mark].
     */
    internal fun firstListedSince(mark: Long): List<Approval>? = synchronized(localLock) {
        if (!pendingListedSince(mark)) return@synchronized null
        val after = maxOf(mark, pending.resetAt)
        // A replay never brings back an approval replaced since that list was merged (§6.8 step 4).
        mergedLists.filter { it.first > after }.minByOrNull { it.first }?.second?.filterNot { it.key in replacedFlow.value }
    }

    private val feedClosedFlow = MutableStateFlow(FeedOnlyAsks.Closed())

    /** The feed's items, as they change (the vault manager forwards them). */
    fun setFeedItems(items: List<com.vettid.core.vault.FeedItem>) {
        feedFlow.value = items
    }

    private val listedApprovals: StateFlow<List<Approval>> =
        combine(
            combine(storedFlow, listedFlow, requestsFlow, connectionsFlow, nowFlow) { stored, listed, requests, cs, now ->
                merge(stored, listed + requests, cs, now)
            },
            mismatchFlow,
            replacedFlow,
        ) { l, differ, gone -> denyDiffering(l, differ).filterNot { it.key in gone } }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** AA8: an approval a `pending.list` read showed otherwise is deny only. */
    private fun denyDiffering(l: List<Approval>, differ: Set<String>): List<Approval> =
        if (differ.isEmpty()) {
            l
        } else {
            l.map { a ->
                // A desktop's keeps the desktop deny-only row (0.1.145 "fail closed"); any other is unshown.
                val deny = if (a is Approval.DeviceRequest && a.role == "desktop") HeldRequest.DesktopStepUp else HeldRequest.Unshown
                if (a is Approval.DeviceRequest && a.key in differ) {
                    a.copy(held = deny, heldConnection = null, heldService = false, heldConnectedOn = null)
                } else {
                    a
                }
            }
        }

    /**
     * The asks as the vault's lists and events have them now, read at once (not through the flows): no entry made from a
     * feed item alone, so what it holds is what the vault said is waiting (owner decision a, 2026-11-15).
     */
    internal fun listedNow(): List<Approval> =
        denyDiffering(merge(storedFlow.value, listedFlow.value + requestsFlow.value, connectionsFlow.value, now()), mismatchFlow.value)
            .filterNot { it.key in replacedFlow.value }

    /** Location requests the member answered "Not now" (memory only, dropped at lock and hold). */
    private val dismissedLocationFlow = MutableStateFlow<Set<String>>(emptySet())

    override suspend fun dismissLocationRequest(requestId: String) {
        // A tap just before a lock or a hold must not put the set back after it: the epochs are read at entry, checked at the write.
        val epoch = lockEpoch.get()
        val hold = holdEpoch.get()
        synchronized(localLock) {
            if (stale(epoch, hold)) return
            dismissedLocationFlow.update { it + "location:$requestId" }
        }
        // Nothing is sent and the vault's feed item is not touched: the plan has no decline, only a local hide.
        closeFeedKey("location:$requestId")
        dropApproval("location:$requestId")
    }

    override val approvals: StateFlow<List<Approval>> =
        combine(
            combine(listedApprovals, dismissedLocationFlow) { l, d -> l.filterNot { it.key in d } },
            feedFlow, listReadFlow, feedClosedFlow,
        ) { base, feed, listRead, closed ->
            // A merged pending.list is authoritative for the asks it lists; the vault does not list pairings yet
            // (0.83.0), so a pairing's entry is kept either way.
            val extra = FeedOnlyAsks.entries(feed, base.mapTo(HashSet()) { it.key }, closed, now())
                .filter { !listRead || it.isPairing }
            replaceSessions(if (extra.isEmpty()) base else (base + extra).sortedByDescending { it.receivedAt })
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The pairing with this `pending_id` was approved, rejected or ended: its entry (from the feed item) goes. */
    fun closePairing(pendingId: String) = closeFeedKey("device:${Approval.DeviceRequest.PAIR_PENDING}:$pendingId")

    /** A device has one access request (§6.8): of several shown, the newest stays. */
    private fun replaceSessions(list: List<Approval>): List<Approval> {
        val newest = list.mapNotNull { it as? Approval.DeviceRequest }.filter { it.sessionDeviceId != null }
            .groupBy { it.sessionDeviceId }.mapValues { (_, v) -> v.maxBy { it.receivedAt }.key }
        return list.filter { a -> val d = (a as? Approval.DeviceRequest)?.sessionDeviceId; d == null || newest[d] == a.key }
    }

    private fun closeFeedKey(key: String) = feedClosedFlow.update { it.copy(keys = it.keys + key) }

    private fun closeFeedDevice(deviceId: String, ts: Instant) = feedClosedFlow.update { it.copy(devices = it.devices + (deviceId to ts)) }

    override val requestEnds: StateFlow<Map<String, RequestEnd>> = endsFlow.asStateFlow()

    override val withdrawn: StateFlow<Set<String>> = withdrawnFlow.asStateFlow()

    /** (GC #20099) The outcomes noted for listed requests ([noteAnswer]); pruned to the list, cleared with it. */
    private val answeredFlow = MutableStateFlow<Map<String, AnswerOutcome>>(emptyMap())

    override fun noteAnswer(key: String, outcome: AnswerOutcome?) = answeredFlow.update { m ->
        when {
            outcome == null -> m - key
            approvals.value.any { it.key == key } -> m + (key to outcome)
            else -> m
        }
    }

    override val answerOutcomes: StateFlow<Map<String, AnswerOutcome>> =
        combine(answeredFlow, approvals) { noted, list -> AnswerOutcomes.shown(noted, list) }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override val peerDeclines: StateFlow<List<PeerDecline>> = declinesFlow.asStateFlow()

    private fun now(): Instant = Instant.now(clock)

    // --- local state (memory only; dropped with the open vault) ---

    /** [raw]: [body] is the vault's own text, so it can be read strictly again (AA8); else a re-encoding, never strict. */
    @Serializable
    private data class StoredEvent(val type: String, val body: String, val at: Long, val raw: Boolean = false)

    /** The name a request showed (0.10.5: kept until a peer's decline can name it). */
    private data class StoredName(val name: String, val at: Long)

    private data class StoredDecline(val id: String, val name: String? = null, val outgoing: Boolean, val at: Long) {
        fun model() = PeerDecline(id, name, outgoing, Instant.ofEpochMilli(at))
    }

    /**
     * Request codes are not kept here: the vault's request list supplies them again (`sas`), and a connection
     * keeps no code (it protects the moment of connecting only, 2026-10-08).
     * [requestNames]: the names open requests showed, by request id; [declines]: the other
     * member's declines not yet dismissed (0.10.5).
     */
    private data class Local(
        val events: List<StoredEvent> = emptyList(),
        val requestNames: Map<String, StoredName> = emptyMap(),
        val declines: List<StoredDecline> = emptyList(),
    )

    /**
     * Set by a lock or a wipe ([dropLocal] with `close`), cleared by [reopen] at the next unlock: while it is set no
     * `pending.list` merge happens, so a read that begins after the lock (the quiet refresh, the retry five seconds later)
     * cannot put asks back into memory. Events still update memory (one that arrives right after the unlock, before
     * [reopen], is shown). Guarded by [localLock].
     */
    private var closed = false

    /** Test hook: runs inside every [edit], under [localLock] (a test blocks here to queue other writes behind it). */
    @Volatile
    internal var editHook: (() -> Unit)? = null

    /** Test hook: runs between a page's read and its guarded write (a test locks here). */
    @Volatile
    internal var pageHook: (() -> Unit)? = null

    /** The connections whose messages are in memory (tests: none after a lock). */
    internal val conversationsHeld: Set<String> get() = messagesFlow.value.keys

    private fun edit(f: (Local) -> Local) = synchronized(localLock) {
        editHook?.invoke()
        val next = f(local)
        if (next == local) return@synchronized
        local = next
        storedFlow.value = next.events
        declinesFlow.value = next.declines.map { it.model() }
    }

    /** The vault is open again (an unlock): the `pending.list` read that follows may merge. */
    fun reopen() {
        synchronized(localLock) { closed = false }
    }

    /**
     * The vault is no longer open on this phone (locked, or a lock was asked for): the connections, messages and
     * requests read from it are dropped from memory, and so are the approvals the vault sent as events, the names
     * requests showed and the peers' declines (owner decision 2026-10-27: none of it is kept on the phone or across a
     * lock). An unlock reads the lists again.
     */
    fun forgetOpenVault() {
        // The pending.list state first, inside the lock that clears the events (see [dropLocal]); the file last, and its
        // failure is thrown to the lock's steps (retry, then end the process), after everything else is dropped.
        pendingFailureFlow.value = null
        answeredFlow.value = emptyMap()
        withdrawnFlow.value = emptySet()
        synchronized(notFoundKeys) { notFoundKeys.clear() }
        dropReads()
        dropLocal(close = true)
    }

    /**
     * The vault is held or its check is due (§3.6.3) while the app is still open: the approvals and connection requests
     * (events, lists, names, declines) are dropped like the feed's. The connections and messages stay as they were
     * before this change; [refreshAllQuietly] reads the lists again after the check is passed. 
     */
    fun forgetPending() {
        pendingFailureFlow.value = null
        answeredFlow.value = emptyMap()
        synchronized(localLock) {
            holdEpoch.incrementAndGet()
            // "Not now" answers are memory only and not kept while held (the list is read again after the check).
            dismissedLocationFlow.value = emptySet()
            listedFlow.value = emptyList()
            mismatchFlow.value = emptySet()
            replacedFlow.value = emptySet()
            requestsFlow.value = emptyList()
        }
        endsFlow.value = emptyMap()
        dropLocal()
    }

    /**
     * The epoch is bumped and everything read from the vault (connections with their names, authentication states,
     * conversations, request and approval lists) dropped under [localLock], the monitor every write of such a read takes
     * with its epoch check: a read from before the lock cannot land after this (an equal, empty map would let a bare
     * compare-and-set succeed).
     */
    private fun dropReads() = synchronized(localLock) {
        lockEpoch.incrementAndGet()
        holdEpoch.incrementAndGet()
        dismissedLocationFlow.value = emptySet() // "Not now" on a location request: memory only, dropped at lock
        connectionsFlow.value = emptyList()
        stateEventOf.clear()
        authFlow.value = emptyMap()
        listedFlow.value = emptyList()
        mismatchFlow.value = emptySet()
        replacedFlow.value = emptySet()
        requestsFlow.value = emptyList()
        messagesFlow.value = emptyMap()
        loadedFlow.value = emptySet()
        reloadFailureFlow.value = null
        pagingFlow.value = emptyMap()
        rereadAgain.clear()
        rereadDue.clear()
        above.clear()
        oldestPage.clear()
    }

    /** Forgets everything (sign-out with a new vault, or a deleted vault). */
    fun clear() {
        pendingFailureFlow.value = null
        answeredFlow.value = emptyMap()
        withdrawnFlow.value = emptySet()
        synchronized(notFoundKeys) { notFoundKeys.clear() }
        dropReads()
        endsFlow.value = emptyMap()
        ttls = null
        runCatching { obsoleteStore?.clear() }
        dropLocal(close = true)
    }

    /**
     * The events, request names and declines held in memory: gone. The `pending.list`
     * state is reset FIRST and inside the lock: a read in flight whose merge takes this lock afterwards has a ticket at or
     * below the floor and merges nothing back (into memory or the file). The delete is not swallowed: a file that stays
     * would restore the pre-lock asks at the next unlock, so the failure is thrown to the caller (ClearSteps).
     */
    private fun dropLocal(close: Boolean = false) = synchronized(localLock) {
        pending.reset()
        mergedLists.clear()
        listReadFlow.value = false
        feedClosedFlow.value = FeedOnlyAsks.Closed()
        if (close) closed = true
        local = Local()
        storedFlow.value = emptyList()
        declinesFlow.value = emptyList()
        notedDeclines.clear()
        deleteLeftoverPending() // best effort, never thrown
    }

    /** Re-reads connections, conversations and approvals; failures are left for the screens to retry. */
    fun refreshAllQuietly() {
        scope.launch {
            runCatching { refresh() }
            try {
                refreshConversations()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                // Not silent: refreshConversations noted it in [reloadFailure] for the Messages screen.
            }
            runCatching { refreshApprovals() }
            retryPendingOnce()
        }
    }

    // --- events ---

    /** Every event of the vault (§9.1). */
    @Suppress("CyclomaticComplexMethod")
    suspend fun onEvent(m: VaultMessage) {
        // The epochs of the session the event is taken in: every write of it checks the epoch under [localLock], so an
        // event handled across a lock writes nothing (the lock's steps run beside the collector, not after it). Both are
        // read together under [localLock], where a lock and a hold bump them, so they are one consistent pair.
        val (epoch, hold) = synchronized(localLock) { lockEpoch.get() to holdEpoch.get() }
        withContext(EventEpoch(epoch, hold)) { handle(m) }
    }

    /** The lock and hold epochs an event was taken in, carried in the coroutine context of its handling. */
    private class EventEpoch(val epoch: Int, val hold: Int) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<EventEpoch>
    }

    /** The epoch the current event was taken in, or the present one outside an event. */
    private suspend fun currentEpoch(): Int = kotlin.coroutines.coroutineContext[EventEpoch]?.epoch ?: lockEpoch.get()

    /** The hold epoch the current event was taken in, or the present one outside an event. */
    private suspend fun currentHold(): Int = kotlin.coroutines.coroutineContext[EventEpoch]?.hold ?: holdEpoch.get()

    /** Test hook: runs in a `connection.authenticate.result` event's handling, before its guarded build and write. */
    @Volatile
    internal var resultHook: (() -> Unit)? = null

    /** Test hook: runs inside an event's handling before its write (a test locks here). */
    @Volatile
    internal var eventHook: (() -> Unit)? = null

    @Suppress("CyclomaticComplexMethod")
    private suspend fun handle(m: VaultMessage) {
        val b = m.body
        val epoch = currentEpoch()
        when (m.type) {
            "message.new" -> runCatching { VaultJson.decode(com.vettid.core.vault.Message.serializer(), b) }
                .getOrNull()?.let {
                    eventHook?.invoke()
                    synchronized(localLock) { if (epoch == lockEpoch.get()) upsert(ApprovalParser.message(it)) }
                }
            in ApprovalParser.TYPES -> {
                // §10.4.2: a creation event not later than the last list is already reflected by it. Decided inside the
                // store's edit, so that no list merge falls between the decision and the write.
                val raw = rawText(m.inner.body)
                val p = if (m.type in PendingAsks.LISTED_TYPES) ApprovalParser.parse(m.type, b, now(), raw) else null
                val admit = p?.let { a ->
                    { pending.acceptCreate(a.key, m.ts, (a as? Approval.DeviceRequest)?.deviceId, m.type == PendingAsks.SESSION) }
                }
                store(m.type, b, admit, m.ts, raw = raw)
            }
            "connection.request.pending" -> ApprovalParser.incoming(b, now())?.let { onRequest(it, it.pendingId) }
            "connection.request.outgoing" -> ApprovalParser.outgoing(b, now())?.let { onRequest(it, it.connectionId) }
            "connection.event" -> onConnectionEvent(b)
            "connection.authenticate.result" -> {
                val conn = VaultJson.str(b, "connection_id") ?: return
                val t = now()
                resultHook?.invoke()
                // Built from the state held at the write, under the lock, so a list read taken in meanwhile is not undone.
                synchronized(localLock) {
                    if (epoch == lockEpoch.get()) {
                        authFlow.update { m -> ApprovalParser.authResult(b, t, m[conn])?.let { m + (conn to it) } ?: m }
                    }
                }
            }
            "connection.authenticate.key" -> onAuthenticateKey(b, Epochs(epoch, currentHold()))
            "sync.event" -> onSync(VaultJson.str(b, "kind") ?: "", b, m.ts)
        }
        nowFlow.value = now()
    }

    /** The held `device.session.pending` events of the same device as [parsed] (a session request), with their keys. */
    private fun sessionsOfSameDevice(events: List<StoredEvent>, parsed: Approval): List<Pair<String, StoredEvent>> {
        val req = parsed as? Approval.DeviceRequest
        val device = req?.sessionDeviceId ?: return emptyList()
        return events.mapNotNull { e ->
            val p = parsed(e) as? Approval.DeviceRequest
            if (p != null && p.sessionDeviceId == device && p.key != parsed.key) p.key to e else null
        }
    }

    /** The lock and hold epochs a write is checked against: the caller's, else the event's (or the current ones). */
    private suspend fun epochsAt(readEpoch: Int?, readHold: Int?): Pair<Int, Int> =
        (readEpoch ?: currentEpoch()) to (readHold ?: holdEpoch.get())

    /**
     * Keeps an event's approval. [readEpoch] and [readHold] are the epochs a caller took before the vault read the body came
     * from (`loadCriticalUse`); an event takes them where it came in. A lock or a hold since then keeps nothing of it.
     */
    @Suppress("CyclomaticComplexMethod") // each check is one rule of what an event may add, in the order they apply
    private suspend fun store(
        type: String,
        body: JsonObject,
        admit: (() -> Boolean)? = null,
        ts: Instant? = null,
        readEpoch: Int? = null,
        readHold: Int? = null,
        raw: String? = null,
    ) {
        val parsed = ApprovalParser.parse(type, body, now(), raw) ?: return
        val (epoch, hold) = epochsAt(readEpoch, readHold)
        val at = now().toEpochMilli()
        // An approval is kept as the vault wrote it, so a later reading is as strict as the first (AA8 "Fail closed").
        val text = raw ?: VaultJson.json.encodeToString(JsonObject.serializer(), body)
        var kept = false
        edit { l ->
            if (stale(epoch, hold)) return@edit l // taken in before a lock or a hold: nothing of it stays
            // Noted under the same monitor as the prunes (localLock, then readLock), and only for an event that is not stale.
            if (parsed is Approval.ShareDecision) noteBatch(parsed)
            // A newer session request of the same device replaces an older (§6.8, by the event's ts): an older one that
            // arrives late is not shown, and the older ones already held go.
            val older = sessionsOfSameDevice(l.events, parsed)
            if (ts != null && older.any { (k, e) -> (pending.createdTs(k) ?: Instant.ofEpochMilli(e.at)).isAfter(ts) }) return@edit l
            if (admit != null && !admit()) return@edit l
            // A request referred again (§6.8 step 4): the approval it replaces goes, and never comes back.
            val replaced = takeReplaced(parsed) ?: return@edit l
            val others = l.events.filterNot { e ->
                keyOf(e).let { k -> k == parsed.key || k == replaced } || older.any { (_, o) -> o === e }
            }
            val merged = if (parsed is Approval.ShareDecision) mergeShare(l.events, parsed, body) else text
            kept = true
            l.copy(events = others + StoredEvent(type, merged, at, raw = raw != null && merged === text))
        }
        // A batch the edit dropped as stale is not added to the listed question either.
        if (kept && parsed is Approval.ShareDecision) addBatch(parsed)
        if (kept) replacedKey(parsed)?.let(::closeFeedKey)
    }

    /**
     * A `share.pending` batch for a rule whose question the list holds adds to it at once, not at the next read (§10.12):
     * the batch's items, keeping the listed item's name, `ask_rule_id` and `shared` where the batch lacks them.
     */
    private fun addBatch(batch: Approval.ShareDecision) = synchronized(readLock) {
        listedFlow.update { l ->
            l.map { a ->
                if (a !is Approval.ShareDecision || a.key != batch.key) return@map a
                a.copy(items = ShareQuestions.addBatch(a.items, batch.items), reason = a.reason ?: batch.reason)
            }
        }
    }

    /** Several `share.pending` batches of one rule add up (§10.12). */
    private fun mergeShare(events: List<StoredEvent>, parsed: Approval.ShareDecision, body: JsonObject): String {
        val old = events.firstOrNull { keyOf(it) == parsed.key }?.let { parseBody(it.body) } ?: return enc(body)
        val items = ((old["items"] as? JsonArray).orEmpty() + (body["items"] as? JsonArray).orEmpty())
            .distinctBy { (it as? JsonObject)?.get("item_id") }
        return enc(JsonObject(body + ("items" to JsonArray(items))))
    }

    private fun enc(o: JsonObject) = VaultJson.json.encodeToString(JsonObject.serializer(), o)

    private fun parseBody(s: String): JsonObject? = try {
        VaultJson.json.parseToJsonElement(s).jsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun parsed(e: StoredEvent): Approval? =
        parseBody(e.body)?.let { ApprovalParser.parse(e.type, it, Instant.ofEpochMilli(e.at), e.body.takeIf { e.raw }) }

    /** [b] as text when it is strictly valid UTF-8, else null (it is then not read strictly at all). */
    @Suppress("SwallowedException")
    private fun rawText(b: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(b)).toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    /**
     * AA8: an approval whose `pending.list` entry reads otherwise than the event shown for the same `approval_id` (what it
     * asks, its flags, `previous_*`, `replaces` or `proxy`) is deny only, while the vault holds it. Under [localLock].
     */
    private fun noteMismatches(held: List<StoredEvent>, listed: List<PendingAsks.Entry>) {
        val shown = held.mapNotNull { parsed(it) as? Approval.DeviceRequest }.associateBy { it.key }
        val differ = listed.mapNotNull { e ->
            val old = shown[e.key] ?: return@mapNotNull null
            val listed = ApprovalParser.parse(e.type, e.body, now(), e.raw) as? Approval.DeviceRequest ?: return@mapNotNull e.key
            val same = HeldRequests.same(old.held, listed.held) && old.role == listed.role && old.requestType == listed.requestType &&
                old.deviceName == listed.deviceName && old.replaces == listed.replaces && old.deviceId == listed.deviceId
            e.key.takeIf { !same }
        }
        if (differ.isNotEmpty()) mismatchFlow.update { it + differ }
    }

    private fun keyOf(e: StoredEvent): String? = parsed(e)?.key

    private suspend fun dropApproval(key: String) = edit { l -> l.copy(events = l.events.filterNot { keyOf(it) == key }) }

    // --- connection requests (§6.4, §10.4; 0.10.2, 0.10.3) ---

    private fun requestId(a: Approval): String? = when (a) {
        is Approval.ConnectionRequest -> a.pendingId
        is Approval.OutgoingRequest -> a.connectionId
        else -> null
    }

    /** A request event (`connection.request.pending` / `.outgoing`): shown at once, its code remembered. */
    private suspend fun onRequest(a: Approval, id: String) {
        val epoch = currentEpoch()
        synchronized(localLock) {
            if (epoch != lockEpoch.get()) return
            putRequest(a, id)
        }
    }

    private fun putRequest(a: Approval, id: String) {
        requestsFlow.update { l ->
            val old = l.firstOrNull { requestId(it) == id }
            val next = when {
                // An event never takes back what a decision already moved on (approved stays approved).
                old is Approval.ConnectionRequest && a is Approval.ConnectionRequest ->
                    a.copy(state = maxOf(old.state, a.state), peerApproved = old.peerApproved || a.peerApproved)
                old is Approval.OutgoingRequest && a is Approval.OutgoingRequest ->
                    a.copy(
                        state = maxOf(old.state, a.state), peerApproved = old.peerApproved || a.peerApproved, name = a.name ?: old.name,
                        service = old.service || a.service, peerFingerprint = RequestKinds.fingerprint(old.peerFingerprint, a),
                    )
                else -> a
            }
            l.filterNot { requestId(it) == id } + next
        }
        endsFlow.update { it - id }
        nameOf(a)?.let { rememberNames(listOf(id to it)) }
    }

    private fun nameOf(a: Approval): String? = when (a) {
        is Approval.ConnectionRequest -> a.name
        is Approval.OutgoingRequest -> a.name
        else -> null
    }

    /** Keeps the names requests showed (0.10.5), dropping ones older than any request can live. */
    private fun rememberNames(names: List<Pair<String, String>>) {
        val fresh = names.filter { (id, n) -> local.requestNames[id]?.name != n }
        if (fresh.isEmpty()) return
        val t = now().toEpochMilli()
        val cutoff = now().minus(NAME_RETENTION).toEpochMilli()
        edit { l ->
            l.copy(requestNames = l.requestNames.filterValues { it.at >= cutoff } + fresh.associate { (id, n) -> id to StoredName(n, t) })
        }
    }

    private fun patchRequest(id: String, f: (Approval) -> Approval) =
        requestsFlow.update { l -> l.map { if (requestId(it) == id) f(it) else it } }

    private suspend fun endRequest(id: String, end: RequestEnd?) {
        val epoch = currentEpoch()
        synchronized(localLock) {
            if (epoch != lockEpoch.get()) return
            requestsFlow.update { l -> l.filterNot { requestId(it) == id } }
            // The other member's decline is what the member is told, whatever end follows it.
            if (end != null) endsFlow.update { if (it[id] == RequestEnd.PEER_DECLINED) it else it + (id to end) }
            // A bare `failed` keeps the name: an older ordering may still bring the peer's decline (0.10.5).
            val keepName = end == RequestEnd.FAILED
            edit { l -> l.copy(requestNames = if (keepName) l.requestNames else l.requestNames - id) }
        }
    }

    /**
     * The other member declined request [id] (`connection.declined`, 0.10.5, §6.4): it ends
     * and the member is told once, with the name the request showed. [outgoing]: this member's
     * own outgoing request (the accepter's side). Comes as `sync.event{peer_declined}` and, on
     * the accepter's side, also as `connection.event{failed, reason: "declined"}`, in either order.
     */
    private suspend fun onPeerDeclined(id: String, outgoing: Boolean) {
        val epoch = currentEpoch()
        synchronized(localLock) {
            if (epoch != lockEpoch.get()) return
            val name = requestsFlow.value.firstOrNull { requestId(it) == id }?.let(::nameOf) ?: local.requestNames[id]?.name
            val first = notedDeclines.add(id) && local.declines.none { it.id == id }
            requestsFlow.update { l -> l.filterNot { requestId(it) == id } }
            endsFlow.update { it + (id to RequestEnd.PEER_DECLINED) }
            val at = now().toEpochMilli()
            edit { l ->
                l.copy(
                    requestNames = l.requestNames - id,
                    declines = if (first) l.declines + StoredDecline(id, name, outgoing, at) else l.declines,
                )
            }
        }
    }

    override suspend fun dismissPeerDecline(requestId: String) =
        edit { l -> l.copy(declines = l.declines.filterNot { it.id == requestId }) }

    private suspend fun refreshRequestsQuietly() {
        try {
            refreshRequests()
        } catch (_: VaultFailure) {
            // a failed read is left to the screens, which retry
        }
    }

    /** Test hook: runs between a request-list read and its guarded write. */
    @Volatile
    internal var requestsHook: (() -> Unit)? = null

    override suspend fun refreshRequests() {
        val epoch = lockEpoch.get()
        val hold = holdEpoch.get()
        val list = vaultGuard(resend = true) { readRequests() }
        val t = now()
        fun entries(k: String) = (list[k] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val parsed = entries("incoming").mapNotNull { ApprovalParser.incoming(it, t) } +
            entries("outgoing").mapNotNull { ApprovalParser.outgoing(it, t) }
        requestsHook?.invoke()
        synchronized(localLock) {
            // A lock or a hold came while the list was read: nothing of it stays.
            if (epoch != lockEpoch.get() || hold != holdEpoch.get()) return
            // A request already known as a service stays one if the list entry lacks the marker.
            requestsFlow.value = RequestKinds.keepServices(requestsFlow.value, parsed)
            rememberNames(parsed.mapNotNull { a -> requestId(a)?.let { id -> nameOf(a)?.let { id to it } } })
        }
    }

    private suspend fun onConnectionEvent(b: JsonObject) {
        val conn = VaultJson.str(b, "connection_id") ?: return
        val event = VaultJson.str(b, "event")
        // (GC #7478; VAULT-MESSAGING 0.88.7 §3.4.1 "Stale is not final") A rekey or reconnect makes a `stale` connection
        // active again: shown so at once, before the re-read below, which confirms it (or corrects it, if the vault still
        // says `stale`).
        if (event == EVENT_REKEYED || event == EVENT_RECONNECTED) setState(conn, ConnectionState.STALE, ConnectionState.ACTIVE)
        // (0.100.30 §10.4) Out of reach at once too: if the re-read fails, no message may go on showing "Sent".
        if (event == EVENT_STALE) setState(conn, ConnectionState.ACTIVE, ConnectionState.STALE)
        runCatching { refresh() }
        when (event) {
            "added" -> onAdded(conn, VaultJson.str(b, "pending_id") ?: conn)
            // An outgoing request ended without a connection other than by this member's decline (§6.4);
            // `reason: "declined"`: the inviter declined (0.10.5), told once with the sync.event that accompanies it.
            "failed" -> if (VaultJson.str(b, "reason") == "declined") {
                onPeerDeclined(conn, outgoing = true)
            } else {
                endRequest(conn, RequestEnd.FAILED)
            }
            "removed" -> {
                messagesFlow.update { it - conn }
                loadedFlow.update { it - conn }
                pagingFlow.update { it - conn }
                dropMarks(conn)
                authFlow.update { it - conn }
            }
        }
    }

    /**
     * A `connection.event` said what [conn] is now: [from] becomes [to] (`rekeyed` or `reconnected`: `stale` to active;
     * `stale`: active to `stale`); a connection in any other state is left as it is. Written only in the epoch the event was
     * taken in ([currentEpoch]), as every event's write.
     */
    private suspend fun setState(conn: String, from: ConnectionState, to: ConnectionState) {
        val epoch = currentEpoch()
        synchronized(localLock) {
            if (epoch != lockEpoch.get()) return
            stateEventOf[conn] = ++stateEvents to to
            connectionsFlow.update { l ->
                l.map { if (it.id == conn && it.state == from) it.copy(state = to) else it }
            }
        }
    }

    /** A new connection: the request it came from ([req], §10.4 `pending_id`) and its code are done with. */
    private suspend fun onAdded(conn: String, req: String) {
        requestsFlow.update { l -> l.filterNot { requestId(it) == req } }
        edit { l -> l.copy(requestNames = l.requestNames - req) }
        val epoch = lockEpoch.get()
        try {
            load(conn)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            noteReloadFailure(e, epoch, reloadSeq.incrementAndGet())
        }
    }

    /**
     * `sync.event{kind: "connection.request"}`: another device's decision, the peer's approval
     * or decline (0.10.5), or an expiry (§10.1). `pending_id` names an incoming request,
     * `connection_id` an outgoing one.
     */
    private suspend fun onRequestSync(b: JsonObject) {
        val pending = VaultJson.str(b, "pending_id")
        val id = pending ?: VaultJson.str(b, "connection_id") ?: return
        when (VaultJson.str(b, "state")) {
            "approved" -> patchRequest(id) { a ->
                when (a) {
                    is Approval.ConnectionRequest -> a.copy(state = RequestState.APPROVED)
                    is Approval.OutgoingRequest -> a.copy(state = RequestState.APPROVED)
                    else -> a
                }
            }
            "peer_approved" -> patchRequest(id) { a ->
                when (a) {
                    is Approval.ConnectionRequest -> a.copy(peerApproved = true)
                    is Approval.OutgoingRequest -> a.copy(peerApproved = true)
                    else -> a
                }
            }
            "declined" -> endRequest(id, RequestEnd.DECLINED)
            "peer_declined" -> onPeerDeclined(id, outgoing = pending == null)
            "expired" -> endRequest(id, RequestEnd.EXPIRED)
        }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private suspend fun onSync(kind: String, b: JsonObject, ts: Instant) {
        fun s(k: String) = VaultJson.str(b, k)
        when (kind) {
            "message.receipt" -> {
                val conn = s("connection_id") ?: return
                val id = s("message_id") ?: return
                val read = s("receipt") == "read"
                patch(conn, id) { it.copy(delivered = true, read = it.read || read).settled() }
            }
            "message.read" -> patch(s("connection_id") ?: return, s("message_id") ?: return) { it.copy(read = true) }
            // §10.5.1: each change of an attachment's state; the message itself is unchanged.
            "message.attachment" -> patch(s("connection_id") ?: return, s("message_id") ?: return) { m ->
                m.attachment?.let { a -> m.copy(attachment = a.copy(state = AttachmentState.of(s("state")), reason = s("reason"))) } ?: m
            }
            // (0.101.4 §8.3) Outcomes changed: read this conversation again.
            "conversation.changed" -> s("connection_id")?.let { onConversationChanged(it) }
            "connection.changed", "block.added", "block.removed" -> runCatching { refresh() }
            "connection.request" -> onRequestSync(b)
            "connection.authenticate.decided" -> s("request_id")?.let { onAuthenticateDecided(it, b, ts) }
            "device.session" -> s("device_id")?.let { onSessionClosed(it, ts) }
            "grant.request.decided" -> s("request_id")?.let { id ->
                dropApproval("grant:$id")
                listedFlow.update { l -> l.filterNot { it.key == "grant:$id" } }
            }
            "critical-secret-use.decided" -> s("request_id")?.let { id ->
                dropApproval("critical:$id")
                listedFlow.update { l -> l.filterNot { it.key == "critical:$id" } }
            }
            "share.decided" -> s("rule_id")?.let { onShareDecided(it, b) }
            "approval.decided" -> s("approval_id")?.let { closeAsk("device:approval.pending:$it", ts) }
            // §10.16: answered (a share named it) or expired; its feed item is read (the vault does not change it).
            "location.request.closed" -> s("request_id")?.let { id ->
                closeAsk("location:$id", ts)
                // A request that came from `pending.list` is in the listed asks, not only in the events.
                synchronized(localLock) { listedFlow.update { l -> l.filterNot { it.key == "location:$id" } } }
                decided("location:$id")
            }
        }
    }

    /**
     * `sync.event{connection.authenticate.decided}`. With `withdrawn: true` (0.80.0 §10.4) the challenger withdrew the ask:
     * it closes as for a decision elsewhere, and the open screen, the batch's entry and its notification say so (the
     * flag is noted first, so that the screen never reads "decided elsewhere" in between). A flag for an id this app
     * never knew does nothing. Without the flag it closes as before.
     */
    private suspend fun onAuthenticateDecided(id: String, b: JsonObject, ts: Instant) {
        val key = "auth:$id"
        val flagged = (b["withdrawn"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true &&
            (b["approved"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull != true
        if (!flagged) {
            closeAsk(key, ts)
            return
        }
        // Read from the stored state, not the published list (which may lag a moment behind the last event).
        val before = merge(storedFlow.value, listedFlow.value + requestsFlow.value, connectionsFlow.value, now())
        val ask = before.firstOrNull { it.key == key } as? Approval.Authentication
        if (ask != null || synchronized(notFoundKeys) { key in notFoundKeys }) {
            // Bounded: the last [MAX_WITHDRAWN] ids (a set keeps its insertion order).
            withdrawnFlow.update { s ->
                (s - id + id).let { if (it.size > MAX_WITHDRAWN) it.drop(it.size - MAX_WITHDRAWN).toSet() else it }
            }
        }
        closeAsk(key, ts)
        if (ask != null) {
            val batch = AskBatching.batchOf(before, key).ifEmpty { listOf(ask) }
            val now = now()
            val left = batch.filter { it.key != key && it.exp?.isAfter(now) != false }
            feedWithdrawn(
                com.vettid.core.data.feed.WithdrawnBatch(
                    connectionId = ask.connectionId,
                    askKeys = batch.map { it.key }.toSet(),
                    receivedAt = ask.receivedAt,
                    remaining = left.size,
                    openUntil = left.mapNotNull { it.exp }.minOrNull(),
                    askKey = key,
                    // The notification may go by itself only when every ask still open has ended: the latest exp, none if one has none.
                    closeAt = if (left.isEmpty() || left.any { it.exp == null }) null else left.mapNotNull { it.exp }.max(),
                    askTs = pending.createdTs(key),
                ),
            )
        }
    }

    /** A closing event of an ask `pending.list` carries: decided inside the edit, with the drop (§10.4.2 ts rule). */
    private suspend fun closeAsk(key: String, ts: Instant) {
        closeFeedKey(key)
        edit { l ->
            if (!pending.acceptClose(key, ts)) l else l.copy(events = l.events.filterNot { keyOf(it) == key })
        }
    }

    /**
     * `sync.event{device.session}` (granted, denied or ended; with `expires_at` a session goes on, and a deny of a
     * renewal keeps it): the device's session request is closed, only it (a device has at most one, §6.8; the held
     * approvals of an ended session arrive as their own `approval.decided`, 0.77.0). A late one for an earlier session
     * (not later than the last list) is ignored, and a request created after the event stays: it is not about it.
     */
    private suspend fun onSessionClosed(deviceId: String, ts: Instant) {
        closeFeedDevice(deviceId, ts)
        closeSessionEvents(deviceId, ts)
    }

    private suspend fun closeSessionEvents(deviceId: String, ts: Instant) = edit { l ->
        if (!pending.acceptDeviceClose(deviceId, ts)) return@edit l
        l.copy(
            events = l.events.filterNot { e ->
                val p = parsed(e) as? Approval.DeviceRequest
                p != null && p.type == PendingAsks.SESSION && p.deviceId == deviceId && !pending.createdAfter(p.key, ts)
            },
        )
    }

    private suspend fun onShareDecided(rule: String, b: JsonObject) {
        applyShareDecided(rule, listOf("included", "declined").flatMap { k -> ids(b, k) }.toSet())
    }

    private fun ids(b: JsonObject, k: String): List<String> =
        (b[k] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }

    /**
     * The items [done] (decided here or on another device) leave the questions of [rule] and of the subject's other
     * rules, where they wait too (one answer per item and subject, §10.12); a question left empty goes. Kept events and
     * the list, and a read now on its way.
     */
    private suspend fun applyShareDecided(rule: String, done: Set<String>, subjectHint: String? = null): Set<String> {
        if (done.isEmpty()) return emptySet()
        val known = subjectHint ?: subjectOfRule(rule)
        // A rule of no known subject: a read now settles the rest.
        if (known == null) scope.launch { runCatching { refreshApprovals() } }
        val subject = known ?: "rule:$rule"
        val applies = { d: Approval.ShareDecision -> d.ruleId == rule || ShareQuestions.subjectKey(d) == subject }
        // The subject's questions before the removal: the one this empties has its feed item read below.
        val asked = (listedFlow.value + storedFlow.value.mapNotNull(::parsed)).filter { it is Approval.ShareDecision && applies(it) }
            .map { it.key }.toSet() + "share:$rule"
        removeShareItems(done, applies) {
            changes++
            if (readSinces.isNotEmpty()) {
                decidedLog += ShareMark(changes, known, rule, done)
                if (decidedLog.size > MAX_LOG) decidedLog.removeAt(0)
            }
        }
        // Every question of the subject now gone from the list and the kept events is read, not only the decided rule's:
        // an item decided under one rule also leaves the others, and the dedupe may have hidden it from their screens.
        return asked.filter { key -> listedFlow.value.none { it.key == key } && storedFlow.value.none { keyOf(it) == key } }
            .onEach(::decided).toSet()
    }

    /**
     * The items [ids] leave the share questions [applies] picks, in the list and the kept events; a question left empty
     * goes. [mark] runs with the list change, so a read taking its result in cannot interleave (it holds the same lock).
     */
    private suspend fun removeShareItems(ids: Set<String>, applies: (Approval.ShareDecision) -> Boolean, mark: () -> Unit = {}) {
        synchronized(readLock) {
            mark()
            listedFlow.update { l ->
                l.mapNotNull { a ->
                    if (a !is Approval.ShareDecision || !applies(a)) return@mapNotNull a
                    a.copy(items = a.items.filter { it.itemId !in ids }).takeIf { it.items.isNotEmpty() }
                }
            }
        }
        edit { l ->
            l.copy(
                events = l.events.mapNotNull { e ->
                    val d = parsed(e) as? Approval.ShareDecision
                    if (d == null || !applies(d)) return@mapNotNull e
                    val o = parseBody(e.body) ?: return@mapNotNull null
                    val left = (o["items"] as? JsonArray).orEmpty().filter {
                        ((it as? JsonObject)?.get("item_id") as? JsonPrimitive)?.content !in ids
                    }
                    if (left.isEmpty()) null else e.copy(body = enc(JsonObject(o + ("items" to JsonArray(left)))), raw = false)
                },
            )
        }
    }

    /**
     * The subject of [rule]'s question: from the raw list first (the deduped [approvals] can hide a rule), then the kept
     * events, then a listed item that names the rule as its `ask_rule_id` (it is the same subject's). Null if unknown.
     */
    private fun subjectOfRule(rule: String): String? {
        val listed = listedFlow.value.filterIsInstance<Approval.ShareDecision>()
        val stored = storedFlow.value.mapNotNull(::parsed).filterIsInstance<Approval.ShareDecision>()
        (listed.firstOrNull { it.ruleId == rule } ?: stored.firstOrNull { it.ruleId == rule })
            ?.let { return ShareQuestions.subjectKey(it) }
        return listed.firstOrNull { d -> d.items.any { it.askRuleId == rule } }?.let(ShareQuestions::subjectOrNull)
    }

    // --- ConnectionsRepository ---

    /** What `connection.list` and `authenticate.list` answered; [authFailure] is thrown after the connections are taken in. */
    internal class ConnectionRead(
        val connections: List<ConnectionInfo>,
        val states: List<AuthenticationState>?,
        val authFailure: Exception? = null,
    )

    /** Test hook: runs between a connection read and its guarded write (a test locks here). */
    @Volatile
    internal var refreshHook: (() -> Unit)? = null

    override suspend fun refresh(): Unit {
        val epoch = lockEpoch.get() // before the read: a lock after this voids what it answers
        vaultGuard(resend = true) {
            val asked = stateEventsNow() // for each send: one sent again after an event reads the state of after it
            val read = readConnections()
            refreshHook?.invoke()
            // Epoch check and writes under [localLock], where a lock bumps the epoch and clears (see [dropReads]).
            synchronized(localLock) {
                if (epoch == lockEpoch.get()) takeConnectionRead(read, asked)
            }
            read.authFailure?.let { throw it }
        }
    }

    /** Counts the events [setState] took; [stateEventOf]: each connection's last one, and the state it gave. Under [localLock]. */
    private var stateEvents = 0L
    private val stateEventOf = mutableMapOf<String, Pair<Long, ConnectionState>>()

    /** The count to take before a read is asked for, for [withLaterState]. */
    private fun stateEventsNow() = synchronized(localLock) { stateEvents }

    /**
     * A record asked for before a `stale`, `rekeyed` or `reconnected` event may land after it with the state from before: a
     * connection with an event later than [asked] has the state the event gave it, also when nothing was held yet (the first
     * list after an unlock). Any other state (blocked, say) is taken as read. The event's own re-read, asked later, confirms
     * or corrects it, and is then kept against a still older read. The caller holds [localLock].
     */
    private fun withLaterState(c: ConnectionInfo, asked: Long): ConnectionInfo {
        val last = stateEventOf[c.id]
        if (last == null || c.state != ConnectionState.ACTIVE && c.state != ConnectionState.STALE) return c
        val (at, state) = last
        // Asked for after the event: what a still older read gets from now on.
        if (at <= asked) stateEventOf[c.id] = at to c.state
        return if (at > asked) c.copy(state = state) else c
    }

    /**
     * Takes a whole `connection.list` / `authenticate.list` read in; the caller holds [localLock] and has checked its
     * epochs. The list is authoritative for what it carries (times, last result, the pinned `key`). Two things it does
     * not carry are kept from the state held: [AuthenticationState.waitingUntil] (this app's own request) and
     * [AuthenticationState.keyChanged]. `key_changed` exists only on a `.result` event (§10.4), so a list read cannot
     * say whether the last verdict was a key change; without the carry-over every re-read (including the one a
     * `connection.authenticate.key` event triggers) would silently drop the warning the member MUST be shown. States
     * the list does not name are kept as they were.
     */
    private fun takeConnectionRead(read: ConnectionRead, asked: Long) {
        connectionsFlow.value = read.connections.map { withLaterState(it, asked) }
        read.states?.let { states ->
            authFlow.update { old ->
                states.associateBy { it.connectionId }.mapValues { (id, st) ->
                    val prev = old[id]
                    val waiting = prev?.waitingUntil?.takeIf { it.isAfter(now()) }
                    st.copy(waitingUntil = waiting, keyChanged = prev?.keyChanged ?: false)
                } + old.filterKeys { k -> states.none { it.connectionId == k } }
            }
        }
    }

    /** Test hook: runs between a `connection.authenticate.key` event's re-read and its guarded write (a test locks here). */
    @Volatile
    internal var keyEventHook: (() -> Unit)? = null

    /** The lock and hold epochs of the event a background re-read answers: its write is checked against both. */
    private class Epochs(val lock: Int, val hold: Int)

    /** Guards [keyRereadRunning] and [keyRereadQueued]; held only to read and set them. */
    private val keyRereadLock = Any()

    /** Whether a `.key` re-read job is running (it reads again while [keyRereadQueued] is set). */
    private var keyRereadRunning = false

    /** A `.key` event that came while a re-read was running: the epochs of the latest one, or null. */
    private var keyRereadQueued: Epochs? = null

    /**
     * `connection.authenticate.key {connection_id, key}` (VAULT-MESSAGING 0.88.1 §10.4): this vault followed a delivered
     * `connection.authenticate.rotated` chain from the key it had pinned and pinned the chain's last key. The vault did
     * every check; the app follows no chain (it never sees `rotated` or `rotations`).
     *
     * What it does: re-reads `connection.list` and `authenticate.list` and takes them in as [refresh] does. The list is
     * authoritative: the event's `key` is only checked for form (an event without a well-formed connection id and key is
     * ignored, no read) and is never written. If the re-read shows another key than the event's, the list wins: it was
     * read after the event, so it reflects any later rotation or key change the vault made (whose own event or
     * `.result` follows).
     *
     * What it does NOT do: change [AuthenticationState.keyChanged]. A standing `keyChanged` came from a `.result` with
     * `key_changed: true`: the vault saw a key its pin did not lead to and re-pinned to it without verifying the step.
     * A `.key` event always starts from the vault's pin at that moment (§10.4: "follows the chain from its pinned
     * key"), so after such a result it starts from the unverified key and verifies nothing about the change the
     * warning is about. Clearing it here would hide a key change that was never checked. Only the next successful
     * `.result` decides it again (`key_changed: false` when the key is the pin or the pin leads to it). Orders, both
     * handled by this:
     * - `.key` then `.result{key_changed: true}`: the result is the later verdict and sets the warning.
     * - `.result{key_changed: true}` then `.key`: the warning stays (above).
     *
     * Off the event collector, conflated: a peer controls how often it rotates (each verified rotation is one `.key` on
     * every owner device), so the read is not done inline, where it would hold up every later event (a `vault.locking`
     * among them) for two vault round trips. One re-read job runs at a time; an event that comes while it runs only
     * marks one more read due (the latest event's epochs), so a burst of events costs at most two reads, and the last
     * read starts after the last event. The job carries the event's epochs explicitly (it runs outside the event's
     * coroutine context). Running beside the collector, a re-read may land after a `.result` handled later; that is
     * [refresh]'s race too, and the carry-over keeps `keyChanged` right (only the times and `key` may be one read old).
     */
    private fun onAuthenticateKey(b: JsonObject, epochs: Epochs) {
        if (VaultJson.str(b, "connection_id") == null || ApprovalParser.credentialKey(b) == null) return
        synchronized(keyRereadLock) {
            if (keyRereadRunning) {
                keyRereadQueued = epochs
                return
            }
            keyRereadRunning = true
        }
        // A job that ends abnormally (cancelled with its scope, or before it started) frees the slot; one that ends
        // normally freed it itself when it found nothing queued.
        scope.launch { rereadAuthStates(epochs) }.invokeOnCompletion { cause ->
            if (cause != null) {
                synchronized(keyRereadLock) {
                    keyRereadRunning = false
                    keyRereadQueued = null
                }
            }
        }
    }

    /** The `.key` re-read job: reads for [first], then once more for each mark left while it read, until none is left. */
    private suspend fun rereadAuthStates(first: Epochs) {
        var next: Epochs? = first
        while (next != null) {
            rereadAuthOnce(next)
            next = synchronized(keyRereadLock) {
                keyRereadQueued.also {
                    keyRereadQueued = null
                    if (it == null) keyRereadRunning = false
                }
            }
        }
    }

    /**
     * One re-read for a `.key` event taken at [epochs]. Written only if neither a lock ([lockEpoch]) nor a hold
     * ([holdEpoch]) came since the event was taken ([onEvent] reads both together under [localLock]); the check and the
     * write are under [localLock], where a lock and a hold bump them. A lock bumps both, so the lock check is implied by
     * the hold check; it is kept as the plain statement of the rule.
     *
     * A read that fails writes nothing, whichever half failed: a failed `connection.list` throws, and a failed
     * `authenticate.list` comes back as no states, in which case the connections it did read are not taken in either
     * (the next [refresh] reads both). Nothing is raised to the member: this is a background read the member did not
     * ask for, so it goes around [vaultGuard], whose `credential_required` handling would put up "This phone can't use
     * your vault" ([com.vettid.core.data.vault.CredentialRequired]); the next unlock or refresh reads again.
     */
    private suspend fun rereadAuthOnce(epochs: Epochs) {
        val asked = stateEventsNow()
        val read = try {
            withContext(readContext) { readConnections() }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
            return
        }
        keyEventHook?.invoke()
        if (read.states == null || read.authFailure != null) return
        synchronized(localLock) {
            if (epochs.lock == lockEpoch.get() && epochs.hold == holdEpoch.get()) takeConnectionRead(read, asked)
        }
    }

    override suspend fun connection(id: String): ConnectionInfo {
        val epoch = lockEpoch.get()
        return vaultGuard(resend = true) {
            val asked = stateEventsNow()
            val read = ApprovalParser.connection(api().connectionGet(id))
            synchronized(localLock) {
                val c = withLaterState(read, asked)
                if (epoch == lockEpoch.get()) {
                    connectionsFlow.update { l -> if (l.any { it.id == id }) l.map { if (it.id == id) c else it } else l + c }
                }
                c
            }
        }
    }

    override suspend fun inviteTtls(): List<InviteTtl> = ttls ?: vaultGuard(resend = true) {
        val l = api().relayLimits()
        val max = minOf(l.openTokenMaxLifetimeSeconds, l.claimTtlSeconds)
        InviteTtl.entries.filter { it.seconds <= max }.ifEmpty { listOf(InviteTtl.TEN_MINUTES) }
    }.also { ttls = it }

    override suspend fun createInvite(ttl: InviteTtl): InviteInfo = vaultGuard {
        val i = api().inviteCreate(ttl.seconds)
        InviteInfo(i.inviteId, i.link, InviteLinks.qrPayload(i.link), ApprovalParser.instant(i.exp) ?: InviteLinks.expiry(i.link), i.remote)
    }

    override suspend fun outstandingInvites(): List<OutstandingInvite> = vaultGuard(resend = true) {
        (api().inviteList()["invites"] as? JsonArray).orEmpty().mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val id = VaultJson.str(o, "invite_id") ?: return@mapNotNull null
            OutstandingInvite(id, ApprovalParser.instant(VaultJson.str(o, "exp")), (o["remote"] as? JsonPrimitive)?.content == "true")
        }.filter { it.exp == null || it.exp.isAfter(now()) }
    }

    override suspend fun cancelInvite(inviteId: String) = vaultGuard { api().inviteCancel(inviteId) }

    override suspend fun acceptInvite(text: String): AcceptedConnection {
        val link = when (val p = InviteLinks.parse(text, now())) {
            is InviteLinks.Parsed.Ok -> p.link
            InviteLinks.Parsed.Expired -> throw VaultFailure(FailureKind.INVITE_EXPIRED)
            InviteLinks.Parsed.NotAConnection -> throw VaultFailure(FailureKind.INVITE_NOT_CONNECTION)
            InviteLinks.Parsed.Invalid -> throw VaultFailure(FailureKind.INVITE_INVALID)
        }
        val epoch = lockEpoch.get()
        val hold = holdEpoch.get()
        val r = vaultGuard {
            try {
                val a = api().inviteAccept(link)
                AcceptedConnection(
                    a.connectionId, a.name?.takeIf { it.isNotBlank() }, exists = false, exp = ApprovalParser.instant(a.exp),
                    service = ApprovalParser.isService(a.peerKind),
                )
            } catch (e: com.vettid.core.vault.VaultOpException) {
                // §6.4 "Already connected" (0.10.2): the vault's own id for that peer; no handshake was made.
                val existing = e.body?.let { VaultJson.str(it, "connection_id") }
                if (e.code != "exists" || existing == null) throw e
                AcceptedConnection(existing, exists = true)
            }
        }
        if (!r.exists) {
            val waiting = Approval.OutgoingRequest(
                r.connectionId, null, remote = false, name = r.name, state = RequestState.WAITING, peerApproved = false,
                introducedBy = null, receivedAt = now(), exp = r.exp, service = r.service,
            )
            // The outgoing event may already have arrived (it follows hs.resp): keep it then.
            // An event that already arrived is kept, and learns the kind the accept's answer gave.
            synchronized(localLock) {
                if (epoch == lockEpoch.get() && hold == holdEpoch.get()) {
                    requestsFlow.update { l -> RequestKinds.withAccepted(l, waiting) }
                    endsFlow.update { it - r.connectionId }
                    r.name?.let { rememberNames(listOf(r.connectionId to it)) }
                }
            }
        }
        return r
    }

    private suspend fun updateMeta(id: String, change: suspend (VaultApi, Long) -> Unit) {
        val epoch = lockEpoch.get()
        vaultGuard {
            updateMetaIn(id, epoch, change)
        }
    }

    private suspend fun updateMetaIn(id: String, epoch: Int, change: suspend (VaultApi, Long) -> Unit) {
        val a = api()
        val version = connectionsFlow.value.firstOrNull { it.id == id }?.version ?: a.connectionGet(id).version
        try {
            change(a, version)
        } catch (e: com.vettid.core.vault.VaultOpException) {
            if (e.code != "conflict") throw e
            change(a, a.connectionGet(id).version) // another device changed it first: retry once on the current version
        }
        val asked = stateEventsNow()
        val read = ApprovalParser.connection(a.connectionGet(id))
        synchronized(localLock) {
            val c = withLaterState(read, asked)
            if (epoch == lockEpoch.get()) connectionsFlow.update { l -> l.map { if (it.id == id) c else it } }
        }
    }

    override suspend fun setFavorite(id: String, favorite: Boolean) =
        updateMeta(id) { a, v -> a.connectionUpdate(id, v, favorite = favorite) }

    override suspend fun remove(id: String) {
        vaultGuard { api().connectionRemove(id) }
        forget(id)
    }

    private fun forget(id: String) {
        connectionsFlow.update { l -> l.filterNot { it.id == id } }
        messagesFlow.update { it - id }
        loadedFlow.update { it - id }
        pagingFlow.update { it - id }
        dropMarks(id)
        authFlow.update { it - id }
    }

    override suspend fun requestAuthentication(id: String, context: String?): String {
        val epoch = lockEpoch.get()
        return vaultGuard {
            val rid = api().authenticateRequest(id, context?.takeIf { it.isNotBlank() })
            synchronized(localLock) {
                if (epoch == lockEpoch.get()) {
                    authFlow.update { m ->
                        val base = m[id] ?: AuthenticationState(id)
                        m + (id to base.copy(lastResult = "requested", lastAt = now(), waitingUntil = now().plus(AUTH_WAIT)))
                    }
                }
            }
            rid
        }
    }

    override suspend fun setAsksMuted(id: String, muted: Boolean) {
        vaultGuard { api().connectionAsksMute(id, muted) }
        patchAsks(id) { it.muted(muted) }
        runCatching { refresh() }
    }

    override suspend fun resumeAsks(id: String) {
        vaultGuard { api().connectionAsksResume(id) }
        patchAsks(id) { it.resumed() }
        runCatching { refresh() }
    }

    /** The answer is in: shown at once, before `sync.event{connection.changed}` and the list say so (§10.4.1). */
    private fun patchAsks(id: String, f: (AskState) -> AskState) {
        connectionsFlow.update { l -> l.map { c -> if (c.id == id) c.copy(asks = f(c.asks ?: AskState())) else c } }
    }

    // --- MessagesRepository ---

    override fun messages(connectionId: String): Flow<List<MessageInfo>> =
        messagesFlow.map { it[connectionId] ?: emptyList() }.distinctUntilChanged()

    /** Test seam: the connections as `connection.list` would have left them. */
    internal fun seedConnections(list: List<ConnectionInfo>) {
        connectionsFlow.value = list
    }

    /**
     * Every caller's failure ends up in [reloadFailure] (set on failure, cleared on success); the latest-started reload
     * wins, and one that ran across a lock writes nothing.
     */
    override suspend fun refreshConversations() {
        val epoch = lockEpoch.get()
        val seq = reloadSeq.incrementAndGet()
        synchronized(localLock) { // count and flag change together: a late "false" cannot overwrite a newer reload's "true"
            reloadsRunning.incrementAndGet()
            reloadingFlow.value = true
        }
        val failed = try {
            if (connectionsFlow.value.isEmpty()) refresh()
            loadEveryThread()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            e
        } finally {
            synchronized(localLock) { reloadingFlow.value = reloadsRunning.decrementAndGet() > 0 }
        }
        if (failed == null) {
            synchronized(localLock) {
                if (epoch == lockEpoch.get() && seq == reloadSeq.get()) reloadFailureFlow.value = null
            }
        } else {
            noteReloadFailure(failed, epoch, seq)
            throw failed
        }
    }

    /**
     * Every thread is tried even when one fails (a vault just restarted may fail the first only); a thread that failed
     * stays "not loaded". Returns the held failure if any, else the first, or null.
     */
    private suspend fun loadEveryThread(): Exception? {
        var first: Exception? = null
        // Messages never lists a service, so no request is spent on one.
        // The connected first: a chat out of reach never delays theirs.
        for (c in connectionsFlow.value.filter { it.hasChat }.sortedBy { it.state != ConnectionState.ACTIVE }) {
            try {
                load(c.id)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                if (first == null || e.isHeld() && !first.isHeld()) first = e
                // A failure that every thread would meet (held, offline, no answer, signed out): no more requests.
                if (e.meetsEveryThread()) break
            }
        }
        return first
    }

    /** Every chat is read: of the people connected or out of reach (Messages never lists a service). */
    private fun allChatsLoaded() = connectionsFlow.value.none { it.hasChat && it.id !in loadedFlow.value }

    /**
     * Held, signed out, paused, offline, or a lock pending: every thread would meet it. Not `VAULT_UNAVAILABLE` (the
     * vault restarting for its update fails the first thread, and the others may well load) nor any other no-answer.
     */
    private fun Exception.meetsEveryThread(): Boolean {
        val f = this as? VaultFailure ?: return false
        // The code whatever the kind: through the API a pending lock arrives as OTHER (or NO_RESPONSE).
        return f.kind in ALL_THREADS || f.code == MoveRepository.CODE_LOCK_PENDING
    }

    private fun Exception.isHeld() = this is VaultFailure && kind == FailureKind.OWNER_CHECK_REQUIRED

    private fun noteReloadFailure(e: Exception, epoch: Int, seq: Int) {
        val failure = e as? VaultFailure ?: VaultFailure(FailureKind.OTHER, cause = e)
        synchronized(localLock) {
            if (epoch == lockEpoch.get() && seq == reloadSeq.get()) reloadFailureFlow.value = failure
        }
    }

    override fun olderAvailable(connectionId: String): Flow<Boolean> =
        pagingFlow.map { it[connectionId]?.hasOlder == true }.distinctUntilChanged()

    /**
     * The newest page (§10.5.2). Older pages the member already scrolled to stay when the new page joins them
     * ([MessagePages.newest]); [fresh] drops them first (a position the vault no longer holds).
     */
    override suspend fun load(connectionId: String) = load(connectionId, fresh = false)

    private suspend fun load(connectionId: String, fresh: Boolean) {
        // Before the read, on the caller's thread: a lock after this point voids the page.
        val (epoch, due) = synchronized(localLock) { lockEpoch.get() to rereadDue.remove(connectionId) }
        try {
            while (!loadPage(connectionId, fresh, epoch)) Unit // a delete came meanwhile: the page is asked for again
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            if (due) synchronized(localLock) { if (epoch == lockEpoch.get()) rereadDue += connectionId }
            throw e
        }
        // Changed before this load (the older pages held are from before it) or during it.
        val again = synchronized(localLock) {
            epoch == lockEpoch.get() && (rereadDue.remove(connectionId) || due && pagingFlow.value[connectionId]?.olderLoaded == true)
        }
        if (again) onConversationChanged(connectionId)
    }

    /** False when the conversation was deleted while the page was on its way: nothing was written. */
    private suspend fun loadPage(connectionId: String, fresh: Boolean, epoch: Int): Boolean = vaultGuard(resend = true) {
        val (known, deleted) = heldNow(connectionId)
        val page = pageFitting { limit -> readPage(connectionId, limit, null) }
        val list = page.messages.map(ApprovalParser::message)
        pages.withLock {
            pageHook?.invoke()
            // Epoch check and writes under [localLock], where a lock bumps the epoch and clears: a page read across a
            // lock writes nothing, whatever the maps held (an empty map equals its clear, so a bare update could land).
            synchronized(localLock) {
                if (epoch == lockEpoch.get()) {
                    if (deletes[connectionId] != deleted) return@vaultGuard false
                    // Merged here, where nothing else writes: a receipt or a message that comes now is not lost.
                    val current = messagesFlow.value[connectionId].orEmpty()
                    val paging = if (fresh) MessagePaging() else pagingFlow.value[connectionId] ?: MessagePaging()
                    val merged = MessagePages.newest(list, page.nextBefore, current, paging, known)
                    val wasLoaded = connectionId in loadedFlow.value
                    write(connectionId, merged, list, later = wasLoaded)
                    loadedFlow.update { it + connectionId }
                    if (!wasLoaded && reloadFailureFlow.value != null && allChatsLoaded()) {
                        // This page was the last unloaded row: a load error no longer describes the list. (A page of a
                        // row that was loaded before says nothing about the failed reload.)
                        reloadFailureFlow.value = null
                    }
                }
            }
        }
        true
    }

    /**
     * A conversation after a read, [page] being what the vault gave; under [localLock]. [later]: not its first load nor an
     * older page, so that what it puts above a message already here was missed, and is not seen until it is displayed.
     */
    private fun write(connectionId: String, merged: PagedMessages, page: List<MessageInfo>, later: Boolean) {
        val now = merged.messages.map { it.messageId }
        val oldest = pagingFlow.value[connectionId]?.nextBefore
        val moved = if (later) {
            ConversationCut.movedAbove(messagesFlow.value[connectionId].orEmpty().map { it.messageId }, oldest, now)
        } else {
            emptySet()
        }
        above[connectionId] = above[connectionId].orEmpty().intersect(now.toSet()) + moved
        val next = merged.paging.nextBefore
        if (next == null || next != oldest) oldestPage -= connectionId
        if (next != null && page.firstOrNull()?.messageId == next) oldestPage[connectionId] = page.map { it.messageId }
        messagesFlow.update { it + (connectionId to merged.messages) }
        pagingFlow.update { it + (connectionId to merged.paging) }
    }

    private fun dropMarks(connectionId: String) = synchronized(localLock) {
        above -= connectionId
        oldestPage -= connectionId
    }

    /** The messages of [connectionId] held now and the count of its deletes, to read before a page is asked for. */
    private fun heldNow(connectionId: String): Pair<Set<String>, Int?> = synchronized(localLock) {
        messagesFlow.value[connectionId].orEmpty().mapTo(HashSet()) { it.messageId } to deletes[connectionId]
    }

    /**
     * Reads the conversation from its newest message down to [oldest] (its first message when null), in the vault's order. A
     * page past everything [held] ends it too ([oldest] was deleted meanwhile, or more than a page was missed): then
     * [ReadDown.nextBefore] is set and [oldest] is not in it, which a delete does not take for the whole.
     */
    private suspend fun readDown(connectionId: String, held: Set<String>, oldest: String?): ReadDown {
        var messages = emptyList<MessageInfo>()
        var before: String? = null
        var met = false
        while (true) {
            val page = pageFitting { limit -> readPage(connectionId, limit, before) }
            val list = page.messages.map(ApprovalParser::message)
            messages = list + messages
            val holds = list.any { it.messageId in held }
            before = page.nextBefore
            val end = list.any { it.messageId == oldest } || met && !holds
            if (end || before == null) return ReadDown(messages, before)
            met = met || holds
        }
    }

    /**
     * `sync.event{conversation.changed}` (§10.1; 0.101.4 §8.3): every part of the conversation held here is read again, the
     * older pages too. Off the event collector, one read at a time per conversation; events that come while it runs cost one
     * more read together. Nothing is read for a conversation that is not loaded: its first load gives it all.
     */
    private fun onConversationChanged(connectionId: String) {
        synchronized(localLock) {
            if (connectionId !in loadedFlow.value) {
                rereadDue += connectionId
                return
            }
            if (!rereading.add(connectionId)) {
                rereadAgain += connectionId
                return
            }
        }
        // A job that ends abnormally (cancelled with its scope, or before it started) frees the slot; the others did.
        scope.launch { rereadConversation(connectionId) }.invokeOnCompletion { cause ->
            if (cause != null) synchronized(localLock) { rereading -= connectionId }
        }
    }

    private suspend fun rereadConversation(connectionId: String) {
        do {
            val done = try {
                withContext(readContext) { rereadOnce(connectionId) }
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                // A background read the member did not ask for: not raised. The next load of the conversation reads it all.
                synchronized(localLock) { if (connectionId in loadedFlow.value) rereadDue += connectionId }
                true
            }
            val more = synchronized(localLock) {
                (rereadAgain.remove(connectionId) || !done).also { if (!it) rereading -= connectionId }
            }
        } while (more)
    }

    /** Test hook: runs between a whole re-read and its guarded write. */
    @Volatile
    internal var rereadHook: (() -> Unit)? = null

    /** One read of all that is held; false when it must be done again (a delete or another page came meanwhile). */
    private suspend fun rereadOnce(connectionId: String): Boolean {
        val epoch: Int
        val paging: MessagePaging?
        val held: Pair<Set<String>, Int?>
        synchronized(localLock) {
            if (connectionId !in loadedFlow.value) return true // locked or removed since
            epoch = lockEpoch.get()
            paging = pagingFlow.value[connectionId]
            held = heldNow(connectionId)
        }
        val (known, deleted) = held
        val read = readDown(connectionId, known, paging?.nextBefore)
        rereadHook?.invoke()
        return pages.withLock {
            synchronized(localLock) {
                when {
                    epoch != lockEpoch.get() || connectionId !in loadedFlow.value -> true
                    deletes[connectionId] != deleted || pagingFlow.value[connectionId] != paging -> false
                    else -> {
                        val merged = MessagePages.whole(read.messages, read.nextBefore, messagesFlow.value[connectionId].orEmpty(), known)
                        write(connectionId, merged, read.messages, later = true)
                        true
                    }
                }
            }
        }
    }

    /** Test hook: runs between an older page's read and its guarded write (a test locks here). */
    @Volatile
    internal var olderHook: (() -> Unit)? = null

    /**
     * The next older page, before the oldest loaded one (§10.5.2). A position the vault no longer holds
     * (`not_found`: the message was deleted meanwhile, on another device) starts again from the newest page.
     */
    override suspend fun loadOlder(connectionId: String) {
        val epoch = lockEpoch.get() // before anything is read, the position included
        val before = pagingFlow.value[connectionId]?.nextBefore ?: return
        val page = try {
            vaultGuard(resend = true) { pageFitting { limit -> readPage(connectionId, limit, before) } }
        } catch (e: VaultFailure) {
            if (e.kind != FailureKind.NOT_FOUND) throw e
            null
        }
        if (page == null) {
            load(connectionId, fresh = true)
        } else {
            val list = page.messages.map(ApprovalParser::message)
            olderHook?.invoke()
            pages.withLock {
                // Epoch check and writes under [localLock] (see [dropReads]): a page read across a lock writes nothing.
                synchronized(localLock) {
                    // A reload may have replaced the position meanwhile: then this page is not the next one.
                    if (epoch == lockEpoch.get() && pagingFlow.value[connectionId]?.nextBefore == before) {
                        val merged = MessagePages.older(list, page.nextBefore, messagesFlow.value[connectionId].orEmpty())
                        write(connectionId, merged, list, later = false)
                    }
                }
            }
        }
    }

    /** A message this app sent another way (a photo, [AttachmentManager]) joins its conversation. */
    internal fun addSent(m: MessageInfo) = upsert(m)

    /**
     * A page asked for with [PAGE] messages and, when the answer could not be sealed (`response_too_large`, §8.1),
     * asked for again with half as many, down to one: a page of long messages still arrives.
     */
    private suspend fun pageFitting(ask: suspend (Int) -> com.vettid.core.vault.MessagePage): com.vettid.core.vault.MessagePage {
        var limit = PAGE
        while (true) {
            try {
                return ask(limit)
            } catch (e: com.vettid.core.vault.VaultOpException) {
                if (e.code != CODE_TOO_LARGE || limit == 1) throw e
                limit /= 2
            }
        }
    }

    private fun upsert(m: MessageInfo) = messagesFlow.update { map ->
        val list = map[m.connectionId].orEmpty()
        val next = if (list.any { it.messageId == m.messageId }) {
            // An outcome already read is kept when this copy has none (the answer to a send); a receipt ends it.
            list.map { if (it.messageId == m.messageId) m.copy(outcome = m.outcome ?: it.outcome).over(it) else it }
        } else {
            // A new message joins at the end, in the order it reached this phone (the vault's order), never by
            // `sent_at`, the sender's clock: the pages join by that order (MessagePages).
            list + m
        }
        map + (m.connectionId to next)
    }

    private fun patch(conn: String, id: String, f: (MessageInfo) -> MessageInfo) = messagesFlow.update { map ->
        val list = map[conn] ?: return@update map
        map + (conn to list.map { if (it.messageId == id) f(it) else it })
    }

    override suspend fun send(connectionId: String, text: String): MessageInfo {
        val size = text.toByteArray(Charsets.UTF_8).size
        if (size == 0 || size > MessagesRepository.MAX_TEXT_BYTES) throw VaultFailure(FailureKind.LIMIT)
        val epoch = lockEpoch.get()
        val sent = vaultGuard { sendMessage(connectionId, text) }
        sendHook?.invoke()
        val m = MessageInfo(
            connectionId,
            sent.messageId,
            true,
            text,
            ApprovalParser.instant(sent.sentAt) ?: now(),
            delivered = false,
            read = false,
        )
        synchronized(localLock) { if (epoch == lockEpoch.get()) upsert(m) }
        return m
    }

    /** Test hook: runs between a `message.send` answer and its write (a test locks here). */
    @Volatile
    internal var sendHook: (() -> Unit)? = null

    override suspend fun markRead(connectionId: String) {
        feedRead(setOf(com.vettid.core.data.feed.FeedAsks.MESSAGE_RECEIVED), null, connectionId)
        val unread = messagesFlow.value[connectionId].orEmpty().filter { !it.outgoing && !it.read }
        if (unread.isEmpty()) return
        vaultGuard {
            val a = api()
            unread.forEach { m ->
                a.messageRead(connectionId, m.messageId)
                patch(connectionId, m.messageId) { it.copy(read = true) }
            }
        }
    }

    /** Runs to its end once asked for, also when the chat that asked is left (see [deleteConversation]). */
    override suspend fun delete(connectionId: String, messageId: String) = withContext<Unit>(NonCancellable) {
        vaultGuard { deleteMessage(connectionId, messageId) }
        dropDeleted(connectionId, messageId)?.let { conversationDeleted(connectionId, it) }
    }

    /** The message goes from the chat; the ids left in it, or null when a lock has dropped the chat meanwhile. */
    private fun dropDeleted(connectionId: String, messageId: String): Set<String>? {
        synchronized(localLock) {
            deletes[connectionId] = (deletes[connectionId] ?: 0) + 1 // a page asked for before this must not bring it back
            val left = messagesFlow.value[connectionId]?.filterNot { it.messageId == messageId } ?: return null
            messagesFlow.update { map -> map + (connectionId to left) }
            // The oldest loaded one: the next of its page is that now (nothing lies between them but what was deleted here).
            oldestPage[connectionId]?.minus(messageId)?.takeIf { it.isNotEmpty() }?.let { page ->
                oldestPage[connectionId] = page
                pagingFlow.update { all -> all + (connectionId to (all[connectionId] ?: MessagePaging()).copy(nextBefore = page.first())) }
            }
            return left.mapTo(HashSet()) { it.messageId }
        }
    }

    override fun loaded(connectionId: String): Flow<Boolean> = loadedFlow.map { connectionId in it }.distinctUntilChanged()

    override fun seen(connectionId: String, shown: Set<String>): SeenConversation? = synchronized(localLock) {
        val paging = if (connectionId in loadedFlow.value) pagingFlow.value[connectionId] ?: MessagePaging() else null
        ConversationCut.seen(connectionId, messagesFlow.value[connectionId].orEmpty(), shown, paging, above[connectionId].orEmpty())
    }

    override fun displayed(connectionId: String, ids: Collection<String>): Unit = synchronized(localLock) {
        above[connectionId]?.let { above[connectionId] = it - ids.toSet() }
    }

    /**
     * The vault's order decides what goes, so it is read first (this phone may hold messages in another order, or miss
     * some): [ConversationCut], which has the rule. `not_found` for `through` means nothing was deleted by this request: it
     * was deleted meanwhile, by another device or by this very request when its answer was lost and it ran twice. The list
     * is read once more to tell. When it returns, nothing of what was seen is left in the vault.
     *
     * Every [FailureKind.CONFLICT] deleted nothing and leaves the chat with the list just read (or being read again, when no
     * list could be read): once the member has looked at what is new in it, the next try goes through unless it changed again.
     *
     * The member confirmed it, so it runs to its end also when they leave the chat meanwhile (the caller's scope is
     * cancelled): stopping halfway would leave it unsaid whether anything went, or the chat list and the photos in memory
     * as they were. A lock before the delete is sent stops it.
     */
    override suspend fun deleteConversation(seen: SeenConversation) = withContext(NonCancellable) { deleteSeen(seen) }

    @Suppress("ThrowsCount") // each is another answer to the member
    private suspend fun deleteSeen(seen: SeenConversation) {
        val id = seen.connectionId
        if (seen.notShown != null) throw VaultFailure(FailureKind.CONFLICT)
        val began = lockEpoch.get()
        repeat(DELETE_TRIES) {
            val (epoch, known) = synchronized(localLock) { lockEpoch.get() to heldNow(id).first }
            try {
                val vault = vaultGuard { readDown(id, seen.seen, seen.oldestLoaded) }
                val cut = ConversationCut.through(vault, seen)
                if (began != lockEpoch.get()) throw VaultFailure(FailureKind.OTHER) // locked since it was confirmed
                if (cut >= 0) vaultGuard { deleteThrough(id, vault.messages[cut].messageId) }
                takeOver(id, vault, cut, known, epoch)
                if (cut < 0 && !wasDone(vault, seen, known)) throw VaultFailure(FailureKind.CONFLICT)
                return
            } catch (e: VaultFailure) {
                if (e.kind != FailureKind.NOT_FOUND) throw e
            }
        }
        try {
            val (epoch, known) = synchronized(localLock) { lockEpoch.get() to heldNow(id).first }
            takeOver(id, vaultGuard { readDown(id, seen.seen, seen.oldestLoaded) }, cut = -1, known, epoch)
        } catch (_: VaultFailure) {
            onConversationChanged(id)
        }
        throw VaultFailure(FailureKind.CONFLICT)
    }

    /**
     * Nothing was left to delete: nothing of what was [seen] is in the vault, and what is there can only have come later (the
     * conversation was loaded from its first message, or this phone holds it all). Else it may be older ones, never loaded.
     */
    private fun wasDone(vault: ReadDown, seen: SeenConversation, known: Set<String>): Boolean {
        val ids = vault.messages.map { it.messageId }
        return ids.none { it in seen.seen } && (seen.oldestLoaded == null || vault.nextBefore == null && ids.all { it in known })
    }

    /**
     * The conversation is now what the vault has: [vault] after [cut] (-1: all of it), then what arrived here since it was
     * asked for. [known] was held before that: of it only what the vault still has stays, whichever page it came with.
     */
    private fun takeOver(id: String, vault: ReadDown, cut: Int, known: Set<String>, epoch: Int) {
        val left = vault.messages.drop(cut + 1)
        val gone: Set<String>
        val kept: Set<String>
        synchronized(localLock) {
            if (epoch != lockEpoch.get() || id !in loadedFlow.value) return
            deletes[id] = (deletes[id] ?: 0) + 1
            val held = messagesFlow.value[id].orEmpty()
            val byId = held.associateBy { it.messageId }
            val inVault = vault.messages.mapTo(HashSet()) { it.messageId }
            // What arrives joins at the end, so it is after everything known; an older page read meanwhile is before it.
            val arrived = held.drop(held.indexOfLast { it.messageId in known } + 1).filter { it.messageId !in inVault }
            val next = left.map { it.over(byId[it.messageId]) } + arrived
            kept = next.mapTo(HashSet()) { it.messageId }
            // A list that stops above the conversation's start says nothing of those below it.
            gone = if (cut < 0 && vault.nextBefore != null) emptySet() else known + byId.keys + inVault - kept
            // After a delete nothing older is left.
            val paging = if (cut < 0) MessagePaging(vault.nextBefore, olderLoaded = true) else MessagePaging()
            write(id, PagedMessages(next, paging), left, later = true)
        }
        conversationDeleted(id, kept)
        // The notifications of the messages that are gone, not those of one that came since.
        gone.forEach { feedRead(ABOUT_A_MESSAGE, it, id) }
    }

    // --- ApprovalsRepository ---

    override suspend fun refreshApprovals() {
        val t = now()
        val a = vaultGuard { api() }
        refreshRequestsQuietly()
        refreshAllLists(t, pendingRead = { readPending(a) }, lists = { readLists(a, t) })
    }

    /**
     * The other lists are read and taken in even when `pending.list` failed; its failure is thrown after them, so the
     * screen is told (no silent failure; a held vault shows as held).
     */
    internal suspend fun refreshAllLists(t: Instant, pendingRead: suspend () -> Unit, lists: suspend () -> ListRead) {
        val pendingFailure = try {
            pendingRead()
            null
        } catch (e: VaultFailure) {
            e
        }
        refreshApprovalsFrom(t, lists)
        pendingFailure?.let { throw it }
    }

    /**
     * Reads every page of `pending.list` (§10.4.2) and replaces the stored asks of its kinds with it, by ask id (an ask
     * not in it is gone: decided elsewhere, expired or withdrawn); events newer than the first page's `ts` stay. A
     * failed read changes nothing and is thrown (and noted in [pendingReadFailure]), `unsupported_type` included (the app
     * requires the vault's current release, which lists them). Reads may overlap; an older
     * list never replaces a newer one. A list is merged only whole: when the cursors do not reach the end (a stale
     * cursor starts again from the beginning, §10.4.2) the read starts over once with a fresh first page and `ts`.
     */
    internal suspend fun refreshPendingFrom(page: suspend (after: String?) -> PendingPage) {
        val ticket = pending.begin()
        try {
            val list = readWhole(page) ?: readWhole(page)
                ?: throw VaultFailure(FailureKind.OTHER, "list_incomplete")
            if (takeInPending(ticket, list.ts, list.asks, list.rawBodies) && pending.current(ticket)) pendingFailureFlow.value = null
        } catch (e: VaultFailure) {
            // A read that is no longer current (a lock, or a later-started read merged) does not touch the notice.
            if (pending.current(ticket)) pendingFailureFlow.value = e
            throw e
        }
    }

    /** Every page from the first, with the first page's `ts`; null when the cursors do not reach the end. */
    private suspend fun readWhole(page: suspend (after: String?) -> PendingPage): PendingPage? {
        val first = page(null)
        val asks = first.asks.toMutableList()
        val raws = first.rawBodies.toMutableList()
        val seen = mutableSetOf<String>()
        var next = first.next
        while (next != null) {
            if (!seen.add(next) || seen.size > MAX_PENDING_PAGES) return null
            val p = page(next)
            asks += p.asks
            raws += p.rawBodies
            next = p.next
        }
        return PendingPage(asks, null, first.ts, raws)
    }

    /** Reads `pending.list` with [a]; a failure is noted and thrown. */
    private suspend fun readPending(a: VaultApi) =
        refreshPendingFrom { after -> vaultGuard(resend = true) { a.pendingList(after, PENDING_PAGE) } }

    /** After a quiet read failed for want of a connection, once more a few seconds later (§10.4.2 is read after an unlock). */
    private suspend fun retryPendingOnce() {
        val kind = pendingFailureFlow.value?.kind
        if (kind != FailureKind.NETWORK && kind != FailureKind.NO_RESPONSE) return
        delay(PENDING_RETRY_MS)
        runCatching { readPending(vaultGuard { api() }) }
    }

    @Suppress("CyclomaticComplexMethod") // the merge's steps under one hold of the lock, each a rule of §10.4.2 or AA8
    private suspend fun takeInPending(ticket: Long, ts: Instant, asks: List<JsonObject>, raws: List<String?>): Boolean {
        val listed = asks.mapIndexedNotNull { i, a ->
            val type = PendingAsks.TYPES[VaultJson.str(a, "kind")] ?: return@mapIndexedNotNull null // action, location, unknown: skipped
            val body = a["body"] as? JsonObject ?: return@mapIndexedNotNull null
            val raw = raws.getOrNull(i)
            val p = ApprovalParser.parse(type, body, now(), raw) ?: return@mapIndexedNotNull null
            PendingAsks.Entry(type, body, p.key, (p as? Approval.DeviceRequest)?.deviceId, raw)
        }.distinctBy { it.key }
        var merged = false
        // The merge and its snapshot under one hold of [localLock]: no other read's merge, and no clear, comes between.
        synchronized(localLock) {
            edit { l ->
                if (closed) return@edit l // a read that began after the lock merges nothing (see [closed])
                val plan = pending.merge(ticket, ts, listed) ?: return@edit l
                merged = true
                listReadFlow.value = true
                val at = now().toEpochMilli()
                val (gone, kept) = l.events.partition { e ->
                    e.type in PendingAsks.LISTED_TYPES && keyOf(e).let { k -> k == null || !plan.keepEvent(k) }
                }
                val stillThere = kept.mapNotNull { keyOf(it) }.toSet()
                val firstSeen = gone.mapNotNull { e -> keyOf(e)?.let { it to e.at } }.toMap()
                // AA8: a listed approval that reads otherwise than the one shown for it makes it deny only, and one
                // referred again replaces the approval it names.
                noteMismatches(l.events, plan.entries)
                noteReplaced(plan.entries)
                val replaced = replacedFlow.value
                l.copy(
                    events = kept.filter { keyOf(it) !in replaced } + plan.entries.filter { it.key !in stillThere && it.key !in replaced }
                        .map { StoredEvent(it.type, it.raw ?: enc(it.body), firstSeen[it.key] ?: at, raw = it.raw != null) },
                )
            }
            if (merged) {
                mergedLists.addLast(ticket to listedNow())
                while (mergedLists.size > MERGED_KEPT) mergedLists.removeFirst()
            }
        }
        // Only once [edit] has published the list: a replay that sees the stamp reads what it listed.
        if (merged) pendingPublished.accumulateAndGet(ticket) { x, y -> maxOf(x, y) }
        return merged
    }

    /** What one read of the vault's lists brought; a flag is false when that list could not be read. */
    internal class ListRead(val listed: List<Approval>, val grantsOk: Boolean, val criticalOk: Boolean, val sharesOk: Boolean)

    private suspend fun readLists(a: VaultApi, t: Instant): ListRead {
        val listed = mutableListOf<Approval>()
        var grantsOk = false
        var criticalOk = false
        try {
            vaultGuard(resend = true) { a.grantList() }["pending"].let { it as? JsonArray }.orEmpty()
                .mapNotNullTo(listed) { (it as? JsonObject)?.let { o -> ApprovalParser.grant(o, t) } }
            grantsOk = true
        } catch (_: VaultFailure) {
            // a failed list covers nothing: what was known of it stays (grantsOk false)
        }
        try {
            vaultGuard(resend = true) { a.criticalUseList() }["incoming"].let { it as? JsonArray }.orEmpty()
                .mapNotNullTo(listed) { (it as? JsonObject)?.let { o -> ApprovalParser.critical(o, t) } }
            criticalOk = true
        } catch (_: VaultFailure) {
            // as above
        }
        val sharesOk = try {
            listed += pendingShares(a, t)
            true
        } catch (_: VaultFailure) {
            false
        }
        return ListRead(listed, grantsOk, criticalOk, sharesOk)
    }

    /** Test hook: runs between an approvals read and its guarded write. */
    @Volatile
    internal var approvalsHook: (() -> Unit)? = null

    /** Test hook: runs between an approvals read's list write and its prune of the kept events. */
    @Volatile
    internal var pruneHook: (() -> Unit)? = null

    /**
     * Runs a read of the lists and takes it in. What happens while it is on its way (the vault answers it as of when it
     * looked): share items decided meanwhile stay out of it, and a `share.pending` batch that arrived meanwhile stays in,
     * in the order the app received them (VAULT-MESSAGING 0.55.7 §10.12 "Share questions that change while the app reads
     * the lists"). Several reads may overlap.
     */
    internal suspend fun refreshApprovalsFrom(t: Instant, read: suspend () -> ListRead) {
        val epoch = lockEpoch.get()
        val hold = holdEpoch.get()
        val since = beginRead()
        try {
            val r = read()
            approvalsHook?.invoke()
            // [localLock] outermost, then [readLock]: [edit] (which holds localLock) reaches keptItems (readLock) below.
            val listed = synchronized(localLock) {
                synchronized(readLock) {
                    // A list the vault did not answer covers nothing: what was known of it stays (§10.12).
                    // A read across a lock or a hold writes nothing, and prunes nothing (below).
                    if (stale(epoch, hold)) return
                    val kept = listedFlow.value.filterNot { covered(it, r) }
                    (shareChangesSince(r.listed, since) + kept).also { listedFlow.value = it }
                }
            }
            // The lists are authoritative for what they cover: drop decided or expired requests kept from events.
            val keys = listed.map { it.key }.toSet()
            val listedItems = listed.filterIsInstance<Approval.ShareDecision>()
                .associate { d -> d.key to d.items.mapTo(mutableSetOf()) { it.itemId } }
            val subjects = r.listed.filterIsInstance<Approval.ShareDecision>().associate { it.ruleId to ShareQuestions.subjectKey(it) }
            pruneHook?.invoke()
            edit { l ->
                // Under [localLock]: a lock (and an unlock, and new events) in the gap since the list was taken in
                // means this read prunes nothing.
                if (stale(epoch, hold)) return@edit l
                l.copy(
                    events = l.events.mapNotNull { e ->
                        val p = parsed(e) ?: return@mapNotNull null
                        val exp = p.exp
                        when {
                            exp != null && !exp.isAfter(t) -> null
                            !covered(p, r) -> e
                            p is Approval.ShareDecision -> withItems(e, keptItems(p, listedItems[p.key], since, subjects))
                            p.key in keys -> e
                            else -> null
                        }
                    },
                )
            }
        } finally {
            endRead(since)
        }
        synchronized(localLock) { if (!stale(epoch, hold)) nowFlow.value = t }
    }

    /** A lock or a hold came since [epoch] and [hold] were taken. */
    private fun stale(epoch: Int, hold: Int) = epoch != lockEpoch.get() || hold != holdEpoch.get()

    /** Whether [a] is of a list [r] read: the vault answered that list, so it says what of it is still asked. */
    private fun covered(a: Approval, r: ListRead): Boolean =
        (a is Approval.GrantRequest && r.grantsOk) || (a is Approval.CriticalUse && r.criticalOk) ||
            (a is Approval.ShareDecision && r.sharesOk)

    // --- share changes during a read (§10.12) ---

    private class ShareMark(val at: Int, val subject: String?, val ruleId: String, val ids: Set<String>)

    private class ShareBatch(val at: Int, val key: String, val items: List<ShareItem>)

    private val readLock = Any()
    private var changes = 0
    private val readSinces = mutableListOf<Int>()
    private val decidedLog = mutableListOf<ShareMark>()
    private val batchLog = mutableListOf<ShareBatch>()

    private fun beginRead(): Int = synchronized(readLock) { changes.also { readSinces += it } }

    /** What was decided or batched stays noted until no read that began before it is on its way. */
    private fun endRead(since: Int) = synchronized(readLock) {
        readSinces.remove(since)
        val floor = readSinces.minOrNull() ?: Int.MAX_VALUE
        decidedLog.removeAll { it.at <= floor }
        batchLog.removeAll { it.at <= floor }
    }

    private fun noteBatch(batch: Approval.ShareDecision) = synchronized(readLock) {
        changes++
        if (readSinces.isNotEmpty()) {
            batchLog += ShareBatch(changes, batch.key, batch.items)
            if (batchLog.size > MAX_LOG) batchLog.removeAt(0)
        }
    }

    /** A question the vault answered `not_found` for loses its noted batches: none of them comes back (§10.12 rule 3). */
    private fun forgetBatches(key: String) = synchronized(readLock) { batchLog.removeAll { it.key == key } }

    /**
     * The decisions in [marks] about the question of [rule] for [subject]: any rule of the same subject (§10.12 rule 1).
     * A rule whose subject was not known when decided gets it from [subjects] (the read's own entries).
     */
    private fun marksFor(marks: List<ShareMark>, rule: String, subject: String, subjects: Map<String, String>) =
        marks.filter { m -> m.ruleId == rule || (m.subject ?: subjects[m.ruleId]) == subject }

    /** The items of [batches], in order, less those a decision of [marks] received after their batch dropped (rule 1). */
    private fun batchItems(batches: List<ShareBatch>, marks: List<ShareMark>): List<ShareItem> = batches.flatMap { b ->
        val later = marks.filter { it.at > b.at }.flatMapTo(mutableSetOf()) { it.ids }
        b.items.filter { it.itemId !in later }
    }

    /**
     * [listed] as a read that began at change [since] brought it, with what changed during the read (§10.12): a listed
     * share question has the read's items less those decided during the read, plus the items of the batches that arrived
     * after the read began, less those a decision received after their batch dropped. Nothing older is added.
     */
    private fun shareChangesSince(listed: List<Approval>, since: Int): List<Approval> {
        val (marks, batches) = synchronized(readLock) {
            decidedLog.filter { it.at > since } to batchLog.filter { it.at > since }
        }
        if (marks.isEmpty() && batches.isEmpty()) return listed
        val subjects = listed.filterIsInstance<Approval.ShareDecision>().associate { it.ruleId to ShareQuestions.subjectKey(it) }
        return listed.mapNotNull { a ->
            if (a !is Approval.ShareDecision) return@mapNotNull a
            val mine = marksFor(marks, a.ruleId, ShareQuestions.subjectKey(a), subjects)
            val gone = mine.flatMapTo(mutableSetOf()) { it.ids }
            var items = a.items.filter { it.itemId !in gone }
            val have = items.mapTo(mutableSetOf()) { it.itemId }
            items = items + batchItems(batches.filter { it.key == a.key }, mine).filter { have.add(it.itemId) }
            if (items.isEmpty()) null else a.copy(items = items)
        }
    }

    /**
     * The item ids the kept event of share question [d] may still hold after a read that began at change [since]
     * (§10.12): for a question the read lists, its [listed] items; for one it covers but does not list, none (rule 2);
     * either way plus the items of the batches noted after the read began, less those a decision received after their
     * batch dropped (rule 1). Taken when the event is pruned, so a batch or decision noted after the read took its
     * result in counts too; the event itself already lost what was decided after it ([applyShareDecided]). [subjects]: the
     * read's rules and their subjects, for a decision whose subject was not known when it was made.
     */
    private fun keptItems(d: Approval.ShareDecision, listed: Set<String>?, since: Int, subjects: Map<String, String>): Set<String> {
        val (marks, batches) = synchronized(readLock) {
            decidedLog.filter { it.at > since } to batchLog.filter { it.at > since && it.key == d.key }
        }
        val mine = marksFor(marks, d.ruleId, ShareQuestions.subjectKey(d), subjects)
        return listed.orEmpty() + batchItems(batches, mine).map { it.itemId }
    }

    /** [e] with only the items [ids] names, or null when it names none of them. */
    private fun withItems(e: StoredEvent, ids: Set<String>): StoredEvent? {
        val o = parseBody(e.body) ?: return null
        val left = (o["items"] as? JsonArray).orEmpty().filter {
            ((it as? JsonObject)?.get("item_id") as? JsonPrimitive)?.content in ids
        }
        val all = (o["items"] as? JsonArray).orEmpty()
        return when {
            left.isEmpty() -> null
            left.size == all.size -> e
            else -> e.copy(body = enc(JsonObject(o + ("items" to JsonArray(left)))), raw = false)
        }
    }

    /** The share decisions waiting (§10.12, [SharePending.decisions]). */
    private suspend fun pendingShares(a: VaultApi, t: Instant): List<Approval.ShareDecision> = SharePending.decisions(
        pendingPage = { after -> vaultGuard(resend = true) { a.sharePendingList(after = after, limit = SharePending.PAGE) } },
        rulePage = { after -> vaultGuard(resend = true) { a.shareRuleList(after = after) } },
        t = t,
    )

    private fun merge(stored: List<StoredEvent>, listed: List<Approval>, cs: List<ConnectionInfo>, now: Instant): List<Approval> {
        val names = cs.filter { it.displayName.isNotBlank() }.associate { it.id to it.displayName }
        val services = cs.filter { it.service }.map { it.id }.toSet()
        val fromEvents = stored.mapNotNull(::parsed)
        // Events carry what lists leave out (a critical request's payload): they win for the same key. A share
        // decision's event names its items; the rule's list says which are still pending, with the rule's tags.
        val listedShares = listed.filterIsInstance<Approval.ShareDecision>().associateBy { it.key }
        val events = fromEvents.map { e ->
            val l = listedShares[e.key]
            if (e is Approval.ShareDecision && l != null) {
                val named = e.items.associateBy { it.itemId }
                val items = l.items.map { li ->
                    val ev = named[li.itemId] ?: return@map li
                    li.copy(
                        name = li.name.ifBlank { ev.name },
                        askRuleId = li.askRuleId ?: ev.askRuleId,
                        shared = li.shared || ev.shared,
                    )
                }
                e.copy(items = items, tags = l.tags, rules = l.rules)
            } else {
                e
            }
        }
        val all = (events + listed.filter { l -> events.none { it.key == l.key } })
            .filter { a -> a.exp?.isAfter(now) ?: true }
            .distinctBy { it.key }
        // One question per item and subject (0.23.0 §10.12), of at most one share.decide's items.
        val firsts = cs.mapNotNull { c -> AccountNames.cleaned(c.firstName)?.let { c.id to it } }.toMap()
        fun named(a: Approval): Approval = withDesktopConnection(withName(a, names, services), cs).let { n ->
            if (n is Approval.LocationRequest) n.copy(firstName = firsts[n.connectionId]) else n
        }
        return ShareQuestions.capped(ShareQuestions.dedupe(all.map(::named))).sortedByDescending { it.receivedAt }
    }

    private fun withName(a: Approval, names: Map<String, String>, services: Set<String>): Approval = when (a) {
        is Approval.ConnectionRequest -> a
        is Approval.OutgoingRequest -> a
        is Approval.Authentication -> a.copy(connectionName = names[a.connectionId], connectionService = a.connectionId in services)
        is Approval.GrantRequest -> a.copy(connectionName = names[a.connectionId], connectionService = a.connectionId in services)
        is Approval.CriticalUse -> a.copy(connectionName = names[a.connectionId], connectionService = a.connectionId in services)
        is Approval.ShareDecision -> a.copy(
            connectionName = a.subjectConnectionId?.let { names[it] },
            connectionService = a.subjectConnectionId in services,
        )
        is Approval.LocationRequest -> a.copy(connectionName = names[a.connectionId], connectionService = a.connectionId in services)
        is Approval.DeviceRequest -> a
    }

    /**
     * (0.1.145) A desktop's held block or removal with the connection it names, when `connection.list` lists it as active or
     * stale with names the app holds; else unnamed, so it stays deny-only ([approveDeviceRequest]).
     */
    private fun withDesktopConnection(a: Approval, cs: List<ConnectionInfo>): Approval {
        val h = (a as? Approval.DeviceRequest)?.held as? HeldRequest.DesktopConnection ?: return a
        val shown = DesktopTargets.shown(h, cs, java.time.ZoneId.systemDefault())
        return a.copy(
            heldConnection = shown?.name,
            heldService = shown != null && DesktopTargets.target(h, cs)?.service == true,
            heldConnectedOn = shown?.connectedOn,
        )
    }

    /** Whether [req] may not be approved here: nothing is approved that the app does not show in full. */
    private suspend fun approvalRefused(req: Approval.DeviceRequest): Boolean {
        // A held request without its body, or one it cannot read.
        val unshown = req.isHeld && (req.fromFeed || req.held?.approvable != true || !HeldRequests.nameable(req.held, itemCache()))
        // A session request known only from its feed item is allowed only for a device the list names.
        val unknownDevice = req.isSession && req.fromFeed && req.deviceId?.let(deviceListed) != true
        // A run with a `cwd` and no `member_folder` only on a vault that does not carry `run.folders` (AA8).
        val run = req.held as? HeldRequest.ItemRun
        val cwdRefused = run != null && run.hasCwd && !runCwdAllowed(req.deviceId.orEmpty(), run.itemId)
        // (0.1.145) A desktop's block or removal only of a connection the list names (withDesktopConnection).
        // Against the list as it is now, not only the derived approvals, which may lag a refresh that dropped or renamed it.
        val desktopRefused = !DesktopTargets.resolved(req, connectionsFlow.value, java.time.ZoneId.systemDefault())
        return unshown || unknownDevice || cwdRefused || desktopRefused
    }

    private fun find(key: String): Approval? = approvals.value.firstOrNull { it.key == key }
        ?: denyDiffering(storedFlow.value.mapNotNull(::parsed), mismatchFlow.value)
            .firstOrNull { it.key == key && it.key !in replacedFlow.value }

    private fun noteNotFound(key: String) = synchronized(notFoundKeys) {
        notFoundKeys += key
        while (notFoundKeys.size > MAX_NOT_FOUND) notFoundKeys.remove(notFoundKeys.first())
    }

    /** Runs a decision; a request the vault no longer knows (`not_found`) is dropped too. */
    private suspend fun decide(key: String, block: suspend (VaultApi) -> Unit) = decideRun(key) { vaultGuard { block(api()) } }

    /**
     * [whole]: a decision answers the whole request, which goes and its feed item is read. A share decision
     * ([decideShareWith]) is not whole: only the items the vault's answer names leave, so an item a batch added meanwhile
     * stays (§10.12 rule 1), and the feed item is read only once the question is gone.
     */
    private suspend fun decideRun(key: String, whole: Boolean = true, run: suspend () -> Unit) {
        try {
            run()
        } catch (e: VaultFailure) {
            if (e.kind == FailureKind.NOT_FOUND) endedAtVault(key)
            throw e
        }
        if (whole) {
            closeFeedKey(key)
            dropApproval(key)
            listedFlow.update { l -> l.filterNot { it.key == key } }
            decided(key)
        }
    }

    /**
     * The vault answered `not_found` about ask [key] (a decision, or the fetch of a challenge's document): it ended there,
     * so it goes here too, with its feed item.
     */
    private suspend fun endedAtVault(key: String) {
        // Only here: a decision the vault took keeps the question's batches (§10.12 rule 3).
        if (key.startsWith("auth:")) noteNotFound(key)
        forgetBatches(key)
        closeFeedKey(key)
        dropApproval(key)
        listedFlow.update { l -> l.filterNot { it.key == key } }
    }

    /** Deciding an ask marks its feed item read (ANDROID-PLAN 0.1.23, §9 question 2). */
    private fun decided(key: String) {
        com.vettid.core.data.feed.FeedAsks.of(key)?.let { (kinds, ref) -> feedRead(kinds, ref, null) }
    }

    /** Runs a decision on a connection request; `not_found` means it already ended. */
    private suspend fun decideRequest(id: String, block: suspend (VaultApi) -> Unit) {
        try {
            vaultGuard { block(api()) }
        } catch (e: VaultFailure) {
            if (e.kind == FailureKind.NOT_FOUND) endRequest(id, null)
            throw e
        }
        decided("connection:$id")
    }

    private fun markApproved(id: String) = patchRequest(id) { a ->
        when (a) {
            is Approval.ConnectionRequest -> a.copy(state = RequestState.APPROVED)
            is Approval.OutgoingRequest -> a.copy(state = RequestState.APPROVED)
            else -> a
        }
    }

    // The connection becomes active with both approvals (0.10.3): the request stays, approved, until `added`.
    override suspend fun approveConnection(pendingId: String) {
        decideRequest(pendingId) { it.connectionApprove(pendingId) }
        markApproved(pendingId)
    }

    override suspend fun declineConnection(pendingId: String) {
        decideRequest(pendingId) { it.connectionDecline(pendingId) }
        endRequest(pendingId, RequestEnd.DECLINED)
    }

    override suspend fun approveOutgoing(connectionId: String) {
        decideRequest(connectionId) { it.outgoingApprove(connectionId) }
        markApproved(connectionId)
    }

    override suspend fun declineOutgoing(connectionId: String) {
        decideRequest(connectionId) { it.outgoingDecline(connectionId) }
        endRequest(connectionId, RequestEnd.DECLINED)
    }

    override suspend fun approveAuthentication(requestId: String, password: String) {
        // (0.89.0 §10.4 "Approval documents") No document hash is sent: the purpose form. A challenge that carries a
        // document is approved only over it, from the screen that showed it whole (the overload below), never here: not
        // from a notification, the feed, a list or this path: refused with `document_not_shown`. An ask this app no longer
        // holds may carry one, so it is never approved here either: it fails as the vault's own `not_found` would read
        // ("no longer waiting"), since the app holds it no more. Both before the unlock window is opened and before
        // anything is sent. The screen decides from the request it shows as well.
        val held = find("auth:$requestId") as? Approval.Authentication ?: throw notFoundAsVault()
        if (held.hasDocument) throw VaultFailure(FailureKind.OTHER, CODE_DOCUMENT_NOT_SHOWN)
        credential.openUnlockWindow(password)
        decideRun("auth:$requestId") { vaultGuard { authOps().approve(requestId, null) } }
    }

    @Suppress("ReturnCount") // no document named, none in the answer, or the checked one
    override suspend fun authenticationDocument(request: Approval.Authentication): ApprovalDocument.Check {
        // Only a challenge that names a document is asked for one: for any other the vault answers not_found, which would
        // drop a live ask.
        if (!request.hasDocument) return ApprovalDocument.Check.Refused(ApprovalDocument.Failure.HASH)
        val answer = try {
            vaultGuard { authOps().document(request.requestId) }
        } catch (e: VaultFailure) {
            // This ask named a document, so not_found means it ended (decided, expired or withdrawn), as for a decision.
            if (e.kind == FailureKind.NOT_FOUND) endedAtVault(request.key)
            throw e
        }
        // An answer without a `document` string is no document.
        val base64 = answer ?: return ApprovalDocument.Check.Refused(ApprovalDocument.Failure.ENCODING)
        return ApprovalDocument.check(base64, request.documentSha256, request.documentSize, request.context, request.requestId)
    }

    @Suppress("ReturnCount") // approved at once, approved after the fetch again, or changed
    override suspend fun approveAuthentication(
        request: Approval.Authentication,
        password: String,
        document: ApprovalDocument,
    ): DocumentApproval {
        // Only the document this request announced, checked for this very request and `context`, before anything is
        // opened or sent.
        if (!request.hasDocument || !document.isFor(request)) {
            throw VaultFailure(FailureKind.OTHER, CODE_DOCUMENT_MISMATCH)
        }
        credential.openUnlockWindow(password)
        try {
            decideRun(request.key) { vaultGuard { authOps().approve(request.requestId, document.sha256) } }
            return DocumentApproval.Approved
        } catch (e: VaultFailure) {
            if (e.code != VaultCodes.DOCUMENT_NOT_FETCHED) throw e
        }
        // The vault has no record of this device's fetch: fetch again, and approve again only the very bytes shown.
        val again = authenticationDocument(request)
        // A Shown document already matched the hash the request announced, so other bytes cannot pass here: the
        // comparison is a defence only.
        if (again !is ApprovalDocument.Check.Shown || again.document != document) return DocumentApproval.Changed(again)
        decideRun(request.key) { vaultGuard { authOps().approve(request.requestId, again.document.sha256) } }
        return DocumentApproval.Approved
    }

    /** The failure the vault's `not_found` to `connection.authenticate.approve` makes, made here with nothing sent. */
    private fun notFoundAsVault(): VaultFailure = VaultFailure(
        com.vettid.core.data.vault.VaultManager.opFailure(CODE_NOT_FOUND, TYPE_AUTH_APPROVE),
        CODE_NOT_FOUND,
        cause = com.vettid.core.vault.VaultOpException(TYPE_AUTH_APPROVE, CODE_NOT_FOUND),
    )

    override suspend fun denyAuthentication(requestId: String) = decide("auth:$requestId") { it.authenticateDeny(requestId) }

    override suspend fun decideGrant(requestId: String, approve: Boolean) {
        val req = find("grant:$requestId") as? Approval.GrantRequest
        if (approve && req?.grantable.isNullOrEmpty()) throw VaultFailure(FailureKind.NOT_SUPPORTED)
        decide("grant:$requestId") { it.grantDecide(requestId, approve, items = if (approve) req?.grantable else null) }
    }

    override suspend fun decideGrant(requestId: String, decision: GrantDecision) {
        if (decision.items.isEmpty()) throw VaultFailure(FailureKind.OTHER, "bad_request")
        val answers = kotlinx.serialization.json.buildJsonArray {
            decision.answers.filterKeys { it in decision.items }.forEach { (i, id) ->
                add(kotlinx.serialization.json.buildJsonObject {
                    put("index", JsonPrimitive(i))
                    put("item_id", JsonPrimitive(id))
                })
            }
        }
        decide("grant:$requestId") {
            it.grantDecide(
                requestId,
                true,
                items = decision.items,
                answers = answers.takeIf { a -> a.isNotEmpty() },
                uses = decision.uses,
                expiresIn = decision.expiresInSeconds?.toInt(),
            )
        }
    }

    override suspend fun approveCriticalUse(requestId: String, password: String): String? {
        val req = find("critical:$requestId") as? Approval.CriticalUse ?: throw VaultFailure(FailureKind.NOT_FOUND)
        // §10.13: the approval is offered only for a payload the member saw and that matches payload_sha256;
        // the hash sealed with the password is the one computed from that payload.
        if (!req.payloadVerified) throw VaultFailure(FailureKind.OTHER, "payload_mismatch")
        val sha = try {
            com.vettid.core.crypto.Bytes.sha256(com.vettid.core.crypto.Base64s.decodeStd(req.payload))
        } catch (e: com.vettid.core.crypto.CryptoException) {
            throw VaultFailure(FailureKind.OTHER, "payload", cause = e)
        }
        var status: String? = null
        decide("critical:$requestId") { status = it.criticalUseApprove(password, requestId, sha) }
        return status
    }

    override suspend fun loadCriticalUse(requestId: String) {
        val key = "critical:$requestId"
        // Taken before the read: an answer that lands after a lock or a hold keeps nothing (store checks them).
        val epoch = lockEpoch.get()
        val hold = holdEpoch.get()
        val body = try {
            vaultGuard { readCriticalUse(requestId) }
        } catch (e: VaultFailure) {
            if (e.kind == FailureKind.NOT_FOUND) {
                dropApproval(key)
                listedFlow.update { l -> l.filterNot { it.key == key } }
            }
            throw e
        }
        // Kept as the event would have been; the screen shows the payload only if it matches the listed hash.
        store("critical-secret-use.pending", body, readEpoch = epoch, readHold = hold)
    }

    override suspend fun denyCriticalUse(requestId: String) = decide("critical:$requestId") { it.criticalUseDeny(requestId) }

    /**
     * Includes [include] and declines [decline] in one change (§10.12 `share.decide{include, decline}`, 0.21.0: one
     * flush, nothing changed on an error); declined items are not asked again. Any refusal, `bad_request` included, is
     * thrown and nothing else is sent (the app requires the vault's current release, which takes this form).
     */
    override suspend fun decideShare(ruleId: String, include: List<String>, decline: List<String>) = decideShareWith(
        ruleId,
        include,
        decline,
        send = { inc, dec -> vaultGuard { api().shareDecide(ruleId, inc, dec) } },
    )

    /** The re-read after a `share.decide` answered `bad_request` (a test replaces it); a failure is left for the screens. */
    @Volatile
    internal var staleShareReread: suspend () -> Unit = { runCatching { refreshApprovals() } }

    internal suspend fun decideShareWith(
        ruleId: String,
        include: List<String>,
        decline: List<String>,
        /** Sends the decision: [include] and [decline] as checked here, each id once. */
        send: suspend (include: List<String>, decline: List<String>) -> JsonObject,
    ) {
        val inc = include.distinct()
        val dec = decline.distinct()
        // What is sent is checked (§10.12): 1–500 ids in all (the questions shown never ask for more,
        // ShareQuestions.capped) and none in both lists. The vault would refuse anything else, so nothing is sent.
        val both = inc.toSet().intersect(dec.toSet())
        if ((inc.size + dec.size) !in 1..ShareQuestions.DECIDE_MAX || both.isNotEmpty()) {
            throw VaultFailure(FailureKind.OTHER, "bad_request")
        }
        // The subject, before the decision takes the rule's question out of the list and the events.
        val subject = subjectOfRule(ruleId)
        var answer: JsonObject? = null
        try {
            decideRun("share:$ruleId", whole = false) { answer = send(inc, dec) }
        } catch (e: VaultFailure) {
            // §10.12: none of the items pending is `bad_request` (another device decided, or they were withdrawn and the
            // event was missed). The question stays until the list says otherwise; the lists are read again in the
            // background so a stale one clears.
            if (e.kind == FailureKind.OTHER && e.code == "bad_request") scope.launch { staleShareReread() }
            throw e
        }
        // The vault's answer says what the decision changed (it also reaches the subject's other rules); only an answer
        // without either list falls back to what was sent.
        val told = answer?.takeIf { "included" in it || "declined" in it }
        val done = if (told == null) {
            (inc + dec).toSet()
        } else {
            listOf("included", "declined").flatMap { k -> ids(told, k) }.toSet()
        }
        val read = applyShareDecided(ruleId, done, subject)
        // Sent but not named by the answer: the vault did not hold them pending. They leave this rule's question here
        // only; that is not a decision, so nothing is noted for a read on its way.
        val ignored = (inc + dec).toSet() - done
        if (ignored.isNotEmpty()) removeShareItems(ignored, { it.ruleId == ruleId })
        // The feed item is read only when nothing of the question is left (a batch may have added an item meanwhile).
        val key = "share:$ruleId"
        if (key !in read && listedFlow.value.none { it.key == key } && storedFlow.value.none { keyOf(it) == key }) decided(key)
    }

    override suspend fun declineDeviceRequest(key: String) {
        val req = find(key) as? Approval.DeviceRequest ?: throw VaultFailure(FailureKind.NOT_FOUND)
        // A pairing is rejected with rejectPairingRequest, never with a session deny.
        if (req.isPairing) throw VaultFailure(FailureKind.NOT_SUPPORTED)
        deviceDecide(key) { ops ->
            if (req.isHeld) ops.approvalDecide(req.id, false) else ops.sessionDeny(req.id)
        }
    }

    /**
     * A decision on a device request: only `not_found` (VAULT-MESSAGING 0.83.0 §10.3: an ended request) means it is no longer
     * waiting, and [decideRun] takes it out of the list; any other failure keeps the entry and is thrown.
     */
    private suspend fun deviceDecide(key: String, block: suspend (DeviceDecisionOps) -> Unit) {
        decideRun(key) { vaultGuard { block(deviceOps()) } }
    }

    /**
     * Rejects a pairing this phone can no longer check (owner decision 2026-11-03): `device.pair.reject` with the entry's
     * `ref` (the request's `pending_id`, VAULT-MESSAGING 0.83.0) in place of `pairing_id`. A key that matches no entry (so no ref)
     * sends nothing;
     * only `not_found` drops the entry as already gone, any other failure keeps it. Nothing is ever approved here.
     */
    override suspend fun rejectPairingRequest(key: String) {
        val req = find(key) as? Approval.DeviceRequest ?: throw VaultFailure(FailureKind.NOT_FOUND)
        if (!req.isPairing) throw VaultFailure(FailureKind.NOT_SUPPORTED)
        deviceDecide(key) { ops -> ops.pairReject(req.id) }
    }

    override suspend fun approveDeviceRequest(key: String, seconds: Int?): DeviceDecision {
        val req = find(key) as? Approval.DeviceRequest ?: throw VaultFailure(FailureKind.NOT_FOUND)
        if (req.isPairing || approvalRefused(req)) throw VaultFailure(FailureKind.NOT_SUPPORTED)
        var decision = DeviceDecision()
        deviceDecide(key) { ops ->
            decision = if (req.isSession) {
                DeviceDecision(expiresAt = ApprovalParser.instant(ops.sessionApprove(req.id, seconds)))
            } else {
                DeviceDecision(result = ops.approvalDecide(req.id, true))
            }
        }
        return decision
    }

    override suspend fun dropDeviceRequests(deviceId: String) {
        closeFeedDevice(deviceId, now())
        val keys = feedFlow.value.filter { it.deviceId == deviceId }.mapNotNull { i -> i.ref?.let { "device:${i.kind}:$it" } }
        feedClosedFlow.update { c -> c.copy(keys = c.keys + keys) }
        edit { l -> l.copy(events = l.events.filterNot { (parsed(it) as? Approval.DeviceRequest)?.deviceId == deviceId }) }
        listedFlow.update { l -> l.filterNot { it is Approval.DeviceRequest && it.deviceId == deviceId } }
    }

    private fun summaries(
        cs: List<ConnectionInfo>,
        ms: Map<String, List<MessageInfo>>,
        loaded: Set<String>,
    ): List<ConversationSummary> =
        cs.filter { it.state == ConnectionState.ACTIVE || ms[it.id].orEmpty().isNotEmpty() }
            .map { c ->
                val list = ms[c.id].orEmpty()
                ConversationSummary(c, list.lastOrNull(), list.count { !it.outgoing && !it.read }, loaded = c.id in loaded)
            }
            .sortedByDescending { it.last?.sentAt ?: it.connection.createdAt ?: Instant.EPOCH }

    // Last in the class: every property above is set before this runs (InitOrderSourceTest).
    init {
        runCatching { obsoleteStore?.clear() }
        deleteLeftoverPending()
    }

    init {
        // A request that leaves the list takes its outcome with it: it does not come back if the request is listed again.
        scope.launch {
            approvals.collect { list ->
                val keys = list.mapTo(HashSet()) { it.key }
                answeredFlow.update { m -> if (m.keys.all { it in keys }) m else m.filterKeys { it in keys } }
            }
        }
    }

    companion object {
        /** The merged `pending.list` reads whose lists are kept for [firstListedSince]. */
        private const val MERGED_KEPT = 8

        /** Failures every thread would meet: a reload stops sending `message.list` after one of these. */
        private val ALL_THREADS = setOf(
            FailureKind.OWNER_CHECK_REQUIRED,
            FailureKind.NETWORK,
            FailureKind.UNAUTHORIZED,
            FailureKind.SERVICE_PAUSED,
        )

        /** Messages asked for per `message.list` page; the vault also stops at 131,072 bytes (§10.5.2). */
        private const val PAGE = 100

        /** A conversation's delete whose `through` is gone reads the list again, once. */
        private const val DELETE_TRIES = 2

        /** Feed kinds whose `ref` is a `message_id` of the conversation (§10.9). */
        private val ABOUT_A_MESSAGE = setOf(
            com.vettid.core.data.feed.FeedAsks.MESSAGE_RECEIVED, "message.attachment_failed", "message.attachment_refused",
        )

        /** `connection.event` `event`s of a new epoch (§10.4): a `stale` connection is active again (0.88.7). */
        private const val EVENT_REKEYED = "rekeyed"
        private const val EVENT_STALE = "stale"
        private const val EVENT_RECONNECTED = "reconnected"

        /** `pending.list` entries asked for per page (§10.4.2: 1-100); the read stops at this many pages. */
        private const val PENDING_PAGE = 100
        private const val MAX_PENDING_PAGES = 1_000
        private const val PENDING_RETRY_MS = 5_000L

        /** At most this many share decisions and batches are remembered for reads on their way. */
        private const val MAX_LOG = 64
        private const val MAX_NOT_FOUND = 100
        private const val MAX_WITHDRAWN = 256
        private const val CODE_TOO_LARGE = "response_too_large"

        /** The app's own refusal of a document that is not the one its request announced (never sent to the vault). */
        const val CODE_DOCUMENT_MISMATCH = "document_mismatch"
        private const val TYPE_AUTH_APPROVE = "connection.authenticate.approve"
        private const val CODE_NOT_FOUND = "not_found"

        /**
         * The app's own refusal to approve a challenge that carries a document (or one it no longer holds) without its
         * document (never sent to the vault).
         */
        const val CODE_DOCUMENT_NOT_SHOWN = "document_not_shown"
        private val AUTH_WAIT: Duration = Duration.ofMinutes(10)

        /** Longer than any request lives (§6.4: an approved incoming one, 16 days). */
        private val NAME_RETENTION: Duration = Duration.ofDays(17)
        private val json = Json { ignoreUnknownKeys = true }
    }
}

/**
 * The vault calls behind approving a member-authentication challenge (VAULT-MESSAGING §10.4) and, for one that carries a
 * document, fetching it (0.89.0 "Approval documents").
 */
interface AuthDecisionOps {
    /** `connection.authenticate.approve{request_id, document_sha256?}`: [documentSha256] only over a fetched document. */
    suspend fun approve(requestId: String, documentSha256: String?)

    /** `connection.authenticate.document{request_id}`: the `document` string of the answer, or null if it has none. */
    suspend fun document(requestId: String): String?
}

internal class VaultAuthDecisions(private val api: VaultApi) : AuthDecisionOps {
    override suspend fun approve(requestId: String, documentSha256: String?) = api.authenticateApprove(requestId, documentSha256)

    override suspend fun document(requestId: String): String? = api.authenticateDocument(requestId)
}

/** The vault calls behind a decision on a device request (VAULT-MESSAGING §10.3): `device.session.approve`, `.deny`, `approval.decide`. */
interface DeviceDecisionOps {
    /** `device.session.approve{request_id, seconds}`: the answer's `expires_at` (RFC 3339), or null if it has none. */
    suspend fun sessionApprove(requestId: String, seconds: Int?): String?

    suspend fun sessionDeny(requestId: String)

    /** `device.pair.reject{pairing_id}` with a pairing's `pending_id` (VAULT-MESSAGING 0.83.0). */
    suspend fun pairReject(pendingId: String)

    /** `approval.decide{approval_id, approve}`: the answer's `result`. */
    suspend fun approvalDecide(approvalId: String, approve: Boolean): String?
}

internal class VaultDeviceDecisions(private val api: VaultApi) : DeviceDecisionOps {
    override suspend fun sessionApprove(requestId: String, seconds: Int?): String? =
        VaultJson.str(api.sessionApprove(requestId, seconds), "expires_at")

    override suspend fun sessionDeny(requestId: String) = api.sessionDeny(requestId)

    override suspend fun pairReject(pendingId: String) = api.devicePairReject(pendingId)

    override suspend fun approvalDecide(approvalId: String, approve: Boolean): String? = api.approvalDecide(approvalId, approve)
}

/** What the request list keeps of `peer_kind` and `ik` whichever answer or event arrives first (VAULT-MESSAGING 0.69.0 §6.4). */
internal object RequestKinds {
    /** The accept's [waiting] request joins [list]; one the outgoing event already put there is kept and learns the kind. */
    fun withAccepted(list: List<Approval>, waiting: Approval.OutgoingRequest): List<Approval> =
        if (list.any { it is Approval.OutgoingRequest && it.connectionId == waiting.connectionId }) {
            list.map {
                val same = it is Approval.OutgoingRequest && it.connectionId == waiting.connectionId
                if (same) (it as Approval.OutgoingRequest).copy(service = it.service || waiting.service) else it
            }
        } else {
            list + waiting
        }

    /**
     * A request list read replaces [old] with [read]. For an outgoing request already known: a service stays one when its entry lacks
     * the marker, and the peer's fingerprint follows [fingerprint] (a valid `ik` replaces it, an invalid one clears it, none keeps it).
     */
    fun keepServices(old: List<Approval>, read: List<Approval>): List<Approval> {
        val known = old.filterIsInstance<Approval.OutgoingRequest>().associateBy { it.connectionId }
        return read.map {
            val before = (it as? Approval.OutgoingRequest)?.let { o -> known[o.connectionId] }
            if (it is Approval.OutgoingRequest && before != null) {
                it.copy(service = it.service || before.service, peerFingerprint = fingerprint(before.peerFingerprint, it))
            } else {
                it
            }
        }
    }

    /** The fingerprint a request [now] shows: its own `ik`'s; none when that `ik` is invalid; the [earlier] one when it sent no `ik`. */
    fun fingerprint(earlier: String?, now: Approval.OutgoingRequest): String? =
        if (now.peerIkInvalid) null else now.peerFingerprint ?: earlier
}

/** `connection.list` and `authenticate.list` as the vault answered them; a failed state read is kept for the caller to throw. */
private suspend fun readConnectionsFrom(a: VaultApi): SocialManager.ConnectionRead {
    val connections = a.connectionList().filter { it.kind == "connection" }.map(ApprovalParser::connection)
    return try {
        val states = (a.authenticateList()["states"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.let(ApprovalParser::authState) }
        SocialManager.ConnectionRead(connections, states)
    } catch (_: com.vettid.core.vault.VaultOpException) {
        SocialManager.ConnectionRead(connections, null)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        SocialManager.ConnectionRead(connections, null, e)
    }
}
