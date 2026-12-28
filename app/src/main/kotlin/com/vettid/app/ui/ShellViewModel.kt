package com.vettid.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.data.feed.FeedBadge
import com.vettid.core.data.feed.FeedRepository
import com.vettid.core.data.prefs.NotificationMode
import com.vettid.core.data.prefs.PreferencesRepository
import com.vettid.core.data.presence.PresenceRepository
import com.vettid.core.data.presence.PresenceState
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.notify.NotificationOpenInbox
import com.vettid.core.notify.NotifyVisibility
import com.vettid.core.notify.Visible
import com.vettid.core.vault.FeedItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import com.vettid.core.data.social.ApprovalsRepository
import com.vettid.core.data.social.InviteLinkInbox
import com.vettid.core.data.social.MessagesRepository
import com.vettid.core.data.social.OpenApprovalRules
import com.vettid.core.data.social.OpenApprovals
import com.vettid.core.data.social.deadlineClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import com.vettid.core.data.vault.ProfileRepository
import com.vettid.core.data.votes.VoteRules
import com.vettid.core.data.votes.VotesRepository
import com.vettid.core.data.wallet.WalletAccess
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The drawer's counts: approvals waiting, conversations with unread messages. */
data class ShellBadges(
    val approvals: Int = 0,
    val unread: Int = 0,
    /** Open votes not yet voted on (ANDROID-PLAN 0.1.102); the Votes entry shows only with [votesShown]. */
    val votes: Int = 0,
    val votesShown: Boolean = false,
    /** The vault has wallets (ANDROID-PLAN §4 "Wallet"; never in a build without the wallet): the Wallet entry shows (W1c-2). */
    val walletShown: Boolean = false,
)

/** A refused change of the member's status: the failure and the vault code it may name (shown with `failureText`). */
data class PresenceFailure(val kind: com.vettid.core.data.vault.FailureKind, val code: String?)

/** The app shell (drawer badges, the Notifications bell, invitation links the app was opened with). */
@HiltViewModel
@Suppress("LongParameterList", "TooManyFunctions") // injected: what the shell shows comes from each of these; one small call per event
class ShellViewModel @Inject constructor(
    private val approvals: ApprovalsRepository,
    messages: MessagesRepository,
    private val invites: InviteLinkInbox,
    profiles: ProfileRepository,
    private val feed: FeedRepository,
    private val prefs: PreferencesRepository,
    private val taps: NotificationOpenInbox,
    private val visibility: NotifyVisibility,
    votes: VotesRepository,
    wallet: WalletAccess,
    private val presence: PresenceRepository,
    private val devices: com.vettid.core.data.devices.DevicesRepository? = null,
    // Scan to add items (GC #22684); a default for the tests that build the shell by hand.
    private val snackLinks: com.vettid.core.data.items.SnackLinkInbox = com.vettid.core.data.items.SnackLinkInbox(),
    private val connections: com.vettid.core.data.social.ConnectionsRepository? = null,
) : ViewModel() {
    /** The clock of the approvals' deadlines; tests set a virtual one before the first read. */
    @androidx.annotation.VisibleForTesting
    internal var clock: () -> java.time.Instant = java.time.Instant::now

    /** A notification's tap waiting for the shell (ANDROID-PLAN 0.1.23). */
    val tap: StateFlow<NotificationOpenInbox.Open?> = taps.pending

    /** [tap] was taken: a newer tap that came meanwhile stays (#472 round, Opus L). */
    fun tapTaken(tap: NotificationOpenInbox.Open) = taps.consume(tap)

    /** The asks waiting now: a batch's notification leads to the ones that are still open. */
    fun openAsks() = approvals.approvals.value

    /**
     * Where a tapped notification's [item] leads, as the Notifications screen opens it: `device.update_needed` opens its
     * device's page only if the device list has it (GC #7254), this phone never. A tap usually finds the list unread (memory
     * only, cleared at a lock and a hold): it is read first, for at most [DEVICES_WAIT_MS]; a read that fails or takes longer
     * opens the list. A storage item of a service opens the service's page, as it has no chat: the connections are waited for
     * the same way.
     */
    suspend fun tapTarget(item: FeedItem): com.vettid.core.data.feed.FeedTarget {
        val d = devices
        if (item.kind == KIND_UPDATE_NEEDED && d != null && d.load.value != com.vettid.core.data.items.ListLoad.LOADED) {
            withTimeoutOrNull(DEVICES_WAIT_MS) {
                try {
                    d.refresh()
                } catch (_: com.vettid.core.data.vault.VaultFailure) {
                    // the list opens instead
                }
            }
        }
        val ids = d?.devices?.value.orEmpty().filterNot { it.thisPhone }.map { it.id }
        return com.vettid.core.data.feed.FeedKinds.target(item, openAsks(), ids, isService(item))
    }

    private suspend fun isService(item: FeedItem): Boolean {
        val c = connections?.connections
        if (c == null || item.connectionId == null || !com.vettid.core.data.feed.FeedKinds.isStorage(item.kind)) return false
        val list = c.value.ifEmpty { withTimeoutOrNull(DEVICES_WAIT_MS) { c.first { it.isNotEmpty() } }.orEmpty() }
        return list.any { it.id == item.connectionId && it.service }
    }

    /** The tapped item, read (not waiting for the answer); waits a little for the feed after a cold start. */
    /** Whether the feed holds the item now (a tap whose item is not there yet waits for it, #472 recheck 4). */
    fun hasItem(itemId: String): Boolean = feed.items.value.any { it.itemId == itemId }

    suspend fun openItem(itemId: String): FeedItem? {
        val list = withTimeoutOrNull(ITEM_WAIT_MS) { feed.items.first { l -> l.any { it.itemId == itemId } } }
        val item = list?.firstOrNull { it.itemId == itemId }
        if (item != null) feed.markReadQuietly(itemId)
        return item
    }

    /** The screen in front, for the notifications ("nothing about what is on screen"); null in the background. */
    fun setVisible(v: Visible?) = visibility.set(v)

    /**
     * Notifications (ANDROID-PLAN 0.1.23, §9 question 13): [ask] the permission once when a mode other than Off is
     * in effect; [note] the one-time "VettID now notifies you in the background" while the mode was never chosen.
     */
    data class NotifyPrompt(val ask: Boolean = false, val note: Boolean = false)

    val notifyPrompt: StateFlow<NotifyPrompt> = prefs.preferences.map { p ->
        val on = p.effectiveNotificationMode != NotificationMode.OFF
        NotifyPrompt(ask = on && !p.notificationsAsked, note = on && p.notificationMode == null && !p.notificationsNoteShown)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, NotifyPrompt())

    fun permissionAsked() {
        viewModelScope.launch { prefs.setNotificationsAsked() }
    }

    fun noteShown() {
        viewModelScope.launch { prefs.setNotificationsNoteShown() }
    }

    /** The bell's count (ANDROID-PLAN 0.1.23): unread feed items, red while one is urgent. */
    val feedBadge: StateFlow<FeedBadge> = feed.badge

    /** The member's own profile photo (§10.8, base64) for the avatar tile and the account sheet; null for none. */
    val photo: StateFlow<String?> = profiles.profile.map { it?.photo }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * The member's own status for the avatar sheet's row (ANDROID-PLAN §4 "Presence"); null until the policy is read (and
     * after a lock or the hold).
     */
    val presenceState: StateFlow<PresenceState?> =
        presence.policy.map { p -> p?.state }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The sheet's picker: the same `presence.set` as Settings → Privacy → Presence. A refused change leaves the row as it was. */
    fun setPresenceState(state: PresenceState) {
        if (presenceBusyFlow.value) return
        presenceFailure.value = null
        presenceBusyFlow.value = true
        viewModelScope.launch {
            try {
                presence.update { it.copy(state = state) }
            } catch (e: VaultFailure) {
                // The row keeps the state the vault still has, and the sheet says why: a failed "Invisible" must not look done.
                presenceFailure.value = PresenceFailure(e.kind, e.shownCode)
            } finally {
                presenceBusyFlow.value = false
            }
        }
    }

    private val presenceBusyFlow = MutableStateFlow(false)

    /** A status pick is on its way to the vault: the sheet's row waits. */
    val presenceBusy: StateFlow<Boolean> = presenceBusyFlow.asStateFlow()

    /** The sheet opened: an earlier refusal is not shown again. */
    fun presenceErrorSeen() {
        presenceFailure.value = null
    }

    private val presenceFailure = MutableStateFlow<PresenceFailure?>(null)

    /** The last refused status pick of the avatar sheet, until the next pick. */
    val presenceError: StateFlow<PresenceFailure?> = presenceFailure.asStateFlow()

    /** An opened invitation link waiting for the connect flow. */
    val inviteLink: StateFlow<String?> = invites.link

    fun inviteLinkTaken() = invites.consume()

    /** A `vettid://add-items#…` link waiting for the scan-to-add screen, which takes it (GC #22684). */
    val snackLink: StateFlow<String?> = snackLinks.link

    private val resumes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The app came back to the front: the approvals' clock reads the time again (a sleep stops in deep sleep). */
    fun resumed() {
        resumes.tryEmit(Unit)
    }

    /**
     * The open approvals (ANDROID-PLAN §4 "The approvals indicator" 1, 3, 5): the indicator's count and countdown, and the
     * drawer badge's count (one source, 8). Recounted at each deadline and at the start of each last 2 minutes by
     * [deadlineClock] (one sleep to the next, no polling), and on [resumed].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val openApprovals: StateFlow<OpenApprovals> = approvals.approvals
        .flatMapLatest { list ->
            deadlineClock(flowOf(OpenApprovalRules.changesAt(list)), resumes, { clock() }).map { now -> OpenApprovalRules.of(list, now) }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, OpenApprovals())

    /** (Owner b, GC #20067) Send holds a typed, unsigned payment: the shell's ways out that would drop it ask first. */
    val sendDraft: StateFlow<Boolean> = wallet.sendDraft

    val badges: StateFlow<ShellBadges> = combine(
        openApprovals,
        messages.conversations,
        combine(votes.votes, votes.reconnect, VoteRules::entry),
        wallet.shown,
    ) { a, c, v, w ->
        ShellBadges(
            approvals = a.count,
            unread = unreadConversations(c),
            votes = v.badge,
            votesShown = v.shown,
            walletShown = w,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ShellBadges())

    // Last in the class: every property above is set before this runs (InitOrderSourceTest).
    init {
        viewModelScope.launch { runCatching { profiles.refreshProfile() } }
    }

    private companion object {
        const val ITEM_WAIT_MS = 10_000L
        const val DEVICES_WAIT_MS = 3_000L
        const val KIND_UPDATE_NEEDED = "device.update_needed"
    }
}

/** The Messages badge: conversations with unread messages. A service is never listed there, so it never counts (ANDROID-PLAN 0.1.90). */
internal fun unreadConversations(c: List<com.vettid.core.data.social.ConversationSummary>): Int =
    c.count { it.unread > 0 && !it.connection.service }
