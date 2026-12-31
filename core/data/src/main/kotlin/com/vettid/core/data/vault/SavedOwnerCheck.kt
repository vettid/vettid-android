package com.vettid.core.data.vault

import com.vettid.core.vault.HeldCounts
import com.vettid.core.vault.OwnerCheckStatus
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * What [OwnerCheckManager] keeps on the phone. [waiting] null: the vault has not said what is waiting (never zero for unknown);
 * [heldTs]: the `ts` of the `vault.held` the counts came from.
 */
@Serializable
internal data class SavedOwnerCheck(
    val state: String,
    val deadline: String? = null,
    val interval: Long = OwnerCheckView.MAX_INTERVAL_S,
    val failures: Int = 0,
    val hold: Boolean = true,
    val holdOffUntil: String? = null,
    val waiting: SavedCounts? = null,
    val heldTs: String? = null,
    /** (Release R) The presence notice is showing ([presenceUnrecorded]), and since which check. */
    val presenceUnrecorded: Boolean = false,
    val presenceCheckAt: String? = null,
    /** (Release L) [idleLockAt]; the vault locked itself ([idleLocked], [idleAfter]); [idleInForce]. */
    val idleLockAt: String? = null,
    val idleLocked: Boolean = false,
    val idleAfter: Long? = null,
    val idleInForce: Long? = null,
    val idleAfterKnown: Long? = null,
    val lockedHere: Boolean = false,
) {
    fun toView() = OwnerCheckView(
        runCatching { OwnerCheckState.valueOf(state) }.getOrDefault(OwnerCheckState.OK),
        instant(deadline), interval, failures, hold, instant(holdOffUntil),
        waiting = waiting?.let { WaitingCounts(it.messages, it.requests, it.calls, it.other) },
        idleLockAt = instant(idleLockAt),
    )

    companion object {
        fun of(v: OwnerCheckView, heldTs: Instant?) = SavedOwnerCheck(
            v.state.name, v.deadline?.toString(), v.intervalSeconds, v.failures, v.hold, v.holdOffUntil?.toString(),
            waiting = v.waiting?.let { SavedCounts(it.messages, it.requests, it.calls, it.other) },
            heldTs = heldTs?.toString(),
            idleLockAt = v.idleLockAt?.toString(),
        )
    }
}

@Serializable
internal data class SavedCounts(val messages: Int = 0, val requests: Int = 0, val calls: Int = 0, val other: Int = 0)

/** An RFC 3339 time, or null for none or one that can't be read. */
internal fun instant(s: String?): Instant? = s?.let {
    try {
        Instant.parse(it)
    } catch (_: DateTimeParseException) {
        null
    }
}

/**
 * The file [persist] writes, never an older state over a newer one: [next] numbers a state in the order it was decided
 * (under the caller's lock), [write] is called outside that lock, so that a slow disk holds up no other caller.
 */
internal class OrderedFile(private val persist: (ByteArray) -> Unit) {
    class Save(val number: Long, val bytes: ByteArray)

    private var numbered = 0L
    private var written = 0L

    /** Under the caller's lock. */
    fun next(bytes: ByteArray) = Save(++numbered, bytes)

    fun write(save: Save) = synchronized(this) {
        if (save.number > written) {
            written = save.number
            runCatching { persist(save.bytes) }
        }
    }
}

internal fun HeldCounts.toCounts() = WaitingCounts(messages, requests, calls, other)

/** The view an owner check's status says; [before]: what was said to wait, for a vault whose status doesn't say it. */
internal fun OwnerCheckStatus.toView(before: WaitingCounts?): OwnerCheckView {
    val shown = when (state) {
        "held" -> OwnerCheckState.HELD
        "due" -> OwnerCheckState.DUE
        else -> OwnerCheckState.OK
    }
    return OwnerCheckView(
        state = shown,
        deadline = instant(deadline),
        intervalSeconds = intervalSeconds ?: OwnerCheckView.MAX_INTERVAL_S,
        failures = failures,
        hold = hold,
        holdOffUntil = instant(holdOffUntil),
        // 0.19.0: the status says what is waiting; from an older vault only `vault.held` does.
        waiting = if (shown == OwnerCheckState.OK) null else waiting?.toCounts() ?: before,
        // (Release L) As the vault computes it now; absent before L.
        idleLockAt = instant(idleLockAt),
    )
}

/**
 * This view of a held or due vault, with what [notice] (the view of a later `vault.held`) says newer: the counts and the
 * times. A `vault.held` also comes with the hold off (§3.6.3) and does not say which, so the state is by this view's own hold.
 */
internal fun OwnerCheckView.withNotice(notice: OwnerCheckView, now: Instant): OwnerCheckView = copy(
    state = if (state == OwnerCheckState.DUE && holdOff(now)) OwnerCheckState.DUE else OwnerCheckState.HELD,
    waiting = notice.waiting ?: waiting,
    deadline = notice.deadline ?: deadline,
    idleLockAt = notice.idleLockAt ?: idleLockAt,
)
