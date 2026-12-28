package com.vettid.feature.messages

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.calls.CallAccess
import com.vettid.core.data.calls.CallAvailability
import com.vettid.core.data.calls.CallHistory
import com.vettid.core.data.calls.CallHistoryEntry
import com.vettid.core.data.calls.NoCallAccess
import android.graphics.Bitmap
import com.vettid.core.data.presence.NoPresence
import com.vettid.core.data.presence.PresenceReading
import com.vettid.core.data.presence.PresenceRepository
import com.vettid.core.data.presence.queryOncePolicyRead
import com.vettid.core.data.social.AttachmentManager
import com.vettid.core.data.social.AttachmentsRepository
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.PendingPhoto
import com.vettid.core.media.PhotoException
import com.vettid.core.media.PreparedPhoto
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.data.social.ConnectionsRepository
import com.vettid.core.data.social.ConversationSummary
import com.vettid.core.data.social.MessageInfo
import com.vettid.core.data.social.MessagesRepository
import com.vettid.core.data.social.SeenConversation
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.OwnerCheckRepository
import com.vettid.core.data.vault.VaultCodes
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.checkCleared
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Immutable UI state of the Messages screen. */
data class MessagesUiState(
    val loading: Boolean = true,
    val conversations: List<ConversationSummary> = emptyList(),
    val unreadOnly: Boolean = false,
    /** True when the member has no active connection at all (the empty state then suggests an invite). */
    val noConnections: Boolean = true,
    val error: FailureKind? = null,
    /** (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names with [error], or null. */
    val errorCode: String? = null,
    /** The top bar's search (owner request 2026-10-08): connection names and the latest message, on this phone. */
    val query: String = "",
    /** Whether there is any conversation at all (the search is offered then). */
    val searchable: Boolean = false,
)

/** Whether [c] matches [query]: the connection's title or display name, or its latest message's text, ignoring case. */
internal fun ConversationSummary.matches(query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    return listOfNotNull(connection.displayName, connection.name, last?.text)
        .any { AccountNames.cleaned(it).orEmpty().contains(q, ignoreCase = true) }
}

/** Messages (ANDROID-PLAN §4, Proton's inbox): conversations by connection, the Unread chip. */
@HiltViewModel
class MessagesViewModel @Inject constructor(
    private val repo: MessagesRepository,
    private val ownerCheck: OwnerCheckRepository,
) : ViewModel() {
    private val local = MutableStateFlow(MessagesUiState())

    val uiState: StateFlow<MessagesUiState> = combine(
        local,
        repo.conversations,
        repo.reloadFailure,
        repo.reloading,
    ) { s, everything, reload, running ->
        // ANDROID-PLAN 0.1.90: a service is never listed here and has no conversation (it can't message the member).
        val all = everything.filterNot { it.connection.service }
        s.copy(
            conversations = (if (s.unreadOnly) all.filter { it.unread > 0 } else all).filter { it.matches(s.query) },
            noConnections = all.none { it.connection.state == ConnectionState.ACTIVE },
            searchable = all.isNotEmpty(),
            // The one list-load failure (this screen's refresh, the quiet reload after an unlock, a new connection's load),
            // set by the repository and cleared by its next good load. Shown only while a row is still not loaded.
            // The one list-load failure (this screen's refresh, the quiet reload after an unlock, a new connection's load),
            // set by the repository and cleared by its next good load; the held one shows as the held notice.
            error = reload?.kind,
            loading = s.loading || running,
            errorCode = reload?.shownCode,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, MessagesUiState())

    init {
        refresh()
        // The daily check passed (or the hold ended): a list refused because it was due reads again by itself.
        viewModelScope.launch {
            ownerCheck.checkCleared().collect {
                if (uiState.value.error == FailureKind.OWNER_CHECK_REQUIRED) refresh()
            }
        }
    }

    fun refresh() {
        local.update { it.copy(loading = true) }
        viewModelScope.launch {
            try {
                repo.refreshConversations()
            } catch (_: VaultFailure) {
                // Noted by the repository in reloadFailure, which is what the screen shows.
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
                // Not a crash in viewModelScope: the repository noted it (as FailureKind.OTHER) in reloadFailure.
            } finally {
                local.update { it.copy(loading = false) }
            }
        }
    }

    fun setUnreadOnly(on: Boolean) = local.update { it.copy(unreadOnly = on) }

    fun setQuery(q: String) = local.update { it.copy(query = q) }

}

/** Immutable UI state of a conversation. */
data class ConversationUiState(
    val connectionId: String,
    val connection: ConnectionInfo? = null,
    val messages: List<MessageInfo> = emptyList(),
    val loading: Boolean = true,
    val draft: String = "",
    val sending: Boolean = false,
    val tooLong: Boolean = false,
    /** The message the member long-pressed: delete is confirmed first. */
    val deleting: MessageInfo? = null,
    /** "Delete this conversation?" is open: what the member had seen when it opened, all that may go. */
    val deletingAll: SeenConversation? = null,
    /** The conversation is being deleted: not asked for again meanwhile. */
    val deleteRunning: Boolean = false,
    /** The conversation is loaded, and one of its messages was displayed: only then could anything be deleted. */
    val deletable: Boolean = false,
    /** A message the member has to see before the conversation can be deleted: the chat scrolls to it, once. */
    val lookAt: String? = null,
    val error: FailureKind? = null,
    /** Whether calls can be made now ([CallAccess]: this build has them and the vault is open); the button follows it. */
    val call: CallAvailability = CallAvailability.NOT_IN_BUILD,
    /** (C4, GC #21845 item 4) This phone can make video calls (a usable camera): the video call button shows only then. */
    val videoCalls: Boolean = false,
    /** The calls with this connection, as the vault's history has them. */
    val calls: List<CallHistoryEntry> = emptyList(),
    /** (GC #7718) Some of the vault's calls with this connection did not read: "Some calls couldn't be shown.". */
    val callsNotShown: Boolean = false,
    /**
     * (Owner-approved 2026-11-15) The last read of the calls failed after an earlier one worked: the lines shown are kept
     * and "Calls may be out of date. VettID couldn't check them just now." says so, until the next read works.
     */
    val callsStale: Boolean = false,
    /** (C2) Calls with this connection are off: the button is disabled, with where to turn them on under it. */
    val callsOff: Boolean = false,
    /** (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names with [error], or null. */
    val errorCode: String? = null,
    /** Older messages remain in the vault (VAULT-MESSAGING 0.32.0 §10.5.2): scrolling to the top loads them. */
    val olderAvailable: Boolean = false,
    /** An older page is being read. */
    val loadingOlder: Boolean = false,
    /** The app's own camera screen is open (ANDROID-PLAN 0.1.39 "Take a photo"). */
    val capturing: Boolean = false,
    /** The vault answered `forbidden` to a message here (ANDROID-PLAN 0.1.90): the composer is gone for good. */
    val serviceRefused: Boolean = false,
    /** Photos picked or taken, prepared in memory, waiting for Send or Cancel. */
    val photoDraft: PhotoDraft? = null,
    /**
     * Changes at every clear of the attachment memory (the bubbles drop their decoded thumbnails) and when the vault opens
     * again after a thumbnail was refused while it was closed (the bubbles ask again).
     */
    val photoGeneration: Long = 0,
    /**
     * What presence knows of this person (ANDROID-PLAN §4 "Presence"): the line under the title. Null for a service, for a
     * connection that is not active, and until the member's policy is read.
     */
    val presence: PresenceReading? = null,
) {
    val canSend: Boolean
        get() = connection?.state == ConnectionState.ACTIVE && draft.isNotBlank() && !sending && !tooLong && !noComposer

    /** No composer: the connection is a service, or the vault said `forbidden` to a message here (ANDROID-PLAN 0.1.90). */
    val noComposer: Boolean get() = serviceRefused || connection?.service == true
    val active: Boolean get() = connection?.state == ConnectionState.ACTIVE

    /** The menu with "Delete conversation": only while there is something to delete that the member has seen. */
    val canDeleteAll: Boolean get() = deletable && !deleteRunning

    /** Messages without a receipt show "Not confirmed", not "Sent" ([ConnectionInfo.unconfirmedSends]). */
    val unconfirmedSends: Boolean get() = connection?.unconfirmedSends == true

    /** At least one message is displayed as "Not confirmed": the condition of both lines (VAULT-MESSAGING 0.100.30 §10.4). */
    private val showsNotConfirmed: Boolean get() = unconfirmedSends && messages.any { it.awaitsReceipt }

    /** The connection is `stale`: its line in place of the composer. Without such a message, an inactive connection's text. */
    val outOfReachLine: Boolean get() = connection?.state == ConnectionState.STALE && showsNotConfirmed

    /** The vault holds messages to a connection that works otherwise: the line above the composer (§3.4.2 RK14). */
    val relayHeldLine: Boolean get() = active && connection?.relayHeld == true && showsNotConfirmed

    /** A call button is shown: the connection is active and the vault is open (every vault the app opens has calls). */
    val callShown: Boolean
        get() = active && !noComposer && (call == CallAvailability.READY || call == CallAvailability.IN_CALL)

    /** Disabled while a call is going on, and while calls with this connection are off (owner decision 2026-11-12). */
    val callEnabled: Boolean get() = call != CallAvailability.IN_CALL && !callsOff
}

/** After a call ended its history is read once more, this much later (the vault takes the hang-up in a moment). */
private const val HISTORY_AGAIN_MS = 2_000L

/**
 * A conversation (ANDROID-PLAN §4): the messages with one connection, oldest
 * first; incoming messages are marked read while it can be seen (the vault sends
 * read receipts, §10.5); send, and delete a message on this vault only.
 */

@HiltViewModel
@Suppress("TooManyFunctions") // the conversation's and its photos' actions
class ConversationViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val messages: MessagesRepository,
    private val connections: ConnectionsRepository,
    private val attachments: AttachmentsRepository,
    private val calls: CallAccess = NoCallAccess,
    private val presence: PresenceRepository = NoPresence,
) : ViewModel() {
    private val connectionId: String = checkNotNull(savedState[ConversationRoute.ARG]) { "no connection" }
    private val local = MutableStateFlow(ConversationUiState(connectionId))

    /** The rows the chat has displayed since it opened, by key: what comes after the last message of them was never seen. */
    private val displayed = MutableStateFlow<Set<String>>(emptySet())

    private val deletable = combine(messages.messages(connectionId), displayed, messages.loaded(connectionId)) { ms, keys, loaded ->
        loaded && ms.any { it.messageId in keys }
    }.distinctUntilChanged()

    val uiState: StateFlow<ConversationUiState> =
        combine(
            local,
            messages.messages(connectionId),
            connections.connections,
            messages.olderAvailable(connectionId),
            deletable,
        ) { s, ms, cs, older, canDelete ->
            s.copy(
                messages = ms,
                connection = cs.firstOrNull { it.id == connectionId } ?: s.connection,
                olderAvailable = older,
                deletable = canDelete,
            )
        }.combine(calls.availability) { s, call -> s.copy(call = call, videoCalls = calls.videoCalls) }
            .combine(calls.permissions) { s, p ->
                val off = !p.of(connectionId).allowed
                s.copy(callsOff = off)
            }
            .combine(presence.policy) { s, p -> s to (p != null) }
            .combine(presence.readings) { (s, on), r ->
                // Not asked yet is "Checking…"; a closed vault (owner check) shows no line.
                val reading = r[connectionId] ?: PresenceReading.Checking
                s.copy(presence = reading.takeIf { on && s.connection?.askable == true && it != PresenceReading.Closed })
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ConversationUiState(connectionId))

    // Every field the `init` coroutines read is declared above `init`: `viewModelScope` runs on `Main.immediate`, so a
    // coroutine can run inside the constructor, before a field declared below `init` is set (a cached connection made
    // the presence query read a null [shown]).

    /** The screen is at least STARTED or stopped ([setVisible]): presence is asked only while it is shown. */
    private val shown = MutableStateFlow(true)

    /** Whether the chat can be seen ([setSeeable]): an incoming message is marked read only then. */
    private val seeable = MutableStateFlow(false)

    /** The upload being sent, kept for Retry (the same request) or Cancel (a discard). */
    private var pendingPhoto: PendingPhoto? = null

    /** The pass that reads and prepares picked pictures, the send loop, and whether the member cancelled. */
    private var photoJob: Job? = null

    @Volatile
    private var photosCancelled = false

    /** A read of the calls worked since the vault was last known to be open with calls. */
    private var callsRead = false

    /**
     * One read of the calls: a good one replaces the lines and clears the note; a failed one keeps the lines shown (it is
     * not an empty history) and, when it kept call lines from a read that worked, says they may be out of date. With no
     * call line kept (none read yet, or a history read empty), nothing.
     */
    private fun takeCalls(h: CallHistory) {
        if (h.failed) {
            if (callsRead) local.update { if (it.calls.isNotEmpty()) it.copy(callsStale = true) else it }
            return
        }
        callsRead = true
        local.update { it.copy(calls = h.entries, callsNotShown = h.someNotShown, callsStale = false) }
    }

    init {
        viewModelScope.launch {
            // The calls of this conversation: read when the vault is open, and again after each call
            // (the availability goes from "in a call" back to "ready").
            calls.availability.collectLatest { a ->
                if (a == CallAvailability.READY) {
                    // Read at the moment a call ends, the vault may not have taken its `call.end` yet: the call
                    // would stay "in a call" in the list. Once more, a moment later (collectLatest: not if the
                    // availability changed meanwhile).
                    takeCalls(calls.history(connectionId))
                    delay(HISTORY_AGAIN_MS)
                    takeCalls(calls.history(connectionId))
                } else if (a != CallAvailability.IN_CALL) {
                    // Not open (locked, the release check, not in the build): nothing of the
                    // vault's history is kept in memory (the rule of #164/#167). During a call the list stays.
                    callsRead = false
                    local.update { it.copy(calls = emptyList(), callsNotShown = false, callsStale = false) }
                }
            }
        }
        viewModelScope.launch {
            try {
                if (connections.connections.value.none { it.id == connectionId }) {
                    val c = connections.connection(connectionId)
                    local.update { it.copy(connection = c) }
                }
                messages.load(connectionId)
                local.update { it.copy(loading = false) }
            } catch (e: VaultFailure) {
                local.update { it.copy(loading = false, error = e.kind, errorCode = e.shownCode) }
            }
        }
        viewModelScope.launch {
            // A lock, the hold or due state, a wipe or an unlink (ANDROID-PLAN 0.1.39 "Memory only"): the draft, the
            // pending upload and the thumbnails shown go, and the bubbles read their thumbnails again.
            attachments.cleared.drop(1).collect {
                dropPhotos(discard = false)
                local.update { it.copy(photoGeneration = it.photoGeneration + 1) }
            }
        }
        viewModelScope.launch {
            // The vault opened again after a thumbnail was refused while it was closed (the owner check passed under its
            // cover, the release gate lifted): the bubbles that show a placeholder ask again.
            attachments.reopened.drop(1).collect {
                local.update { it.copy(photoGeneration = it.photoGeneration + 1) }
            }
        }
        viewModelScope.launch {
            // Presence is asked when the conversation opens, and only then (ANDROID-PLAN §4 "Presence"): never from a list.
            val c = uiState.map { it.connection }.filterNotNull().first()
            if (c.askable) presence.queryOncePolicyRead(connectionId, shown)
        }
        viewModelScope.launch {
            // Read while the chat can be seen: every incoming message is marked read (best effort), which tells its sender.
            // What comes while it can't be seen (the app in the background or locked, a call, another screen) waits for that.
            combine(messages.messages(connectionId), seeable) { ms, seen -> seen && ms.any { !it.outgoing && !it.read } }.collect { due ->
                // [due] can be from before a slow mark: whether the chat can be seen is asked again now.
                if (due && seeable.value) {
                    try {
                        messages.markRead(connectionId)
                    } catch (_: VaultFailure) {
                        // the next arrival or the next visit tries again
                    }
                }
            }
        }
    }

    /** The screen is at least STARTED ([shown]) or stopped: presence is asked only while it is shown. */
    fun setVisible(visible: Boolean) {
        shown.value = visible
    }

    /** The chat can be seen: on the screen, the app in the foreground, nothing over it (the screen tells). */
    fun setSeeable(on: Boolean) {
        seeable.value = on
    }

    /** Presence is asked of a person who is connected, never of a service (a service is not a person). */
    private val ConnectionInfo.askable: Boolean get() = state == ConnectionState.ACTIVE && !service

    fun setDraft(v: String) = local.update {
        it.copy(draft = v, tooLong = v.toByteArray(Charsets.UTF_8).size > MessagesRepository.MAX_TEXT_BYTES)
    }

    fun send() {
        // The draft from the local state (the combined state may not have caught up yet).
        val s = local.value.copy(connection = uiState.value.connection ?: local.value.connection)
        if (!s.canSend) return
        val text = s.draft.trim()
        local.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            try {
                messages.send(connectionId, text)
                local.update { it.copy(sending = false, draft = "") }
            } catch (e: VaultFailure) {
                if (e.code == VaultCodes.FORBIDDEN && serviceAfterForbidden()) {
                    // ANDROID-PLAN 0.1.90: `forbidden` to a message of a service. Said once; the composer goes.
                    local.update { it.copy(sending = false, draft = "", error = FailureKind.SERVICE_FORBIDDEN, serviceRefused = true) }
                    return@launch
                }
                // The draft stays so that the member can retry.
                local.update { it.copy(sending = false, error = e.kind, errorCode = e.shownCode) }
            }
        }
    }

    /**
     * Reads the connections again after a `forbidden`, so that the vault's `peer_kind` arrives and the removal holds after the member
     * leaves the screen, and says whether this connection is a service (known before, or by the read). `forbidden` can also come from
     * a recovering app (VAULT-MESSAGING 0.51.2), where conversations aren't reachable and the read may fail: for a person it is
     * the generic failure, as before, with the draft kept.
     */
    private suspend fun serviceAfterForbidden(): Boolean {
        runCatching { connections.refresh() }
        val known = uiState.value.connection?.service == true
        return known || connections.connections.value.firstOrNull { it.id == connectionId }?.service == true
    }

    /**
     * The member scrolled to the top: the next older page (§10.5.2), one at a time. `response_too_large` (§8.1) and
     * every other failure are shown; the list keeps what it has, and the next scroll to the top tries again.
     */
    fun loadOlder() {
        if (local.value.loadingOlder || !uiState.value.olderAvailable) return
        local.update { it.copy(loadingOlder = true) }
        viewModelScope.launch {
            try {
                messages.loadOlder(connectionId)
                local.update { it.copy(loadingOlder = false) }
            } catch (e: VaultFailure) {
                local.update { it.copy(loadingOlder = false, error = e.kind, errorCode = e.shownCode) }
            }
        }
    }

    fun askDelete(m: MessageInfo?) = local.update { it.copy(deleting = m) }

    fun confirmDelete() {
        val m = local.value.deleting ?: return
        local.update { it.copy(deleting = null) }
        viewModelScope.launch {
            try {
                messages.delete(connectionId, m.messageId)
            } catch (e: VaultFailure) {
                local.update { it.copy(error = e.kind, errorCode = e.shownCode) }
            }
        }
    }

    /** The chat displays the rows [keys] now (a message's key is its id; calls and day lines have others). */
    fun onDisplayed(keys: Collection<String>) {
        displayed.update { it + keys }
        messages.displayed(connectionId, keys)
    }

    /**
     * "Delete conversation": what the member has seen up to now is fixed here, before they decide. When a message came in
     * above what they saw, there is no question yet: the chat says that it changed and goes to that message.
     */
    fun askDeleteAll() {
        if (!uiState.value.canDeleteAll) return
        val seen = messages.seen(connectionId, displayed.value) ?: return
        if (seen.notShown != null) {
            local.update { it.copy(error = FailureKind.CONFLICT, errorCode = null, lookAt = seen.notShown) }
        } else {
            local.update { it.copy(deletingAll = seen) }
        }
    }

    /** The chat has scrolled to [ConversationUiState.lookAt]. */
    fun onLookedAt(id: String) = local.update { if (it.lookAt == id) it.copy(lookAt = null) else it }

    fun cancelDeleteAll() = local.update { it.copy(deletingAll = null) }

    fun confirmDeleteAll() {
        val seen = local.value.deletingAll ?: return
        local.update { it.copy(deletingAll = null, deleteRunning = true, error = null) }
        viewModelScope.launch {
            try {
                messages.deleteConversation(seen)
                local.update { it.copy(deleteRunning = false) }
            } catch (e: VaultFailure) {
                val look = if (e.kind == FailureKind.CONFLICT) messages.seen(connectionId, displayed.value)?.notShown else null
                local.update { it.copy(deleteRunning = false, error = e.kind, errorCode = e.shownCode, lookAt = look) }
            }
        }
    }

    fun dismissError() = local.update { it.copy(error = null) }

    /** The call button. The call screen follows from the call's state; here only the tap. */
    fun call() {
        val s = uiState.value
        if (s.callShown && s.callEnabled) calls.call(connectionId)
    }

    /** (C4) The video call button, on the same terms as the call button. */
    fun callVideo() {
        val s = uiState.value
        if (s.callShown && s.callEnabled && s.videoCalls) calls.callVideo(connectionId)
    }

    // --- photos (ANDROID-PLAN 0.1.39) ---
    // Every vault the app talks to has photos (Rule 3), so the composer always offers the button. While the vault is
    // closed (not open, the owner check due or held, the release gate checking or pausing) the shell covers the screen,
    // and nothing is taken in or sent from here: [AttachmentsRepository.closed] is asked at each entry.

    fun startCapture() {
        if (attachments.closed()) return
        local.update { it.copy(capturing = true) }
    }

    fun stopCapture() = local.update { it.copy(capturing = false) }

    /**
     * Pictures the Photo Picker handed over, read into memory and prepared one at a time (bounds, orientation, JPEG,
     * thumbnail): only one source and one prepared photo are being worked on at once. [sources] read one each; a
     * pick that cannot be read or prepared is counted and said.
     */
    fun onPicked(sources: List<suspend () -> ByteArray?>) {
        // Nothing is read while closed. A clear after this check cancels [photoJob] and wipes what it prepared (dropPhotos).
        if (sources.isEmpty() || attachments.closed()) return
        photosCancelled = false
        local.update { it.copy(photoDraft = PhotoDraft(preparing = true)) }
        photoJob = viewModelScope.launch {
            val ready = mutableListOf<PreparedPhoto>()
            var problem: PhotoProblem? = null
            var failed = 0
            try {
                for (read in sources.take(PhotoDraft.MAX_PHOTOS)) {
                    if (photosCancelled) break
                    val src = try {
                        read()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    val failure = prepareOne(src, ready)
                    if (failure != null) {
                        failed++
                        problem = failure
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Cancelled (Cancel, a clear, the screen gone): nothing prepared is kept.
                ready.forEach { it.wipe() }
                throw e
            }
            if (photosCancelled) {
                ready.forEach { it.wipe() }
                return@launch
            }
            val shownFailures = if (ready.isEmpty()) 0 else failed
            local.update { it.copy(photoDraft = PhotoDraft(photos = ready, problem = problem, failedPicks = shownFailures)) }
        }
    }

    /** Prepares one picked picture into [ready] and zeroes its source; the problem when it cannot be used. */
    private suspend fun prepareOne(src: ByteArray?, ready: MutableList<PreparedPhoto>): PhotoProblem? {
        if (src == null || src.isEmpty()) return PhotoProblem.UNREADABLE
        return try {
            ready += attachments.prepare(src)
            null
        } catch (e: PhotoException) {
            PhotoProblem.of(e.failure)
        } finally {
            src.fill(0)
        }
    }

    /** A shot from the app's camera, upright, in memory (no file); recycled here once prepared. */
    fun onShot(shot: Bitmap) {
        // The generation before the open check: a clear right after it voids what is prepared.
        val generation = attachments.cleared.value
        if (attachments.closed()) {
            shot.recycle()
            local.update { it.copy(capturing = false) }
            return
        }
        photosCancelled = false
        local.update { it.copy(capturing = false, photoDraft = PhotoDraft(preparing = true)) }
        // [photoJob], so that Cancel and a clear (dropPhotos) stop it; one cancelled while preparing gets nothing back.
        photoJob = viewModelScope.launch {
            val draft = try {
                PhotoDraft(photos = listOf(attachments.prepare(shot)))
            } catch (e: PhotoException) {
                PhotoDraft(problem = PhotoProblem.of(e.failure))
            } finally {
                shot.recycle()
            }
            if (photosCancelled || attachments.cleared.value != generation) {
                // Cancelled, or a clear while it was prepared: nothing of it is kept.
                draft.photos.forEach { it.wipe() }
                local.update { it.copy(photoDraft = null) }
                return@launch
            }
            local.update { it.copy(photoDraft = draft) }
        }
    }

    fun setPhotoCaption(v: String) = local.update { s ->
        s.copy(photoDraft = s.photoDraft?.copy(caption = v, problem = null))
    }

    /**
     * Sends the draft's photos one after another, each as its own message, the caption with the first; the next
     * upload starts after the previous message's answer. A lost answer stops with Retry offered (the same request,
     * no new upload); a full mailbox or vault says so; any other refusal ends that photo. Cancel is offered only
     * between requests ([PhotoDraft.inFlight]); a cancel stops the loop before the next photo is begun.
     */
    @Suppress("CyclomaticComplexMethod")
    fun sendPhotos() {
        val draft = local.value.photoDraft ?: return
        if (draft.sending || draft.preparing || draft.photos.isEmpty()) return
        photosCancelled = false
        local.update { it.copy(photoDraft = draft.copy(sending = true, problem = null)) }
        photoJob = viewModelScope.launch {
            var d = draft
            while (d.photos.isNotEmpty()) {
                if (photosCancelled) return@launch
                // The mark before the open check, carried into begin: a clear after the check ends the photo unsent.
                val mark = attachments.cleared.value
                if (attachments.closed()) {
                    // Closed (before the first photo or between two): nothing more is begun; the draft waits for Send.
                    local.update { it.copy(photoDraft = d.copy(sending = false, inFlight = false)) }
                    return@launch
                }
                val p = pendingPhoto ?: attachments.begin(connectionId, if (d.sent == 0) d.caption.trim() else "", d.photos.first(), mark)
                pendingPhoto = p
                local.update { s -> s.copy(photoDraft = s.photoDraft?.copy(inFlight = true)) }
                try {
                    attachments.send(p)
                    pendingPhoto = null
                    d = d.copy(photos = d.photos.drop(1), sent = d.sent + 1)
                    if (photosCancelled) return@launch
                    local.update { it.copy(photoDraft = d.copy(sending = true, inFlight = false)) }
                } catch (e: VaultFailure) {
                    if (photosCancelled) return@launch
                    if (e.code == VaultCodes.FORBIDDEN && serviceAfterForbidden()) {
                        // ANDROID-PLAN 0.1.90: as a refused message of a service: the photos go, the composer goes.
                        pendingPhoto?.let { runCatching { attachments.abandon(it) } }
                        pendingPhoto = null
                        d.photos.forEach { it.wipe() }
                        local.update { it.copy(photoDraft = null, error = FailureKind.SERVICE_FORBIDDEN, serviceRefused = true) }
                        return@launch
                    }
                    val retry = AttachmentManager.retryable(e)
                    val problem = when {
                        e.code == AttachmentManager.CODE_QUOTA -> PhotoProblem.MAILBOX_FULL
                        e.kind == FailureKind.LIMIT -> PhotoProblem.VAULT_FULL
                        retry -> PhotoProblem.NO_ANSWER
                        else -> PhotoProblem.NOT_SENT
                    }
                    if (!retry && e.code != AttachmentManager.CODE_QUOTA) {
                        // Final for this photo: it is dropped, the others wait for Send.
                        pendingPhoto = null
                        d = d.copy(photos = d.photos.drop(1))
                    }
                    local.update { it.copy(photoDraft = d.copy(sending = false, inFlight = false, problem = problem, retry = retry)) }
                    return@launch
                }
            }
            local.update { it.copy(photoDraft = null) }
        }
    }

    /**
     * Cancel: no further photo is begun, an upload not yet sent is discarded at the vault, and the prepared photos
     * are wiped. Not while a request is on its way (the vault may already act on it): the screen disables it then.
     */
    fun cancelPhotos() {
        val draft = local.value.photoDraft
        if (draft?.inFlight == true) return
        dropPhotos(discard = true)
    }

    /** Everything of the photos in this conversation goes: the draft, the pending upload, the camera. */
    private fun dropPhotos(discard: Boolean) {
        photosCancelled = true
        photoJob?.cancel()
        photoJob = null
        val draft = local.value.photoDraft
        val p = pendingPhoto
        pendingPhoto = null
        local.update { it.copy(photoDraft = null, capturing = false) }
        if (p != null && discard) attachments.abandon(p)
        draft?.photos?.forEach { it.wipe() }
    }

    fun dismissPhotoProblem() = local.update { s ->
        s.copy(photoDraft = s.photoDraft?.takeIf { it.photos.isNotEmpty() }?.copy(problem = null))
    }

    /**
     * A message's thumbnail, from memory or fetched (`part: "thumb"`); null when it cannot be had. One that arrives after
     * a clear (ANDROID-PLAN "Memory only, wiped at lock") is zeroed and not shown.
     */
    suspend fun thumbnail(messageId: String): ByteArray? {
        val generation = attachments.cleared.value
        val t = attachments.cachedThumbnail(connectionId, messageId) ?: try {
            attachments.thumbnail(connectionId, messageId)
        } catch (_: VaultFailure) {
            null
        }
        if (t != null && attachments.cleared.value != generation) {
            t.fill(0)
            return null
        }
        return t
    }

    override fun onCleared() {
        // Leaving the conversation is a Cancel: an upload not sent is discarded at the vault.
        pendingPhoto?.let(attachments::abandon)
        local.value.photoDraft?.photos?.forEach { it.wipe() }
    }
}

/** Immutable UI state of the new-message picker. */
data class NewMessageUiState(
    val loading: Boolean = true,
    val connections: List<ConnectionInfo> = emptyList(),
    val error: FailureKind? = null,
    /** (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names with [error], or null. */
    val errorCode: String? = null,
)

/** The compose button: pick an active connection to write to. */
@HiltViewModel
class NewMessageViewModel @Inject constructor(private val repo: ConnectionsRepository) : ViewModel() {
    private val local = MutableStateFlow(NewMessageUiState())

    val uiState: StateFlow<NewMessageUiState> = combine(local, repo.connections) { s, cs ->
        s.copy(
            // A service is not offered: it can't be messaged (ANDROID-PLAN 0.1.90).
            connections = cs.filter { it.state == ConnectionState.ACTIVE && !it.service }
                .sortedWith(
                    compareByDescending<ConnectionInfo> { it.favorite }
                        .thenBy { AccountNames.cleaned(it.displayName).orEmpty().lowercase() },
                ),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, NewMessageUiState())

    init {
        viewModelScope.launch {
            try {
                repo.refresh()
                local.update { it.copy(loading = false) }
            } catch (e: VaultFailure) {
                local.update { it.copy(loading = false, error = e.kind, errorCode = e.shownCode) }
            }
        }
    }
}
