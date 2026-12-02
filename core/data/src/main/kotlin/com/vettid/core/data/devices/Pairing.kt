package com.vettid.core.data.devices

import com.vettid.core.crypto.CryptoException
import com.vettid.core.crypto.invite.InviteKind
import com.vettid.core.crypto.invite.InviteQr
import com.vettid.core.data.social.ApprovalParser
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.vaultGuard
import com.vettid.core.vault.VaultApi
import com.vettid.core.vault.VaultJson
import com.vettid.core.vault.VaultMessage
import com.vettid.core.vault.devicePairApprove
import com.vettid.core.vault.devicePairCreate
import com.vettid.core.vault.devicePairReject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.Instant

/**
 * What this phone pairs (`device.pair.create{role}`, VAULT-MESSAGING §10.3): an agent, or (owner decision 2026-11-05, reversing
 * ANDROID-PLAN decision 9) a desktop. [wire] is the role as the vault says it in `device.pair.create` and `device.pair.pending`;
 * [kind] is the `t` of the link (`a` or `d`, §6.7.1), which must match the role or the code is never shown.
 */
enum class PairRole(val wire: String, val kind: InviteKind) {
    AGENT("agent", InviteKind.AGENT),
    DESKTOP("desktop", InviteKind.DESKTOP),
}

/**
 * A pairing code the vault made for an agent or a desktop (`device.pair.create`): [link] is the bare pairing payload, a bearer
 * secret for its few minutes (VAULT-MESSAGING §6.4; ANDROID-PLAN 0.1.53 AA2). (0.1.143, §6.7.2) Or, for a code pairing,
 * [short]: the 8 symbols the device types, shown `XXXX-XXXX` ([shown]), also a bearer secret; with [relay] the relay to type
 * with it (host, and `:port` when `r` has one) when it is not the app's built-in relay. One of [link] and [short]. Its text
 * form never carries either.
 */
class PairingCode(
    val pairingId: String,
    val link: String?,
    val exp: Instant,
    val short: String? = null,
    val relay: String? = null,
) {
    init {
        require((link == null) != (short == null)) { "a pairing has one form" }
    }

    /** The short code as the screen shows it, `XXXX-XXXX`; null for a link. */
    val shown: String? get() = short?.let { it.substring(0, SHORT_HALF) + "-" + it.substring(SHORT_HALF) }

    override fun toString(): String = "PairingCode(exp=$exp)"

    override fun equals(other: Any?): Boolean =
        other is PairingCode && other.pairingId == pairingId && other.link == link && other.exp == exp &&
            other.short == short && other.relay == relay

    override fun hashCode(): Int = pairingId.hashCode()

    private companion object {
        const val SHORT_HALF = 4
    }
}

/**
 * (0.1.143 AA2, 0.1.147) The form a pairing is asked for: the short code first; the link once the member chose "Show a link
 * instead", or the vault answered with a link (a vault before 0.94.0, `claim_unavailable`, a code-less answer asked again).
 */
enum class PairForm { CODE, LINK }

/**
 * A pairing the new device has answered (`device.pair.pending`): what the member compares. [name] is what the device says
 * about itself, sanitised (never trusted); [sas] is the six digits, or null when the event did not carry six digits or
 * was not for the role this phone made the code for, so that it cannot be compared and only rejected. [ends] is when this
 * phone stops offering the approval (10 minutes after the event, never later than the vault's own end).
 */
class PendingPairing(
    val pairingId: String,
    val name: String,
    val sas: String?,
    val ends: Instant,
    /** The event's `pending_id` = the `ref` of the pairing's feed item (VAULT-MESSAGING 0.83.0 §10.3); null if absent. */
    val pendingId: String? = null,
) {
    /** An approval is offered only for a code that can be compared. */
    val comparable: Boolean get() = sas != null

    override fun toString(): String = "PendingPairing(ends=$ends)"

    override fun equals(other: Any?): Boolean =
        other is PendingPairing && other.pairingId == pairingId && other.name == name && other.sas == sas &&
            other.ends == ends && other.pendingId == pendingId

    override fun hashCode(): Int = pairingId.hashCode()
}

/** Where a pairing is (ANDROID-PLAN 0.1.53 AA2). Held in memory only. */
sealed interface PairingStage {
    /** Nothing held. */
    data object Idle : PairingStage

    /** `device.pair.create` is on its way. */
    data object Creating : PairingStage

    /** Step 1: the code is shown. */
    data class Code(val code: PairingCode) : PairingStage

    /**
     * The code expired unused: nothing was paired. The pairing's id and end are kept, only to take a late answer of the
     * device (a pending up to [LATE] after [exp]); the code itself is gone, and the comparison is still required.
     */
    data class CodeExpired(val pairingId: String, val exp: Instant) : PairingStage {
        companion object {
            val LATE: Duration = Duration.ofSeconds(60)
        }
    }

    /** Step 2: the new device has answered; the member compares the code. */
    data class Compare(val pending: PendingPairing) : PairingStage

    /** The member rejected it. [told]: the vault took the rejection (the device is told); false when the request failed. */
    data class Rejected(val told: Boolean) : PairingStage

    /** The approval went through. [deviceId] is the new device's id when known (null: the list opens instead). */
    data class Paired(val name: String, val deviceId: String?) : PairingStage

    /** The pairing ended without an approval (its time ran out, or the vault refused the approval): nothing is paired. */
    data object Ended : PairingStage
}

/** The pairing as the screen sees it: the stage, a request in flight, and the last request's failure. */
data class PairingState(
    val stage: PairingStage = PairingStage.Idle,
    val busy: Boolean = false,
    val error: FailureKind? = null,
    val errorCode: String? = null,
    /** With [PairingStage.Ended]: the approval's outcome is unknown (no answer), so the device may be in the list. */
    val unknownOutcome: Boolean = false,
    /** With [unknownOutcome]: the name the device gave itself (sanitised), for "If <name> is listed…". */
    val agentName: String? = null,
    /** What this pairing is for: the screens say "agent" or "desktop" by it. Set by [PairingManager.start]. */
    val role: PairRole = PairRole.AGENT,
)

/** `device.pair.*` and the vault's device list, so that [PairingManager] can be tested without a vault. */
interface PairingOps {
    /** `device.pair.create{role}`; [code]: with `form: "code"` (§6.7.2). */
    suspend fun create(role: PairRole, code: Boolean = false): JsonObject

    suspend fun approve(pairingId: String, sessionSeconds: Int?)

    suspend fun reject(pairingId: String)
}

/** [PairingOps] over the vault client. */
internal class VaultPairingOps(private val api: VaultApi) : PairingOps {
    override suspend fun create(role: PairRole, code: Boolean): JsonObject = api.devicePairCreate(role.wire, code)

    override suspend fun approve(pairingId: String, sessionSeconds: Int?) = api.devicePairApprove(pairingId, sessionSeconds)

    override suspend fun reject(pairingId: String) = api.devicePairReject(pairingId)
}

/** Pairing an agent or a desktop (ANDROID-PLAN 0.1.53 AA2), as the screens use it. Every failure is a [VaultFailure] in the state. */
@Suppress("TooManyFunctions") // one per screen action, each also by its owner (GC #7370)
interface PairingRepository {
    val state: StateFlow<PairingState>

    /**
     * Step 1: `device.pair.create{role}`; also "New code". A pairing already shown or compared for the same role is kept;
     * one held for the other role is rejected and replaced in this call, and a create of the other role still in flight is
     * superseded (its answer is dropped and rejected).
     */
    /**
     * Step 1 for the screen [owner] (GC #7370, as iOS): from here the pairing is [owner]'s, so that an earlier screen's late
     * [leave] or [acknowledge] (Navigation may clear a popped screen after the next one started) touches nothing of it.
     */
    suspend fun start(role: PairRole, owner: Any?)

    /**
     * (0.1.143 AA2) "Show a link instead" on the code screen of [owner]: the code is rejected, and a link pairing is made and
     * shown. From here New code and Try again make links too, until the member leaves the pairing screen ([leave]).
     */
    suspend fun showLink(owner: Any?)

    /** A screen opened for the pairing held (from its feed item) takes it as its own: see [start]'s owner. */
    fun claim(owner: Any)

    /**
     * Step 3: `device.pair.approve`, with the first access length in seconds (null: no access yet); never any grants. Bound to
     * the comparison the sheet showed (GC #7370): refused, with nothing sent, when the pairing held is not [pairingId].
     */
    suspend fun approve(sessionSeconds: Int?, pairingId: String)

    /**
     * "They don't match": `device.pair.reject`; the stage becomes [PairingStage.Rejected]. Bound to the comparison shown:
     * nothing is done when the pairing held is not [pairingId].
     */
    suspend fun reject(pairingId: String)

    /**
     * The screen [owner] left without an answer: a pairing not approved is rejected, and nothing is held; nothing is done
     * when the pairing held is another screen's (null: whatever is held).
     */
    fun leave(owner: Any?)

    /** A final stage was read (rejected, paired, ended, expired): back to nothing held. */
    fun acknowledge() = acknowledge(null)

    /** [acknowledge] by the screen [owner]: nothing is done when the pairing held is another screen's (null: whatever is held). */
    fun acknowledge(owner: Any?)

    /**
     * (iOS #255) The daily check passed: the refusal of a comparison [owner] holds ([FailureKind.OWNER_CHECK_REQUIRED] on a
     * kept comparison) is cleared so that it may be approved again. Nothing else: not another screen's, not a failed create
     * (its failure stays, with Try again), not while busy. Checked and cleared in one step under the lock.
     */
    fun acknowledgeRefusal(owner: Any)
}

/**
 * [PairingRepository] over [PairingOps]. Fails secure: nothing is approved except by the member's tap on a code that
 * can be compared, within the time the vault allows; an expired code, a rejected, abandoned or failed pairing grants
 * nothing. Memory only: [clear] (lock, hold, wipe, deletion) drops all of it. Events reach it through [onEvent] only
 * after the app's lock guard took them.
 *
 * [knownDeviceIds] (null while the list was never read) and [readDevices] find the new device's `device_id` when the
 * `device.paired` feed item does not arrive in time ([ID_WAIT]).
 */
@Suppress("TooManyFunctions") // the repository, plus the no-screen forms tests use
class PairingManager(
    private val scope: CoroutineScope,
    private val ops: suspend () -> PairingOps,
    private val now: () -> Instant = Instant::now,
    private val knownDeviceIds: () -> Set<String>? = { null },
    private val readDevices: suspend () -> List<DeviceInfo> = { emptyList() },
    private val onPaired: () -> Unit = {},
    /**
     * The comparison of the pairing with this `pending_id` (the `ref` of its feed item) is over: approved, rejected, ended,
     * expired or cleared. Its entry in Approvals goes (AA5).
     */
    private val onCompareLeft: (pendingId: String) -> Unit = {},
    /** The app's built-in relay for its environment (canonical, `https://host[:port]`): a code's other relay is shown. */
    private val builtInRelay: () -> String? = { null },
) : PairingRepository {
    /**
     * (0.1.143, 0.1.147) The form the next pairing is asked for: the code, until the link was asked for (Show a link instead,
     * or the vault's fallback); back to the code only when the screen is left ([cancel]), a new screen takes the pairing
     * ([begin], [claim]), or at a lock ([clear]: the lead's ruling, GC #22582). Under [lock].
     */
    private var form = PairForm.CODE

    private val lock = Any()
    private val flow = Notifying()

    /**
     * The state, telling [onCompareLeft] when a comparison is left (any new state whose comparison is not the one it was in):
     * approved, rejected, ended, expired or cleared.
     */
    private inner class Notifying {
        private val inner = MutableStateFlow(PairingState())

        var value: PairingState
            get() = inner.value
            set(v) {
                val before = pendingOf(inner.value)
                inner.value = v.copy(role = role)
                if (before != null && before != pendingOf(v)) onCompareLeft(before)
            }

        fun update(f: (PairingState) -> PairingState) {
            value = f(value)
        }

        fun asStateFlow(): StateFlow<PairingState> = inner.asStateFlow()

        private fun pendingOf(s: PairingState): String? = (s.stage as? PairingStage.Compare)?.pending?.pendingId
    }
    private var generation = 0

    /**
     * The screen whose pairing is held (GC #7370): set by its [start] or [claim], dropped by [clear]. A [leave] or [acknowledge]
     * of another screen does nothing.
     */
    private var owner: Any? = null

    /**
     * (Re-check Low 1) The owner left while its approval was out (a cancel can't stop it): if the vault then keeps the
     * comparison open (the daily check due), it is rejected instead of kept with no screen. The same holds while the member's
     * own reject is out (busy too): that reject settles it. Reset by a new owner ([claim], a [start] by another screen), by a
     * start that makes a new code, when the member's rejection of that comparison settles, and by [clear]. A settled
     * approval does not reset it: it then outlives that comparison until the next new code, [claim] or [clear].
     */
    private var ownerLeft = false

    /** (Tests) The owner-left mark (iOS #255: cleared when a rejection settles). */
    internal val abandoned: Boolean get() = synchronized(lock) { ownerLeft }

    /** Whether [by] may act on the pairing held: an unowned call, or the owner's. */
    private fun mayAct(by: Any?): Boolean = by == null || owner === by

    override fun claim(owner: Any) {
        synchronized(lock) {
            // A screen that takes the pairing over is there: the earlier one's leaving no longer decides it (re-check nit 1).
            // (0.1.147) A screen opened again starts with the code: its New code asks for one.
            if (this.owner !== owner) form = PairForm.CODE
            this.owner = owner
            ownerLeft = false
        }
    }

    /** What the pairing in hand is for; every state is stamped with it. */
    private var role = PairRole.AGENT
    private var timer: Job? = null

    /** `device_id`s of `device.paired` feed items seen while an approval was in flight or just done. */
    private var arrivals = mutableListOf<String>()
    private var watching = false

    /** The ids listed before the approval, and when it started: an arrival that was listed before, or older, is not it. */
    private var baseline: Set<String>? = null
    private var watchFrom: Instant = Instant.EPOCH

    override val state: StateFlow<PairingState> = flow.asStateFlow()

    /** Forgets everything: the vault locked, was held or wiped. A request on its way is not applied afterwards. */
    fun clear() {
        synchronized(lock) {
            generation++
            // A lock: the next screen starts with the code, even one still open behind the lock (fail-safe, one tap; the
            // lead's ruling, GC #22582, the ANDROID-PLAN 0.1.147 erratum).
            form = PairForm.CODE
            timer?.cancel()
            timer = null
            arrivals = mutableListOf()
            watching = false
            role = PairRole.AGENT
            owner = null
            ownerLeft = false
            flow.value = PairingState()
        }
    }

    /** `device.pair.pending` for the pairing shown, and the `device.paired` feed item that names the new device. */
    fun onEvent(m: VaultMessage) {
        when (m.type) {
            "device.pair.pending" -> pending(m.body)
            "feed.event" -> if (VaultJson.str(m.body, "kind") == "device.paired") {
                val id = VaultJson.str(m.body, "device_id")?.takeIf { it.isNotEmpty() }
                val at = ApprovalParser.instant(VaultJson.str(m.body, "at"))
                synchronized(lock) {
                    // Only a new device, from after the approval started (a little slack for the clocks).
                    val fresh = at != null && !at.isBefore(watchFrom.minus(CLOCK_SLACK))
                    if (!watching || id == null) return@synchronized
                    val usable = fresh && baseline?.contains(id) != true
                    if (usable && id !in arrivals) arrivals.add(id)
                }
            }
        }
    }

    private fun pending(body: JsonObject) {
        val id = VaultJson.str(body, "pairing_id")?.takeIf { it.isNotEmpty() } ?: return
        val at = now()
        synchronized(lock) {
            val s = flow.value
            // Only the pairing this phone made, once: a second event for it, or one for another, changes nothing.
            if (!ours(s.stage, id, at)) return
            val sas = if (VaultJson.str(body, "role") == role.wire) readSas(VaultJson.str(body, "sas")) else null
            val ends = at.plus(WINDOW)
            val p = PendingPairing(
                id, DeviceWire.cleanName(VaultJson.str(body, "name")), sas, ends,
                VaultJson.str(body, "pending_id")?.takeIf { it.isNotEmpty() },
            )
            timer?.cancel()
            val gen = generation
            timer = scope.launch { endAt(ends, gen) { it is PairingStage.Compare && it.pending.pairingId == id } }
            flow.value = PairingState(PairingStage.Compare(p))
        }
    }

    /** Whether [stage] is the pairing [id] this phone made and still takes the device's answer at [at]. */
    private fun ours(stage: PairingStage, id: String, at: Instant): Boolean = when (stage) {
        // (iOS #242 review) A pending up to [PairingStage.CodeExpired.LATE] after exp, also while the stage is still Code because
        // the timer has not run (a deep sleep: `delay` stops while the wall clock runs on), as the expired stage takes it.
        is PairingStage.Code -> stage.code.pairingId == id && !at.isAfter(stage.code.exp.plus(PairingStage.CodeExpired.LATE))
        is PairingStage.CodeExpired -> stage.pairingId == id && !at.isAfter(stage.exp.plus(PairingStage.CodeExpired.LATE))
        else -> false
    }

    /** At [at] a stage that [still] holds ends: nothing was approved, so nothing is. */
    private suspend fun endAt(at: Instant, gen: Int, still: (PairingStage) -> Boolean) {
        val wait = Duration.between(now(), at)
        if (!wait.isNegative) delay(wait.toMillis() + 1)
        synchronized(lock) {
            val s = flow.value
            if (gen != generation || !still(s.stage)) return
            // An approval in flight settles it by its answer.
            if (s.busy) return
            val st = s.stage
            flow.value = if (st is PairingStage.Code) {
                PairingState(PairingStage.CodeExpired(st.code.pairingId, st.code.exp))
            } else {
                PairingState(PairingStage.Ended)
            }
        }
    }

    /** [start] with no screen named (tests): what is held is nobody's in particular. */
    internal suspend fun start(role: PairRole = PairRole.AGENT) = start(role, null)

    /** [leave] with no screen named (tests). */
    internal fun leave() = leave(null)

    override suspend fun start(role: PairRole, owner: Any?) = begin(role, owner, toLink = false)

    override suspend fun showLink(owner: Any?) = begin(null, owner, toLink = true)

    /**
     * [start], or with [toLink] "Show a link instead": only over a code shown to [owner] ([role] null: the role held), which is
     * rejected and replaced by a link pairing.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongMethod") // the guards of a state machine: each is one early exit
    private suspend fun begin(role: PairRole?, owner: Any?, toLink: Boolean) {
        val gen: Int
        // A pairing of the other role that this start replaces: the vault is told it is not wanted.
        var replaced: String? = null
        val wanted: PairRole
        synchronized(lock) {
            if (toLink) {
                // Only over a code of this screen's, shown (not a link, not a comparison, not while a request is out).
                val shortShown = (flow.value.stage as? PairingStage.Code)?.code?.short != null
                if (!mayAct(owner) || flow.value.busy || !shortShown) return
            }
            wanted = role ?: this.role
            // A new screen starts with the code (0.1.147: the form goes back to a code only when the screen is left and opened
            // again); the same screen's New code and Try again keep the form shown.
            if (owner != null && this.owner !== owner && !toLink) form = PairForm.CODE
            // From here what is held is this screen's, also a pairing kept below (a live code, a comparison) that it shows. By
            // design before the guards: a screen that is shown a kept pairing (it returns early) owns it as much as a new one.
            if (owner != null) {
                // (iOS #255) Only a new owner resets the mark: a screen that takes over a pairing kept below (a busy
                // comparison) is there; the same screen starting again has not come back from leaving.
                if (this.owner !== owner) ownerLeft = false
                this.owner = owner
            }
            val s = flow.value
            if (s.stage !is PairingStage.Idle && this.role != wanted) {
                // The other button: the held pairing is rejected and replaced in one step, so no state of it is left behind. An
                // approval in flight is not interrupted. A create in flight is superseded: its answer is dropped and rejected.
                if (s.busy && s.stage !is PairingStage.Creating) return
                replaced = when (val st = s.stage) {
                    is PairingStage.Code -> st.code.pairingId
                    is PairingStage.CodeExpired -> st.pairingId
                    is PairingStage.Compare -> st.pending.pairingId
                    else -> null
                }
            } else {
                if (s.busy || s.stage is PairingStage.Creating || s.stage is PairingStage.Compare) return
                if (!toLink && s.stage is PairingStage.Code && s.stage.code.exp.isAfter(now())) return
                // (iOS #242 review) "New code" after the code ended: its pairing may still take a late handshake, so the
                // vault is told it is not wanted, as for the other role.
                replaced = heldId(s.stage)
            }
            // Every start is a new generation (iOS #242 review): nothing of an earlier start's request, timer or id search applies,
            // and its arrivals are not this pairing's.
            generation++
            arrivals = mutableListOf()
            watching = false
            ownerLeft = false
            gen = generation
            timer?.cancel()
            this.role = wanted
            if (toLink) form = PairForm.LINK
            flow.value = PairingState(PairingStage.Creating, busy = true)
        }
        // "Show a link instead" (0.1.143): the code is rejected first, then the link is asked for; any other replaced pairing in
        // the background. Best effort, as every reject here: one that fails (the vault ends the code itself within its
        // minutes) does not stop the link.
        replaced?.let { id -> if (toLink) withContext(NonCancellable) { sendReject(id) } else scope.launch { sendReject(id) } }
        // Once sent, the answer is applied (or rejected) whatever became of the caller: a cancelled screen must neither strand
        // the pairing in Creating nor leave an unwanted code at the vault.
        withContext(NonCancellable) {
            try {
                val code = obtain(wanted, gen)
                var stale: String? = null
                synchronized(lock) {
                    if (gen != generation) {
                        // Superseded or cleared while the request was out: not shown. Told it is not wanted, unless it is the
                        // pairing held now.
                        if (code.pairingId != heldId(flow.value.stage)) stale = code.pairingId
                    } else {
                        timer = scope.launch { endAt(code.exp, gen) { it is PairingStage.Code } }
                        flow.value = PairingState(PairingStage.Code(code))
                    }
                }
                // In the manager's scope, like the replaced id's: it never depends on the caller staying alive.
                stale?.let { id -> scope.launch { sendReject(id) } }
            } catch (e: VaultFailure) {
                synchronized(lock) {
                    if (gen == generation) flow.value = PairingState(PairingStage.Idle, error = e.kind, errorCode = e.shownCode)
                }
            }
        }
    }

    /**
     * The pairing to show for [role] (0.1.143 AA2; VAULT-MESSAGING §6.7.2): in the form held, the code first. A link answer (a
     * vault before 0.94.0) or `claim_unavailable` goes to the link at once, as does a code answer that does not read (its
     * pairing rejected). A code-less answer (the vault's cached copy, step 6) is asked again once with a new request; still
     * code-less, or a `limit` on that re-ask, the link is made. Every code-less pairing is rejected, however the re-ask ends.
     * (When the re-ask brings a code, the code-less pairing is not: the new one replaced it.) The code-less pairings are rejected
     * before the link is asked for (§6.7.2 step 6 b), each best effort as every reject here: one that fails does not stop the
     * link. From the link on, the form held is the link ([form]). A start superseded meanwhile (a new start, a leave, a lock)
     * asks nothing more: a second code request would cancel the code another start shows (one live code per vault, and five
     * codes an hour). The checks are made under the lock just before each request; a start superseded between a check and its
     * request (the request is already out) is caught by its answer, which [begin] drops and rejects.
     */
    @Suppress("ReturnCount")
    private suspend fun obtain(role: PairRole, gen: Int): PairingCode {
        // The form and the generation under one lock: a start superseded (Show a link instead's own reject is awaited first)
        // asks for nothing, whatever form the screen that superseded it reset.
        if (heldForm(gen) == PairForm.LINK) return vaultGuard { read(ops().create(role), role) }
        val first = try {
            vaultGuard { ops().create(role, code = true) }
        } catch (e: VaultFailure) {
            if (e.code == CLAIM_UNAVAILABLE) return toLink(role, gen)
            throw e
        }
        val codeless = mutableListOf<String>()
        try {
            coded(first, role, gen)?.let { return it }
            VaultJson.str(first, "pairing_id")?.takeIf { it.isNotEmpty() }?.let { codeless += it }
            return reAsk(role, gen, codeless)
        } finally {
            // What is left (a failure on the way): rejected in the background.
            codeless.forEach { id -> scope.launch { sendReject(id) } }
        }
    }

    /** The form held for the start [gen]; throws when it was superseded (nothing more is asked for it). Under [lock]. */
    private fun heldForm(gen: Int): PairForm =
        synchronized(lock) { if (gen != generation) null else form } ?: throw VaultFailure(FailureKind.OTHER, SUPERSEDED)

    /**
     * §6.7.2 step 6: a code-less answer is asked again once, with a new request. [codeless] holds the code-less pairings; those
     * still in it when this ends are the caller's to reject.
     */
    @Suppress("ReturnCount") // each end of the re-ask: a code, the link
    private suspend fun reAsk(role: PairRole, gen: Int, codeless: MutableList<String>): PairingCode {
        current(gen)
        val again = try {
            vaultGuard { ops().create(role, code = true) }
        } catch (e: VaultFailure) {
            if (e.code == CLAIM_UNAVAILABLE || e.code == LIMIT) return toLink(role, gen, codeless)
            throw e
        }
        coded(again, role, gen)?.let {
            // The re-ask's code: its new pairing replaced the code-less one at the vault (one live code), and is not rejected
            // here, whatever its id.
            if (it.short != null) codeless.clear()
            return it
        }
        VaultJson.str(again, "pairing_id")?.takeIf { it.isNotEmpty() }?.let { codeless += it }
        return toLink(role, gen, codeless)
    }

    /** Throws when the start [gen] was superseded: nothing more is asked for it. */
    private fun current(gen: Int) {
        if (synchronized(lock) { gen != generation }) throw VaultFailure(FailureKind.OTHER, SUPERSEDED)
    }

    /**
     * From here on the link (0.1.147): only for the start still current. The pairings in [rejectFirst] are rejected before the
     * link is asked for (§6.7.2 step 6 b), and taken out of the list (so they are not sent again).
     */
    private suspend fun toLink(role: PairRole, gen: Int, rejectFirst: MutableList<String> = mutableListOf()): PairingCode {
        rejectFirst.forEach { sendReject(it) }
        rejectFirst.clear()
        synchronized(lock) {
            if (gen != generation) throw VaultFailure(FailureKind.OTHER, SUPERSEDED)
            form = PairForm.LINK
        }
        return vaultGuard { read(ops().create(role), role) }
    }

    /**
     * A `form: "code"` answer: the code, a link (a vault before 0.94.0 ignores `form`: the link screen at once, and the form
     * held becomes the link), or null when it carries neither (the cached copy, §6.7.2 step 6). A code that does not read is
     * never shown: its pairing is rejected and the link is made, so the member is never left without a way to pair.
     */
    private suspend fun coded(body: JsonObject, role: PairRole, gen: Int): PairingCode? = when {
        VaultJson.str(body, "link") != null -> {
            synchronized(lock) { if (gen == generation) form = PairForm.LINK }
            read(body, role)
        }
        VaultJson.str(body, "code") == null -> null
        else -> readShort(body) ?: toLink(role, gen, listOfNotNull(VaultJson.str(body, "pairing_id")).toMutableList())
    }

    /**
     * A code answer `{pairing_id, code, exp, r}`: [code] exactly 8 symbols of the §6.7.2 alphabet and `r` a canonical relay
     * (`https://`, a lower-case DNS host, `:port` only when not 443) and a readable `exp`; else null, and it is never shown
     * (the caller rejects it and makes the link). The relay is shown when it is not the app's built-in one.
     */
    private fun readShort(body: JsonObject): PairingCode? {
        val id = VaultJson.str(body, "pairing_id")?.takeIf { it.isNotEmpty() } ?: throw VaultFailure(FailureKind.OTHER, "unreadable_result")
        val code = VaultJson.str(body, "code")?.takeIf { CODE.matches(it) }
        val r = VaultJson.str(body, "r")?.takeIf { canonicalRelay(it) }
        val vaultExp = ApprovalParser.instant(VaultJson.str(body, "exp"))
        if (code == null || r == null || vaultExp == null) return null
        val exp = minOf(vaultExp, now().plus(CODE_MAX))
        val relay = r.takeIf { it != builtInRelay() }?.removePrefix("https://")
        return PairingCode(id, link = null, exp = exp, short = code, relay = relay)
    }

    /** The id of the pairing a stage holds, if it holds one. */
    private fun heldId(stage: PairingStage): String? = when (stage) {
        is PairingStage.Code -> stage.code.pairingId
        is PairingStage.CodeExpired -> stage.pairingId
        is PairingStage.Compare -> stage.pending.pairingId
        else -> null
    }

    /**
     * The answer as a code: a link that is not a pairing of [role] (an agent's for a desktop, or the reverse), or one that
     * does not read, is never shown.
     */
    @Suppress("ThrowsCount")
    private fun read(body: JsonObject, role: PairRole): PairingCode {
        val id = VaultJson.str(body, "pairing_id")?.takeIf { it.isNotEmpty() }
        val link = VaultJson.str(body, "link")?.takeIf { it.isNotEmpty() }
        if (id == null || link == null) throw VaultFailure(FailureKind.OTHER, "unreadable_result")
        val q = try {
            InviteQr.parseLink(link)
        } catch (e: CryptoException) {
            throw unwanted(id, e)
        } catch (e: IllegalArgumentException) {
            throw unwanted(id, e)
        }
        if (q.kind != role.kind) throw unwanted(id, null)
        val at = now()
        val own = Instant.ofEpochSecond(q.exp)
        // The earliest of what the vault says and what the link says, and never longer than a code lives (§6.4).
        val exp = listOfNotNull(ApprovalParser.instant(VaultJson.str(body, "exp")), own, at.plus(CODE_MAX)).min()
        return PairingCode(id, link, exp)
    }

    /**
     * A pairing the vault made that this phone will not show (a link of the other kind, or one that does not read): it is
     * rejected by its id at once, in this manager's scope, instead of being left to expire. Nothing of it is shown.
     */
    private fun unwanted(id: String, cause: Throwable?): VaultFailure {
        scope.launch { sendReject(id) }
        return VaultFailure(FailureKind.OTHER, "unreadable_result", cause = cause)
    }

    @Suppress("ReturnCount")
    override suspend fun approve(sessionSeconds: Int?, pairingId: String) {
        val gen: Int
        val p: PendingPairing
        val forRole: PairRole
        synchronized(lock) {
            val s = flow.value
            val c = s.stage as? PairingStage.Compare ?: return
            // Only the comparison the sheet showed (GC #7370): another pairing held now is not approved by that tap.
            if (c.pending.pairingId != pairingId) return
            forRole = role
            // Never an approval of what cannot be compared, nor after this phone's time ran out, nor twice.
            if (s.busy || !c.pending.comparable || !c.pending.ends.isAfter(now())) return
            if (sessionSeconds != null && sessionSeconds !in SESSION_MIN..SESSION_MAX) return
            gen = generation
            p = c.pending
            arrivals = mutableListOf()
            watching = true
            // What the list shows now, and nothing is read first (the list may never have been loaded: then no guess).
            baseline = knownDeviceIds()
            watchFrom = now()
            flow.value = PairingState(c, busy = true)
        }
        // Once sent, everything up to the settled stage runs to its end: a screen that left (a cancelled caller) must not
        // strand the pairing busy and watching.
        withContext(NonCancellable) {
            try {
                settle(gen, p, forRole, sessionSeconds)
            } finally {
                // Only this approval's watch: a newer pairing's (a later generation) goes on.
                synchronized(lock) { if (gen == generation) watching = false }
            }
        }
    }

    private suspend fun settle(gen: Int, p: PendingPairing, forRole: PairRole, sessionSeconds: Int?) {
        try {
            sent { ops().approve(p.pairingId, sessionSeconds) }
        } catch (e: VaultFailure) {
            failed(gen, p, forRole, e)
            return
        }
        synchronized(lock) {
            if (gen != generation) return
            timer?.cancel()
            timer = null
            flow.value = PairingState(PairingStage.Paired(p.name, null))
        }
        runCatching { onPaired() }
        val id = findDevice(p, forRole, gen)
        synchronized(lock) {
            if (gen == generation && flow.value.stage is PairingStage.Paired) flow.value = PairingState(PairingStage.Paired(p.name, id))
        }
    }

    @Suppress("ReturnCount")
    private suspend fun failed(gen: Int, p: PendingPairing, forRole: PairRole, e: VaultFailure) {
        // No answer at all: the vault may have taken the approval. Look for the new device before saying anything.
        val unknown = e.kind == FailureKind.NETWORK || e.kind == FailureKind.NO_RESPONSE
        val found = if (unknown) findDevice(p, forRole, gen) else null
        synchronized(lock) {
            if (gen != generation) return
            watching = false
            if (found != null) {
                timer?.cancel()
                timer = null
                flow.value = PairingState(PairingStage.Paired(p.name, found))
                runCatching { onPaired() }
                return
            }
            // The daily check is due: the approval was not sent for it, and the same code may still be compared, unless the
            // screen that asked has left (then nothing may approve it any more: it is rejected below).
            if (e.kind == FailureKind.OWNER_CHECK_REQUIRED && p.ends.isAfter(now()) && !ownerLeft) {
                flow.value = PairingState(PairingStage.Compare(p), error = e.kind, errorCode = e.shownCode)
                return
            }
            timer?.cancel()
            timer = null
            // A definite refusal only: when there was no answer at all the vault may have taken it, which the ending below says.
            if (ownerLeft && !unknown) {
                // Its screen is gone: nothing is held, and the vault is told the pairing is not wanted.
                flow.value = PairingState()
                scope.launch { sendReject(p.pairingId) }
                return
            }
            // Any other answer: the pairing may have ended (the app does not know when, §10.3), so nothing is paired
            // as far as this phone knows. When there was no answer at all the vault may have taken it: say so.
            flow.value = PairingState(
                PairingStage.Ended,
                error = e.kind,
                errorCode = e.shownCode,
                unknownOutcome = unknown,
                agentName = p.name,
            )
        }
    }

    /**
     * The new device's `device_id` (ANDROID-PLAN 0.1.53 AA2 step 4): from the `device.paired` feed item, else within
     * [ID_WAIT] from the list, the one entry of the role that was not listed before and carries the compared name. Null when
     * none or more than one fits: the list opens instead.
     */
    @Suppress("ReturnCount")
    private suspend fun findDevice(p: PendingPairing, forRole: PairRole, gen: Int): String? {
        var waited = 0L
        while (waited < ID_WAIT.toMillis()) {
            synchronized(lock) {
                // The arrivals are the newest approval's: a pairing started since is not this one's to read.
                if (gen != generation) return null
                arrivals.singleOrNull()?.let { return it }
            }
            delay(POLL_MS)
            waited += POLL_MS
        }
        synchronized(lock) {
            if (gen != generation) return null
            if (arrivals.size == 1) return arrivals.single()
            if (arrivals.size > 1) return null
        }
        val known = synchronized(lock) { baseline } ?: return null
        val list = try {
            readDevices()
        } catch (_: VaultFailure) {
            return null
        }
        return list.filter { forRole.matches(it) && it.id !in known && it.name == p.name }.singleOrNull()?.id
    }

    @Suppress("ReturnCount") // the guards of a state machine: each is one early exit
    override suspend fun reject(pairingId: String) {
        val p: PendingPairing
        synchronized(lock) {
            val c = flow.value.stage as? PairingStage.Compare ?: return
            // Only the comparison shown (GC #7440): another pairing held now is not rejected by that tap.
            if (c.pending.pairingId != pairingId) return
            if (flow.value.busy) return
            p = c.pending
            flow.value = PairingState(c, busy = true)
        }
        val told = sendReject(p.pairingId)
        synchronized(lock) {
            val s = flow.value.stage
            if (s is PairingStage.Compare && s.pending.pairingId == p.pairingId) {
                // (iOS #255) The rejection of this comparison has settled: a leave made while it was out has nothing more to
                // decide. Only for it: a late rejection of an earlier pairing leaves a later one's mark alone.
                ownerLeft = false
                timer?.cancel()
                timer = null
                flow.value = PairingState(PairingStage.Rejected(told))
            }
        }
    }

    /** Cancel with no screen named (tests): a pairing not approved is rejected, and nothing is held. */
    internal suspend fun cancel() = cancel(null)

    @Suppress("ReturnCount") // the guards of a state machine: each is one early exit
    private suspend fun cancel(by: Any?) {
        val id: String
        synchronized(lock) {
            // Also checked here: another screen may have started between the leave and this.
            if (!mayAct(by)) return
            // (0.1.147) The screen is left: the next one starts with the code again.
            form = PairForm.CODE
            val s = flow.value
            id = when (val st = s.stage) {
                is PairingStage.Code -> st.code.pairingId
                is PairingStage.Compare -> if (s.busy) {
                    // The approval is out: it settles by its answer, which rejects rather than keeps it (re-check Low 1).
                    ownerLeft = true
                    return
                } else {
                    st.pending.pairingId
                }
                // A late handshake of the expired code may still be live: the vault is told this one is not wanted.
                is PairingStage.CodeExpired -> st.pairingId
                else -> {
                    // (iOS #242 review) Leaving while the create is out: a new generation, so that its answer is dropped and
                    // rejected when it arrives (as for any dropped create), and nothing is held.
                    if (st is PairingStage.Creating) {
                        generation++
                        timer?.cancel()
                        timer = null
                        flow.value = PairingState()
                    } else if (!s.busy) {
                        flow.value = PairingState()
                    }
                    return
                }
            }
            timer?.cancel()
            timer = null
            flow.value = PairingState()
        }
        // Nothing is held any more; the vault is told (best effort: the pairing ends by itself within 10 minutes).
        sendReject(id)
    }

    override fun leave(owner: Any?) {
        // Decided now, under the lock: a screen that left after another started takes nothing of the other's.
        synchronized(lock) { if (!mayAct(owner)) return }
        scope.launch { cancel(owner) }
    }

    override fun acknowledgeRefusal(owner: Any) {
        synchronized(lock) {
            val s = flow.value
            // Busy is a defence only: an approval or a rejection going out clears the error, so no state is busy and refused.
            if (owner !== this.owner || s.busy) return
            if (s.stage is PairingStage.Compare && s.error == FailureKind.OWNER_CHECK_REQUIRED) flow.value = PairingState(s.stage)
        }
    }

    override fun acknowledge(owner: Any?) {
        synchronized(lock) {
            if (!mayAct(owner)) return
            val s = flow.value
            if (s.busy) return
            when (val st = s.stage) {
                is PairingStage.Rejected, is PairingStage.Paired, PairingStage.Ended -> flow.update { PairingState() }
                // (iOS #242 review) An expired code's pairing may still take a late handshake: the vault is told it is not
                // wanted ("New code" reads the expired stage first).
                is PairingStage.CodeExpired -> {
                    flow.update { PairingState() }
                    scope.launch { sendReject(st.pairingId) }
                }
                PairingStage.Idle -> if (s.error != null) flow.value = PairingState()
                // The daily check passed: the refused approval may be sent again for the same comparison. (iOS #255) Only by
                // that comparison's owner: a screen's start-time acknowledge (no owner) leaves a refusal another screen kept.
                is PairingStage.Compare -> if (s.error != null && owner != null && owner === this.owner) flow.value = PairingState(s.stage)
                else -> Unit
            }
        }
    }

    /** `device.pair.reject`; whether the vault took it. A failure is not an error to show: nothing is paired either way. */
    private suspend fun sendReject(id: String): Boolean = try {
        sent { ops().reject(id) }
        true
    } catch (_: VaultFailure) {
        false
    }

    /**
     * A request that is not abandoned half way: once it was sent, its answer is applied even if the screen that asked has
     * gone (a cancelled caller would leave the state waiting for an answer that nobody reads).
     */
    private suspend fun <T> sent(block: suspend () -> T): T = withContext(NonCancellable) { vaultGuard { block() } }

    private companion object {
        val WINDOW: Duration = Duration.ofMinutes(10)
        val CODE_MAX: Duration = Duration.ofMinutes(10).plusSeconds(60)
        val ID_WAIT: Duration = Duration.ofSeconds(10)
        const val POLL_MS = 250L
        val CLOCK_SLACK: Duration = Duration.ofSeconds(30)
        const val SESSION_MIN = 60
        const val SESSION_MAX = 86_400
        val SAS = Regex("[0-9]{6}")

        /** A short code: 8 symbols of `23456789ABCDEFGHJKMNPQRSTUVWXYZ` (VAULT-MESSAGING §6.7.2, ENROLLMENT-CODES §3.1). */
        val CODE = Regex("[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{8}")

        /**
         * A canonical relay base URL (§6.7.2 "The relay's base URL"): `https://`, a lower-case ASCII DNS name (labels of letters,
         * digits and inner hyphens; the last starts with a letter, so no IPv4 literal; no brackets, so no IPv6), `:port` (1 to
         * 65535, no leading zero) only when not 443, nothing after.
         */
        private val RELAY = Regex(
            "https://(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)*[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?(?::([1-9][0-9]{0,4}))?",
        )
        private const val MAX_HOST = 253
        private const val MAX_PORT = 65_535
        private const val HTTPS_PORT = 443

        /** Whether [r] is a relay base URL in the vault's canonical form (§6.7.2). */
        fun canonicalRelay(r: String): Boolean {
            val m = RELAY.matchEntire(r) ?: return false
            val port = m.groupValues[1].takeIf { it.isNotEmpty() }?.toInt()
            val host = r.removePrefix("https://").substringBefore(':')
            return host.length <= MAX_HOST && (port == null || port in 1..MAX_PORT && port != HTTPS_PORT)
        }
        const val CLAIM_UNAVAILABLE = "claim_unavailable"
        const val SUPERSEDED = "superseded"
        const val LIMIT = "limit"

        /** The six digits, from "123456" or "123 456"; null for anything else. */
        fun readSas(s: String?): String? = s?.replace(" ", "")?.takeIf { SAS.matches(it) }
    }
}

/** Whether [d] is a device of this role (this phone is neither). */
internal fun PairRole.matches(d: DeviceInfo): Boolean = when (this) {
    PairRole.AGENT -> d.isAgent
    PairRole.DESKTOP -> !d.thisPhone && d.kind == DeviceInfo.KIND_DESKTOP
}
