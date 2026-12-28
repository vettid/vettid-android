package com.vettid.core.data.social

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Connections and invitations (VAULT-MESSAGING §6.4, §10.4). Every failure is
 * a [com.vettid.core.data.vault.VaultFailure].
 */
@Suppress("TooManyFunctions")
interface ConnectionsRepository {
    /** The vault's connections, as last read (refreshed on connection events). */
    val connections: StateFlow<List<ConnectionInfo>>

    /** Member authentication per connection id (§10.4). */
    val authentication: StateFlow<Map<String, AuthenticationState>>

    suspend fun refresh()

    suspend fun connection(id: String): ConnectionInfo

    /** The invite lifetimes the relay allows (§6.4: never above its open-token and claim limits). */
    suspend fun inviteTtls(): List<InviteTtl>

    suspend fun createInvite(ttl: InviteTtl): InviteInfo

    suspend fun outstandingInvites(): List<OutstandingInvite>

    suspend fun cancelInvite(inviteId: String)

    /**
     * Accepts a pasted or opened link or a scanned QR code (every form of §6.4; see
     * [InviteLinks]): an outgoing request, or [AcceptedConnection.exists] when this
     * vault is already connected to (or requesting) the inviter.
     */
    suspend fun acceptInvite(text: String): AcceptedConnection

    suspend fun setFavorite(id: String, favorite: Boolean)

    suspend fun remove(id: String)

    /** Asks the connection's member to prove presence (§10.4); returns the request id. */
    suspend fun requestAuthentication(id: String, context: String?): String

    /** Mutes or unmutes the connection's asks (`connection.asks.mute`, VAULT-MESSAGING 0.23.0 §10.4.1). */
    suspend fun setAsksMuted(id: String, muted: Boolean)

    /** Resumes the connection's paused asks and clears its cooldowns (`connection.asks.resume`, §10.4.1). */
    suspend fun resumeAsks(id: String)
}

/** Messages with connections (§10.5). */
@Suppress("TooManyFunctions") // a conversation's pages, sends and deletes
interface MessagesRepository {
    /** One entry per active connection with messages or not, and per one out of reach with messages; newest conversation first. */
    val conversations: StateFlow<List<ConversationSummary>>

    /** The messages with one connection, oldest first, as loaded and as they arrive. */
    fun messages(connectionId: String): Flow<List<MessageInfo>>

    /**
     * Why the quiet reload after an unlock or a passed check could not load every conversation, or null: cleared by a
     * good reload and a lock. The Messages screen shows it with a retry.
     */
    val reloadFailure: StateFlow<com.vettid.core.data.vault.VaultFailure?>

    /** Whether a reload of the conversations is running (any caller): the list shows it is loading, not failed. */
    val reloading: StateFlow<Boolean>

    /** Reloads every conversation (`message.list` per connection); every one is tried, the first failure is thrown after. */
    suspend fun refreshConversations()

    /** Reloads one conversation's newest page (VAULT-MESSAGING 0.32.0 §10.5.2), keeping older pages already loaded. */
    suspend fun load(connectionId: String)

    /** Whether older messages than those loaded remain in the vault (`next_before`, §10.5.2). */
    fun olderAvailable(connectionId: String): Flow<Boolean>

    /**
     * Loads the next older page of the conversation (the member scrolled to its top). A position the vault no
     * longer holds starts again from the newest page; `response_too_large` (§8.1) is a [com.vettid.core.data.vault.VaultFailure].
     */
    suspend fun loadOlder(connectionId: String)

    /** Sends [text] (1 byte to 16 KiB in UTF-8). */
    suspend fun send(connectionId: String, text: String): MessageInfo

    /** Marks every unread incoming message of the conversation read (the vault sends read receipts). */
    suspend fun markRead(connectionId: String)

    /** Deletes a message on this vault only (the connection keeps its copy). */
    suspend fun delete(connectionId: String, messageId: String)

    /** Whether the conversation's newest page was read since the vault opened: before that, other messages may exist unknown here. */
    fun loaded(connectionId: String): Flow<Boolean>

    /**
     * What the member has seen of a conversation now, to ask whether to delete it: the messages held up to the last of
     * [shown] (those the chat displayed). Null when none was, or while the conversation is not [loaded]. With
     * [SeenConversation.notShown] there is one to look at first: nothing can be deleted before.
     */
    fun seen(connectionId: String, shown: Set<String>): SeenConversation?

    /** The chat displays the messages [ids] (other keys do no harm). */
    fun displayed(connectionId: String, ids: Collection<String>)

    /**
     * Deletes the conversation on this vault only, up to the last message the member had seen (`message.delete` with
     * `through`, VAULT-MESSAGING 0.101.4 §7.5), older ones never loaded included; what came after it, or was not seen, stays.
     * On a failure nothing is dropped from this phone; when it cannot be told what was seen (`CONFLICT`), nothing is deleted
     * and the conversation shows what the vault has.
     */
    suspend fun deleteConversation(seen: SeenConversation)

    companion object {
        /** `message.send` limit (§10.5). */
        const val MAX_TEXT_BYTES = 16 * 1024
    }
}

/** Decisions the member makes (ANDROID-PLAN §4 Approvals). */
@Suppress("TooManyFunctions")
interface ApprovalsRepository {
    /** Everything waiting for a decision, newest first. */
    val approvals: StateFlow<List<Approval>>

    /**
     * Connection requests that ended without a connection, by request id
     * (`pending_id` incoming, `connection_id` outgoing), as this app learned it.
     */
    val requestEnds: StateFlow<Map<String, RequestEnd>>

    /** Requests the other member declined (0.10.5), oldest first, until [dismissPeerDecline]. */
    val peerDeclines: StateFlow<List<PeerDecline>>

    /** The member has seen that the other member declined [requestId]: it is not shown again. */
    suspend fun dismissPeerDecline(requestId: String)

    /**
     * Why the last read of the open asks (`pending.list`, §10.4.2) failed, or null: set on a failure (a held vault has the kind
     * [com.vettid.core.data.vault.FailureKind.OWNER_CHECK_REQUIRED]), cleared by a good read and a lock
     * (`unsupported_type` is a failure like any other). The quiet reads after an unlock and a passed check set it too, so
     * no failure is silent.
     */
    val pendingReadFailure: StateFlow<com.vettid.core.data.vault.VaultFailure?>

    /** Re-reads what the vault lists (connection, grant and critical-item requests) and drops expired requests. */
    suspend fun refreshApprovals()

    /** Re-reads the connection requests (`connection.request.list`, §10.4). */
    suspend fun refreshRequests()

    /**
     * **Not now** on a location request (ANDROID-PLAN §4 "Location", L1b): nothing is sent (the vault has no decline); the request
     * leaves the list and stays away until the vault is locked (it ends by itself after 24 hours).
     */
    suspend fun dismissLocationRequest(requestId: String) = Unit

    /** Approves an incoming request (the inviter's side) after comparing the safety code. */
    suspend fun approveConnection(pendingId: String)

    suspend fun declineConnection(pendingId: String)

    /** Approves this vault's outgoing request (the accepter's side) after comparing the safety code. */
    suspend fun approveOutgoing(connectionId: String)

    /** Declines this vault's outgoing request; the vault tells the inviter's vault (`connection.declined`, 0.10.5). */
    suspend fun declineOutgoing(connectionId: String)

    /**
     * Fetches a critical-item request's payload (`critical-secret-use.get`, §10.13)
     * when the app has only its hash; it is shown only if it matches the hash.
     */
    suspend fun loadCriticalUse(requestId: String)

    /**
     * (VAULT-MESSAGING 0.80.0 §10.4) The `request_id`s of sign-in and approval challenges the challenger withdrew
     * (`connection.authenticate.decided{withdrawn: true}`) that this app knew: their screens say so instead of "decided
     * elsewhere". Memory only; cleared when the vault is not open.
     */
    val withdrawn: StateFlow<Set<String>> get() = NO_WITHDRAWN

    /**
     * (ANDROID-PLAN §4 "The approvals indicator" 9, GC #20099) What the last answer from this phone to each request still
     * listed came to, by its `key`, when it did not simply succeed; and [AnswerOutcome.ASKED_AGAIN] for a request the vault
     * referred again, until this phone answers it. Memory only: gone when the request leaves the list, at a lock and at the hold.
     */
    val answerOutcomes: StateFlow<Map<String, AnswerOutcome>> get() = NO_OUTCOMES

    /** The last answer to the listed request [key] came to [outcome] (null: it succeeded, nothing to say). Not kept once unlisted. */
    fun noteAnswer(key: String, outcome: AnswerOutcome?) = Unit

    /**
     * Opens the credential's unlock window with [password] and signs the challenge (§10.4) in the purpose form, sending no
     * document hash. Refused ([com.vettid.core.data.vault.FailureKind.OTHER], `document_not_shown`, before the unlock window
     * opens and with nothing sent) for a challenge held with a document (0.89.0 "Approval documents"), which is approved
     * only over its document from the screen that showed it. A challenge this app no longer holds (which may carry one) is
     * never approved here either: it fails as the vault's `not_found` reads ([com.vettid.core.data.vault.FailureKind.NOT_FOUND],
     * "no longer waiting"), with nothing opened or sent.
     */
    suspend fun approveAuthentication(requestId: String, password: String)

    /**
     * Fetches the document of [request], a challenge that carries one (`connection.authenticate.document`), and checks it
     * against what the vault said of it (VAULT-MESSAGING 0.89.0 §10.4 "Approval documents"): a
     * [ApprovalDocument.Check.Refused] means it cannot be shown, and the request can only be denied. A vault failure is
     * thrown; `not_found` (the ask ended) also drops the ask.
     */
    suspend fun authenticationDocument(request: Approval.Authentication): ApprovalDocument.Check

    /**
     * Opens the credential's unlock window with [password] and signs the challenge in the document form over [document],
     * the document the screen showed whole: its `document_sha256` is of exactly the fetched bytes. When the vault answers
     * `document_not_fetched`, the document is fetched again: the same bytes are approved again, once; anything else comes
     * back as [DocumentApproval.Changed], nothing approved and the request still open. Every other refusal is thrown and
     * leaves the request open (`not_found` drops it).
     */
    suspend fun approveAuthentication(request: Approval.Authentication, password: String, document: ApprovalDocument): DocumentApproval

    suspend fun denyAuthentication(requestId: String)

    /** Approves the grantable entries ([Approval.GrantRequest.grantable]) or denies the request. */
    suspend fun decideGrant(requestId: String, approve: Boolean)

    /**
     * Decides a grant request entry by entry (§10.12 `grant.decide`): the [GrantDecision.items] indexes granted,
     * category entries answered with the member's item, and the uses and lifetime the member chose.
     */
    suspend fun decideGrant(requestId: String, decision: GrantDecision)

    /**
     * One use of a critical item, consented with the credential password (§10.13). Returns the status the connection
     * receives (`ok`, `unsuitable`, `unavailable`); a wrong password leaves the request pending (`bad_password`).
     */
    suspend fun approveCriticalUse(requestId: String, password: String): String?

    suspend fun denyCriticalUse(requestId: String)

    /** Includes [include] and declines [decline], items of one share rule's decision (§10.12). */
    suspend fun decideShare(ruleId: String, include: List<String>, decline: List<String>)

    /** Declines a desktop's or agent's request (§6.8). */
    suspend fun declineDeviceRequest(key: String)

    /** Rejects a pairing entry this phone can't check (`device.pair.reject` with its `ref`); never approves anything. */
    suspend fun rejectPairingRequest(key: String): Unit =
        throw com.vettid.core.data.vault.VaultFailure(com.vettid.core.data.vault.FailureKind.NOT_SUPPORTED)

    /**
     * Approves a desktop's or agent's request (ANDROID-PLAN 0.1.116 AA5): a session request with [seconds]
     * (`device.session.approve`), a held approval (`approval.decide{approve: true}`) whose answer is in
     * [DeviceDecision.result]. A request the vault no longer knows is dropped and thrown as the vault's failure.
     */
    suspend fun approveDeviceRequest(key: String, seconds: Int? = null): DeviceDecision =
        throw com.vettid.core.data.vault.VaultFailure(com.vettid.core.data.vault.FailureKind.NOT_SUPPORTED)

    /**
     * A device's access ended or the device was removed here (ANDROID-PLAN 0.1.53 AA1): its waiting requests are gone
     * (the vault declined them, §6.8), so its entries leave the list at once.
     */
    suspend fun dropDeviceRequests(deviceId: String) {}
}

/** What approving a device request came to: a session's end ([expiresAt]), or a held approval's `result`. */
class DeviceDecision(val result: String? = null, val expiresAt: java.time.Instant? = null) {
    override fun toString(): String = "DeviceDecision(result=$result)"
}

private val NO_WITHDRAWN: StateFlow<Set<String>> = kotlinx.coroutines.flow.MutableStateFlow(emptySet())
private val NO_OUTCOMES: StateFlow<Map<String, AnswerOutcome>> = kotlinx.coroutines.flow.MutableStateFlow(emptyMap())

/** (GC #20099) What a request's last answer came to, as its row in the Approvals list says (owner-approved texts, #22416). */
enum class AnswerOutcome {
    /** The answer may not have reached the vault: "Your answer wasn't sent. Open it to try again." */
    NOT_SENT,

    /** The vault refused it for a reason the request's screen explains: "Your answer wasn't accepted. Open it to see why." */
    NOT_ACCEPTED,

    /** The vault referred the request again (§6.8 step 4): "Asked again. Open it to answer." */
    ASKED_AGAIN,
    ;

    companion object {
        /** The failures where the answer may not have reached the vault; every other one was the vault's refusal. */
        private val UNSENT = setOf(
            com.vettid.core.data.vault.FailureKind.NETWORK,
            com.vettid.core.data.vault.FailureKind.NO_RESPONSE,
            com.vettid.core.data.vault.FailureKind.VAULT_UNAVAILABLE,
            com.vettid.core.data.vault.FailureKind.SERVICE_PAUSED,
            com.vettid.core.data.vault.FailureKind.ROUTE_PENDING,
            // The member API refused this phone's session, or its release manifest could not be had: nothing went on.
            com.vettid.core.data.vault.FailureKind.UNAUTHORIZED,
            com.vettid.core.data.vault.FailureKind.MANIFEST_UNAVAILABLE,
        )

        /**
         * [kind] with its [code]: a lock on its way (`lock_pending`) held the answer back. Every other failure is one the request's
         * screen explains ("see why"), the app's own refusals before sending included.
         */
        fun of(kind: com.vettid.core.data.vault.FailureKind, code: String? = null): AnswerOutcome =
            if (kind in UNSENT || code == com.vettid.core.data.vault.ReleaseUpdateManager.CODE_LOCK_PENDING) NOT_SENT else NOT_ACCEPTED
    }
}
