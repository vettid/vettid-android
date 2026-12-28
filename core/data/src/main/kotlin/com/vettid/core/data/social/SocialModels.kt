package com.vettid.core.data.social

import com.vettid.core.data.account.AccountNames
import java.time.Duration
import java.time.Instant

/** A connection's state as the app shows it (VAULT-MESSAGING §10.4, ANDROID-PLAN §4). */
enum class ConnectionState {
    ACTIVE,
    PENDING,
    STALE,
    BLOCKED,
    OTHER,
    ;

    companion object {
        fun of(wire: String): ConnectionState = when (wire) {
            "active" -> ACTIVE
            "pending" -> PENDING
            "stale" -> STALE
            "blocked" -> BLOCKED
            else -> OTHER
        }
    }
}

/**
 * A connection (§10.4). [firstName] and [lastName] are the names on the peer's VettID account, from the shared
 * profile's core (VAULT-MESSAGING 0.18.0 §10.8; on the inviter's side, before the first `profile.update`, from the
 * request): null before they arrived, never verified. [name] (the display name), [photo] and [sharedItems] are
 * the peer's self-asserted extras; [favorite] and [archived] are the owner's own metadata, never sent to the peer.
 * The owner's alias and note (§10.4) are not read: the app neither shows nor sets them (owner decision 2026-10-08);
 * any a vault holds stay there untouched.
 */
data class ConnectionInfo(
    val id: String,
    /** The peer's display name (optional); "" without one. Never the title on its own (§10.8). */
    val name: String,
    val state: ConnectionState,
    val favorite: Boolean = false,
    val archived: Boolean = false,
    val tags: List<String> = emptyList(),
    val version: Long = 0,
    val firstName: String? = null,
    val lastName: String? = null,
    /** The `@profile` items the peer shares, as the peer presents them. */
    val sharedItems: List<SharedProfileItem> = emptyList(),
    /** Whether the peer shares a photo. */
    val hasPhoto: Boolean = false,
    /** The peer's shared photo (§10.8, base64 JPEG or PNG, self-asserted); decoded defensively by the UI. */
    val photo: String? = null,
    /** The fingerprint of the peer vault's pinned identity key (§10.8: 8 groups of 4 hex digits). */
    val keyFingerprint: String? = null,
    /** (C2) That key itself, canonical base64 of 32 bytes; null when it does not read. A form 2 call names it. */
    val ik: String? = null,
    val createdAt: Instant? = null,
    val lastActiveAt: Instant? = null,
    /** Whether the connection's asks are muted or paused (`<connection>.asks`, 0.23.0 §10.4.1); null from an older vault. */
    val asks: AskState? = null,
    /** (VAULT-MESSAGING 0.69.0 §6.4) The connection declared itself a service (`peer_kind: "service"`); never inferred. */
    val service: Boolean = false,
    /** (VAULT-MESSAGING 0.90.0 §10.4 `relay_held`) The vault holds deposits to this connection: its mailbox moved. */
    val relayHeld: Boolean = false,
) {
    /**
     * (VAULT-MESSAGING 0.100.30 §10.4) The member's messages without a `delivered` receipt show "Not confirmed", never as sent:
     * the connection is out of reach (`stale`), or the vault says it holds what goes to it.
     */
    val unconfirmedSends: Boolean get() = state == ConnectionState.STALE || relayHeld

    /**
     * Its chat is read and can be opened: a person, connected or out of reach (`stale`). Out of reach nothing can be sent, but
     * the messages stay readable (GC #33638).
     */
    val hasChat: Boolean get() = !service && (state == ConnectionState.ACTIVE || state == ConnectionState.STALE)

    /** "First Last" from the names on the peer's account; null before they arrived (§10.8). */
    val accountName: String? get() = AccountNames.full(firstName, lastName)

    /**
     * The title (§10.8): "First Last"; "" before the names arrived, for which the UI shows "Name not shared yet".
     * Never the display name alone for a person, never an alias. A service (`peer_kind`, ANDROID-PLAN 0.1.90) without names
     * falls back to its cleaned display name: every name of a service is "Name given by the service".
     */
    val displayName: String get() = accountName ?: if (service) AccountNames.cleaned(name).orEmpty() else ""

    /** The peer's display name when it adds something to the title (non-empty and different), for secondary text. */
    val secondaryName: String?
        get() = AccountNames.cleaned(name)
            ?.takeIf { it != AccountNames.cleaned(displayName) && it != AccountNames.cleaned(accountName) }
}

/**
 * A connection's asks as the member's vault holds them (VAULT-MESSAGING 0.23.0 §10.4.1): [muted] by the member,
 * [paused] (since [pausedAt]) after three declines within 30 days, and [cooldowns] declined asks that are refused for
 * 7 days. Muting and a pause only stop asks (grant requests, critical-item uses, actions that prompt, authentication
 * challenges, introductions, location requests); messages, profile updates, grants and shares go on.
 */
data class AskState(val muted: Boolean = false, val paused: Boolean = false, val pausedAt: Instant? = null, val cooldowns: Int = 0) {
    /** What the connection page offers: unmute (or mute), and resume while paused or with cooldowns. */
    val canResume: Boolean get() = paused || cooldowns > 0

    /** After `connection.asks.mute{muted}`: unmuting does not resume a pause (§10.4.1). */
    fun muted(on: Boolean): AskState = copy(muted = on)

    /** After `connection.asks.resume`: the pause ends and the declines and cooldowns are cleared; a mute stays. */
    fun resumed(): AskState = copy(paused = false, pausedAt = null, cooldowns = 0)
}

/** One `@profile` item of a peer's shared profile (§10.8): self-asserted. */
data class SharedProfileItem(val itemId: String, val name: String, val fields: List<Pair<String, String>>)

/** The invite lifetimes of §6.4: 10 minutes in person (default), longer for remote invites. */
@Suppress("MagicNumber") // the spec's values
enum class InviteTtl(val seconds: Int) {
    TEN_MINUTES(600),
    ONE_HOUR(3_600),
    ONE_DAY(86_400),
    SEVEN_DAYS(604_800),
    ;

    /** Remote invites stay pending until the inviter approves; auto-approval never applies (§6.4). */
    val remote: Boolean get() = this != TEN_MINUTES
}

/**
 * A new invitation: [link] the bare payload, [url] the invitation URL to share
 * (`<r>/connect#<link>` on the invitation's relay, §6.4), [qr] (compact JSON) to
 * show as a QR code.
 */
data class InviteInfo(
    val inviteId: String,
    val link: String,
    val qr: String,
    val exp: Instant,
    val remote: Boolean,
) {
    val url: String get() = InviteLinks.url(link) ?: link
}

/** An outstanding invitation (`connection.invite.list`). */
data class OutstandingInvite(val inviteId: String, val exp: Instant?, val remote: Boolean)

/**
 * `connection.invite.accept` (§6.4): the outgoing request [connectionId] (its
 * safety code follows once the handshake has run, 0.10.3) and the inviter's
 * [name] from the invitation; or, with [exists], the connection (or request)
 * this vault already has with the inviter (0.10.2).
 */
data class AcceptedConnection(
    val connectionId: String,
    val name: String? = null,
    val exists: Boolean = false,
    val exp: Instant? = null,
    /** (VAULT-MESSAGING 0.69.0 §6.4) The invitation declared itself a service (`peer_kind: "service"`); never inferred. */
    val service: Boolean = false,
)

/** Where a connection request stands (§10.4, 0.10.3). */
enum class RequestState {
    /** Outgoing only: the handshake has not run yet, no safety code. */
    WAITING,

    /** The safety code is known; this member has not decided. */
    PENDING,

    /** This member approved; the other member's approval is awaited. */
    APPROVED,
    ;

    companion object {
        fun of(wire: String?): RequestState = when (wire) {
            "waiting" -> WAITING
            "approved" -> APPROVED
            else -> PENDING
        }
    }
}

/** How a connection request ended without a connection (§6.4). */
enum class RequestEnd {
    /** This member declined (on this or another of their devices). */
    DECLINED,
    EXPIRED,

    /** The handshake was aborted, or an older vault let the request run out. */
    FAILED,

    /** The other member declined (`connection.declined`, 0.10.5). */
    PEER_DECLINED,
}

/**
 * The other member declined a connection request of this member's (0.10.5,
 * §6.4): shown once, until the member dismisses it. [outgoing]: this member
 * accepted an invitation ("<name> declined your connection request"); else this
 * member invited ("<name> declined the connection"). [name] is the one the
 * request showed (self-asserted), kept from the request since it has left the list.
 */
data class PeerDecline(val requestId: String, val name: String?, val outgoing: Boolean, val at: Instant)

/** What this vault knows about a connection's member authentication (§10.4). */
data class AuthenticationState(
    val connectionId: String,
    val verifiedAt: Instant? = null,
    /** `authenticated`, `denied`, `bad_signature` or `requested`. */
    val lastResult: String? = null,
    val lastAt: Instant? = null,
    val keyChanged: Boolean = false,
    /** A request this app sent and is waiting for (until it expires). */
    val waitingUntil: Instant? = null,
    /**
     * The credential key this vault has pinned for the connection (VAULT-MESSAGING 0.88.1 §10.4): canonical standard
     * base64 of 32 bytes (an Ed25519 public key), checked by [ApprovalParser.credentialKey]; null when the vault sent
     * none (nothing pinned yet, or an older vault) or sent one that is not well formed. A String, so the state stays
     * immutable and comparable. Not a secret, but nothing shows it (no fingerprint is displayed) and [toString] leaves
     * it out. The vault follows rotation chains itself (§10.4 "Following a credential-key rotation"); the app only
     * records what the vault reports.
     *
     * It can be one read stale: a list read answered before a `.result` may land after it (the re-read on
     * `connection.authenticate.key` and [SocialManager.refresh] both run beside the event collector) and puts the list's
     * older key back over the verdict's. Do not treat it as the vault's current pin; anything that shows it later (a
     * fingerprint, say) must read `connection.authenticate.list` again first, or order list reads against verdicts.
     */
    val key: String? = null,
) {
    /** Prints no connection id and no key. */
    override fun toString(): String =
        "AuthenticationState(verifiedAt=$verifiedAt, lastResult=$lastResult, lastAt=$lastAt, keyChanged=$keyChanged, " +
            "waitingUntil=$waitingUntil, hasKey=${key != null})"
}

/** One message (§10.5). */
data class MessageInfo(
    val connectionId: String,
    val messageId: String,
    val outgoing: Boolean,
    val text: String,
    val sentAt: Instant,
    val delivered: Boolean,
    val read: Boolean,
    /** (VAULT-MESSAGING 0.32.0, release A) The message's photo, if it has one; [text] is then its caption. */
    val attachment: AttachmentInfo? = null,
    /** (VAULT-MESSAGING 0.101.4 §8.3 "Each message's outcome") Only for a text message of the member's without a receipt. */
    val outcome: MessageOutcome? = null,
) {
    /**
     * (VAULT-MESSAGING 0.100.30 §10.4) One of the member's messages with nothing that says it arrived or failed: no receipt,
     * or for a photo, one still on its way. A photo that is delivered or failed keeps its own text, as does a message that
     * couldn't be delivered.
     */
    val awaitsReceipt: Boolean
        get() = outgoing && when (attachment?.state) {
            null -> !delivered && !read && outcome != MessageOutcome.NOT_DELIVERED
            AttachmentState.PREPARING, AttachmentState.SENDING -> true
            else -> false
        }

    /**
     * This message as the vault just gave it, over the copy [held] on this phone: a receipt is never taken back (one may have
     * come while the vault's answer was on its way) and ends an outcome; without one, the vault's outcome counts, also when
     * it has none any more (a message sent again, §8.3).
     */
    internal fun over(held: MessageInfo?): MessageInfo {
        if (held == null) return this
        return copy(delivered = delivered || held.delivered, read = read || held.read).settled()
    }

    /** Without its outcome if a receipt came (§8.3 "A receipt always wins"). */
    internal fun settled(): MessageInfo = if (outcome != null && (delivered || read)) copy(outcome = null) else this
}

/**
 * What became of a text message of the member's when no receipt came (VAULT-MESSAGING 0.101.4 §8.3 "Each message's outcome").
 * The vault's `refused` (the contact's vault had no room) is [NOT_DELIVERED] from here on: the member is never told the
 * reason (owner decision 2026-10-15), so nothing past the parser knows it.
 */
enum class MessageOutcome {
    NOT_DELIVERED,
    NOT_CONFIRMED,
    ;

    companion object {
        /** Null for none, and for a value a newer vault may add. */
        fun of(wire: String?): MessageOutcome? = when (wire) {
            "not_delivered", "refused" -> NOT_DELIVERED
            "not_confirmed" -> NOT_CONFIRMED
            else -> null
        }
    }
}

/**
 * Where a message's attachment stands (VAULT-MESSAGING 0.32.0 §10.5.1 "state"): outgoing [PREPARING], [SENDING],
 * [DELIVERED]; incoming [FETCHING], [STORED]; either way [FAILED] with a reason. [UNKNOWN] for a state a newer vault
 * may add.
 */
enum class AttachmentState(val wire: String) {
    PREPARING("preparing"),
    SENDING("sending"),
    DELIVERED("delivered"),
    FETCHING("fetching"),
    STORED("stored"),
    FAILED("failed"),
    UNKNOWN(""),
    ;

    companion object {
        fun of(wire: String?): AttachmentState = entries.firstOrNull { it.wire == wire && it != UNKNOWN } ?: UNKNOWN
    }
}

/**
 * A message's photo as the vault describes it (the device view: never a blob key or id). [mime] is the type the
 * vault sniffed, once stored; [name] the sender's, sanitized for showing and never used as a file name; [width]
 * and [height] the sender's claim, for a placeholder only. The thumbnail and the photo live in memory only
 * ([AttachmentsRepository]), never here.
 */
data class AttachmentInfo(
    val attId: String,
    val state: AttachmentState,
    val reason: String? = null,
    val mime: String? = null,
    val size: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val name: String? = null,
) {
    /** Whether the photo can be fetched (`message.attachment.get` serves only a stored attachment). */
    val viewable: Boolean get() = state == AttachmentState.STORED || state == AttachmentState.SENDING || state == AttachmentState.DELIVERED
}

/** One row of the Messages screen: a connection with its latest message. */
data class ConversationSummary(
    val connection: ConnectionInfo,
    val last: MessageInfo?,
    val unread: Int,
    /** The newest page was read since the vault opened; false: [last] null means "not read yet", not "no messages". */
    val loaded: Boolean = true,
)

/**
 * The member's answer to a grant request (§10.12): [items] are the request's entry indexes granted; [answers] name
 * the member's item for category entries (index → item id); [uses] (1–100) and [expiresInSeconds]
 * (60–31,536,000) replace the request's when set.
 */
data class GrantDecision(
    val items: List<Int>,
    val answers: Map<Int, String> = emptyMap(),
    val uses: Int? = null,
    val expiresInSeconds: Long? = null,
)

/**
 * An item of a grant request (§10.12): an item the asker names, or a category the member answers. [label] is the
 * asker's own words. For an available `item` entry the member's vault adds the item's current [name], [category] and
 * the [labels] of the fields it would grant (VAULT-MESSAGING 0.21.0); null from an older vault.
 */
data class GrantEntry(
    val kind: String,
    val ref: String,
    val label: String?,
    val available: Boolean,
    val name: String? = null,
    val category: String? = null,
    val labels: List<com.vettid.core.data.items.FieldLabel>? = null,
)

/**
 * An item waiting for a share decision (§10.12 `share.pending`). Since 0.23.0: [askRuleId] names the `ask` rule of
 * the same subject that holds it in an `auto` rule (`ask` wins), and [shared] says another rule of the subject already
 * shares it, which a decline stops. [alsoIn] are the subject's other rules where it waits too (one answer for all).
 */
data class ShareItem(
    val itemId: String,
    val name: String,
    val category: String,
    val sensitivity: String,
    val askRuleId: String? = null,
    val shared: Boolean = false,
    val alsoIn: List<String> = emptyList(),
)

/**
 * Something that needs the member's decision (ANDROID-PLAN §4 Approvals).
 * [key] is stable and unique across kinds; [connectionName] is resolved from
 * the connection list when the request names a connection.
 */
sealed interface Approval {
    val key: String
    val receivedAt: Instant
    val exp: Instant?
    val connectionName: String?

    /** The connection [connectionName] names is a service (ANDROID-PLAN 0.1.90): rows carry the label "Service". */
    val connectionService: Boolean get() = false

    /** `connection.request.pending` (§6.4): approve after comparing the safety code. */
    data class ConnectionRequest(
        val pendingId: String,
        val inviteId: String?,
        val sas: String,
        val remote: Boolean,
        /**
         * The requester's "First Last" from its `hs.init` profile (VAULT-MESSAGING 0.18.0 §6.2, §10.8): the names on
         * its VettID account, not verified; null when the profile carries none.
         */
        val name: String?,
        val introducedBy: String?,
        override val receivedAt: Instant,
        override val exp: Instant?,
        override val connectionName: String? = null,
        /** [RequestState.PENDING], or [RequestState.APPROVED] (by this member, or by in-person auto-approval). */
        val state: RequestState = RequestState.PENDING,
        /** The other member approved too (their vault's `connection.approved` arrived). */
        val peerApproved: Boolean = false,
        /** The requester's self-asserted display name (`profile.name`), if any and different from [name]. */
        val displayName: String? = null,
    ) : Approval {
        override val key: String get() = "connection:$pendingId"
    }

    /**
     * This vault's outgoing request (§6.4, 0.10.2/0.10.3): an invitation this
     * member accepted. Once the handshake has run its [sas] is known and the
     * member approves or declines after comparing it with the inviter's screen.
     */
    data class OutgoingRequest(
        val connectionId: String,
        val sas: String?,
        val remote: Boolean,
        /** The inviter's name from the invitation (`hint.name`). */
        val name: String?,
        val state: RequestState,
        val peerApproved: Boolean,
        val introducedBy: String?,
        override val receivedAt: Instant,
        override val exp: Instant?,
        override val connectionName: String? = null,
        /** (VAULT-MESSAGING 0.69.0 §6.4) `peer_kind` is `"service"`: the request says "a service, not a person". */
        val service: Boolean = false,
        /**
         * (VAULT-MESSAGING 0.83.7 §10.4) The fingerprint of the `ik` sent with `sas`, formatted; null without a valid `ik`.
         * Screens show it for a service only.
         */
        val peerFingerprint: String? = null,
        /** The message had an `ik` (with its `sas`) that is not a valid key: it clears an earlier [peerFingerprint]. */
        val peerIkInvalid: Boolean = false,
    ) : Approval {
        override val key: String get() = "outgoing:$connectionId"
        override val connectionService: Boolean get() = service
    }

    /** `connection.authenticate.pending` (§10.4): sign a connection's challenge with the credential key. */
    data class Authentication(
        val requestId: String,
        val connectionId: String,
        val context: String?,
        override val receivedAt: Instant,
        override val exp: Instant?,
        override val connectionName: String? = null,
        /** Why it asks (§10.4 "Purpose", 0.65.0), from the vault's `purpose` only; [AuthPurpose.NONE] when absent or unknown. */
        val purpose: AuthPurpose = AuthPurpose.NONE,
        /**
         * (0.79.0 §10.4) A sign-in's match code: exactly 2 or 3 ASCII digits as sent (a string, "07" stays "07"), read only
         * from the vault's `match_code` and only for a sign-in; null otherwise. Never taken from [context].
         */
        val matchCode: String? = null,
        override val connectionService: Boolean = false,
        /**
         * (0.89.0 §10.4 "Approval documents") On a challenge that carries a document: `document_sha256`, standard base64
         * of its SHA-256, as the vault sent it, checked only against the fetched document ([ApprovalDocument.check]). A
         * `document_sha256` that is present but not a string is kept as "": it still names a document, which then fails
         * the hash check. Never the document itself, which `connection.authenticate.document` fetches.
         */
        val documentSha256: String? = null,
        /** The document's byte length (`document_size`), when the vault sent a whole number; null otherwise. */
        val documentSize: Int? = null,
        /** `document_required: true`: an approval that does not sign the document cannot count (`update_required`). */
        val documentRequired: Boolean = false,
    ) : Approval {
        override val key: String get() = "auth:$requestId"

        /** Whether the challenge carries a document: it can then never be approved as if it had none. */
        val hasDocument: Boolean get() = documentSha256 != null
    }

    /** `grant.pending` (§10.12): a connection asks to read items. */
    data class GrantRequest(
        val requestId: String,
        val connectionId: String,
        val entries: List<GrantEntry>,
        val uses: Int?,
        val expiresIn: Long?,
        val reason: String?,
        override val receivedAt: Instant,
        override val exp: Instant?,
        override val connectionName: String? = null,
        override val connectionService: Boolean = false,
    ) : Approval {
        override val key: String get() = "grant:$requestId"

        /** The entries an approval grants now (named items that exist); categories are answered in Items. */
        val grantable: List<Int> get() = entries.indices.filter { entries[it].kind == "item" && entries[it].available }
    }

    /** `critical-secret-use.pending` (§10.13): one use of a critical item, with the password. */
    data class CriticalUse(
        val requestId: String,
        val connectionId: String,
        val itemName: String,
        val fieldLabel: String,
        val operation: String,
        val payload: String,
        val payloadSha256: String,
        val context: String?,
        override val receivedAt: Instant,
        override val exp: Instant?,
        override val connectionName: String? = null,
        /** The field's kind (VAULT-MESSAGING 0.21.0 §10.13), as the vault recorded it; null from an older vault. */
        val kind: String? = null,
        override val connectionService: Boolean = false,
    ) : Approval {
        override val key: String get() = "critical:$requestId"

        /**
         * Whether the field can hold the Ed25519 seed a use needs (§10.13 Suitability: a `password`, `text` or
         * `multiline` field); null when the vault did not say. A 0.21.0 vault refuses the others at once and never
         * asks the member; one that still arrives can only be denied.
         */
        val suitable: Boolean? get() = kind?.let { it in SUITABLE_KINDS }

        /**
         * The payload is here and SHA-256(payload) equals [payloadSha256] (§10.13): only then is
         * it shown and the approval offered. A list entry has no payload until `critical-secret-use.get`.
         */
        val payloadVerified: Boolean
            get() = payload.isNotEmpty() && ApprovalParser.payloadSha256(payload)?.let {
                com.vettid.core.crypto.Bytes.constantTimeEquals(it.toByteArray(), payloadSha256.toByteArray())
            } == true
    }

    /** `share.pending` (§10.12): items a share rule asks about. */
    data class ShareDecision(
        val ruleId: String,
        val subjectConnectionId: String?,
        val subjectAgentId: String?,
        val items: List<ShareItem>,
        val reason: String?,
        override val receivedAt: Instant,
        override val exp: Instant? = null,
        override val connectionName: String? = null,
        /** The rule's tags (from `share.rule.list`; the event does not carry them). */
        val tags: List<String> = emptyList(),
        /** The subject's rules (this one included), to name the rule that asks (§10.12, 0.23.0); empty when unknown. */
        val rules: List<com.vettid.core.data.items.ShareRule> = emptyList(),
        override val connectionService: Boolean = false,
    ) : Approval {
        override val key: String get() = "share:$ruleId"

        /** This rule, when the subject's rules are known. */
        val rule: com.vettid.core.data.items.ShareRule? get() = rules.firstOrNull { it.ruleId == ruleId }
    }

    /**
     * `location.request.pending` (§10.16, ANDROID-PLAN §4 "Location", L1b): a connection asks where the member is. There is no
     * decline message: **Not now** sends nothing and the request ends at [exp] (24 h). [note] is the asker's, shown as text.
     */
    data class LocationRequest(
        val requestId: String,
        val connectionId: String,
        val note: String?,
        override val receivedAt: Instant,
        override val exp: Instant?,
        override val connectionName: String? = null,
        override val connectionService: Boolean = false,
        /** The connection's first name for "{First} asks where you are"; null before the names arrive. */
        val firstName: String? = null,
    ) : Approval {
        override val key: String get() = "location:$requestId"
    }

    /**
     * Requests of desktops and agents (`approval.pending`, `device.session.pending`,
     * §6.8): shown as typed rows; v1 pairs no desktops or agents, so they can only be declined.
     */
    data class DeviceRequest(
        val type: String,
        val id: String,
        val deviceName: String?,
        val role: String?,
        val requestType: String?,
        override val receivedAt: Instant,
        override val exp: Instant?,
        override val connectionName: String? = null,
        /** The requesting device (`device_id` of both events, §6.8); null when an event did not say. */
        val deviceId: String? = null,
        /** The length the device asked for (`device.session.pending.seconds`); null for another request or one not known. */
        val seconds: Int? = null,
        /** What a held approval asks (AA5); null for a session request and for one known only from its feed item. */
        val held: HeldRequest? = null,
        /**
         * The approval an agent's `item.run` or `item.proxy` referred again `replaces` (§6.8 step 4), read from the
         * envelope whatever [held] reads as: a deny-only one still replaces the approval it names.
         */
        val replaces: String? = null,
        /** Known only from its feed item (the process ended, `pending.list` not read): deny-only, or Allow for a session. */
        val fromFeed: Boolean = false,
        /**
         * (0.1.145) For a desktop's held block or removal ([HeldRequest.DesktopConnection]): the connection it names, its
         * "First Last" (or a service's name) from `connection.list`, and whether it is a service; unset when the connection
         * is not listed as active or stale, or its names are not held. Not [connectionName]: the entry is the desktop's,
         * and what names an entry generically (the approvals indicator, a row's "from") must not name the target.
         */
        val heldConnection: String? = null,
        val heldService: Boolean = false,
        /** (0.1.146) The day [heldConnection] was connected, set only when another connection has the same shown name. */
        val heldConnectedOn: java.time.LocalDate? = null,
    ) : Approval {
        override val key: String get() = "device:$type:$id"

        /** Prints no name, id or body. */
        override fun toString(): String = "DeviceRequest(type=$type, fromFeed=$fromFeed)"

        /** `device.pair.pending` known from its feed item (AA2 step 2): offers only Reject (owner decision
         * 2026-11-03), or Compare when this phone holds it.
         */
        val isPairing: Boolean get() = type == PAIR_PENDING

        /** `approval.pending`. */
        val isHeld: Boolean get() = type == APPROVAL_PENDING

        /** An access-session request (`device.session.pending`); a renewal when the device has a live session. */
        val isSession: Boolean get() = type == SESSION_PENDING

        /** The device of an access-session request, or null for any other request or an event without one. */
        val sessionDeviceId: String? get() = deviceId.takeIf { isSession }

        companion object {
            const val SESSION_PENDING = "device.session.pending"
            const val APPROVAL_PENDING = "approval.pending"
            const val PAIR_PENDING = "device.pair.pending"
        }
    }
}

/**
 * Whether the member has something to decide: a connection request whose safety code is
 * known and that this member has not approved yet; every other kind until it is decided.
 * Requests waiting for the handshake or for the other member are shown but not counted.
 */
val Approval.needsDecision: Boolean
    get() = when (this) {
        is Approval.ConnectionRequest -> state == RequestState.PENDING
        is Approval.OutgoingRequest -> state == RequestState.PENDING
        else -> true
    }

/** How long an unanswered incoming connection request is kept (§6.4: 7 days). */
val CONNECTION_REQUEST_TTL: Duration = Duration.ofDays(7)

/** The field kinds that can hold an Ed25519 seed for a critical-item use (VAULT-MESSAGING 0.21.0 §10.13). */
val SUITABLE_KINDS: Set<String> = setOf("password", "text", "multiline")
