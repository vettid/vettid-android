package com.vettid.core.data.vault

/**
 * Which `vault.status` answer the owner check's view takes ([OwnerCheckManager]), when answers cross with passed checks,
 * `vault.held` and each other. Not thread-safe: the manager uses it under the lock it publishes its view under, so that
 * nothing comes between a decision and what is shown.
 *
 * An answer is dropped when it was asked for before
 * - a check that passed since, here or on another device, whatever it says: it tells the state the pass ended;
 * - the vault said it is held or due, if it says the check is not due;
 * - a try spent since, or a start or an unlock, which begins a new count: its count may not be the one now (that the vault is
 *   held or due is still true: [Verdict.STATE_ONLY]);
 * - an answer already shown that was asked for later;
 * - the phone forgot the vault.
 */
internal class StatusOrder {
    private var passes = 0
    private var gates = 0
    private var clears = 0
    private var spends = 0
    private var counts = 0
    private var number = 0L

    /** The newest read taken, as it was sent, with the passes and gates known when it was shown. */
    private var shown = Sent(number = 0, passes = 0, gates = 0, clears = 0, spends = 0, counts = 0)

    /** The newest read anything was shown of ([Verdict.STATE_ONLY] included): an older one says nothing after it. */
    private var newest = 0L

    /** What was known when a read was sent. */
    data class Sent(val number: Long, val passes: Int, val gates: Int, val clears: Int, val spends: Int, val counts: Int)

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

    /** One of the tries left was spent; [began]: none was, but the vault opened, and no count is known until one is read. */
    fun spent(began: Boolean = false) {
        if (began) counts++ else spends++
    }

    /** A request (a status read, or a check) is about to be sent. */
    fun send(): Sent = Sent(++number, passes, gates, clears, spends, counts)

    /** The answer to [sent] came; [gated]: it says the check is due or the vault held. What is shown of it is recorded. */
    fun answered(sent: Sent, gated: Boolean): Verdict {
        val outdated = passedSince(sent) || !countStands(sent) || (gatedSince(sent) && !gated)
        val older = sent.number < newest
        return when {
            forgotten(sent) -> Verdict.FORGOTTEN
            !outdated && !older -> record(sent, Verdict.TAKE)
            older && shownIsCurrent() -> Verdict.SUPERSEDED
            older || !gated || passedSince(sent) -> Verdict.ASK_AGAIN
            else -> record(sent, Verdict.STATE_ONLY)
        }
    }

    /**
     * Whether the answer taken last was asked for after [sent] and its count is still the vault's own: nothing spent, no new
     * count and no check passed since it was asked for.
     */
    fun countAfter(sent: Sent): Boolean = shown.number > sent.number && shown.passes == passes && countStands(shown)

    /** A check passed after [sent]. */
    fun passedSince(sent: Sent): Boolean = passes != sent.passes

    /** The phone forgot the vault after [sent]. */
    fun forgotten(sent: Sent): Boolean = clears != sent.clears

    /** The tries spent after [sent]. */
    fun spentSince(sent: Sent): Int = spends - sent.spends

    private fun record(sent: Sent, verdict: Verdict): Verdict {
        newest = sent.number
        if (verdict == Verdict.TAKE) shown = sent.copy(gates = gates)
        return verdict
    }

    /** Nothing was learned since the answer taken last. */
    private fun shownIsCurrent(): Boolean = shown.passes == passes && shown.gates == gates && countStands(shown)

    private fun countStands(sent: Sent): Boolean = spends == sent.spends && counts == sent.counts

    /** The vault said it is held or due after [sent]. */
    private fun gatedSince(sent: Sent): Boolean = gates != sent.gates
}
