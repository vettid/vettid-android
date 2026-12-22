package com.vettid.feature.approvals

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.devices.DevicesRepository
import com.vettid.core.data.devices.PairingRepository
import com.vettid.core.data.devices.PairingStage
import com.vettid.core.data.social.Approval
import com.vettid.core.data.social.ApprovalDocument
import com.vettid.core.data.social.DocumentApproval
import com.vettid.core.data.social.ApprovalsRepository
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionsRepository
import com.vettid.core.data.social.GrantDecision
import com.vettid.core.data.items.ItemSummary
import com.vettid.core.data.items.ItemsRepository
import com.vettid.core.data.items.ListLoad
import com.vettid.core.data.items.Sensitivity
import com.vettid.core.data.social.AnswerOutcome
import com.vettid.core.data.social.PeerDecline
import com.vettid.core.data.social.RequestState
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.OwnerCheckRepository
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.checkCleared
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import javax.inject.Inject

/** Immutable UI state of the Approvals screen. */
data class ApprovalsUiState(
    val loading: Boolean = true,
    val approvals: List<Approval> = emptyList(),
    /** Requests the other member declined (0.10.5): told once, until dismissed. */
    val peerDeclines: List<PeerDecline> = emptyList(),
    val error: FailureKind? = null,
    /** (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names with [error], or null. */
    val errorCode: String? = null,
    /**
     * Why the last read of the open asks (`pending.list`, §10.4.2) failed, or null: shown as a notice with Retry, and as
     * held for [FailureKind.OWNER_CHECK_REQUIRED]. Also set by the quiet reads after an unlock or a passed check.
     */
    val openAsksError: FailureKind? = null,
    /** The code `error_vault_code` names with [openAsksError], or null (not the code of the screen's own [error]). */
    val openAsksCode: String? = null,
    /** Connections whose asks are paused after several declines (0.23.0 §10.4.1): resume, or remove the connection. */
    val paused: List<ConnectionInfo> = emptyList(),
    /** A paused connection the member asked to remove (confirmed first). */
    val confirmRemove: ConnectionInfo? = null,
    val busy: Boolean = false,
    /** The member's items (names and field labels), to name what a held request is about (AA5). */
    val items: List<ItemSummary> = emptyList(),
    /** The item cache has been read (or failed): until then a held request's item is "Loading…". */
    val itemsLoaded: Boolean = true,
    /** (GC #20099) What each listed request's last answer came to, when it did not simply succeed: its row says so. */
    val outcomes: Map<String, AnswerOutcome> = emptyMap(),
) {
    /** The rows: one per approval, a connection's asks within 10 minutes as one batch (§10.4.1). */
    val entries: List<ApprovalEntry> get() = AskBatches.group(approvals)
}

/**
 * Whether the item cache has been read at least once (loaded or failed): a later background re-read does not turn a held
 * request's item back into "Loading…" or switch Approve off. One per screen; read on the main thread.
 */
internal class ItemsSettled {
    private var settled = false

    operator fun invoke(ld: ListLoad): Boolean {
        if (ld == ListLoad.LOADED || ld == ListLoad.FAILED) settled = true
        return settled
    }
}

/** The inputs of the list's state, before the devices and the items are added. */
private class ListIn(
    val s: ApprovalsUiState,
    val list: List<Approval>,
    val declines: List<PeerDecline>,
    val cs: List<ConnectionInfo>,
    val now: Instant,
)

/** Approvals (ANDROID-PLAN §4): everything waiting for the member's decision, newest first. */
@HiltViewModel
class ApprovalsViewModel @Inject constructor(
    private val repo: ApprovalsRepository,
    private val connections: ConnectionsRepository,
    private val ownerCheck: OwnerCheckRepository,
    private val devices: DevicesRepository,
    private val items: ItemsRepository,
) : ViewModel() {
    private val local = MutableStateFlow(ApprovalsUiState())
    private val settled = ItemsSettled()

    private val resumed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Ticks at each expiry still to come among the listed requests. */
    private val clock = expiryClock(
        repo.approvals.map { l -> l.mapNotNull { it.exp }.filter { it.isAfter(Instant.now()) } },
        resumed,
    )

    /** The screen came back to the front: the time is read again (a sleep stops in deep sleep). */
    fun tick() {
        resumed.tryEmit(Unit)
    }

    val uiState: StateFlow<ApprovalsUiState> =
        combine(
            combine(
                combine(local, repo.approvals, repo.peerDeclines, connections.connections, clock) { s, list, declines, cs, now ->
                    ListIn(s, list, declines, cs, now)
                },
                devices.devices,
                combine(items.items, items.load) { its, ld -> its to settled(ld) },
            ) { q, ds, itl ->
                val (its, loaded) = itl
                val s = q.s
                // An expired request is not offered (the list drops it itself only at the next vault event).
                s.copy(
                    items = its,
                    itemsLoaded = loaded,
                    approvals = q.list.filterNot { it.expiredAt(q.now) }.map { DeviceAsks.named(it, ds) },
                    peerDeclines = q.declines,
                    paused = q.cs.filter { it.asks?.paused == true },
                )
            },
            repo.pendingReadFailure,
            repo.answerOutcomes,
        ) { s, openAsks, outcomes ->
            s.copy(openAsksError = openAsks?.kind, openAsksCode = openAsks?.shownCode, outcomes = outcomes)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, ApprovalsUiState())

    init {
        refresh()
        // The daily check passed (or the hold ended): a list refused because it was due reads again by itself.
        viewModelScope.launch {
            ownerCheck.checkCleared().collect {
                val held = FailureKind.OWNER_CHECK_REQUIRED
                if (local.value.error == held || uiState.value.openAsksError == held) refresh()
            }
        }
    }

    fun refresh() {
        local.update { it.copy(error = null) }
        viewModelScope.launch {
            try {
                repo.refreshApprovals()
                local.update { it.copy(loading = false) }
            } catch (e: VaultFailure) {
                local.update { it.copy(loading = false, error = e.kind, errorCode = e.shownCode) }
            }
        }
    }

    /** Resumes a paused connection's asks (`connection.asks.resume`, 0.23.0 §10.4.1). */
    fun resumeAsks(connectionId: String) = act { connections.resumeAsks(connectionId) }

    fun askRemove(c: ConnectionInfo?) = local.update { it.copy(confirmRemove = c) }

    /** Removes the paused connection the member confirmed (§10.4.1 offers it with the pause). */
    fun remove() {
        val c = local.value.confirmRemove ?: return
        local.update { it.copy(confirmRemove = null) }
        act { connections.remove(c.id) }
    }

    private fun act(block: suspend () -> Unit) {
        local.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                block()
                local.update { it.copy(busy = false) }
            } catch (e: VaultFailure) {
                local.update { it.copy(busy = false, error = e.kind, errorCode = e.shownCode) }
            }
        }
    }

    /** The member saw that the other member declined [requestId] (0.10.5): not shown again. */
    fun dismissPeerDecline(requestId: String) {
        viewModelScope.launch {
            try {
                repo.dismissPeerDecline(requestId)
            } catch (e: VaultFailure) {
                local.update { it.copy(error = e.kind, errorCode = e.shownCode) }
            }
        }
    }
}

/** What a decision needs from the member. */
enum class Needs { NOTHING, PASSWORD }

/**
 * What a document is fetched and checked for: the hash, the line (`context`) and the `request_id` the request names. A
 * change in any of them fetches and checks it again, so the screen never stays on a document the request no longer matches.
 */
data class DocumentKey(val sha256: String?, val context: String?, val requestId: String) {
    companion object {
        fun of(x: Approval.Authentication) = DocumentKey(x.documentSha256, x.context, x.requestId)
    }
}

/** A challenge's document on the approval screen (VAULT-MESSAGING 0.89.0 §10.4 "Approval documents"). */
sealed interface DocumentStep {
    /** Being fetched (`connection.authenticate.document`). */
    data object Loading : DocumentStep

    /** Fetched and checked: shown, and approvable once it has all been on screen. */
    data class Shown(val document: ApprovalDocument, val presentation: DocumentPresentation) : DocumentStep

    /** Fetched, but it failed the app's checks: "This request can't be shown", Deny only. */
    data class Unshowable(val reason: ApprovalDocument.Failure) : DocumentStep

    /** The fetch failed (the vault could not be reached, say): said, with Try again; Deny stays. */
    data class Failed(val kind: FailureKind, val code: String?) : DocumentStep
}

/** Why "Deny and end access now" did not end access: the failure's kind and the code its message names (or null). */
data class EndFailure(val kind: FailureKind, val code: String?)

/** Immutable UI state of one approval. */
data class ApprovalDetailUiState(
    val key: String,
    val approval: Approval? = null,
    val password: String = "",
    val busy: Boolean = false,
    /** Decided here: the screen closes. */
    val done: Boolean = false,
    /**
     * An answer was sent from this screen (a decision, Share once or its permission prompt, an end of access, a mute): what it came to
     * is on screen until the screen closes ([showsOutcome]).
     */
    val answered: Boolean = false,
    /**
     * (owner decision a, GC #20668) The screen opened less than [DECISION_SETTLE_MS] ago: its decisions are not taken yet, so a tap
     * meant for the screen it replaced cannot land on them. Set by the screen's composition, never by the view model.
     */
    val settling: Boolean = false,
    /** It left the list without a decision here (decided on another device, or expired). */
    val gone: Boolean = false,
    val error: FailureKind? = null,
    /** (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names with [error], or null. */
    val errorCode: String? = null,
    /** A share decision's items the member unticked: declined, the rest included (§10.12). */
    val shareExcluded: Set<String> = emptySet(),
    /** The member's `data` and `secret` items (§10.12: only they are granted), to name and answer grant entries. */
    val items: List<ItemSummary> = emptyList(),
    /** A grant request's entries the member chose (indexes); null: the default (every named item that exists). */
    val grantSelected: Set<Int>? = null,
    /** A category entry's answer: index → the member's item id. */
    val grantAnswers: Map<Int, String> = emptyMap(),
    /** Uses and lifetime the member set (null: the request's). */
    val grantUses: Int? = null,
    val grantExpiresIn: Long? = null,
    /** A critical-item use was approved: the status the connection received (`ok`, `unsuitable`, `unavailable`). */
    val criticalResult: String? = null,
    /** The end of a password backoff (`retry_after`, VAULT-MESSAGING 0.17.0). */
    val retryUntil: java.time.Instant? = null,
    /** The limit a `limit` error named (VAULT-MESSAGING 0.21.0 §10.1: `grants_given`, say). */
    val limit: com.vettid.core.data.vault.VaultLimit? = null,
    /**
     * A renewal request (VAULT-MESSAGING 0.78.0 §6.8 step 3): when the session the device already has ends, or null for a
     * first request. Set only while that session has not expired and the device list was read when the request was shown.
     */
    val renewalUntil: java.time.Instant? = null,
    /** "End access for <device>?" is open (from "Deny and end access now"). */
    val confirmEnd: Boolean = false,
    /** Ending access failed: said plainly with Try again; the request stays open. */
    val endFailure: EndFailure? = null,
    /** The device list was read when the request was shown (a failed read leaves this false: a first request). */
    val deviceListRead: Boolean = false,
    /** The vault is held (§3.6.3) and this is a session request: it left the screen, and a confirmation ends nothing. */
    val held: Boolean = false,
    /** Ending access is being sent (`busy` too) from the gone screen (the request had left): that screen stays. */
    val ending: Boolean = false,
    /**
     * (VAULT-MESSAGING 0.80.0 §10.4) The challenger withdrew this sign-in or approval: the screen stays, says so and offers
     * Close instead of the choices. Set as soon as the withdrawal is seen, also after the screen read "decided elsewhere".
     */
    val withdrawn: Boolean = false,
    /** The challenger's connection can be muted from the withdrawn notice (it exists and its requests are not muted). */
    val canMute: Boolean = false,
    /** The fingerprint of an outgoing request's `ik` (§10.8) when the connection list has it (shown for a service). */
    val peerFingerprint: String? = null,
    /** The connection is a service (`peer_kind`): muting asks first. */
    val connectionIsService: Boolean = false,
    /** "Mute requests from …" asked on a service connection: the confirmation is open. */
    val confirmMute: Boolean = false,
    /** The member muted the connection from this screen. */
    val muted: Boolean = false,
    /** Muting failed: the only error the withdrawn notice shows (a decision that failed meanwhile is moot). */
    val muteError: FailureKind? = null,
    val muteErrorCode: String? = null,
    /** (AA5) The length of access the member chose for a session request, in seconds; null: the preselected one. */
    val sessionSeconds: Int? = null,
    /** (AA5) How the decision on a device request ended; the screen says so before it closes. */
    val outcome: DeviceOutcome? = null,
    /**
     * AA8 "Fail closed": for a run with a `cwd` and no `member_folder`, whether the item's settings, read when the detail
     * opened, allow it (they carry `run` without `folders`); null until they answer. Deny only until true.
     */
    val cwdAllowed: Boolean? = null,
    /** (AA5) The device of a request known only from its feed item is in `device.list` (the list was read). */
    val deviceListed: Boolean = false,
    /** (AA5) A pairing is held on this phone (`PairingStage.Compare`): its comparison opens from the entry. */
    val pairingHeld: Boolean = false,
    /** (AA5) The held pairing's name for the entry, sanitised by the pairing; null when none. */
    val pairingName: String? = null,
    /** The held pairing is for a desktop (Pair a desktop, owner decision 2026-11-05): the entry says "desktop", not "agent". */
    val pairingDesktop: Boolean = false,
    /** The item cache has been read (or failed): until then a held request's item is "Loading…", and nothing is approvable. */
    val itemsLoaded: Boolean = true,
    /** A location request could not be answered by sharing because nothing could be sent (permission, location switch…). */
    val locationIssue: com.vettid.core.data.location.SendIssue? = null,
    /** This phone already shares its location with the asker until then: Share once and Share for a while… are not offered. */
    val sharingUntil: Instant? = null,
    /** (0.89.0 §10.4) The challenge's document, for a member authentication that carries one; null for any other request. */
    val document: DocumentStep? = null,
    /** Counts the documents shown: the screen follows each from nothing seen, the same document shown again included. */
    val documentGeneration: Int = 0,
    /** What the request named when [document] was fetched (its hash, `context` and `request_id`): any change fetches again. */
    val documentFor: DocumentKey? = null,
    /** The hash of the document whose whole the screen has shown (in [documentGeneration]): Approve is enabled only for it. */
    val documentSeen: String? = null,
) {
    /**
     * A challenge with a document that is not shown (loading, failed, can't be shown): only Deny is offered, with no password
     * field and no Approve (§10.4 "offers only Deny").
     */
    val onlyDeny: Boolean
        get() = (approval as? Approval.Authentication)?.hasDocument == true && document !is DocumentStep.Shown

    /**
     * The document shown and checked, once it has all been on screen: the only one an approval signs. It is the document
     * the request held now names, checked for this request and its line, so Approve is never enabled over an older one.
     */
    val documentToApprove: ApprovalDocument?
        get() {
            val d = (document as? DocumentStep.Shown)?.document ?: return null
            val x = approval as? Approval.Authentication ?: return null
            return d.takeIf { documentSeen == it.sha256 && it.isFor(x) }
        }

    /**
     * A request is open for the member's decision (any kind, a device's or an agent's too), typed or not: the daily owner check
     * waits for it (VAULT-MESSAGING §3.6.5). Not once it was decided (its outcome or result shown), left, withdrawn, or held.
     */
    val openForDecision: Boolean
        get() = approval != null && !done && !gone && !withdrawn && !held && outcome == null && criticalResult == null

    /**
     * The daily check waits for this screen ([com.vettid.core.ui.components.HoldsInput], within its usual bound): while a
     * request is open for a decision, and while its outcome or result is on screen until it is read (OK, Back). A check
     * that came up the moment an outcome was set would take it away unread (R33).
     */
    val holdsCheck: Boolean get() = openForDecision || (!done && (outcome != null || criticalResult != null))

    /**
     * (AA5) The length that Allow sends: the member's choice while it is still one of the rows (the request on screen may
     * have been replaced since), else the requested one as offered, else 1 hour.
     */
    val allowSeconds: Int
        get() {
            val requested = (approval as? Approval.DeviceRequest)?.let { a -> a.seconds?.takeIf { !a.fromFeed } }
            return sessionSeconds?.takeIf { it in DeviceAsks.choices(requested) } ?: DeviceAsks.preselected(requested)
        }

    /** (AA5) What a held request shows, or null for another kind of approval. */
    internal val heldShow: HeldShow?
        get() = (approval as? Approval.DeviceRequest)?.takeIf { it.isHeld }?.let { DeviceAsks.show(it, items, itemsLoaded) }
            ?.let { h -> if (h is HeldShow.Run && h.run.hasCwd && cwdAllowed != true) HeldShow.Other else h }

    /** The grant entries that will be granted: chosen, and for a category answered. */
    val grantIndexes: Set<Int>
        get() {
            val g = approval as? Approval.GrantRequest ?: return emptySet()
            val chosen = grantSelected ?: g.grantable.toSet()
            fun ok(i: Int) = g.entries.getOrNull(i)?.let { it.kind == "item" && it.available || grantAnswers[i] != null } == true
            return chosen.filter(::ok).toSet()
        }

    /** Items the member may answer with: `data` and `secret` (never `critical`, §10.12). */
    val answerable: List<ItemSummary> get() = items.filter { it.sensitivity != Sensitivity.CRITICAL }

    /** Critical actions ask for the credential password (ANDROID-PLAN §4). */
    val needs: Needs get() = when (approval) {
        is Approval.Authentication, is Approval.CriticalUse -> Needs.PASSWORD
        else -> Needs.NOTHING
    }

    val canApprove: Boolean get() = when (val a = approval) {
        null -> false
        // AA5: a session request is allowed with a length (a request known only from its feed item only for a device
        // `device.list` names); a held approval only when the app shows it in full; a pairing offers nothing here.
        is Approval.DeviceRequest -> when {
            a.isSession -> !a.fromFeed || deviceListed
            a.isHeld -> itemsLoaded && heldShow?.approvable == true
            else -> false
        }
        is Approval.GrantRequest -> grantIndexes.isNotEmpty()
        // 0.10.3: only once the safety code is known, and only once per member.
        is Approval.ConnectionRequest -> a.state == RequestState.PENDING
        is Approval.OutgoingRequest -> a.state == RequestState.PENDING && a.sas != null
        // §10.13: only a payload that matches its hash, shown to the member, can be approved; a field that cannot
        // hold a seed (0.21.0: never asked by a 0.21.0 vault) only denied.
        is Approval.CriticalUse -> a.suitable != false &&
            a.payloadVerified && password.isNotEmpty() && (retryUntil == null || java.time.Instant.now().isAfter(retryUntil))
        is Approval.ShareDecision -> a.items.any { it.itemId !in shareExcluded }
        // §10.4 "Approval documents": a challenge with a document only once it was shown, checked and seen whole.
        is Approval.Authentication -> password.isNotEmpty() && (!a.hasDocument || documentToApprove != null)
        else -> needs == Needs.NOTHING || password.isNotEmpty()
    }

    override fun toString(): String = "ApprovalDetailUiState(key=$key, busy=$busy, done=$done, error=$error)"

    /**
     * What an answer here came to is on screen and the screen has not closed: an answer was sent and it is no longer on its way. Every
     * ending counts (a failure, a critical use's result, a device request's outcome, a document change, a withdrawal, an issue of
     * Share once, a refused permission, a share already running); a failure with no answer sent (a payload that did not load) does not.
     */
    val showsOutcome: Boolean
        get() = answered && !busy && !done
}

/**
 * One approval (ANDROID-PLAN §4): what is asked, by whom, and approve / deny.
 * Member authentication and critical-item uses take the credential password
 * (§10.4, §10.13); a connection request shows its safety code and can be
 * blocked; a desktop's or agent's request can only be declined (approving comes with AA5), and a renewal can also deny and end access
 * (VAULT-MESSAGING 0.78.0 §6.8 step 3).
 */
@HiltViewModel
@Suppress("TooManyFunctions")
class ApprovalDetailViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val repo: ApprovalsRepository,
    private val items: ItemsRepository,
    private val devices: DevicesRepository,
    private val ownerCheck: OwnerCheckRepository,
    private val connections: ConnectionsRepository,
    private val pairing: PairingRepository,
    private val location: com.vettid.core.data.location.LocationRepository = com.vettid.core.data.location.NoLocation,
    /** AA8: the item's settings, read after an approval that records a fingerprint (the vault sends this phone no event). */
    private val itemWays: com.vettid.core.data.devices.ItemWaysRepository = com.vettid.core.data.devices.NoItemWays,
) : ViewModel() {
    private val key: String = checkNotNull(savedState[ApprovalDetailRoute.ARG]) { "no approval" }
    private val settled = ItemsSettled()
    private val local = MutableStateFlow(ApprovalDetailUiState(key, approval = repo.approvals.value.firstOrNull { it.key == key }))

    /** Whether this screen holds taps for other requests ([ApprovalsDeciding]): its answer is on its way. Main thread only. */
    private var holdsTaps = false

    /** Whether this screen shows its answer's outcome ([ApprovalsDeciding.showsOutcome]). Main thread only. */
    private var showsOutcome = false

    /** A screen that goes holds nothing any more (its answer, if one was on its way, went with its scope). */
    override fun onCleared() {
        if (holdsTaps) ApprovalsDeciding.release(key)
        if (showsOutcome) ApprovalsDeciding.outcomeShown(key, false)
    }

    /**
     * Where [show] lays a document out: [Dispatchers.Default] (a test sets its own dispatcher, so that its scheduler runs
     * this too).
     */
    @androidx.annotation.VisibleForTesting
    internal var documentCompute: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.Default

    // init-order: before the properties below on purpose: the document is marked as loading before [uiState] takes its
    // first value, so the screen offers only Deny from the start; its fetch reads only what is above.
    init {
        loadDocument()
    }

    private val resumed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The end of the session this request renews, as the device list says now; null for a first request. */
    private val sessionEnd = combine(
        repo.approvals,
        devices.devices,
        local.map { it.deviceListRead }.distinctUntilChanged(),
    ) { l, ds, read ->
        Renewal.sessionEnd(l.firstOrNull { it.key == key } ?: local.value.approval, ds, read)
    }

    /** Ticks at this request's expiry and at the end of the session it renews, so an open screen follows both. */
    private val clock = expiryClock(
        combine(repo.approvals, sessionEnd) { l, end -> listOfNotNull(l.firstOrNull { it.key == key }?.exp, end) },
        resumed,
    )

    /** The screen came back to the front: the time is read again (a sleep stops in deep sleep). */
    fun tick() {
        resumed.tryEmit(Unit)
    }

    /** A decision on a request that has expired by the clock: nothing is sent, the screen reads as expired. */
    private fun expiredNow(a: Approval): Boolean = a.expiredAt(Instant.now()).also { if (it) tick() }

    /** Whether the vault is held (§3.6.3): a session request leaves the screen, and a confirmation open ends nothing. */
    private fun isHeld(): Boolean = ownerCheck.ownerCheck.value?.state == OwnerCheckState.HELD

    /** What the screen also follows: the devices, the daily check, the withdrawn challenges and the connections. */
    private class Aux(
        val devices: List<com.vettid.core.data.devices.DeviceInfo>,
        val check: OwnerCheckView?,
        val withdrawn: Set<String>,
        val connections: List<ConnectionInfo>,
        val pairing: com.vettid.core.data.devices.PairingState,
        val itemsLoaded: Boolean,
    )

    private val aux = combine(
        combine(devices.devices, ownerCheck.ownerCheck, repo.withdrawn, connections.connections, pairing.state) { d, o, w, c, p ->
            arrayOf<Any?>(d, o, w, c, p)
        },
        combine(items.load, items.items) { ld, _ -> settled(ld) },
    ) { a, loaded ->
        @Suppress("UNCHECKED_CAST")
        Aux(
            a[0] as List<com.vettid.core.data.devices.DeviceInfo>, a[1] as OwnerCheckView?, a[2] as Set<String>,
            a[3] as List<ConnectionInfo>, a[4] as com.vettid.core.data.devices.PairingState, loaded,
        )
    }

    /** Whether [a] is the pairing entry of the pairing this phone holds in its comparison: same `pending_id` as its `ref`. */
    private fun ourPairing(a: Approval?, p: com.vettid.core.data.devices.PairingState): Boolean {
        val d = a as? Approval.DeviceRequest ?: return false
        val held = (p.stage as? PairingStage.Compare)?.pending?.pendingId
        return d.isPairing && held != null && held == d.id
    }

    /** The member's outgoing shares and what is being stopped: Share once and Share for a while… wait while one to the asker is active. */
    private val sharingNow = combine(location.outgoing, location.serviceState) { o, s -> o to s }

    val uiState: StateFlow<ApprovalDetailUiState> =
        combine(local, repo.approvals, clock, aux, sharingNow) { s, list, now, x, sharing ->
            val a = list.firstOrNull { it.key == key }
            val shown = (a ?: s.approval)?.let { DeviceAsks.named(it, x.devices) }
            // The challenger withdrew it (0.80.0): the screen stays and says so, whatever else is true of the request.
            val withdrawn = (shown as? Approval.Authentication)?.requestId?.let { it in x.withdrawn } == true
            // Gone from the list, or expired while open: both read as "Already decided … or it expired" (no actions).
            val over = (a == null || a.expiredAt(now)) && shown != null && !withdrawn
            // The hold drops a session request and a held approval (§3.6.3): they leave the screen even before the list says so.
            val held = x.check?.state == OwnerCheckState.HELD &&
                (shown as? Approval.DeviceRequest)?.let { it.isSession || it.isHeld } == true
            val peer = (shown as? Approval.Authentication)?.connectionId?.let { id -> x.connections.firstOrNull { it.id == id } }
            s.copy(
                approval = shown,
                // While access is being ended the gone screen stays (it does not flicker back to the request).
                gone = (over || held) && !s.done && (!s.busy || s.ending) && s.criticalResult == null && s.outcome == null,
                deviceListed = (shown as? Approval.DeviceRequest)?.let { s.deviceListRead && DeviceAsks.listed(it, x.devices) } == true,
                // Only the feed item of the pairing this phone holds (its `ref` is the event's `pending_id`) is named and compared.
                pairingHeld = ourPairing(shown, x.pairing),
                pairingName = com.vettid.core.data.feed.FeedNames.pairingName(x.pairing).takeIf { ourPairing(shown, x.pairing) },
                pairingDesktop = ourPairing(shown, x.pairing) && x.pairing.role == com.vettid.core.data.devices.PairRole.DESKTOP,
                itemsLoaded = x.itemsLoaded,
                sharingUntil = (shown as? Approval.LocationRequest)?.let {
                    sharingUntil(sharing.first, sharing.second, it.connectionId, now)
                },
                held = held,
                // Past the session's end the request reads as a first request: no notice, only Deny.
                renewalUntil = Renewal.expiresAt(shown, x.devices, s.deviceListRead, now),
                withdrawn = withdrawn,
                // A decision's failure is moot once the ask is withdrawn (a late `not_found` is not an error).
                error = s.error.takeUnless { withdrawn },
                // Only a connection with names: "Mute requests from A connection" is not offered (as in History).
                canMute = withdrawn && peer != null && peer.asks?.muted != true && !s.muted &&
                    AccountNames.isolateOrNull(shown?.connectionName) != null,
                connectionIsService = peer?.service == true,
                // An invalid `ik` clears it, as on the connect screen: no fallback to the connection list's fingerprint.
                peerFingerprint = (shown as? Approval.OutgoingRequest)?.takeIf { it.service && !it.peerIkInvalid }
                    ?.let { o -> o.peerFingerprint ?: x.connections.firstOrNull { it.id == o.connectionId }?.keyFingerprint },
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, local.value)

    fun setPassword(v: String) = local.update { it.copy(password = v, error = null) }

    /**
     * (0.89.0 §10.4 "Approval documents") A member authentication that carries a document: it is fetched and checked when
     * the screen first holds the request, and again whenever the request it holds comes to name another document than the
     * one fetched (from any state but a fetch on its way, which looks again once it is answered).
     */
    @Suppress("ReturnCount") // no document, nothing new to fetch, or the fetch
    private fun loadDocument() {
        val x = local.value.approval as? Approval.Authentication ?: return
        if (!x.hasDocument) return
        var start = false
        local.update { s ->
            val key = DocumentKey.of(x)
            start = s.document != DocumentStep.Loading && (s.document == null || s.documentFor != key)
            // The password goes while there is nothing to approve; it does not come back filled.
            if (start) s.copy(document = DocumentStep.Loading, documentFor = key, documentSeen = null, password = "") else s
        }
        if (!start) return
        viewModelScope.launch {
            try {
                show(repo.authenticationDocument(x), DocumentKey.of(x))
            } catch (e: VaultFailure) {
                local.update { it.copy(document = DocumentStep.Failed(e.kind, e.shownCode), documentSeen = null) }
            }
            // The request may have come to name another document meanwhile.
            loadDocument()
        }
    }

    /**
     * [checked], made for [key], in place of whatever document the screen showed: it is shown from the start, not yet seen
     * whole. A result for a key the screen no longer holds (the request changed while it was made, or another result
     * came first) is dropped.
     */
    private suspend fun show(checked: ApprovalDocument.Check, key: DocumentKey) {
        // Laid out off the main thread: a document is up to 65 KB of text to clean, character by character.
        val step = withContext(documentCompute) { stepOf(checked) }
        // (The fetch of the request held now is already on its way: the key changes only when one starts.)
        local.update { s ->
            if (s.documentFor == key) s.copy(document = step, documentSeen = null, documentGeneration = s.documentGeneration + 1) else s
        }
    }

    private fun stepOf(checked: ApprovalDocument.Check): DocumentStep {
        return when (checked) {
            // Shown with the line it was checked against (the request's `context` it is bound to).
            is ApprovalDocument.Check.Shown -> DocumentPresentation.of(checked.document, checked.document.context)
                ?.let { DocumentStep.Shown(checked.document, it) } ?: DocumentStep.Unshowable(ApprovalDocument.Failure.SHAPE)
            is ApprovalDocument.Check.Refused -> DocumentStep.Unshowable(checked.reason)
        }
    }

    /** The document's fetch failed: Try again. */
    fun retryDocument() {
        if (local.value.document !is DocumentStep.Failed) return
        local.update { it.copy(document = null, documentFor = null) }
        loadDocument()
    }

    /**
     * The screen has ([whole]), or no longer has (another text size or width: it follows the document again from nothing
     * seen), shown the whole of the document whose hash is [sha256], from its top to its end without a gap, in
     * [generation]. A report about a document no longer shown, or from an earlier showing, counts for nothing.
     */
    fun documentSeen(sha256: String, generation: Int, whole: Boolean) = local.update { s ->
        val d = (s.document as? DocumentStep.Shown)?.document
        if (d == null || d.sha256 != sha256 || generation != s.documentGeneration) s else s.copy(documentSeen = sha256.takeIf { whole })
    }

    /**
     * Decided from the request in hand, never from what the repository still holds: a challenge with a document is
     * approved only over the document shown here, whole (§10.4: nowhere else, and never without it).
     */
    private suspend fun approveOverDocument(s: ApprovalDetailUiState, password: String) {
        val x = s.approval as Approval.Authentication
        val d = s.documentToApprove ?: throw VaultFailure(FailureKind.OTHER, CODE_DOCUMENT_NOT_SHOWN)
        val r = repo.approveAuthentication(x, password, d)
        if (r is DocumentApproval.Changed) {
            show(r.check, DocumentKey.of(x))
            throw DocumentRestarted()
        }
    }

    /** Ticks or unticks one entry of a grant request. */
    private fun chosen(s: ApprovalDetailUiState): Set<Int> =
        s.grantSelected ?: (uiState.value.approval as? Approval.GrantRequest)?.grantable?.toSet() ?: emptySet()

    fun toggleGrantEntry(index: Int) = local.update { s ->
        val cur = chosen(s)
        s.copy(grantSelected = if (index in cur) cur - index else cur + index)
    }

    /** Answers a category entry with one of the member's items (and ticks it). */
    fun answerGrantEntry(index: Int, itemId: String) = local.update { s ->
        val cur = chosen(s)
        s.copy(grantAnswers = s.grantAnswers + (index to itemId), grantSelected = cur + index)
    }

    fun setGrantUses(uses: Int?) = local.update { it.copy(grantUses = uses) }

    fun setGrantExpiresIn(seconds: Long?) = local.update { it.copy(grantExpiresIn = seconds) }

    /** Ticks or unticks one item of a share decision. */
    fun toggleShareItem(itemId: String) = local.update { s ->
        s.copy(shareExcluded = if (itemId in s.shareExcluded) s.shareExcluded - itemId else s.shareExcluded + itemId)
    }

    /**
     * [shown]: for a share decision, the item ids the screen showed when the member tapped. Only those are decided, so a
     * `share.pending` batch that lands just before the tap is not included or declined unseen (§10.12).
     */
    @Suppress("CyclomaticComplexMethod")
    fun approve(shown: List<String>? = null) {
        val s = local.value.copy(
            approval = uiState.value.approval ?: local.value.approval,
            deviceListed = uiState.value.deviceListed,
        )
        val a = s.approval ?: return
        // One decision at a time: a second one waits for the first (also while a changed document is being shown).
        if (s.busy || !s.canApprove || expiredNow(a)) return
        val pw = s.password
        decide {
            when (a) {
                is Approval.ConnectionRequest -> repo.approveConnection(a.pendingId)
                is Approval.OutgoingRequest -> repo.approveOutgoing(a.connectionId)
                // Decided from the request on screen: one with a document only over it, never by the old path.
                is Approval.Authentication -> if (a.hasDocument) approveOverDocument(s, pw) else repo.approveAuthentication(a.requestId, pw)
                is Approval.GrantRequest -> repo.decideGrant(
                    a.requestId,
                    GrantDecision(
                        s.grantIndexes.sorted(),
                        s.grantAnswers.filterKeys { it in s.grantIndexes },
                        s.grantUses,
                        s.grantExpiresIn,
                    ),
                )
                is Approval.CriticalUse -> {
                    val status = repo.approveCriticalUse(a.requestId, pw)
                    local.update { it.copy(criticalResult = status ?: CRITICAL_NO_STATUS) }
                }
                is Approval.ShareDecision -> {
                    val ids = shown ?: a.items.map { it.itemId }
                    repo.decideShare(a.ruleId, include = ids - s.shareExcluded, decline = ids.filter { it in s.shareExcluded })
                }
                is Approval.DeviceRequest -> approveDevice(a, s.allowSeconds)
                // Answered by Share once / Share for a while… (shareOnce, the share sheet), never by Approve.
                is Approval.LocationRequest -> Unit
            }
        }
    }

    /** Allow (a session request, for [seconds]) or Approve (a held approval); the answer is kept for the screen to say. */
    private suspend fun approveDevice(a: Approval.DeviceRequest, seconds: Int) {
        val d = repo.approveDeviceRequest(a.key, if (a.isSession) seconds else null)
        val shown = uiState.value.heldShow
        val way = when (a.held) {
            is com.vettid.core.data.social.HeldRequest.ItemRun -> AgentWay.RUN
            is com.vettid.core.data.social.HeldRequest.ItemProxy -> AgentWay.PROXY
            else -> null
        }
        val item = (shown as? HeldShow.Run)?.item ?: (shown as? HeldShow.Proxy)?.item
        val outcome = when {
            a.isSession -> DeviceOutcome.Allowed(d.expiresAt)
            // AA8 "Referred again": not done; the new approval is listed as a new decision.
            way != null && d.result == "referred" -> DeviceOutcome.Referred
            // A result of `not_found` is said as the vault's answer, as any other code (ANDROID-PLAN §4, owner a #18392):
            // only the error `not_found` is "no longer waiting". A run's or a proxy's has its own text.
            else -> DeviceOutcome.Approved(d.result, way, pinRecorded = d.result == "ok" && pinNowRecorded(a), item = item)
        }
        local.update { it.copy(outcome = outcome) }
    }

    /** The cwd rule's read was started (once per detail). */
    private var cwdRead = false

    /** The wait after each failed cwd read; there are as many reads as waits. */
    private val cwdRetries = listOf(2_000L, 5_000L, 15_000L)

    /** AA8 "Fail closed": a run's `cwd` without `member_folder` is shown only once the item's settings allow it. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException", "ReturnCount")
    private fun readCwdRule() {
        if (cwdRead) return
        val a = local.value.approval as? Approval.DeviceRequest ?: return
        val run = a.held as? com.vettid.core.data.social.HeldRequest.ItemRun ?: return
        val agent = a.deviceId ?: return
        if (!run.hasCwd) return
        cwdRead = true
        viewModelScope.launch {
            // Three reads, each failure followed by a wait (2, 5, 15 s), deny only meanwhile (AA8 "until that answer
            // comes"); after the third failure's wait the run stays deny only for good.
            for (wait in cwdRetries) {
                val ok = try {
                    com.vettid.core.data.devices.ItemWaysRules.runCwdAllowed(itemWays.read(agent, run.itemId))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (ok != null) {
                    local.update { it.copy(cwdAllowed = ok) }
                    return@launch
                }
                kotlinx.coroutines.delay(wait)
            }
            local.update { it.copy(cwdAllowed = false) }
        }
    }

    /**
     * AA8 "Approving and the pin": approving a run flagged `program_unrecorded` or `program_changed` records its
     * fingerprint; it is said only when the item's settings, read now, show the matched entry with this run's `sha256` and
     * `program`. A read that fails says nothing.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException", "ReturnCount")
    private suspend fun pinNowRecorded(a: Approval.DeviceRequest): Boolean {
        val run = a.held as? com.vettid.core.data.social.HeldRequest.ItemRun ?: return false
        val pins = setOf(com.vettid.core.data.social.RunFlag.PROGRAM_UNRECORDED, com.vettid.core.data.social.RunFlag.PROGRAM_CHANGED)
        if (run.flags.none { it in pins }) return false
        val agent = a.deviceId ?: return false
        return try {
            // The matched entry records the run's file at its `path` (a bare-name entry's `program` is only its name).
            itemWays.read(agent, run.itemId)?.ways?.run?.programs?.any { it.path == run.program && it.sha256 == run.sha256 } == true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * **Share once** (ANDROID-PLAN §4 "Location", L1b): one position now at the sheet's default precision (Approximate), answering this
     * request (`request_id`). The phone's permission is the screen's to ask first. Refused for a service. The vault's list is read
     * first and nothing starts while a share to the asker is active (`startAnsweringRequest`, the sheet's rule too): the screen then
     * says until when, as for a share already known.
     */
    fun shareOnce() {
        val a = (uiState.value.approval as? Approval.LocationRequest)?.takeIf { mayShareOnce(it) } ?: return
        local.update { it.copy(busy = true, answered = true, error = null, errorCode = null, locationIssue = null) }
        viewModelScope.launch {
            try {
                val started = location.startAnsweringRequest(
                    com.vettid.core.data.location.ShareRequest(
                        a.connectionId,
                        com.vettid.core.data.location.ShareTiming.Once,
                        com.vettid.core.data.location.SharePrecision.APPROXIMATE,
                        requestId = a.requestId,
                    ),
                )
                if (started == null) {
                    local.update { it.copy(busy = false) }
                    return@launch
                }
                repo.dismissLocationRequest(a.requestId)
                repo.noteAnswer(a.key, null)
                local.update { it.copy(busy = false, done = true) }
            } catch (e: VaultFailure) {
                // Nothing could be sent (permission, location off, app not in front): the request stays, with the reason shown.
                val issue = com.vettid.core.data.location.SendIssue.of(e.code)
                // (GC #20099) Its row says so: nothing sent (a reason on the phone), or the vault's refusal.
                repo.noteAnswer(a.key, if (issue != null) AnswerOutcome.NOT_SENT else AnswerOutcome.of(e.kind, e.code))
                local.update {
                    it.copy(busy = false, error = e.kind.takeIf { issue == null }, errorCode = e.shownCode, locationIssue = issue)
                }
            }
        }
    }

    /**
     * One share per tap: a second tap (or the permission result of the first) while a start is out does nothing; and none while
     * already sharing with this connection (a share not ended, not being stopped, not over): another would replace it.
     */
    private fun mayShareOnce(a: Approval.LocationRequest): Boolean = !local.value.busy && mayShare(a)

    /**
     * Whether this request may be answered by sharing at all: not from a service, not expired, still listed (it may have been closed
     * elsewhere while the permission prompt was up), the daily check not due or held, and no share to the asker active. Share
     * once and Share for a while both follow it.
     */
    private fun mayShare(a: Approval.LocationRequest): Boolean = !a.connectionService && !expiredNow(a) && !checkGatedNow() &&
        repo.approvals.value.any { it.key == a.key } &&
        sharingUntil(location.outgoing.value, location.serviceState.value, a.connectionId, Instant.now()) == null

    /**
     * The daily owner check is due or held now ([OwnerCheckView.gated], the share sheet's gate), judged at the tap since a deadline
     * passes by time alone: nothing is shared and the phone's permission is not asked for until it passes.
     */
    private fun checkGatedNow(): Boolean = ownerCheck.ownerCheck.value?.gated(Instant.now()) == true

    /** **Share for a while…**: the request to open the connection's share sheet for, or null when it may not be answered by sharing. */
    fun shareWhileTarget(): Approval.LocationRequest? = (uiState.value.approval as? Approval.LocationRequest)?.takeIf { mayShare(it) }

    /** The phone's permission is being asked for (the system's prompt is up): taps wait, and the result starts the share once. */
    fun permissionAsked(): Boolean {
        // Not while the daily check is due or held: no system prompt then (the share could not start anyway).
        if (checkGatedNow()) return false
        var taken = false
        local.update {
            taken = !it.busy
            if (taken) it.copy(busy = true, answered = true, error = null, errorCode = null, locationIssue = null) else it
        }
        return taken
    }

    /** The permission is granted now (the member came back from Android's settings): the stale reason goes. */
    fun permissionNowGranted() = local.update {
        if (it.locationIssue == com.vettid.core.data.location.SendIssue.NO_PERMISSION) it.copy(locationIssue = null) else it
    }

    /** The permission prompt came back: granted, the share starts (once); refused, the request stays with its reason. */
    fun permissionAnswered(granted: Boolean) {
        local.update { it.copy(busy = false) }
        if (granted) {
            shareOnce()
        } else {
            local.update { it.copy(locationIssue = com.vettid.core.data.location.SendIssue.NO_PERMISSION) }
            // (GC #20099) Nothing could be sent, as when the share's start finds no permission.
            (uiState.value.approval as? Approval.LocationRequest)?.let { repo.noteAnswer(it.key, AnswerOutcome.NOT_SENT) }
        }
    }

    /** **Not now**: nothing is sent (the vault has no decline); the request leaves the list and ends by itself after 24 hours. */
    fun notNow() {
        val a = uiState.value.approval as? Approval.LocationRequest ?: return
        viewModelScope.launch {
            repo.dismissLocationRequest(a.requestId)
            local.update { it.copy(done = true) }
        }
    }

    /** When the active outgoing share to [connectionId] ends, or null when there is none (`activeShareTo` in `:core:data`). */
    private fun sharingUntil(
        shares: List<com.vettid.core.data.location.OutgoingShare>,
        service: com.vettid.core.data.location.ServiceState,
        connectionId: String,
        now: Instant,
    ): Instant? = com.vettid.core.data.location.activeShareTo(shares, service, connectionId, now)?.expiresAt

    /** The length of access chosen for a session request (AA5, decision 6). */
    fun chooseSeconds(seconds: Int) = local.update { it.copy(sessionSeconds = seconds) }

    /** [shown]: as for [approve]; only the share items the screen showed are declined. */
    fun deny(shown: List<String>? = null) {
        val a = uiState.value.approval ?: return
        // The pairing this phone holds is compared, never rejected from here (Reject is for the one it can't check).
        if (expiredNow(a) || heldPairing(a)) return
        decide {
            when (a) {
                is Approval.ConnectionRequest -> repo.declineConnection(a.pendingId)
                is Approval.OutgoingRequest -> repo.declineOutgoing(a.connectionId)
                is Approval.Authentication -> repo.denyAuthentication(a.requestId)
                is Approval.GrantRequest -> repo.decideGrant(a.requestId, approve = false)
                is Approval.CriticalUse -> repo.denyCriticalUse(a.requestId)
                is Approval.ShareDecision -> repo.decideShare(a.ruleId, include = emptyList(), decline = shown ?: a.items.map { it.itemId })
                is Approval.DeviceRequest -> denyDevice(a)
                is Approval.LocationRequest -> repo.dismissLocationRequest(a.requestId)
            }
        }
    }

    private fun heldPairing(a: Approval): Boolean = a is Approval.DeviceRequest && a.isPairing && uiState.value.pairingHeld

    private suspend fun denyDevice(a: Approval.DeviceRequest) {
        if (a.isPairing) {
            // AA5, owner decision 2026-11-03: Reject (`device.pair.reject` with the entry's ref); the entry just closes.
            repo.rejectPairingRequest(a.key)
            return
        }
        repo.declineDeviceRequest(a.key)
        // A held request says "Denied"; a session request just closes, as it always did.
        if (a.isHeld) local.update { it.copy(outcome = DeviceOutcome.Denied) }
    }

    /** "Deny and end access now" on a renewal request: asks "End access for <device>?" first; nothing is sent yet. */
    fun askEndAccess() {
        val s = uiState.value
        // From the gone screen (the request left) only a failure's Try again, and only while the session is live.
        if (s.busy || s.held || s.renewalUntil == null) return
        if (s.gone && s.endFailure == null) return
        local.update { it.copy(confirmEnd = true, endFailure = null) }
    }

    fun dismissEndAccess() = local.update { it.copy(confirmEnd = false) }

    fun dismissEndFailure() = local.update { it.copy(endFailure = null) }

    /**
     * The member confirmed: `device.session.end{device_id}` alone (§6.8 step 3), never `device.session.deny` as well: an
     * end drops the pending request, and is audited and synced once, as an end. A confirmation already open stays and
     * ends access when confirmed, even after the session passed; nothing is sent while the vault is held. A failure
     * says so and leaves the request open; Try again asks the confirmation again.
     */
    fun endAccess() {
        val s = local.value
        if (!s.confirmEnd || s.busy || isHeld()) return
        val id = (uiState.value.approval as? Approval.DeviceRequest)?.sessionDeviceId ?: return
        local.update { it.copy(confirmEnd = false, busy = true, answered = true, ending = uiState.value.gone, endFailure = null) }
        viewModelScope.launch {
            try {
                devices.endAccess(id)
                repo.noteAnswer(s.key, null)
                // The request left the list with the end (the repository declines it); the screen closes.
                local.update { it.copy(busy = false, ending = false, done = true) }
            } catch (e: VaultFailure) {
                // (GC #20099) The renewal stays listed: its row says so.
                repo.noteAnswer(s.key, AnswerOutcome.of(e.kind, e.code))
                local.update { it.copy(busy = false, ending = false, endFailure = EndFailure(e.kind, e.shownCode)) }
                // What the vault says now settles whether the device still has a session.
                devices.refreshQuietly()
            }
        }
    }

    private fun decide(block: suspend () -> Unit) {
        // One decision per screen: none while one is on its way, and none once it is done. A share question over 500
        // items holds its next round under the same key at once, so a second tap before the screen closes would decide
        // items the member never saw.
        if (local.value.busy || local.value.done) return
        local.update { it.copy(busy = true, answered = true, error = null) }
        viewModelScope.launch {
            try {
                block()
                // (GC #20099) A plain success leaves nothing for the list's row to say.
                repo.noteAnswer(local.value.key, null)
                // A critical use stays on screen with its result; everything else closes.
                local.update { it.copy(busy = false, done = it.criticalResult == null && it.outcome == null, password = "") }
            } catch (_: DocumentRestarted) {
                // Another document than the one shown: nothing was approved, and it is shown from the start; no failure.
                local.update { it.copy(busy = false, password = "") }
            } catch (e: VaultFailure) {
                // AA5: `not_found` (VAULT-MESSAGING 0.83.0 §10.3: replaced, decided elsewhere, dropped) is "no longer
                // waiting"; any other failure shows its error and keeps the request.
                if (uiState.value.approval is Approval.DeviceRequest && e.kind == FailureKind.NOT_FOUND) {
                    local.update { it.copy(busy = false, error = null, outcome = DeviceOutcome.NoLongerWaiting) }
                    return@launch
                }
                // A sign-in or approval the challenger withdrew is answered `not_found` like any request that is not
                // waiting: the withdrawn notice shows only if the flag is seen (VAULT-MESSAGING 0.80.0), after a short
                // wait for the sync event with the progress still showing; else the screen reads as it always did.
                if (e.kind == FailureKind.NOT_FOUND && withdrawnSeen()) {
                    local.update { it.copy(busy = false, error = null, password = "") }
                    return@launch
                }
                if (uiState.value.withdrawn) {
                    // Withdrawn meanwhile: whatever this decision came to, the screen says it was withdrawn.
                    local.update { it.copy(busy = false, error = null, password = "") }
                    return@launch
                }
                // (GC #20099) The request stays listed: its row says the answer wasn't sent or wasn't accepted.
                repo.noteAnswer(local.value.key, AnswerOutcome.of(e.kind, e.code))
                val backoff = e.kind == FailureKind.BACKOFF && e.retryAfterSeconds > 0
                val until = if (backoff) java.time.Instant.now().plusSeconds(e.retryAfterSeconds) else null
                local.update {
                    it.copy(busy = false, error = e.kind, errorCode = e.shownCode, limit = e.limit, password = "", retryUntil = until)
                }
            }
        }
    }

    /** Whether the withdrawal of the open sign-in or approval is (or within about 2 seconds is) seen. */
    private suspend fun withdrawnSeen(): Boolean {
        val id = (uiState.value.approval as? Approval.Authentication)?.requestId
        return id != null &&
            (id in repo.withdrawn.value || withTimeoutOrNull(WITHDRAWN_WAIT_MS) { repo.withdrawn.first { id in it } } != null)
    }

    /**
     * "Mute requests from <name>" on the withdrawn notice (ANDROID-PLAN 0.1.101): the existing mute. A service connection
     * asks first (a superseded sign-in is routine there); a person's connection mutes at once.
     */
    fun askMute() {
        val s = uiState.value
        if (!s.withdrawn || !s.canMute || s.busy) return
        if (s.connectionIsService) local.update { it.copy(confirmMute = true, muteError = null) } else mute()
    }

    fun dismissMute() = local.update { it.copy(confirmMute = false) }

    fun mute() {
        val s = uiState.value
        val a = s.approval as? Approval.Authentication ?: return
        if (!s.withdrawn || !s.canMute || s.busy) return
        local.update { it.copy(confirmMute = false, busy = true, answered = true, muteError = null) }
        viewModelScope.launch {
            try {
                connections.setAsksMuted(a.connectionId, true)
                local.update { it.copy(busy = false, muted = true) }
            } catch (e: VaultFailure) {
                local.update { it.copy(busy = false, muteError = e.kind, muteErrorCode = e.shownCode) }
            }
        }
    }

    /** The member read the critical-use result, or how a device request ended. */
    fun finish() = local.update { it.copy(done = true) }

    // Last in the class: every property above is set before this runs (InitOrderSourceTest).
    init {
        // The ask as the list has it now: a screen opened before the ask was listed (a cold start or an unlock, before
        // `pending.list` lands) still knows it when it is withdrawn.
        viewModelScope.launch {
            repo.approvals.collect { l ->
                l.firstOrNull { it.key == key }?.let { a -> local.update { s -> if (s.approval == a) s else s.copy(approval = a) } }
                // An approval listed after the detail opened (a cold start, an unlock): its run's cwd rule is read then.
                readCwdRule()
                // A request that comes to name another document fetches it again.
                loadDocument()
            }
        }
        viewModelScope.launch { items.items.collect { l -> local.update { it.copy(items = l.sortedBy { i -> i.name.lowercase() }) } } }
        // (§4 "The approvals indicator" 9) While an answer is on its way, a tap for another request waits for it to settle, so
        // that replacing this screen does not end the answer; once it has settled the tap goes ahead. What the answer came to, shown
        // only here, makes the tapped request go over this screen, not in its place: one collector, which flags the outcome before
        // it releases the hold, so the waiting tap never sees the hold gone and the outcome not yet flagged.
        viewModelScope.launch {
            local.map { it.busy to it.showsOutcome }.distinctUntilChanged().collect { (busy, outcome) ->
                if (outcome != showsOutcome) ApprovalsDeciding.outcomeShown(key, outcome)
                showsOutcome = outcome
                if (busy && !holdsTaps) ApprovalsDeciding.hold(key) else if (!busy && holdsTaps) ApprovalsDeciding.release(key)
                holdsTaps = busy
            }
        }
        if (items.load.value == ListLoad.NOT_LOADED) viewModelScope.launch { runCatching { items.refresh() } }
        // A session request: whether it renews a live session comes from the device list, read now (§6.8 step 3). The
        // read never holds the request back: if it fails the request is shown as a first request.
        if ((local.value.approval as? Approval.DeviceRequest)?.deviceId != null) {
            viewModelScope.launch {
                try {
                    devices.refresh()
                    local.update { it.copy(deviceListRead = true) }
                } catch (_: VaultFailure) {
                    // Nothing is logged or shown: the request is a first request, until a later read succeeds (a
                    // `sync.event` of kind `device.session` re-reads the list in the repository).
                    devices.load.first { it == ListLoad.LOADED }
                    local.update { it.copy(deviceListRead = true) }
                }
            }
        }
        // A critical-item request from the list has only the payload's hash: fetch the payload (§10.13).
        val a = local.value.approval
        if (a is Approval.CriticalUse && a.payload.isEmpty()) {
            viewModelScope.launch {
                try {
                    repo.loadCriticalUse(a.requestId)
                } catch (e: VaultFailure) {
                    local.update { it.copy(error = e.kind, errorCode = e.shownCode) }
                }
            }
        }
    }

    init {
        // A failure about a session that then ended has nothing left to retry: cleared on that change only, so a failure
        // recorded after the session had already passed is still shown.
        viewModelScope.launch {
            var live = false
            // The triggers are the hold, the list's load state, the list and the clock's view of the session; the session
            // itself is read from `devices.devices` when one fires (the manager sets the list before it says LOADED), not
            // from `uiState`, which may not have caught up yet.
            combine(
                uiState.map { it.held },
                devices.load,
                devices.devices,
                uiState.map { it.renewalUntil != null },
            ) { _, _, _, _ -> }.collect {
                // While held, or before the list is read again, nothing is known: the hold clears the list although the
                // session is only suspended. `live` stays as it was, so a real end during the hold is seen once it lifts.
                // Read live, not from the combined values: the hold is set before the list is cleared.
                if (isHeld() || devices.load.value != ListLoad.LOADED) return@collect
                val now = Renewal.expiresAt(local.value.approval, devices.devices.value, local.value.deviceListRead, Instant.now()) != null
                if (live && !now) local.update { it.copy(endFailure = null) }
                live = now
            }
        }
        // The hold closes a confirmation: nothing is ended while held (§6.8).
        viewModelScope.launch {
            uiState.map { it.held }.distinctUntilChanged().collect { held ->
                if (held) local.update { it.copy(confirmEnd = false) }
            }
        }
    }

    private companion object {
        /** How long a `not_found` waits for the withdrawal's sync event before it reads as an ordinary closed request. */
        const val WITHDRAWN_WAIT_MS = 2_000L

        /** The app's own refusal to approve a challenge with a document that is not shown whole (never sent). */
        const val CODE_DOCUMENT_NOT_SHOWN = "document_not_shown"
    }
}

/**
 * The approval found another document than the one shown (`document_not_fetched`, then other bytes): nothing was approved
 * and the screen shows what it has now from the start; no failure is said for it.
 */
private class DocumentRestarted : Exception()
