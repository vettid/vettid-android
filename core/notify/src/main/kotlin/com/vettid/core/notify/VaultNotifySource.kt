package com.vettid.core.notify

import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.feed.FeedNames
import com.vettid.core.data.feed.VoteTitles
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.CredentialAlarm
import com.vettid.core.data.vault.OwnerCheckState
import com.vettid.core.data.vault.OwnerCheckView
import com.vettid.core.data.vault.VaultManager
import com.vettid.core.data.votes.VotesRepository
import com.vettid.core.vault.FeedItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * True only when [votes]' list was read and applied: false when it could not be read (locked, held, no answer) and when a
 * lock or hold voided the read while it was out, so that the names are never taken as the vault's state after the item.
 */
internal suspend fun votesReadAfresh(votes: VotesRepository): Boolean = try {
    votes.refresh()
} catch (_: com.vettid.core.data.vault.VaultFailure) {
    false
}

/** [NotifySource] over the app's [VaultManager]: the feed, the phase and the owner check, names from the caches. */
class VaultNotifySource(
    private val vault: VaultManager,
    scope: CoroutineScope,
    override val covered: StateFlow<Boolean>,
    private val coveredNow: () -> Boolean = { covered.value },
    /** The resources for a photo's text ("Photo", "Photo: <caption>"). */
    private val res: () -> android.content.res.Resources? = { null },
) : NotifySource {
    override val arrivals: Flow<FeedItem> = vault.feed.arrivals
    override val items: StateFlow<List<FeedItem>> = vault.feed.items
    override fun coveredNow(): Boolean = coveredNow.invoke()

    /** Open, not held or due, and no update of the vault's release required first (Rule 3, the release gate: [shellOpen]). */
    override val open: StateFlow<Boolean> = combine(vault.phase, vault.ownerCheck.ownerCheck, vault.releaseUpdate.required, ::shellOpen)
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** [open] from its sources now: the feed tells what it held during the release check once [required] is false. */
    override fun openNow(): Boolean = shellOpen(vault.phase.value, vault.ownerCheck.ownerCheck.value, vault.releaseUpdate.required.value)
    override val lockedElsewhere: StateFlow<Boolean> = vault.lockedElsewhere
    override val idleLocked: StateFlow<com.vettid.core.data.vault.IdleLocked?> = vault.ownerCheck.idleLocked
    override val ownerCheck: StateFlow<OwnerCheckView?> = vault.ownerCheck.ownerCheck
    override val alarm: StateFlow<CredentialAlarm?> = vault.alarm

    /** The connections' names in memory changed: a `connection.added` posted before its name was known is named then. */
    override val connectionsChanged: Flow<Unit> = vault.social.connections.map { }

    /** The votes list read afresh (review 1, M3): [votesReadAfresh]. */
    override suspend fun refreshVotes(): Boolean = votesReadAfresh(vault.votes)

    override fun names(): FeedNames = FeedNames(
        connections = vault.social.connections.value.associateBy { it.id },
        items = vault.items.items.value.associate { it.itemId to it.name },
        approvals = vault.social.approvals.value.associateBy { it.key },
        // Vote titles from the list in memory (ANDROID-PLAN 0.1.102): the second line of a vote item, never a choice.
        votes = vault.votes.votes.value.mapNotNull { v ->
            AccountNames.isolateOrNull(v.title)?.let { VoteTitles.key(v.connectionId, v.proposalId) to it }
        }.toMap(),
        votesGaveUp = FeedNames.votesGaveUp(vault.votes.votes.value),
        devices = FeedNames.deviceNames(vault.devices.devices.value),
        pairingName = FeedNames.pairingName(vault.pairing.state.value),
        pairingPendingId = FeedNames.pairingPendingId(vault.pairing.state.value),
    )

    /** A photo's notification says "Photo" and, with previews on, its caption; never the image or the thumbnail. */
    override suspend fun messageText(connectionId: String, messageId: String): String? {
        val m = vault.social.messages(connectionId).first().firstOrNull { it.messageId == messageId && !it.outgoing }
        return m?.let { notifyMessageText(it.text, it.attachment != null, res()) }
    }
}

/**
 * Whether the notifications may speak of the open vault: unlocked, not held or due (§3.6.3), and no update of its release
 * required first (Rule 3, the release gate): then only the update is shown, and nothing posts.
 */
internal fun shellOpen(phase: AppPhase, check: OwnerCheckView?, releaseRequired: Boolean): Boolean =
    phase == AppPhase.Unlocked && (check == null || check.state == OwnerCheckState.OK) && !releaseRequired

/**
 * A received message's text for a notification: the first line that shows something, cleaned and isolated
 * (VAULT-MESSAGING 0.76.0 §10.8 step 6); "Photo" for a photo with nothing to show; null for a text with nothing to show.
 */
internal fun notifyMessageText(text: String, photo: Boolean, r: android.content.res.Resources?): String? {
    val line = AccountNames.firstLineIsolated(text)
    return when {
        !photo || r == null -> line
        line == null -> r.getString(R.string.notify_photo)
        else -> r.getString(R.string.notify_photo_caption, line)
    }
}

/** A notification's tap, handed from the launcher activity to the shell: an item to open, or Settings → Notifications. */
class NotificationOpenInbox(
    /** An item notification was tapped (it goes by itself): the notifier stops tracking its tag, so a cover-up cannot bring it back. */
    private val onItemTapped: (String) -> Unit = {},
) {
    sealed interface Open {
        data class Item(val itemId: String) : Open

        data object Settings : Open

        /** A connection's page (the stalled-location notice). */
        data class Connection(val connectionId: String) : Open
    }

    private val flow = MutableStateFlow<Open?>(null)
    val pending: StateFlow<Open?> = flow.asStateFlow()

    fun offer(o: Open) {
        if (o is Open.Item) onItemTapped(o.itemId)
        flow.value = o
    }

    fun consume() {
        flow.value = null
    }

    /** [tap] was taken: cleared only if it is still the one waiting (a newer tap that came meanwhile stays). */
    fun consume(tap: Open) {
        flow.compareAndSet(tap, null)
    }

    /**
     * The member locked the vault on this phone, or this phone is wiped: a tap not yet taken is dropped, so it never opens
     * anything at a later unlock. A lock the phone only learns of (the vault locked itself or elsewhere), a cold start and a
     * tap made while locked keep it until the unlock: the tap that woke the app may come just before such a lock is seen.
     */
    fun vaultClosed() {
        flow.value = null
    }

    companion object {
        private val ID_SHAPE = Regex("[A-Za-z0-9._:-]{1,128}")

        /**
         * Whether [id] has the shape of a vault id. Another app can send the launcher activity any extra; one that does not have
         * this shape is not offered.
         */
        fun plausibleId(id: String?): Boolean = id != null && ID_SHAPE.matches(id)
    }
}
