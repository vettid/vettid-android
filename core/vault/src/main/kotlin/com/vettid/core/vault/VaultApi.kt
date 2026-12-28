package com.vettid.core.vault

import com.vettid.core.crypto.Base64s
import com.vettid.core.crypto.Bytes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Duration

/**
 * One function per VAULT-MESSAGING §10 type the v1 app sends (lifecycle,
 * credential, items, tags, profile, settings, share rules, connections and
 * invitations, blocks, member authentication, messaging, approvals of
 * desktop sessions, grants and critical-item uses, audit and feed), plus
 * typed Flows of the events it receives. Errors are [VaultOpException]
 * with the spec's code. Critical operations ask for the credential
 * password and run as credential operations (§3.5.3).
 */
@Suppress("TooManyFunctions")
class VaultApi(
    val device: VaultDevice,
    /** (Release R, §11.14.7) Whether the vault normalizes passwords to NFC; false for a vault before release R. */
    normalizePasswords: () -> Boolean = { false },
) {
    private val cred = CredentialOps(device, normalizePasswords)

    /** The credential operations, for the extension files of later releases ([pinChange], [secretRenew]). */
    internal val credentialOps: CredentialOps get() = cred

    private fun <T> JsonObject.decode(s: KSerializer<T>): T = VaultJson.decode(s, this)

    private suspend fun op(type: String, body: JsonObjectBuilder.() -> Unit = {}): JsonObject = device.op(type, buildJsonObject(body))

    // --- event flows (§9.1, §10) ---

    fun events(type: String): Flow<VaultMessage> = device.events.filter { it.type == type }

    /** `message.new`: incoming and (from other devices) outgoing messages. */
    val messages: Flow<Message> get() = events("message.new").map { it.body.decode(Message.serializer()) }

    /** `connection.request.pending`: a connection asks to be approved (its handshake has checked out). */
    val connectionRequests: Flow<IncomingRequest>
        get() = events("connection.request.pending").map { it.body.decode(IncomingRequest.serializer()) }

    /** `connection.request.outgoing`: the safety code of this vault's outgoing request (0.10.3). */
    val outgoingRequests: Flow<OutgoingRequest>
        get() = events("connection.request.outgoing").map { it.body.decode(OutgoingRequest.serializer()) }

    /** `connection.event`: added, removed, stale, rekeyed, reconnected, failed, profile. */
    val connectionEvents: Flow<ConnectionEvent> get() = events("connection.event").map { it.body.decode(ConnectionEvent.serializer()) }

    /** `sync.event`: side effects of the owner's other devices (§10.1). */
    val syncEvents: Flow<SyncEvent> get() = events("sync.event").map { SyncEvent(VaultJson.str(it.body, "kind") ?: "", it.body) }

    /** `feed.event`: new activity items. */
    val feedEvents: Flow<FeedItem> get() = events("feed.event").map { it.body.decode(FeedItem.serializer()) }

    /** `vault.held` (§3.6.3): the vault is held (or the app gated); content-free counts. */
    val held: Flow<HeldNotice> get() = events("vault.held").map { it.body.decode(HeldNotice.serializer()) }

    /** The approvals the app shows (§4 Approvals): connection requests, grants, critical-item uses, share decisions, held requests. */
    val approvals: Flow<VaultMessage>
        get() = device.events.filter { it.type in APPROVAL_TYPES }

    // --- lifecycle (§10.2) ---

    suspend fun enrollConfirm() {
        op("vault.enroll.confirm")
    }

    /**
     * `vault.status`. Its `unlock_id` (release L) becomes this device's current one ([VaultDevice.unlockId]), unless
     * the device learned of another opening while the answer was on its way.
     */
    suspend fun status(): VaultStatusInfo {
        // (Release L) Applied only if no opening came between the request and its answer (VaultDevice.openingMark).
        val mark = device.openingMark()
        return op("vault.status").decode(VaultStatusInfo.serializer()).also { device.noteUnlockId(it.unlockId, mark) }
    }

    /** `account.get` (§10.2, §11.13, 0.15.0): the member's account snapshot from the member API, display only. */
    suspend fun accountGet(): AccountView = op("account.get").decode(AccountView.serializer())

    /**
     * Locks the vault (it answers, then sends vault.locking). Deposited **once** and with an `exp`: never from the
     * outbox, so a lock that could not be delivered is not delivered by a later flush, and the vault drops one that
     * reaches it more than [validFor] after it was asked. A lock must never land on a vault the member has opened
     * again since. Throws without an answer within [timeout]; the caller decides what follows.
     *
     * (0.29.0, release L) With [unlockId] a bound lock, `vault.lock {unlock_id}`: the vault locks only if it names its
     * current unlock, and otherwise answers `stale_lock` ([VaultOpException], [CODE_STALE_LOCK]) and does nothing.
     * Without it, `{}`: carried out as before L. [validFor] is at most 60 s (§8.6).
     */
    suspend fun lock(timeout: Duration = LOCK_ANSWER, validFor: Duration = LOCK_VALID, unlockId: String? = null) {
        val body = if (unlockId == null) VaultDevice.EMPTY else buildJsonObject { put("unlock_id", unlockId) }
        device.opOnce("vault.lock", body, timeout = timeout, exp = device.clockNow().plus(validFor.coerceAtMost(LOCK_VALID_MAX)))
    }

    /**
     * Deletes the vault (§12.5) with the PIN and the credential password
     * (the holder's credential operation). Irreversible: the UI confirms first.
     */
    suspend fun deleteVault(pin: String, password: String?) {
        val payload: JsonObjectBuilder.() -> Unit = {
            put("pin", pin)
            password?.let { put("password", it) }
        }
        val extra: JsonObjectBuilder.() -> Unit = { put("confirm", "delete my vault") }
        if (device.hasCredential()) cred.credOp("vault.delete", payload, extra = extra) else cred.sealedOp("vault.delete", payload, extra)
        device.forget()
    }

    /**
     * The daily owner check (§3.6.1): the PIN and the credential password sealed together to one UTK, with the
     * blob (a credential operation: the CEK rotates and the new blob is kept and acked). [hold] `false` with an
     * optional [holdOffUntil] (RFC 3339, at most 30 days ahead) turns the hold off (§3.6.7); `true` turns it on.
     */
    suspend fun ownerCheck(pin: String, password: String, hold: Boolean? = null, holdOffUntil: String? = null): OwnerCheckPassed =
        cred.credOp(TYPE_OWNER_CHECK, {
            put("pin", pin)
            put("password", password)
            hold?.let { put("hold", it) }
            holdOffUntil?.let { put("hold_off_until", it) }
        }).first.decode(OwnerCheckPassed.serializer())

    /**
     * Changes the account's first and last name (§10.8, 0.18.0): the PIN, the credential password and the two names
     * sealed together to one UTK, with the blob, checked as an owner check is (the CEK rotates; the deadline does
     * not move). Returns the stored request (`pending`); the member API's outcome arrives in the account snapshot.
     * `too_soon` carries `{allowed_after}` in the error body; the other refusals are the owner check's.
     */
    suspend fun accountNameSet(pin: String, password: String, firstName: String, lastName: String): NameRequest {
        val o = cred.credOp(TYPE_ACCOUNT_NAME_SET, {
            put("pin", pin)
            put("password", password)
            put("first_name", firstName)
            put("last_name", lastName)
        }).first
        val r = o["request"] as? JsonObject ?: throw VaultStateException("account.name.set without request")
        return r.decode(NameRequest.serializer())
    }

    // --- credential (§10.6) ---

    /**
     * Creates the Protean Credential under [password] and keeps the blob (enrollment, §3.5.7). (0.33.0, release R)
     * With [pin] the vault verifies it against its unlock key and arms recovery; a weak password is `weak_password`.
     */
    suspend fun credentialCreate(password: String, pin: String? = null) {
        cred.sealedOp("credential.create", {
            pin?.let { put("pin", it) }
            put("password", password)
        })
    }

    suspend fun credentialFetch() = cred.fetchLocking()

    suspend fun credentialVersion(): CredentialInfo = op("credential.version").decode(CredentialInfo.serializer())

    /** Opens the unlock window (§3.5.3); returns its expiry. */
    suspend fun credentialUnlock(password: String): String =
        VaultJson.str(cred.credOp("credential.unlock", { put("password", password) }).first, "expires_at") ?: ""

    suspend fun credentialLock() {
        op("credential.lock")
    }

    /**
     * Rotates the credential key (and the vault's ik and kem, §3.4). [alarmOpen]: a clone alarm is open, so the held blob
     * is checked against `credential.version` first and refreshed when superseded (vettid.org #358,
     * [CredentialOps.rotate]); a `rotation_required` or `credential_frozen` answer gets the same check and one retry.
     */
    suspend fun credentialRotate(password: String, alarmOpen: Boolean = false) {
        cred.rotate({ put("password", password) }, alarmOpen)
    }

    // No `credential.delete` (VAULT-MESSAGING 0.15.2): a credential goes only with the vault (`vault.delete`);
    // starting over with a new one is a recovery's `credential.reset`.

    /** A recovering app authenticates with the password and takes over the credential (§11.11.5). */
    suspend fun credentialRecover(password: String) {
        cred.sealedOp("credential.recover", { put("password", password) })
        device.endRecovery()
    }

    /**
     * After a direct transfer (§6.7.1 step 5): fetches the blob the vault kept
     * (`credential.get`), confirms it (`credential.ack`) and fills the UTK pool
     * (`credential.utk.get`).
     */
    suspend fun credentialTakeOver() {
        cred.fetchLocking()
        cred.keep(op("credential.utk.get"))
    }

    // --- direct transfer, the old app's side (§6.7.1, §10.3) ---

    /** `device.transfer.create`: the QR link (pairing kind `p`, TTL 10 minutes) for the new phone. */
    suspend fun transferCreate(): TransferOffer = op("device.transfer.create").let { o ->
        TransferOffer(
            VaultJson.str(o, "transfer_id") ?: throw VaultStateException("transfer without id"),
            VaultJson.str(o, "link") ?: throw VaultStateException("transfer without link"),
            VaultJson.str(o, "exp"),
        )
    }

    /**
     * Waits for `device.transfer.pending{transfer_id, name, sas, signer?, signer_changed?}`: the new app's
     * handshake checked out. (0.27.0, §11.7.1) `signer` is the attested class of the new app's signer and
     * `signer_changed` whether it differs from the vault's binding; both absent from an older vault or for iOS.
     */
    suspend fun awaitTransferPending(transferId: String, timeout: Duration): TransferPending =
        device.awaitEvent("device.transfer.pending", timeout) { VaultJson.str(it, "transfer_id") == transferId }
            .let { TransferPending.of(transferId, it.body) }

    /** `device.transfer.reject`: cancels the transfer before or after the scan. */
    suspend fun transferReject(transferId: String) {
        op("device.transfer.reject") { put("transfer_id", transferId) }
    }

    /** Answers a clone alarm (§3.5.9): [mine] = "that was me". Returns the alarm's new state. */
    suspend fun credentialAlarmConfirm(alarmId: String, mine: Boolean): String? = VaultJson.str(
        op("credential.alarm.confirm") {
            put("alarm_id", alarmId)
            put("mine", mine)
        },
        "state",
    )

    /** Changes the vault PIN (§10.6). */
    suspend fun pinChange(pin: String, newPin: String) {
        op("pin.change") {
            put("pin", pin)
            put("new_pin", newPin)
        }
    }

    // --- items (§10.7) ---

    private fun JsonObjectBuilder.content(c: ItemContent) {
        put("name", c.name)
        c.category?.let { put("category", it) }
        c.template?.let { put("template", it) }
        c.fields?.let { fs -> put("fields", VaultJson.json.encodeToJsonElement(ListSerializer(ItemField.serializer()), fs)) }
        c.notes?.let { put("notes", it) }
        if (c.keepNotes) put("keep_notes", true)
    }

    private fun JsonObjectBuilder.tags(tags: List<String>) = putJsonArray("tags") { tags.forEach { add(JsonPrimitive(it)) } }

    /** Creates ([itemId] null) or replaces a `data` or `secret` item; [tags] null leaves them as they are. */
    suspend fun itemPut(
        content: ItemContent,
        sensitivity: String? = null,
        tags: List<String>? = null,
        itemId: String? = null,
        version: Long? = null,
    ): ItemRef =
        op("item.put") {
            itemId?.let { put("item_id", it) }
            version?.let { put("version", it) }
            sensitivity?.let { put("sensitivity", it) }
            tags?.let { tags(it) }
            content(content)
        }.decode(ItemRef.serializer())

    /** Creates or replaces a `critical` item with the credential password; the content and id travel UTK-sealed (§10.7). */
    suspend fun itemPutCritical(
        password: String,
        content: ItemContent,
        tags: List<String>? = null,
        itemId: String? = null,
        version: Long? = null,
    ): ItemRef =
        cred.credOp(
            "item.put",
            {
                put("password", password)
                put("item", buildJsonObject { content(content) })
                itemId?.let { put("item_id", it) }
            },
            extra = {
                put("sensitivity", "critical")
                version?.let { put("version", it) }
                tags?.let { tags(it) }
            },
        ).first.decode(ItemRef.serializer())

    /**
     * What an `item.put` would do to sharing (§10.7 Dry run, 0.21.0): `{version?, shares, withdrawals}`, changing
     * nothing. Never carries content: an older vault, which knows no `dry_run`, refuses a put without `name`
     * (`bad_request`) instead of saving anything.
     */
    suspend fun itemPutDryRun(
        itemId: String? = null,
        version: Long? = null,
        sensitivity: String? = null,
        tags: List<String>? = null,
    ): JsonObject = op("item.put") {
        put("dry_run", true)
        itemId?.let { put("item_id", it) }
        version?.let { put("version", it) }
        sensitivity?.let { put("sensitivity", it) }
        tags?.let { tags(it) }
    }

    suspend fun itemGet(itemId: String): Item = op("item.get") { put("item_id", itemId) }.decode(Item.serializer())

    /** A `secret` (or `data`) item with its values; [fields] narrows it. */
    suspend fun itemReveal(itemId: String, fields: List<String>? = null): Item = op("item.reveal") {
        put("item_id", itemId)
        fields?.let { f -> putJsonArray("fields") { f.forEach { add(JsonPrimitive(it)) } } }
    }.decode(Item.serializer())

    /**
     * A `critical` item's values, sealed by the vault to a one-time reply key
     * (§3.5.4): `{"fields": [{field_id, value}], "notes"?}`. Wipe it after use.
     */
    suspend fun itemRevealCritical(password: String, itemId: String, pin: String? = null): Revealed {
        val (o, rk, id) = cred.credOp(
            "item.reveal",
            {
                put("password", password)
                put("item_id", itemId)
                // (0.56.0, §10.18) The item of a wallet that has a spending limit: the PIN with the password (`pin_required`).
                pin?.let { put("pin", it) }
            },
            reply = true,
            extra = { put("item_id", itemId) },
        )
        val sealed = VaultJson.str(o, "values_sealed") ?: throw VaultStateException("item.reveal without values_sealed")
        return Revealed(o, cred.open(rk!!, id, sealed))
    }

    suspend fun itemList(
        tags: List<String>? = null,
        match: String? = null,
        category: String? = null,
        sensitivity: String? = null,
        after: String? = null,
        limit: Int? = null,
    ): ItemPage =
        op("item.list") {
            tags?.let { tags(it) }
            match?.let { put("match", it) }
            category?.let { put("category", it) }
            sensitivity?.let { put("sensitivity", it) }
            after?.let { put("after", it) }
            limit?.let { put("limit", it) }
        }.decode(ItemPage.serializer())

    suspend fun itemTag(itemId: String, version: Long, tags: List<String>): Long = VaultJson.long(
        op("item.tag") {
            put("item_id", itemId)
            put("version", version)
            tags(tags)
        },
        "version",
    ) ?: 0

    /** Changes sensitivity; to or from `critical` needs the password (apps warn before an item leaves critical). */
    suspend fun itemSensitivity(itemId: String, version: Long, sensitivity: String, password: String? = null): Long {
        val o = if (password == null) {
            op("item.sensitivity") {
                put("item_id", itemId)
                put("version", version)
                put("sensitivity", sensitivity)
            }
        } else {
            cred.credOp(
                "item.sensitivity",
                {
                    put("password", password)
                    put("item_id", itemId)
                },
                extra = {
                    put("item_id", itemId)
                    put("version", version)
                    put("sensitivity", sensitivity)
                },
            ).first
        }
        return VaultJson.long(o, "version") ?: 0
    }

    /** Deletes an item; a critical item needs the password. */
    suspend fun itemDelete(itemId: String, password: String? = null) {
        if (password == null) {
            op("item.delete") { put("item_id", itemId) }
        } else {
            cred.credOp(
                "item.delete",
                {
                    put("password", password)
                    put("item_id", itemId)
                },
                extra = { put("item_id", itemId) },
            )
        }
    }

    // --- tags, profile, settings (§10.8) ---

    suspend fun tagList(after: String? = null, limit: Int? = null): TagPage = op("tag.list") {
        after?.let { put("after", it) }
        limit?.let { put("limit", it) }
    }.decode(TagPage.serializer())

    suspend fun tagSet(
        version: Long,
        tag: String,
        color: String? = null,
        icon: String? = null,
        description: String? = null,
    ): Long = VaultJson.long(
        op("tag.set") {
            put("version", version)
            put("tag", tag)
            color?.let { put("color", it) }
            icon?.let { put("icon", it) }
            description?.let { put("description", it) }
        },
        "version",
    ) ?: 0

    suspend fun tagDelete(version: Long, tag: String, dryRun: Boolean = false): JsonObject = op("tag.delete") {
        put("version", version)
        put("tag", tag)
        if (dryRun) put("dry_run", true)
    }

    suspend fun tagMerge(version: Long, from: List<String>, into: String, dryRun: Boolean = false): JsonObject = op("tag.merge") {
        put("version", version)
        putJsonArray("from") { from.forEach { add(JsonPrimitive(it)) } }
        put("into", into)
        if (dryRun) put("dry_run", true)
    }

    suspend fun profileGet(): Profile = op("profile.get").decode(Profile.serializer())

    /** [name] or [photo] "" removes it. Never names the core (`first_name`, `last_name`, `ik`): it is read-only (§10.8). */
    suspend fun profileSet(version: Long, name: String? = null, photo: String? = null): Long = VaultJson.long(
        op("profile.set") {
            put("version", version)
            name?.let { put("name", it) }
            photo?.let { put("photo", it) }
        },
        "version",
    ) ?: 0

    suspend fun settingsGet(): Settings = op("settings.get").decode(Settings.serializer())

    suspend fun settingsSet(version: Long, set: Map<String, JsonElement>): Long = VaultJson.long(
        op("settings.set") {
            put("version", version)
            put("set", JsonObject(set))
        },
        "version",
    ) ?: 0

    // --- share rules (§10.12) ---

    /** Creates or replaces a share rule ([rule] as §10.12: subject, tags, match, mode, ...); returns the rule or a dry run's matches. */
    suspend fun shareRuleSet(rule: JsonObject): JsonObject = device.op("share.rule.set", rule)

    suspend fun shareRuleList(connectionId: String? = null, agentId: String? = null, after: String? = null): JsonObject =
        op("share.rule.list") {
            connectionId?.let { put("connection_id", it) }
            agentId?.let { put("agent_id", it) }
            after?.let { put("after", it) }
        }

    suspend fun shareRuleDelete(ruleId: String) {
        op("share.rule.delete") { put("rule_id", ruleId) }
    }

    /** Includes [include] and declines [decline], items of one rule, in one change (§10.12, 0.21.0). */
    suspend fun shareDecide(ruleId: String, include: List<String>, decline: List<String>): JsonObject = op("share.decide") {
        put("rule_id", ruleId)
        if (include.isNotEmpty()) putJsonArray("include") { include.forEach { add(JsonPrimitive(it)) } }
        if (decline.isNotEmpty()) putJsonArray("decline") { decline.forEach { add(JsonPrimitive(it)) } }
    }

    /**
     * The items waiting for the member's share decisions (§10.12 `share.pending.list`, 0.21.0): `{pending: [{rule_id,
     * subject, item_id, name, category, sensitivity, at}], next?}`, sorted by rule, then item.
     */
    suspend fun sharePendingList(
        ruleId: String? = null,
        connectionId: String? = null,
        agentId: String? = null,
        after: String? = null,
        limit: Int? = null,
    ): JsonObject = op("share.pending.list") {
        ruleId?.let { put("rule_id", it) }
        connectionId?.let { put("connection_id", it) }
        agentId?.let { put("agent_id", it) }
        after?.let { put("after", it) }
        limit?.let { put("limit", it) }
    }

    // --- connections (§10.4) ---

    /** The relay's limits: invite lifetimes above `open_token_max_lifetime_seconds` or `claim_ttl_seconds` are not offered (§6.4). */
    suspend fun relayLimits() = device.relayLimits()

    /** [ttlSeconds]: 600, 3600, 86400 or 604800. */
    suspend fun inviteCreate(
        ttlSeconds: Int = INVITE_TTL_DEFAULT): Invite = op("connection.invite.create",
    ) { put("ttl_seconds", ttlSeconds) }.decode(Invite.serializer())

    suspend fun inviteList(): JsonObject = op("connection.invite.list")

    suspend fun inviteCancel(inviteId: String) {
        op("connection.invite.cancel") { put("invite_id", inviteId) }
    }

    /**
     * Accepts an invitation (the bare payload, §6.4): an outgoing request in
     * state `waiting`, whose safety code follows in `connection.request.outgoing`
     * (0.10.3). A vault already connected to the inviter, or with an outgoing
     * request to it, answers `exists` with `{connection_id}` ([VaultOpException.body]).
     */
    suspend fun inviteAccept(link: String): AcceptedInvite =
        op("connection.invite.accept") { put("link", link) }.decode(AcceptedInvite.serializer())

    /** Approves an incoming request (the inviter's side) after comparing the safety code. */
    suspend fun connectionApprove(pendingId: String) {
        op("connection.approve") { put("pending_id", pendingId) }
    }

    /** Declines an incoming request (any state; since 0.10.5 the vault tells the peer when it can, §6.4). */
    suspend fun connectionDecline(pendingId: String) {
        op("connection.decline") { put("pending_id", pendingId) }
    }

    /** Approves this vault's outgoing request (the accepter's side, 0.10.2); `bad_request` while it is `waiting`. */
    suspend fun outgoingApprove(connectionId: String) {
        op("connection.approve") { put("connection_id", connectionId) }
    }

    /** Declines this vault's outgoing request, in any state, `waiting` included (0.10.4). */
    suspend fun outgoingDecline(connectionId: String) {
        op("connection.decline") { put("connection_id", connectionId) }
    }

    /**
     * Pending incoming and outgoing requests with their safety codes (§10.4):
     * `{incoming: [...], outgoing: [...]}`, entries as [IncomingRequest] and [OutgoingRequest].
     */
    suspend fun requestList(): JsonObject = op("connection.request.list")

    suspend fun connectionList(): List<Connection> =
        VaultJson.decode(ListSerializer(Connection.serializer()), op("connection.list")["connections"] ?: JsonArray(emptyList()))

    suspend fun connectionGet(
        connectionId: String): Connection = op("connection.get",
    ) { put("connection_id", connectionId) }.decode(Connection.serializer())

    /** The owner's own metadata; at least one change; "" clears alias or note. Returns the new version. */
    suspend fun connectionUpdate(
        connectionId: String,
        version: Long,
        alias: String? = null,
        note: String? = null,
        tags: List<String>? = null,
        favorite: Boolean? = null,
        archived: Boolean? = null,
    ): Long = VaultJson.long(
        op("connection.update") {
            put("connection_id", connectionId)
            put("version", version)
            alias?.let { put("alias", it) }
            note?.let { put("note", it) }
            tags?.let { tags(it) }
            favorite?.let { put("favorite", it) }
            archived?.let { put("archived", it) }
        },
        "version",
    ) ?: 0

    suspend fun connectionRemove(connectionId: String) {
        op("connection.remove") { put("connection_id", connectionId) }
    }

    /** Blocks a connection or a pending request's sender; returns the block id. */
    suspend fun blockAdd(connectionId: String? = null, pendingId: String? = null, note: String? = null): String = VaultJson.str(
        op("block.add") {
            connectionId?.let { put("connection_id", it) }
            pendingId?.let { put("pending_id", it) }
            note?.let { put("note", it) }
        },
        "block_id",
    ) ?: ""

    suspend fun blockRemove(blockId: String) {
        op("block.remove") { put("block_id", blockId) }
    }

    suspend fun blockList(): JsonObject = op("block.list")

    /** Asks a connection's member to prove presence (§10.4); returns the request id. */
    suspend fun authenticateRequest(connectionId: String, context: String? = null): String = VaultJson.str(
        op("connection.authenticate.request") {
            put("connection_id", connectionId)
            context?.let { put("context", it) }
        },
        "request_id",
    ) ?: ""

    /**
     * Signs a challenge with the credential key (the unlock window must be open: credentialUnlock first).
     * (VAULT-MESSAGING 0.89.0 §10.4 "Approval documents") [documentSha256]: standard base64 of the SHA-256 of the document
     * this device fetched and showed, so that the vault signs the document form; `document_not_fetched` when this device
     * has not fetched that document, `bad_request` for another hash or for a challenge without one, `update_required` for
     * none on a `document_required` challenge (each leaves the challenge open). Null sends none, as before 0.89.0.
     */
    suspend fun authenticateApprove(requestId: String, documentSha256: String?) {
        device.op("connection.authenticate.approve", authenticateApproveBody(requestId, documentSha256))
    }

    /**
     * `connection.authenticate.document{request_id}` (VAULT-MESSAGING 0.89.0 §10.4 "Approval documents"): the challenge's
     * document, standard base64, whenever `pending.list` would list the ask for this device; `not_found` otherwise, and for
     * a challenge without one. The vault records the fetch: only the device that fetched the document can approve it in
     * the document form. Null when the answer has no `document` string.
     */
    suspend fun authenticateDocument(requestId: String): String? =
        authenticateDocumentOf(device.op("connection.authenticate.document", authenticateDocumentBody(requestId)))

    suspend fun authenticateDeny(requestId: String) {
        op("connection.authenticate.deny") { put("request_id", requestId) }
    }

    suspend fun authenticateList(): JsonObject = op("connection.authenticate.list")

    // --- messaging (§10.5) ---

    /** Sends [text] (1 byte to 16 KiB) to a connection. */
    suspend fun messageSend(connectionId: String, text: String): SentMessage = op("message.send") {
        put("connection_id", connectionId)
        put("text", text)
    }.decode(SentMessage.serializer())

    /** The newest page of the history, oldest first ([limit] 1–500); [messagePage] for the older ones. */
    suspend fun messageList(connectionId: String, limit: Int? = null): List<Message> = messagePage(connectionId, limit).messages

    /**
     * One page of `message.list` (VAULT-MESSAGING 0.32.0 §10.5.2): without [before] the page ends with the newest
     * message, with it the messages the vault stored before that `message_id` (exclusive). Oldest first, at most
     * [limit] (1–500) and 131,072 bytes; [MessagePage.nextBefore] continues to older ones. A [before] the vault does
     * not hold is `not_found` (the app starts again from the newest); an answer the vault could not seal is
     * `response_too_large` (§8.1).
     */
    suspend fun messagePage(connectionId: String, limit: Int? = null, before: String? = null): MessagePage {
        val o = op("message.list") {
            put("connection_id", connectionId)
            limit?.let { put("limit", it) }
            before?.let { put("before", it) }
        }
        val list = VaultJson.decode(ListSerializer(Message.serializer()), o["messages"] ?: JsonArray(emptyList()))
        return MessagePage(list, VaultJson.str(o, "next_before")?.takeIf { it.isNotEmpty() })
    }

    suspend fun messageGet(connectionId: String, messageId: String): Message = op("message.get") {
        put("connection_id", connectionId)
        put("message_id", messageId)
    }.decode(Message.serializer())

    /** Marks a message read; the vault sends a read receipt. */
    suspend fun messageRead(connectionId: String, messageId: String) {
        op("message.read") {
            put("connection_id", connectionId)
            put("message_id", messageId)
        }
    }

    /**
     * Deletes a whole conversation locally (VAULT-MESSAGING 0.101.4 §7.5 "Deleting"), up to and including the message
     * [through] in the vault's order; with that message gone, nothing is deleted and the answer is `not_found`.
     */
    suspend fun conversationDelete(connectionId: String, through: String) {
        device.op("message.delete", conversationDeleteBody(connectionId, through))
    }

    /** Deletes a message locally (the peer keeps its copy). */
    suspend fun messageDelete(connectionId: String, messageId: String) {
        op("message.delete") {
            put("connection_id", connectionId)
            put("message_id", messageId)
        }
    }

    // --- approvals: devices and sessions (§6.8, §10.3), grants (§10.12), critical-item uses (§10.13) ---

    suspend fun deviceList(): JsonObject = op("device.list")

    suspend fun sessionApprove(requestId: String, seconds: Int? = null): JsonObject = op("device.session.approve") {
        put("request_id", requestId)
        seconds?.let { put("seconds", it) }
    }

    suspend fun sessionDeny(requestId: String) {
        op("device.session.deny") { put("request_id", requestId) }
    }

    /** Decides a desktop's step-up request or an agent's referred request (`approval.pending`); returns its outcome. */
    suspend fun approvalDecide(approvalId: String, approve: Boolean): String? = VaultJson.str(
        op("approval.decide") {
            put("approval_id", approvalId)
            put("approve", approve)
        },
        "result",
    )

    /** Decides a connection's grant request (`grant.pending`): [items] the indexes approved, [answers] chosen items. */
    suspend fun grantDecide(
        requestId: String,
        approve: Boolean,
        items: List<Int>? = null,
        answers: JsonArray? = null,
        uses: Int? = null,
        expiresIn: Int? = null,
    ): JsonObject =
        op("grant.decide") {
            put("request_id", requestId)
            put("approve", approve)
            items?.let { i -> putJsonArray("items") { i.forEach { add(JsonPrimitive(it)) } } }
            answers?.let { put("answers", it) }
            uses?.let { put("uses", it) }
            expiresIn?.let { put("expires_in", it) }
        }

    suspend fun grantList(): JsonObject = op("grant.list")

    /**
     * Asks a connection for items (§10.12 `grant.request`): [items] are `{kind: "item", ref, label?}` or
     * `{kind: "category", ref: <category>, label?}`; returns the `request_id`. The answer arrives as `grant.event`.
     */
    suspend fun grantRequest(
        connectionId: String,
        items: JsonArray,
        uses: Int? = null,
        expiresIn: Int? = null,
        reason: String? = null,
    ): String =
        VaultJson.str(
            op("grant.request") {
                put("connection_id", connectionId)
                put("items", items)
                uses?.let { put("uses", it) }
                expiresIn?.let { put("expires_in", it) }
                reason?.let { put("reason", it) }
            },
            "request_id",
        ) ?: throw VaultStateException("grant.request without request_id")

    /**
     * Fetches a received grant's current content (§10.12): a one-time KEM key for this fetch only, `grant.fetch`,
     * then the connection's answer in `grant.value` (matched by `fetch_id`), opened and the key destroyed. The
     * plaintext is the item's content JSON; the caller wipes it. A refusal of the member's vault is [GrantFetched.error].
     */
    suspend fun grantFetch(grantId: String, timeout: Duration = Duration.ofSeconds(GRANT_FETCH_WAIT_S)): GrantFetched {
        val rk = com.vettid.core.crypto.hpke.KemPrivateKey.generate()
        try {
            val r = op("grant.fetch") {
                put("grant_id", grantId)
                put("reply_key", Base64s.encodeStd(rk.publicKey.bytes()))
            }
            val fetchId = VaultJson.str(r, "fetch_id") ?: throw VaultStateException("grant.fetch without fetch_id")
            val ev = device.awaitEvent("grant.value", timeout) { VaultJson.str(it, "fetch_id") == fetchId }.body
            VaultJson.str(ev, "error")?.let { return GrantFetched(grantId, null, null, it, VaultJson.long(ev, "retry_after")) }
            val sealed = VaultJson.str(ev, "value_sealed") ?: throw VaultStateException("grant.value without value_sealed")
            val pt = com.vettid.core.crypto.grant.GrantSeal.openValue(rk, grantId, fetchId, Base64s.decodeStd(sealed))
            return GrantFetched(grantId, pt, VaultJson.long(ev, "uses_left"), null)
        } finally {
            rk.destroy()
        }
    }

    suspend fun grantRevoke(grantId: String) {
        op("grant.revoke") { put("grant_id", grantId) }
    }

    /**
     * Consents to one use of a critical item by a connection with the
     * password (§10.13): the sealed payload binds the password to this
     * request and to the payload's SHA-256 shown to the member. Returns the status.
     */
    suspend fun criticalUseApprove(password: String, requestId: String, payloadSha256: ByteArray): String? {
        val (o, _, _) = cred.credOp(
            "critical-secret-use.approve",
            {
                put("password", password)
                put("request_id", requestId)
                put("payload_sha256", Base64s.encodeStd(payloadSha256))
            },
            extra = { put("request_id", requestId) },
        )
        return VaultJson.str(o, "status")
    }

    suspend fun criticalUseDeny(requestId: String) {
        op("critical-secret-use.deny") { put("request_id", requestId) }
    }

    suspend fun criticalUseList(): JsonObject = op("critical-secret-use.list")

    /**
     * An incoming request with its payload, to show it again (§10.13, 0.10.2): the
     * `critical-secret-use.pending` body. The caller checks SHA-256(payload)
     * against `payload_sha256` before showing it or offering the approval.
     */
    suspend fun criticalUseGet(requestId: String): JsonObject = op("critical-secret-use.get") { put("request_id", requestId) }

    // --- audit and feed (§10.9) ---

    /**
     * [q], [since] (inclusive) and [until] (exclusive, RFC 3339) are the search of VAULT-MESSAGING 0.20.0 §10.9, sent
     * only when given; a search answers `partial` when its scan budget ran out.
     */
    @Suppress("LongParameterList")
    suspend fun auditList(
        connectionId: String? = null,
        kinds: List<String>? = null,
        beforeSeq: Long? = null,
        afterSeq: Long? = null,
        limit: Int? = null,
        q: String? = null,
        since: String? = null,
        until: String? = null,
    ): AuditPage {
        val type = if (connectionId != null && afterSeq == null) "connection.audit.list" else "audit.list"
        return op(type) {
            connectionId?.let { put("connection_id", it) }
            kinds?.let { k -> putJsonArray("kinds") { k.forEach { add(JsonPrimitive(it)) } } }
            beforeSeq?.let { put("before_seq", it) }
            afterSeq?.let { put("after_seq", it) }
            limit?.let { put("limit", it) }
            q?.let { put("q", it) }
            since?.let { put("since", it) }
            until?.let { put("until", it) }
        }.decode(AuditPage.serializer())
    }

    private fun JsonObjectBuilder.exportFilters(f: AuditExportFilters) {
        f.connectionId?.let { put("connection_id", it) }
        f.kinds?.let { k -> putJsonArray("kinds") { k.forEach { add(JsonPrimitive(it)) } } }
        f.q?.let { put("q", it) }
        f.since?.let { put("since", it) }
        f.until?.let { put("until", it) }
    }

    /**
     * `audit.export`'s preview (VAULT-MESSAGING 0.22.0 §10.9 History export): counts what [filters] match, without
     * the PIN; spends nothing and writes no audit entry. [format] (`csv` / `json`) is only checked.
     */
    suspend fun auditExportPreview(filters: AuditExportFilters, format: String? = null): AuditExportAnswer = op(TYPE_AUDIT_EXPORT) {
        exportFilters(filters)
        put("dry_run", true)
        format?.let { put("format", it) }
    }.decode(AuditExportAnswer.serializer())

    /**
     * The export (§10.9): the same [filters], [format], the preview's [uptoSeq] and the vault [pin] alone sealed to a
     * UTK (no blob, not a credential operation). Answers the preview's members for `seq` ≤ [uptoSeq] with `entry_seq`,
     * and the answer's `ts` (the file's `exported_at`). No UTKs come back: the pool is topped up when it runs empty.
     */
    suspend fun auditExport(
        filters: AuditExportFilters,
        format: String,
        uptoSeq: Long,
        pin: String,
    ): Pair<AuditExportAnswer, java.time.Instant> {
        val (body, ts) = cred.sealedOpAt(TYPE_AUDIT_EXPORT, { put("pin", pin) }) {
            exportFilters(filters)
            put("format", format)
            put("upto_seq", uptoSeq)
        }
        return body.decode(AuditExportAnswer.serializer()) to ts
    }

    suspend fun feedList(status: String? = null, afterSeq: Long? = null, limit: Int? = null): FeedPage = op("feed.list") {
        status?.let { put("status", it) }
        afterSeq?.let { put("after_seq", it) }
        limit?.let { put("limit", it) }
    }.decode(FeedPage.serializer())

    suspend fun feedGet(itemId: String): FeedItem = op("feed.get") { put("item_id", itemId) }.decode(FeedItem.serializer())

    suspend fun feedUpdate(itemId: String, status: String? = null, priority: String? = null): FeedItem = op("feed.update") {
        put("item_id", itemId)
        status?.let { put("status", it) }
        priority?.let { put("priority", it) }
    }.decode(FeedItem.serializer())

    suspend fun feedDelete(itemId: String) {
        op("feed.delete") { put("item_id", itemId) }
    }

    /** Waits for the next event of [type] whose body matches. */
    suspend fun awaitEvent(
        type: String,
        timeout: Duration = Duration.ofSeconds(AWAIT_S),
        match: (JsonObject) -> Boolean = { true },
    ): JsonObject =
        device.awaitEvent(type, timeout, match).body

    companion object {
        /** How long the app waits for the vault's answer to `vault.lock`. */
        val LOCK_ANSWER: Duration = Duration.ofSeconds(10)

        /** How long after it was asked a `vault.lock` may still be acted on. */
        val LOCK_VALID: Duration = Duration.ofSeconds(30)

        /** The longest `exp` a `vault.lock` may have (§8.6, 0.29.0): it must not wait at the relay for long. */
        val LOCK_VALID_MAX: Duration = Duration.ofSeconds(60)

        /** (0.29.0, release L) `vault.lock {unlock_id}` named an unlock that is not the vault's current one. */
        const val CODE_STALE_LOCK = "stale_lock"

        const val INVITE_TTL_DEFAULT = 3600

        /**
         * The owner check's message type (§3.6.1, §10.2; renamed from `vault.owner_check` in VAULT-MESSAGING 0.15.2
         * to fit §5.3's `type` grammar). Settings keys, error code, feed kinds and `owner_check` members keep
         * their underscores.
         */
        const val TYPE_OWNER_CHECK = "vault.owner-check"
        const val TYPE_AUDIT_EXPORT = "audit.export"
        const val TYPE_ACCOUNT_NAME_SET = "account.name.set"
        private const val AWAIT_S = 90L
        private const val GRANT_FETCH_WAIT_S = 60L
        val APPROVAL_TYPES = setOf(
            "connection.request.pending", "connection.request.outgoing", "grant.pending", "critical-secret-use.pending",
            "share.pending", "approval.pending",
            "device.session.pending", "connection.authenticate.pending", "credential.alarm",
        )

        /**
         * Checks that audit entries chain (§10.9): each entry's `hash` is
         * SHA-256("vettid/vms/2/audit" || prev || seq || at_ms || lp(kind) ||
         * lp(connection_id) || lp(device_id) || lp(ref) || lp(direction)) and
         * `prev` is the previous entry's hash. [entries] oldest first.
         */
        fun auditChains(entries: List<AuditEntry>, atMillis: (String) -> Long): Boolean {
            var prev: ByteArray? = null
            for (e in entries) {
                val p = Base64s.decodeStd(e.prev)
                if (prev != null && !Bytes.constantTimeEquals(prev, p)) return false
                fun lp(s: String?): ByteArray {
                    val b = (s ?: "").toByteArray()
                    return Bytes.concat(Bytes.uintBE(b.size.toLong(), 2), b)
                }
                val h = Bytes.sha256(
                    "vettid/vms/2/audit".toByteArray(), p, Bytes.uintBE(e.seq, 8), Bytes.uintBE(atMillis(e.at), 8),
                    lp(e.kind), lp(e.connectionId), lp(e.deviceId), lp(e.ref), lp(e.direction),
                )
                if (!Bytes.constantTimeEquals(h, Base64s.decodeStd(e.hash))) return false
                prev = h
            }
            return true
        }
    }
}

/** The body of [VaultApi.authenticateApprove]: `{request_id}`, plus `document_sha256` only when given (0.89.0 §10.4). */
internal fun authenticateApproveBody(requestId: String, documentSha256: String?): JsonObject = buildJsonObject {
    put("request_id", requestId)
    documentSha256?.let { put("document_sha256", it) }
}

/** The body of [VaultApi.authenticateDocument]: `{request_id}` (0.89.0 §10.4 "Approval documents"). */
internal fun authenticateDocumentBody(requestId: String): JsonObject = buildJsonObject { put("request_id", requestId) }

/** The `document` string of a `connection.authenticate.document` answer; null when it is absent or not a string. */
internal fun authenticateDocumentOf(answer: JsonObject): String? = VaultJson.str(answer, "document")

/** `message.delete` of a whole conversation (§10.5): no `message_id`, which would make it a single message's delete. */
internal fun conversationDeleteBody(connectionId: String, through: String): JsonObject = buildJsonObject {
    put("connection_id", connectionId)
    put("through", through)
}
