package com.vettid.core.testing

import com.vettid.core.data.social.AcceptedConnection
import com.vettid.core.data.social.Approval
import com.vettid.core.data.social.AskState
import com.vettid.core.data.social.ApprovalsRepository
import com.vettid.core.data.social.ApprovalDocument
import com.vettid.core.data.social.AuthenticationState
import com.vettid.core.data.social.DocumentApproval
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.data.social.ConnectionsRepository
import com.vettid.core.data.social.GrantDecision
import com.vettid.core.data.social.ConversationSummary
import com.vettid.core.data.social.InviteInfo
import com.vettid.core.data.social.InviteLinks
import com.vettid.core.data.social.InviteTtl
import com.vettid.core.data.social.MessageInfo
import com.vettid.core.data.social.MessagesRepository
import com.vettid.core.data.social.OutstandingInvite
import com.vettid.core.data.social.PeerDecline
import com.vettid.core.data.social.RequestEnd
import com.vettid.core.data.social.RequestState
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.time.Instant

/**
 * TEST ONLY. In-memory connections, messages and approvals for ViewModel
 * tests, like [FakeVault]: every call is recorded in [calls]; [fail] makes the
 * next call of a name throw.
 */
@Suppress("TooManyFunctions")
class FakeSocial : ConnectionsRepository, MessagesRepository, ApprovalsRepository {
    val calls = mutableListOf<String>()
    val fail = mutableMapOf<String, VaultFailure>()
    var lastPassword: String? = null
    var lastText: String? = null
    var acceptResult = AcceptedConnection("conn-new", "Inviter")
    var ttls = InviteTtl.entries.toList()
    var invite = InviteInfo("01JINVITE0000000000000000A", "link", "{}", Instant.parse("2026-10-04T12:10:00Z"), remote = false)
    var outstanding = listOf<OutstandingInvite>()
    private var seq = 0

    override val connections = MutableStateFlow<List<ConnectionInfo>>(emptyList())
    override val authentication = MutableStateFlow<Map<String, AuthenticationState>>(emptyMap())
    val messageMap = MutableStateFlow<Map<String, List<MessageInfo>>>(emptyMap())
    override val approvals = MutableStateFlow<List<Approval>>(emptyList())
    override val requestEnds = MutableStateFlow<Map<String, RequestEnd>>(emptyMap())
    override val peerDeclines = MutableStateFlow<List<PeerDecline>>(emptyList())
    override val withdrawn = MutableStateFlow<Set<String>>(emptySet())

    /** (GC #20099) Every [noteAnswer], in order; [answerOutcomes] holds what is noted. */
    val notedAnswers = mutableListOf<Pair<String, com.vettid.core.data.social.AnswerOutcome?>>()
    override val answerOutcomes = MutableStateFlow<Map<String, com.vettid.core.data.social.AnswerOutcome>>(emptyMap())

    override fun noteAnswer(key: String, outcome: com.vettid.core.data.social.AnswerOutcome?) {
        notedAnswers += key to outcome
        answerOutcomes.value = if (outcome == null) answerOutcomes.value - key else answerOutcomes.value + (key to outcome)
    }
    override val pendingReadFailure = MutableStateFlow<com.vettid.core.data.vault.VaultFailure?>(null)
    override val reloading = MutableStateFlow(false)
    override val reloadFailure = MutableStateFlow<com.vettid.core.data.vault.VaultFailure?>(null)
    override val conversations = MutableStateFlow<List<ConversationSummary>>(emptyList())

    /** Connections whose newest page counts as not read yet (their rows are not loaded); set before [seed]. */
    val notLoaded = mutableSetOf<String>()

    /** Sets the connections and messages and recomputes [conversations]. */
    fun seed(connections: List<ConnectionInfo>, messages: Map<String, List<MessageInfo>> = emptyMap()) {
        this.connections.value = connections
        messageMap.value = messages
        recompute()
    }

    private fun recompute() {
        conversations.value = summaries()
    }

    private fun summaries() = connections.value.filter { it.state == ConnectionState.ACTIVE }.map { c ->
        val l = messageMap.value[c.id].orEmpty()
        ConversationSummary(c, l.lastOrNull(), l.count { !it.outgoing && !it.read }, loaded = c.id !in notLoaded)
    }.sortedByDescending { it.last?.sentAt ?: Instant.EPOCH }

    private fun call(name: String) {
        calls += name
        fail.remove(name)?.let { throw it }
    }

    /** Runs at every [refresh], to play what the vault's list says by then (e.g. a connection that turns out to be a service). */
    var onRefresh: (() -> Unit)? = null

    override suspend fun refresh() {
        call("refresh")
        onRefresh?.invoke()
    }

    override suspend fun connection(id: String): ConnectionInfo {
        call("connection")
        return connections.value.firstOrNull { it.id == id } ?: throw VaultFailure(FailureKind.NOT_FOUND)
    }

    override suspend fun inviteTtls(): List<InviteTtl> {
        call("inviteTtls")
        return ttls
    }

    override suspend fun createInvite(ttl: InviteTtl): InviteInfo {
        call("createInvite")
        return invite.copy(remote = ttl.remote)
    }

    override suspend fun outstandingInvites(): List<OutstandingInvite> {
        call("outstandingInvites")
        return outstanding
    }

    override suspend fun cancelInvite(inviteId: String) {
        call("cancelInvite")
        outstanding = outstanding.filterNot { it.inviteId == inviteId }
    }

    override suspend fun acceptInvite(text: String): AcceptedConnection {
        call("acceptInvite")
        lastText = text
        when (InviteLinks.parse(text)) {
            is InviteLinks.Parsed.Ok -> Unit
            InviteLinks.Parsed.Expired -> throw VaultFailure(FailureKind.INVITE_EXPIRED)
            InviteLinks.Parsed.NotAConnection -> throw VaultFailure(FailureKind.INVITE_NOT_CONNECTION)
            InviteLinks.Parsed.Invalid -> if (text != "test-link") throw VaultFailure(FailureKind.INVITE_INVALID)
        }
        return acceptResult
    }

    private fun edit(id: String, f: (ConnectionInfo) -> ConnectionInfo) =
        connections.update { l -> l.map { if (it.id == id) f(it).copy(version = it.version + 1) else it } }.also { recompute() }

    override suspend fun setFavorite(id: String, favorite: Boolean) {
        call("setFavorite")
        edit(id) { it.copy(favorite = favorite) }
    }

    override suspend fun remove(id: String) {
        call("remove")
        connections.update { l -> l.filterNot { it.id == id } }
    }

    override suspend fun requestAuthentication(id: String, context: String?): String {
        call("requestAuthentication")
        authentication.update { it + (id to AuthenticationState(id, lastResult = "requested")) }
        return "auth-request"
    }

    override suspend fun setAsksMuted(id: String, muted: Boolean) {
        call("asksMute:$id:$muted")
        connections.value = connections.value.map { if (it.id == id) it.copy(asks = (it.asks ?: AskState()).muted(muted)) else it }
    }

    override suspend fun resumeAsks(id: String) {
        call("asksResume:$id")
        connections.value = connections.value.map { if (it.id == id) it.copy(asks = (it.asks ?: AskState()).resumed()) else it }
    }

    override fun messages(connectionId: String): Flow<List<MessageInfo>> = messageMap.map { it[connectionId].orEmpty() }

    override suspend fun refreshConversations() {
        // As the real manager: every caller's failure is the one reload failure, cleared by a good reload.
        try {
            call("refreshConversations")
            reloadFailure.value = null
        } catch (e: com.vettid.core.data.vault.VaultFailure) {
            reloadFailure.value = e
            throw e
        }
    }

    override suspend fun load(connectionId: String) = call("load")

    /** Older pages per connection, served newest page first by [loadOlder] (each page oldest first). */
    val olderPages = mutableMapOf<String, ArrayDeque<List<MessageInfo>>>()
    private val olderFlow = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /** Announces (or not) older messages for [connectionId], as the vault's `next_before` does. */
    fun setOlder(connectionId: String, pages: List<List<MessageInfo>>) {
        olderPages[connectionId] = ArrayDeque(pages)
        olderFlow.update { it + (connectionId to pages.isNotEmpty()) }
    }

    override fun olderAvailable(connectionId: String): Flow<Boolean> = olderFlow.map { it[connectionId] == true }

    override suspend fun loadOlder(connectionId: String) {
        call("loadOlder")
        val q = olderPages[connectionId] ?: return
        val page = q.removeFirstOrNull() ?: return
        messageMap.update { it + (connectionId to page + it[connectionId].orEmpty()) }
        olderFlow.update { it + (connectionId to q.isNotEmpty()) }
        recompute()
    }

    override suspend fun send(connectionId: String, text: String): MessageInfo {
        call("send")
        lastText = text
        val m = MessageInfo(
            connectionId,
            "m${++seq}",
            true,
            text,
            Instant.parse("2026-10-04T12:00:00Z").plusSeconds(seq.toLong()),
            false,
            false,
        )
        messageMap.update { it + (connectionId to it[connectionId].orEmpty() + m) }
        recompute()
        return m
    }

    /** While set, a [markRead] waits for it before it marks what was unread when it was asked. */
    var markReadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun markRead(connectionId: String) {
        call("markRead")
        val ids = messageMap.value[connectionId].orEmpty().map { it.messageId }.toSet()
        markReadGate?.await()
        messageMap.update { map ->
            map + (connectionId to map[connectionId].orEmpty().map { if (it.messageId in ids) it.copy(read = true) else it })
        }
        recompute()
    }

    override suspend fun delete(connectionId: String, messageId: String) {
        call("delete")
        messageMap.update { map -> map + (connectionId to map[connectionId].orEmpty().filterNot { it.messageId == messageId }) }
    }

    /** Conversations whose newest page was not read ([loaded] false). */
    val unread = MutableStateFlow<Set<String>>(emptySet())

    override fun loaded(connectionId: String): Flow<Boolean> = unread.map { connectionId !in it }

    /** What each [deleteConversation] was asked to delete. */
    val deletedConversations = mutableListOf<com.vettid.core.data.social.SeenConversation>()

    override fun seen(connectionId: String, shown: Set<String>): com.vettid.core.data.social.SeenConversation? {
        val held = messageMap.value[connectionId].orEmpty().map { it.messageId }
        val last = held.indexOfLast { it in shown }
        if (last < 0 || connectionId in unread.value) return null
        val upTo = held.take(last + 1)
        val ids = upTo.takeWhile { it !in above || it in shown }
        val notShown = upTo.getOrNull(ids.size)
        return com.vettid.core.data.social.SeenConversation(connectionId, ids.toSet(), oldestLoaded = null, notShown)
    }

    /** Messages a later read put above ones already here, not displayed since. */
    val above = mutableSetOf<String>()

    override fun displayed(connectionId: String, ids: Collection<String>) {
        above -= ids.toSet()
    }

    override suspend fun deleteConversation(seen: com.vettid.core.data.social.SeenConversation) {
        call("deleteConversation")
        deletedConversations += seen
        messageMap.value += seen.connectionId to messageMap.value[seen.connectionId].orEmpty().filterNot { it.messageId in seen.seen }
    }

    override suspend fun refreshApprovals() = call("refreshApprovals")

    override suspend fun refreshRequests() = call("refreshRequests")

    private fun drop(key: String) = approvals.update { l -> l.filterNot { it.key == key } }

    private fun approved(key: String) = approvals.update { l ->
        l.map {
            when {
                it.key != key -> it
                it is Approval.ConnectionRequest -> it.copy(state = RequestState.APPROVED)
                it is Approval.OutgoingRequest -> it.copy(state = RequestState.APPROVED)
                else -> it
            }
        }
    }

    override suspend fun approveConnection(pendingId: String) {
        call("approveConnection")
        approved("connection:$pendingId")
    }

    /** The other member declined request [id] (0.10.5): it ends and the member is told once. */
    fun peerDeclined(id: String, name: String?, outgoing: Boolean) {
        drop(if (outgoing) "outgoing:$id" else "connection:$id")
        requestEnds.update { it + (id to RequestEnd.PEER_DECLINED) }
        peerDeclines.update { it + PeerDecline(id, name, outgoing, Instant.parse("2026-10-05T12:00:00Z")) }
    }

    override suspend fun dismissPeerDecline(requestId: String) {
        call("dismissPeerDecline")
        peerDeclines.update { l -> l.filterNot { it.requestId == requestId } }
    }

    override suspend fun declineConnection(pendingId: String) {
        call("declineConnection")
        drop("connection:$pendingId")
        requestEnds.update { it + (pendingId to RequestEnd.DECLINED) }
    }

    override suspend fun approveOutgoing(connectionId: String) {
        call("approveOutgoing")
        approved("outgoing:$connectionId")
    }

    override suspend fun declineOutgoing(connectionId: String) {
        call("declineOutgoing")
        drop("outgoing:$connectionId")
        requestEnds.update { it + (connectionId to RequestEnd.DECLINED) }
    }

    /** Payloads [loadCriticalUse] returns, by request id. */
    val criticalPayloads = mutableMapOf<String, String>()

    override suspend fun loadCriticalUse(requestId: String) {
        call("loadCriticalUse")
        val p = criticalPayloads[requestId] ?: return
        approvals.update { l -> l.map { if (it is Approval.CriticalUse && it.requestId == requestId) it.copy(payload = p) else it } }
    }

    override suspend fun approveAuthentication(requestId: String, password: String) {
        call("approveAuthentication")
        // As SocialManager: a challenge held with a document is approved only over it (0.89.0 §10.4), and one not held at
        // all (it may carry one) fails as the vault's not_found.
        val held = approvals.value.firstOrNull { it.key == "auth:$requestId" } as? Approval.Authentication
            ?: throw VaultFailure(FailureKind.NOT_FOUND, "not_found")
        if (held.hasDocument) throw VaultFailure(FailureKind.OTHER, "document_not_shown")
        lastPassword = password
        drop("auth:$requestId")
    }

    /** What [authenticationDocument] answers (VAULT-MESSAGING 0.89.0 §10.4 "Approval documents"). */
    var authDocument: ApprovalDocument.Check = ApprovalDocument.Check.Refused(ApprovalDocument.Failure.HASH)

    /** What [approveAuthentication] over a document answers; only [DocumentApproval.Approved] takes the ask out. */
    var documentApproval: DocumentApproval = DocumentApproval.Approved

    /** When set, [approveAuthentication] over a document waits for it before it answers (to order it against other work). */
    var documentApprovalGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun authenticationDocument(request: Approval.Authentication): ApprovalDocument.Check {
        call("authenticationDocument")
        return authDocument
    }

    override suspend fun approveAuthentication(
        request: Approval.Authentication,
        password: String,
        document: ApprovalDocument,
    ): DocumentApproval {
        call("approveAuthenticationDocument")
        lastPassword = password
        documentApprovalGate?.await()
        if (documentApproval == DocumentApproval.Approved) drop("auth:${request.requestId}")
        return documentApproval
    }

    override suspend fun denyAuthentication(requestId: String) {
        call("denyAuthentication")
        drop("auth:$requestId")
    }

    override suspend fun decideGrant(requestId: String, approve: Boolean) {
        call(if (approve) "approveGrant" else "denyGrant")
        drop("grant:$requestId")
    }

    /** What [approveCriticalUse] answers (§10.13 status). */
    var criticalStatus: String? = "ok"
    var lastGrant: GrantDecision? = null

    override suspend fun approveCriticalUse(requestId: String, password: String): String? {
        call("approveCriticalUse")
        lastPassword = password
        drop("critical:$requestId")
        return criticalStatus
    }

    override suspend fun decideGrant(requestId: String, decision: GrantDecision) {
        call("decideGrant")
        lastGrant = decision
        drop("grant:$requestId")
    }

    override suspend fun denyCriticalUse(requestId: String) {
        call("denyCriticalUse")
        drop("critical:$requestId")
    }

    /** The last split share decision: (included, declined). */
    var lastShare: Pair<List<String>, List<String>>? = null

    override suspend fun decideShare(ruleId: String, include: List<String>, decline: List<String>) {
        call("decideShare")
        lastShare = include to decline
        drop("share:$ruleId")
    }

    override suspend fun dismissLocationRequest(requestId: String) {
        call("dismissLocationRequest:$requestId")
        drop("location:$requestId")
    }

    override suspend fun declineDeviceRequest(key: String) {
        call("declineDeviceRequest")
        drop(key)
    }

    /** The key of the last pairing entry rejected (AA5). */
    var lastPairingReject: String? = null

    override suspend fun rejectPairingRequest(key: String) {
        call("rejectPairingRequest")
        lastPairingReject = key
        drop(key)
    }

    /** The last approved device request: its key and the length sent (AA5). */
    var lastDeviceApproval: Pair<String, Int?>? = null

    /** What [approveDeviceRequest] answers. */
    var deviceDecision = com.vettid.core.data.social.DeviceDecision(result = "ok")

    /** When set, [approveDeviceRequest] waits for it once called: the answer is on its way. */
    var deviceApprovalGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun approveDeviceRequest(key: String, seconds: Int?): com.vettid.core.data.social.DeviceDecision {
        call("approveDeviceRequest")
        deviceApprovalGate?.await()
        lastDeviceApproval = key to seconds
        drop(key)
        return deviceDecision
    }

    companion object {
        /**
         * A connection titled "[first] [last]" (the names on the peer's account, VAULT-MESSAGING 0.18.0 §10.8), with
         * [first] also as its self-asserted display name.
         */
        fun connection(
            id: String,
            first: String,
            favorite: Boolean = false,
            state: ConnectionState = ConnectionState.ACTIVE,
            last: String = "Doe",
        ) = ConnectionInfo(
            id = id,
            name = first,
            state = state,
            favorite = favorite,
            firstName = first,
            lastName = last,
            createdAt = Instant.parse("2026-10-01T09:00:00Z"),
        )

        fun message(conn: String, id: String, text: String, outgoing: Boolean, read: Boolean = outgoing, minute: Long = 0) =
            MessageInfo(
                conn,
                id,
                outgoing,
                text,
                Instant.parse("2026-10-04T12:00:00Z").plusSeconds(minute * 60),
                delivered = true,
                read = read,
            )
    }
}
