package com.vettid.core.data.vault

/**
 * Which `vault.status` answer the owner check's view takes ([OwnerCheckManager]), when answers cross with passed checks,
 * `vault.held` and each other. Not thread-safe: the manager uses it under the lock it publishes its view under, so that
 * nothing comes between a decision and what is shown.
 *
 * An answer is dropped when it was asked for before
 * - a check that passed since, here or on another device, whatever it says: it tells the state the pass ended;
 * - the vault said it is held or due, if it says the check is not due;
 * - a try spent since (or an unlock, which starts a new count): its count may not know of it (that the vault is held or due
 *   is still true: [Verdict.STATE_ONLY]);
 * - an answer already shown that was asked for later;
 * - the phone forgot the vault.
 */
internal class StatusOrder {
    private var passes = 0
    private var gates = 0
    private var clears = 0
    private var spends = 0
    private var number = 0L

    /** The newest read shown, as it was sent, with the passes and gates known when it was shown. */
    private var shown = Sent(number = 0, passes = 0, gates = 0, clears = 0, spends = 0)

    /** What was known when a read was sent. */
    data class Sent(val number: Long, val passes: Int, val gates: Int, val clears: Int, val spends: Int)

    enum class Verdict {
        /** Show it. */
        TAKE,

        /** Drop it: an answer asked for later is shown already and knew every pass, gate and spent try. */
        SUPERSEDED,

        /** Drop it and ask again: nothing says the state since. */
        ASK_AGAIN,

        /** It says the vault is held or due, and only its count may be old: show that, and ask again. */
        STATE_ONLY,

        /** Drop it: it is of a vault this phone has forgotten. */
        FORGOTTEN,
    }

    /** A check passed. */
    fun passed() {
        passes++
    }

    /** The vault said it is held or due (`vault.held`, `owner_check_required`). */
    fun gated() {
        gates++
    }

    /** The phone forgot the vault (a wipe, a sign-out). */
    fun cleared() {
        clears++
    }

    /** One of the tries left was spent, or the count began anew. */
    fun spent() {
        spends++
    }

    /** A request (a status read, or a check) is about to be sent. */
    fun send(): Sent = Sent(++number, passes, gates, clears, spends)

    /** The answer to [sent] came; [gated]: it says the check is due or the vault held. [Verdict.TAKE] records it as shown. */
    fun answered(sent: Sent, gated: Boolean): Verdict {
        val outdated = passes != sent.passes || spends != sent.spends || (gatedSince(sent) && !gated)
        val older = sent.number < shown.number
        return when {
            forgotten(sent) -> Verdict.FORGOTTEN
            !outdated && !older -> Verdict.TAKE.also { shown = sent.copy(gates = gates) }
            older && shown == shown.copy(passes = passes, gates = gates, spends = spends) -> Verdict.SUPERSEDED
            gated && !older && passes == sent.passes -> Verdict.STATE_ONLY
            else -> Verdict.ASK_AGAIN
        }
    }

    /**
     * Whether the answer shown was asked for after [sent] and its count is still the vault's own (nothing spent and no check
     * passed since it was asked for); null: it was asked for before [sent].
     */
    fun countAfter(sent: Sent): Boolean? =
        if (shown.number > sent.number) shown.passes == passes && shown.spends == spends else null

    /** A check passed after [sent]. */
    fun passedSince(sent: Sent): Boolean = passes != sent.passes

    /** The phone forgot the vault after [sent]. */
    fun forgotten(sent: Sent): Boolean = clears != sent.clears

    /** The tries spent (and counts begun anew) after [sent]. */
    fun spentSince(sent: Sent): Int = spends - sent.spends

    /** The vault said it is held or due after [sent]. */
    private fun gatedSince(sent: Sent): Boolean = gates != sent.gates
}
