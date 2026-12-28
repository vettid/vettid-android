package com.vettid.core.vault

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.put

// Body models of VAULT-MESSAGING §10 that the v1 app reads. Unknown members
// are ignored (§10.1); members the app does not read stay in the raw bodies.

/** `vault.status` (§10.2). */
@Serializable
data class VaultStatusInfo(
    @SerialName("vault_id") val vaultId: String,
    @SerialName("state_seq") val stateSeq: Long = 0,
    @SerialName("header_seq") val headerSeq: Long = 0,
    val provisional: Boolean = false,
    val devices: Int = 0,
    val connections: Int = 0,
    /** The daily owner check (§3.6, 0.13.0); absent from a vault older than 0.13.0. */
    @SerialName("owner_check") val ownerCheck: OwnerCheckStatus? = null,
    /** (0.33.0, release R) Recovery's state and attempts (§11.14.11); absent before release R. */
    val recovery: RecoveryStatus? = null,
    /**
     * (0.43.0, STAGING-TIME-SCALE §5.2) The release's time scale (§11.10.8), to the app and desktops; absent from a
     * release before the scale. Which values the app takes is its build's rule, as for the descriptor's.
     */
    @SerialName("time_scale") val timeScale: Long? = null,
    /**
     * (0.29.0, release L) The name of the vault's current opening (§10.2 "Locks"), to the app and desktops; absent from
     * a release before L. Read through `UnlockIds.of`: anything not of the form counts as absent.
     */
    @SerialName("unlock_id") val unlockId: String? = null,
    /**
     * (VAULT-MESSAGING 0.84.0 §3.4, §10.2) The relay key's state: `"refused"` while the key the vault rotated to is
     * refused by the relay (the new relay address could not be taken up); absent otherwise. Kept raw so that any other
     * value, or a member of another type, decodes and counts as absent. Read through [relayRefused].
     */
    val relay: JsonElement? = null,
) {
    /** Whether `relay` is `"refused"` (the lasting notice, §3.4 "What the member sees"); an unknown value counts as absent. */
    val relayRefused: Boolean get() = RelayState.refused(relay)
}

/** `vault.status`'s `relay` (VAULT-MESSAGING 0.84.0 §10.2). */
object RelayState {
    const val REFUSED = "refused"

    /** True only for the string `"refused"`; absent, null, another string or another type is false. */
    fun refused(relay: JsonElement?): Boolean = (relay as? JsonPrimitive)?.takeIf { it.isString }?.content == REFUSED
}

/**
 * `vault.status`'s `owner_check` (§3.6, §3.6.7): `state` is `ok`, `due` (past the deadline with the hold off: the
 * app is gated) or `held` (past the deadline with the hold on). [waiting] (VAULT-MESSAGING 0.19.0, while `due` or
 * `held`): what arrived since the deadline, as `vault.held` counts it; null from a vault that does not send it.
 */
@Serializable
data class OwnerCheckStatus(
    val state: String,
    val deadline: String? = null,
    @SerialName("interval_seconds") val intervalSeconds: Long? = null,
    val failures: Int = 0,
    val hold: Boolean = true,
    @SerialName("hold_off_until") val holdOffUntil: String? = null,
    val waiting: HeldCounts? = null,
    /**
     * (VAULT-MESSAGING 0.29.0 §3.6.8, release L) When the vault will lock itself if no check is passed (RFC 3339), as
     * it computes it now; absent from a release before L and for a vault without a credential.
     */
    @SerialName("idle_lock_at") val idleLockAt: String? = null,
)

/** `vault.owner_check`'s answer (§3.6.1), less the blob and UTKs the credential layer keeps. */
@Serializable
data class OwnerCheckPassed(
    val deadline: String? = null,
    @SerialName("interval_seconds") val intervalSeconds: Long? = null,
    val hold: Boolean = true,
    @SerialName("hold_off_until") val holdOffUntil: String? = null,
    /**
     * (0.33.0, release R) `recovery{state, present_recorded}` (§11.14.5): [OwnerCheckRecovery.presentRecorded] false
     * means the vault could not record that the member was here (the presence notice).
     */
    val recovery: OwnerCheckRecovery? = null,
)

/** The owner check answer's `recovery` (VAULT-MESSAGING 0.33.0 §11.14.5). */
@Serializable
data class OwnerCheckRecovery(val state: String? = null, @SerialName("present_recorded") val presentRecorded: Boolean? = null)

/**
 * `vault.held` (§3.6.3): content-free counts of what waits since the deadline; (0.29.0, release L) [idleLockAt], when
 * the vault will lock itself if no check is passed (§3.6.8).
 */
@Serializable
data class HeldNotice(
    val deadline: String? = null,
    val waiting: HeldCounts = HeldCounts(),
    @SerialName("idle_lock_at") val idleLockAt: String? = null,
)

/** `vault.held`'s `waiting`. */
@Serializable
data class HeldCounts(val messages: Int = 0, val requests: Int = 0, val calls: Int = 0, val other: Int = 0)

/** `credential.version` (§10.6). */
@Serializable
data class CredentialInfo(
    val exists: Boolean,
    val version: Long? = null,
    val key: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    val alarm: JsonObject? = null,
)

/** A connection (§10.4). `name` and `profile` are the peer's self-asserted values. */
@Serializable
data class Connection(
    val id: String,
    val kind: String = "connection",
    val state: String,
    val name: String = "",
    val ik: String = "",
    val profile: JsonObject? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("last_active_at") val lastActiveAt: String? = null,
    val version: Long = 0,
    val alias: String? = null,
    val note: String? = null,
    val tags: List<String> = emptyList(),
    val favorite: Boolean = false,
    val archived: Boolean = false,
    /** The connection's asks (VAULT-MESSAGING 0.23.0 §10.4.1); absent from an older vault. */
    val asks: ConnectionAsks? = null,
    /** (VAULT-MESSAGING 0.69.0 §6.4) `"service"` for a connection that declared itself a service; absent for a person. */
    @SerialName("peer_kind") val peerKind: String? = null,
    /**
     * (VAULT-MESSAGING 0.90.0 §10.4) Present while the vault holds deposits to this connection (§3.4.2 RK14). Only its presence
     * is used, so any value but null is taken: one odd entry never keeps the whole list from loading.
     */
    @SerialName("relay_held") val relayHeld: JsonElement? = null,
)

/** `<connection>.asks` (§10.4.1, 0.23.0): muted, paused (since [pausedAt]) and the number of cooldowns in force. */
@Serializable
data class ConnectionAsks(
    val muted: Boolean = false,
    val paused: Boolean = false,
    @SerialName("paused_at") val pausedAt: String? = null,
    val cooldowns: Int = 0,
)

/** `connection.invite.create` (§10.4): the link to show as a QR code or share. */
@Serializable
data class Invite(
    @SerialName("invite_id") val inviteId: String,
    val link: String,
    val exp: String,
    val remote: Boolean = false,
)

/**
 * `connection.invite.accept` response (§10.4, 0.10.3): an outgoing request in
 * state `waiting`; its SAS follows in `connection.request.outgoing` once the
 * handshake has run. [name] is the bundle's `hint.name`.
 */
@Serializable
data class AcceptedInvite(
    @SerialName("connection_id") val connectionId: String,
    val state: String = "waiting",
    val remote: Boolean = false,
    val exp: String? = null,
    val name: String? = null,
    /** (VAULT-MESSAGING 0.69.0 §6.4) `"service"` when the invitation declared itself a service; absent, or any other value: a person. */
    @SerialName("peer_kind") val peerKind: String? = null,
)

/**
 * An incoming connection request (§10.4): `connection.request.pending`, or an
 * entry of `connection.request.list`'s `incoming` ([peerApproved],
 * [createdAt] only there). [state] is `pending` or `approved`.
 */
@Serializable
data class IncomingRequest(
    @SerialName("pending_id") val pendingId: String,
    @SerialName("invite_id") val inviteId: String? = null,
    val sas: String,
    val remote: Boolean = false,
    val state: String = "pending",
    @SerialName("peer_approved") val peerApproved: Boolean = false,
    @SerialName("created_at") val createdAt: String? = null,
    val exp: String? = null,
    val profile: JsonObject? = null,
    @SerialName("introduced_by") val introducedBy: String? = null,
)

/**
 * An outgoing connection request (§10.4): `connection.request.outgoing`, or an
 * entry of `connection.request.list`'s `outgoing`. [state] is `waiting` (no
 * SAS yet), `pending` or `approved`.
 */
@Serializable
data class OutgoingRequest(
    @SerialName("connection_id") val connectionId: String,
    val sas: String? = null,
    val remote: Boolean = false,
    val state: String = "pending",
    @SerialName("peer_approved") val peerApproved: Boolean = false,
    @SerialName("created_at") val createdAt: String? = null,
    val exp: String? = null,
    val name: String? = null,
    @SerialName("introduced_by") val introducedBy: String? = null,
    /** (VAULT-MESSAGING 0.69.0 §6.4) `"service"` for a service's request; absent, or any other value: a person. */
    @SerialName("peer_kind") val peerKind: String? = null,
    /** (VAULT-MESSAGING 0.83.7 §10.4) A service's vault identity key (standard base64, 32 bytes), with [sas]; absent otherwise. */
    val ik: String? = null,
)

/** `connection.event` (§10.4). */
@Serializable
data class ConnectionEvent(@SerialName("connection_id") val connectionId: String, val event: String)

/** `message.new` and the history (§10.5). */
@Serializable
data class Message(
    @SerialName("connection_id") val connectionId: String,
    @SerialName("message_id") val messageId: String,
    val direction: String,
    val text: String,
    @SerialName("sent_at") val sentAt: String,
    val delivered: Boolean = false,
    val read: Boolean = false,
    /** (0.32.0, release A) The device view of the message's attachment (§10.5.1); `thumb` only in `message.new`. */
    val attachment: AttachmentView? = null,
    /** (0.101.4 §8.3 "Each message's outcome") What became of an outgoing text message without a receipt; absent otherwise. */
    val outcome: String? = null,
)

/**
 * The device view of an attachment (§10.5.1): never a blob key or id. [mime] is the type the vault sniffed, present
 * once stored; [name] the sender's, as stored (shown only after sanitizing); [state] and [reason] as §10.5.1's table;
 * [thumb] base64, in `message.new` and `message.attachment.get{part: "thumb"}` only.
 */
@Serializable
data class AttachmentView(
    @SerialName("att_id") val attId: String,
    val kind: String = "photo",
    val mime: String? = null,
    val size: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val name: String? = null,
    val state: String = "",
    val reason: String? = null,
    val thumb: String? = null,
)

/** A §5.5 blob reference: [key] and [sha256] base64; [size] the content's length; [mime] and [name] the sender's claims. */
@Serializable
data class BlobRef(
    val id: String,
    val key: String,
    val sha256: String,
    val size: Long,
    val mime: String = "",
    val name: String? = null,
)

/** `message.send` with an attachment (0.32.0): answered once the vault's checks passed. */
@Serializable
data class SentAttachment(
    @SerialName("message_id") val messageId: String,
    @SerialName("sent_at") val sentAt: String,
    @SerialName("att_id") val attId: String,
)

/** `message.attachment.get{part: "content"}`: a fresh blob the vault uploaded to this device's mailbox. */
@Serializable
data class FetchedAttachment(val blob: BlobRef, @SerialName("expires_at") val expiresAt: String? = null)

/**
 * One page of `message.list` (§10.5.2): [messages] oldest first; [nextBefore] the `message_id` of the page's oldest
 * message when older ones remain (the next page's `before`), null at the start of the conversation.
 */
data class MessagePage(val messages: List<Message>, val nextBefore: String?)

/** `message.send` response. */
@Serializable
data class SentMessage(@SerialName("message_id") val messageId: String, @SerialName("sent_at") val sentAt: String)

/** One field of an item (§10.7). [value] is a string, or an object for `address`; absent for hidden values. */
@Serializable
data class ItemField(
    @SerialName("field_id") val fieldId: String? = null,
    val label: String,
    val kind: String,
    val value: JsonElement? = null,
)

/** An item (§10.7); `secret` and `critical` items come without values and notes unless revealed. */
@Serializable
data class Item(
    @SerialName("item_id") val itemId: String,
    val version: Long,
    val name: String,
    val category: String = "other",
    val sensitivity: String = "data",
    val template: String? = null,
    val tags: List<String> = emptyList(),
    val fields: List<ItemField> = emptyList(),
    val notes: String? = null,
    @SerialName("has_notes") val hasNotes: Boolean = false,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    /**
     * The item's size as the vault counts it (§10.7 Size; `item.get` since 0.21.0): null from an older vault, and for
     * a critical item the vault has not written or opened since it was upgraded.
     */
    val size: Long? = null,
)

/**
 * What an app writes in `item.put`. A field of a replacement without `value` keeps its stored value, and
 * [keepNotes] the stored notes (§10.7 Kept values, 0.21.0); [notes] and [keepNotes] never go together.
 */
data class ItemContent(
    val name: String,
    val category: String? = null,
    val template: String? = null,
    val fields: List<ItemField>? = null,
    val notes: String? = null,
    val keepNotes: Boolean = false,
)

/** `item.put` response; for a critical item also the credential's new version. */
@Serializable
data class ItemRef(
    @SerialName("item_id") val itemId: String,
    val version: Long,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("credential_version") val credentialVersion: Long? = null,
)

@Serializable
data class ItemPage(val items: List<Item> = emptyList(), val next: String? = null)

/** `tag.list` entry (§10.8). */
@Serializable
data class TagInfo(
    val tag: String,
    val color: String? = null,
    val icon: String? = null,
    val description: String? = null,
    val items: Int = 0,
    val rules: List<String> = emptyList(),
)

@Serializable
data class TagPage(val version: Long = 0, val tags: List<TagInfo> = emptyList(), val next: String? = null)

/**
 * `profile.get` (§10.8): the profile object (the display [name], absent as "", and the photo) and, since 0.18.0,
 * the shared profile's read-only core: the account's [firstName] and [lastName] from the vault's snapshot and the
 * vault's [ik]. The core is null from a vault before 0.18.0.
 */
@Serializable
data class Profile(
    val version: Long = 0,
    val name: String = "",
    val photo: String? = null,
    @SerialName("first_name") val firstName: String? = null,
    @SerialName("last_name") val lastName: String? = null,
    val ik: String? = null,
)

/** `settings.get` (§10.8). */
@Serializable
data class Settings(val version: Long = 0, val settings: JsonObject = JsonObject(emptyMap()))

/** An activity feed item (§10.9). */
@Serializable
data class FeedItem(
    @SerialName("item_id") val itemId: String,
    val seq: Long,
    val kind: String,
    val at: String,
    val status: String,
    val priority: String = "normal",
    @SerialName("connection_id") val connectionId: String? = null,
    /** (0.88.10 §10.9) Only on `message.not_delivered` and `message.delivery_unconfirmed`: names a connection that is gone. */
    @SerialName("connection_name") val connectionName: String? = null,
    @SerialName("device_id") val deviceId: String? = null,
    val ref: String? = null,
    /** The number of asks a batch's item stands for (0.23.0 §10.4.1), from 2; null for every other item. */
    val count: Int? = null,
    val title: String? = null,
    val body: String? = null,
    /**
     * Never on the wire. Set by the app when it re-posts a batch's notification after one ask of it was withdrawn
     * (VAULT-MESSAGING 0.80.0 §10.4): the earliest `exp` among the asks still open.
     */
    @kotlinx.serialization.Transient val openUntil: java.time.Instant? = null,
    /** Never on the wire: when that re-posted notification may go by itself (the latest `exp`; null if an open ask has none). */
    @kotlinx.serialization.Transient val closeAt: java.time.Instant? = null,
    /** Never on the wire: a re-post after a withdrawal. It is quiet, and not shown again if the member dismissed it. */
    @kotlinx.serialization.Transient val quietRepost: Boolean = false,
    /**
     * Never on the wire: an ask notified again after a passed check (ANDROID-PLAN 0.1.132); a notification still posted
     * for it is removed first, so it comes as a new arrival.
     */
    @kotlinx.serialization.Transient val replayed: Boolean = false,
)

@Serializable
data class FeedPage(val items: List<FeedItem> = emptyList(), val seq: Long = 0)

/** An audit log entry (§10.9). */
@Serializable
data class AuditEntry(
    @SerialName("entry_id") val entryId: String,
    val seq: Long,
    val at: String,
    val kind: String,
    @SerialName("connection_id") val connectionId: String? = null,
    @SerialName("device_id") val deviceId: String? = null,
    val ref: String? = null,
    val direction: String? = null,
    val prev: String,
    val hash: String,
)

@Serializable
data class AuditPage(
    val entries: List<AuditEntry> = emptyList(),
    val head: String? = null,
    val seq: Long = 0,
    @SerialName("next_before_seq") val nextBeforeSeq: Long? = null,
    @SerialName("next_after_seq") val nextAfterSeq: Long? = null,
    /** A search that ran out of its 2,000-entry scan budget (0.20.0): continue with the cursor. */
    val partial: Boolean = false,
)

/**
 * `audit.export`'s answer (VAULT-MESSAGING 0.22.0 §10.9 History export), a preview's and an export's: [count]
 * (0–10,000, newest first) entries match, [more] beyond the cap; [uptoSeq] bounds the export and [uptoHash] (base64,
 * 32 bytes) is its entry's hash; the range only when [count] > 0; [entrySeq] the `audit.exported` entry (an export,
 * not a preview).
 */
@Serializable
data class AuditExportAnswer(
    val count: Long,
    val more: Boolean = false,
    @SerialName("upto_seq") val uptoSeq: Long,
    @SerialName("upto_hash") val uptoHash: String,
    @SerialName("oldest_seq") val oldestSeq: Long? = null,
    @SerialName("newest_seq") val newestSeq: Long? = null,
    @SerialName("oldest_at") val oldestAt: String? = null,
    @SerialName("newest_at") val newestAt: String? = null,
    @SerialName("entry_seq") val entrySeq: Long? = null,
)

/** The filters of `audit.list` that `audit.export` takes (§10.9): no cursor, no `limit`. [since]/[until] as sent. */
data class AuditExportFilters(
    val connectionId: String? = null,
    val kinds: List<String>? = null,
    val q: String? = null,
    val since: String? = null,
    val until: String? = null,
)

/** `sync.event` (§10.1): [kind] and its members; devices fetch what changed. */
data class SyncEvent(val kind: String, val body: JsonObject)

/**
 * The old phone's approval answer (VAULT-MESSAGING 0.33.0 §11.14.10): [keepUntilNewUnlock] when the vault said
 * `{"unlink": "after_new_unlock"}` (release R): this phone keeps its keys until `device.unlinked{transferred}` or for
 * 7 days; `{}` from an earlier release, where the transfer is complete and this phone is removed at once.
 */
data class TransferApproved(val keepUntilNewUnlock: Boolean) {
    companion object {
        fun of(o: JsonObject): TransferApproved = TransferApproved(VaultJson.str(o, "unlink") == "after_new_unlock")
    }
}

/**
 * `vault.status`'s `recovery` (VAULT-MESSAGING 0.33.0 §11.14.11, release R): [state] `armed`, `off`, `needs_check`,
 * `change_required` or `unknown`; [used] of 10 attempts (never shown as 0 when [state] is `unknown`); [counter] `ok` or
 * `unavailable`.
 */
@Serializable
data class RecoveryStatus(
    val state: String = "",
    val attempts: RecoveryAttempts? = null,
    @SerialName("present_recorded_at") val presentRecordedAt: String? = null,
    val counter: String? = null,
)

@Serializable
data class RecoveryAttempts(val used: Int = 0, val of: Int = 10)

/** `device.transfer.create`'s answer (§10.3): [link] is the pairing link the new phone scans (QR `t: "p"`). */
data class TransferOffer(val transferId: String, val link: String, val exp: String?)

/**
 * `device.transfer.pending` (§10.3): the new app's self-asserted [name] and the SAS to compare. (0.27.0, §11.7.1)
 * [signer]: the attested class of the new app's signer; [signerChanged]: it differs from the vault's binding, and
 * the approval must then name [signer].
 */
data class TransferPending(
    val transferId: String,
    val name: String,
    val sas: String,
    val signer: String? = null,
    val signerChanged: Boolean = false,
) {
    companion object {
        /** The body of a `device.transfer.pending` for [transferId]; `signer_changed` counts only as a JSON `true`. */
        internal fun of(transferId: String, o: JsonObject) = TransferPending(
            transferId, VaultJson.str(o, "name") ?: "", VaultJson.str(o, "sas") ?: "",
            signer = VaultJson.str(o, "signer"),
            signerChanged = (o["signer_changed"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true,
        )

        /** The outer members of a `device.transfer.approve` beside the sealed ones: `signer` only when confirmed. */
        internal fun approval(transferId: String, signer: String?): JsonObjectBuilder.() -> Unit = {
            put("transfer_id", transferId)
            signer?.let { put("signer", it) }
        }
    }
}

/**
 * The member's account snapshot from the member API (§11.13, 0.15.0): display only, never a security signal.
 * `email` (VAULT-MESSAGING 0.20.0 / MEMBER-API 2.3.0) is the member's full verified address, shown only to the member;
 * the snapshot no longer carries the masked `email_hint` (that stays in the code-redeem and recovery-claim answers).
 */
@Serializable
data class AccountSnapshot(
    val v: Int = 1,
    @SerialName("as_of") val asOf: String? = null,
    /** The full address (0.20.0, required); optional here so that a snapshot without it reads, and shows no address. */
    val email: String? = null,
    /** `member` (or another account state). */
    val state: String? = null,
    /** `active` or `canceled`. */
    @SerialName("account_status") val accountStatus: String? = null,
    @SerialName("deletes_at") val deletesAt: String? = null,
    val terms: AccountTerms? = null,
    val subscription: AccountSubscription? = null,
    @SerialName("voting_rights") val votingRights: Boolean = false,
    /** The account's names (0.18.0): what every connection sees in the shared profile's core (§10.8). */
    @SerialName("first_name") val firstName: String? = null,
    @SerialName("last_name") val lastName: String? = null,
    /** The member API's state of the name changes (0.18.0, §11.13). */
    @SerialName("name_change") val nameChange: AccountNameChange? = null,
)

/**
 * The snapshot's `name_change` (§11.13): [allowedAfter], when the next change may be applied (null: now), and
 * [last], the outcome of this vault's latest `account.name.set` the member API processed.
 */
@Serializable
data class AccountNameChange(
    @SerialName("allowed_after") val allowedAfter: String? = null,
    val last: AccountNameResult? = null,
)

/** `name_change.last` (§11.13, 0.19.0): [status] `applied` or `refused`; [reason] only with `refused`. */
@Serializable
data class AccountNameResult(val seq: Long, val status: String, val reason: String? = null)

/**
 * A name request (§10.8, 0.18.0): the latest `account.name.set`, as `account.name.set` and `account.get` answer it.
 * [state] is `pending`, `applied` or `refused`; [reason] (`too_soon`, `invalid`, `account`) only with `refused`.
 */
@Serializable
data class NameRequest(
    val seq: Long,
    @SerialName("first_name") val firstName: String,
    @SerialName("last_name") val lastName: String,
    @SerialName("requested_at") val requestedAt: String? = null,
    val state: String,
    val reason: String? = null,
)

@Serializable
data class AccountTerms(@SerialName("needs_acceptance") val needsAcceptance: Boolean = false)

@Serializable
data class AccountSubscription(
    @SerialName("type_name") val typeName: String? = null,
    /** `trial`, `active`, `expired` or `canceled`. */
    val status: String? = null,
    val paid: Boolean = false,
    @SerialName("expires_at") val expiresAt: String? = null,
)

/**
 * `account.get` (§10.2, 0.15.0): `account` null (and `version` 0) before any snapshot arrived. A change of
 * `name_request` alone repeats the stored `version` in `sync.event{account.changed}` (0.19.0): never skip one.
 */
@Serializable
data class AccountView(
    val account: AccountSnapshot? = null,
    val version: Long = 0,
    @SerialName("received_at") val receivedAt: String? = null,
    /** The latest `account.name.set` request (0.18.0, §10.8); absent before the first. */
    @SerialName("name_request") val nameRequest: NameRequest? = null,
)

/**
 * A received grant's fetch (§10.12): the opened content (`{item_id, version, name, category, fields, notes?}`, wipe it
 * after use) and the uses left, or the member's vault's refusal [error] (`not_found`, `revoked`, `expired`,
 * `exhausted`, `unavailable`).
 */
class GrantFetched(
    val grantId: String,
    val content: ByteArray?,
    val usesLeft: Long?,
    val error: String?,
    /** With `rate_limited` (0.23.0 §10.12): whole seconds until the fetch can succeed again. */
    val retryAfter: Long? = null,
) {
    override fun toString(): String = "GrantFetched($grantId, error=$error)"
}
