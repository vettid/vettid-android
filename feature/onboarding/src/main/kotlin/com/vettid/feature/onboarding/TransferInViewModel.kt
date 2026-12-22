package com.vettid.feature.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.data.social.InviteLinks
import com.vettid.core.data.vault.AccountRepository
import com.vettid.core.data.vault.AppPhase
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.MoveRepository
import com.vettid.core.data.vault.SetupStage
import com.vettid.core.data.vault.TransferInWaiting
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.VaultRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.inject.Inject

/** The steps of a direct transfer on the new phone (VAULT-MESSAGING §6.7.1). */
enum class TransferInStep {
    INTRO,
    SCAN,
    PASTE,

    /** `hs.init` sent; waiting for the vault's `hs.resp`. */
    CONNECTING,

    /**
     * The SAS is shown; waiting for the old phone's approval (`device.paired`) until 10 minutes after
     * `hs.init`, then fetching the credential (`credential.get`, `credential.ack`, `credential.utk.get`).
     */
    COMPARE,

    DONE,

    /** `device.pair.rejected` (0.10.5): "Rejected on your phone". */
    REJECTED,

    /**
     * No approval by the 11-minute deadline (A6 audit N1; VAULT-MESSAGING 0.56.2 §11.14.10 rule 5): the collects for the
     * settlement window at
     * the deadline brought no `device.paired`, so the handshake was dropped. A new code is offered.
     */
    TIMED_OUT,

    /**
     * (A6 audit N1) The steps after the approval (the credential's take-over) failed: kept, and tried again (also at the
     * next start). "Finishing the move" with Try again.
     */
    FINISHING_FAILED,

    /**
     * No `hs.resp` within 60 seconds (§6.7.1 step 2, 0.10.6): the code may have been used already, or this phone
     * could not be verified (a dropped `hs.init` is never answered). A new code is offered.
     */
    NOT_ANSWERED,

    /**
     * (VAULT-MESSAGING 0.85.2 §11.14.10 rule 5; the recheck of #302) The session ended before the settlement could say
     * whether the old phone approved (a dead mailbox, a wipe, a sign-out): neither dropped nor finishing. The member
     * scans a new code, or recovers the vault if the move was approved.
     */
    SESSION_ENDED,
}

/** (owner a, GC #20806) Why a confirmed "Cancel the move" did not cancel: said on the comparison screen. */
enum class CancelNotice {
    /** From minute 10 the move can no longer be stopped (it ends within the settlement window). */
    REFUSED,

    /** The abandon, or the read-back after it, did not get through. */
    NOT_REACHED,

    /** (#491 pair) Whether the cancel took is not known ([TransferInUiState.cancelUnknown]): it could not be confirmed. */
    UNKNOWN,

    /** (#491 pair) Not known, and this phone could not save the transfer's drop: only a new start shows where it stands. */
    STOPPED,
}

/** Immutable UI state of the transfer on the new phone. */
data class TransferInUiState(
    val step: TransferInStep = TransferInStep.INTRO,
    /** (Release R) This phone made a phone key for the transfer: "Finish the move" follows the approval. */
    val phoneSecret: Boolean = false,
    val input: String = "",
    /** Why the scanned or pasted text is not used: [FailureKind.INVITE_INVALID] or [FailureKind.INVITE_EXPIRED]. */
    val inputProblem: FailureKind? = null,
    val sas: String? = null,
    /** 10 minutes after `hs.init` (§6.7, 0.10.4). */
    val deadline: Instant? = null,
    val secondsLeft: Long = 0,
    /**
     * (VAULT-MESSAGING 0.85.2 §11.14.10 rule 5, ANDROID-PLAN 0.1.121 (vettid.org #537))
     * The countdown reached 0: the old phone can no longer
     * approve, and the repository is checking one last time (the settlement window, about 90 s). The screen hides the
     * code and says so, and offers no cancel or new code: the repository refuses both until the window ends.
     */
    val settling: Boolean = false,
    val busy: Boolean = false,
    val error: FailureKind? = null,
    /** (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names with [error], or null. */
    val errorShown: String? = null,
    val errorCode: String? = null,
    /** (A6 audit N1) The member asked to cancel a transfer whose code was shown: confirmed first. */
    val confirmCancel: Boolean = false,
    /**
     * (ANDROID-PLAN 0.1.142) A different code scanned or pasted while a transfer to this phone is live, before minute 10: it
     * waits behind the same confirmation, and is used only once the waiting transfer is abandoned and that is saved.
     */
    val pendingCode: String? = null,
    /**
     * (ANDROID-PLAN 0.1.141) The screen is still reading back a transfer that may wait (after a restart): Back keeps the
     * move screen meanwhile.
     */
    val reading: Boolean = true,
    /** The confirmed cancel's abandon is on its way: the screen stays and offers no other cancel meanwhile. */
    val abandoning: Boolean = false,
    /** Back waits for a drop's abandon on the first step (at most its bound): the screen says it is cancelling. */
    val backWaiting: Boolean = false,
    /**
     * (owner a, GC #20806) Why the last confirmed cancel did not cancel, on the comparison screen only; it goes when the
     * transfer ends (the step leaves COMPARE), another cancel starts, or the screen is left (memory only).
     */
    val cancelNotice: CancelNotice? = null,
    /**
     * (#491 pair) Whether a confirmed cancel took is not known: the read-back after the abandon failed twice, or the drop's save
     * failed (memory no longer holds the transfer, the file still does). The comparison screen then says it couldn't cancel and
     * shows no code and no countdown (nothing invites an approval on the old phone for a transfer this phone may have dropped),
     * and it never reads as cancelled. Cancel tries again; a waiting transfer read again ends it.
     */
    val cancelUnknown: Boolean = false,
    /** (#491 pair) In [cancelUnknown], this phone's transfer device was stopped: Back leaves for the first step, claiming nothing. */
    val cancelStopped: Boolean = false,
) {
    override fun toString(): String = "TransferInUiState(step=$step, busy=$busy, error=$error)"
}

/** What the transfer screens on the new phone can ask for. */
@Suppress("TooManyFunctions") // one action per button of the transfer's steps
interface TransferInActions {
    fun scan()
    fun paste()
    fun back(): Boolean
    fun scanned(text: String)
    fun setInput(v: String)
    fun submitInput()
    fun cancel()
    fun again()
    fun finish()

    /** (A6 audit N1) Tries the steps after the approval again ([TransferInStep.FINISHING_FAILED]). */
    fun retryFinish() {}

    /** (#491 pair) Out of the unknown state once the transfer device was stopped: the first step, claiming nothing. */
    fun leaveStopped() {}

    /** (N1) The confirmed cancel of a transfer whose code was shown. */
    fun confirmCancel() {}

    /** (N1) The cancel was not confirmed: the transfer goes on. */
    fun dismissCancel() {}
}

/**
 * The new phone's side of a direct transfer (VAULT-MESSAGING §6.7.1), as
 * vettid-vault's `vaultctl pair`: scan the old phone's QR (or paste its link),
 * send the attested `hs.init`, show the SAS once the handshake checked out,
 * (or, without the vault's `hs.resp` within 60 seconds, say that the code may have
 * been used or this phone could not be verified, and offer a new code, §6.7.1 step 2)
 * and wait for the old phone's approval, which completes the transfer
 * (`device.paired{transfer: true}`), or its rejection (`device.pair.rejected`).
 * Then the credential the vault kept is fetched and confirmed.
 */
@Suppress("TooManyFunctions") // one action per button of the transfer's steps
@HiltViewModel
class TransferInViewModel @Inject constructor(
    private val move: MoveRepository,
    private val vault: VaultRepository,
    private val account: AccountRepository,
) : ViewModel(), TransferInActions {
    private val state = MutableStateFlow(TransferInUiState())
    val uiState: StateFlow<TransferInUiState> = state.asStateFlow()
    private var waiter: Job? = null
    private var ticker: Job? = null

    /** Tests set a fixed clock. */
    internal var clock: Clock = Clock.systemUTC()

    /** Closes a confirmation of [TransferInUiState.pendingCode] at minute 10, when no abandon is offered any more. */
    private var pendingCloser: Job? = null

    /**
     * The first read-back found a waiting transfer while a code of the member's was being checked, and left the screen to
     * that check. A check that then starts nothing goes back to the waiting transfer ([madeUpReadBack]). Also set by a check
     * that sees a waiting transfer behind its text ([waitBehind]).
     */
    private var readBackSkipped = false

    /**
     * The wait for a waiting transfer a code check saw, started while a code check's text stays on screen ([waitBehind]): an
     * approval that lands meanwhile still ends the move, and Back still goes to the transfer ([madeUpReadBack]).
     */
    private var behind: Job? = null

    /**
     * Bumped by what supersedes a stopped move not yet told ([supersedeStoppedMove]): a code started, or a live transfer
     * seen. A stopped move read before the last bump is never told.
     */
    private var superseded = 0

    /**
     * A stopped move read while a code check was busy: told once that check starts nothing ([madeUpStoppedMove]); cleared
     * by what supersedes it.
     */
    private var stoppedMoveOwed = false

    /** The step a different code waiting behind "Cancel the move?" came from (scan or paste), to start from there. */
    private var pendingFrom = TransferInStep.SCAN

    /**
     * Bumped when "Cancel the move?" opens for a different code, when a confirmation is confirmed or dismissed, and at a new
     * start of the steps ([again]): a code check, Back's read or the read after Keep waiting that began before it writes
     * nothing over what came after. (The confirmation Cancel opens on the comparison or connecting screen bumps it only
     * when it is answered.)
     */
    private var confirmations = 0

    /** Bumped by each code check as it takes the busy mark: only the check that holds it gives it back. */
    private var busyCheck = 0
    private val drops = TransferDrops(viewModelScope) { move.transferInWaiting() }
    private var checks = 0 // code checks started ([start]): a failed Back read says nothing over one of them

    /**
     * The input attempt: taken by a code as it is submitted or scanned ([start]), and bumped by [again], Back from a first
     * step, a new scan or paste, a change to the pasted text ([setInput]) and a dropped connection ([drop]). A code check
     * (and [begin]'s refusal) writes its text only while its attempt is current;
     * one whose attempt has passed is a check whose screen was left ([leftMeanwhile]): a waiting transfer it saw is still
     * waited for, since that is about the transfer, not the input.
     */
    private var inputAttempt = 0

    /** The waiting transfer [w] on screen again: its code, the countdown from its stored start, and the wait for its approval. */
    private fun resumeWaiting(w: TransferInWaiting) {
        readBackSkipped = false
        supersedeStoppedMove()
        behind = null
        val deadline = w.startedAt.plus(WINDOW)
        state.update {
            it.noProblem().copy(
                step = TransferInStep.COMPARE, busy = false, sas = w.sas, deadline = deadline, cancelUnknown = false, cancelStopped = false,
            )
        }
        waiter?.cancel()
        waiter = viewModelScope.launch { waitForApproval(deadline) { move.awaitTransferIn() } }
    }

    /**
     * (VAULT-MESSAGING §6.7.1) No transfer waits: if the last one stopped for its `user_guid` before a restart, its
     * existing "The move stopped on this phone", once (the repository clears it as it is read).
     */
    private suspend fun toldStoppedMove() {
        if (!onAFirstStep() || waiter?.isActive == true) return
        val at = superseded
        val stopped = try {
            move.takeTransferStopped()
        } catch (_: VaultFailure) {
            false
        }
        if (!stopped) return
        when {
            // (The #446 review, L3; #452's pair, L3) A code started, or a live transfer seen, while it was read supersedes
            // the stopped move: not shown over them or their ending.
            superseded != at || !onAFirstStep() -> Unit
            // (#18128) A code being checked: read once, and told when that check starts nothing.
            state.value.busy -> stoppedMoveOwed = true
            else -> showStoppedMove()
        }
    }

    /** A code started, or a live transfer seen: a stopped move read before now is never told. */
    private fun supersedeStoppedMove() {
        superseded++
        stoppedMoveOwed = false
    }

    /**
     * (#18128) A code check that started nothing, after a stopped move was read while it ran: the move is told now (the
     * screen is then on a first step, and nothing waits: the mark is read only when no transfer does).
     */
    private fun madeUpStoppedMove() {
        if (toldStoppedDevice() || !stoppedMoveOwed) return
        stoppedMoveOwed = false
        if (onAFirstStep()) showStoppedMove()
    }

    private fun showStoppedMove() =
        state.update { it.copy(step = TransferInStep.SESSION_ENDED, sas = null, secondsLeft = 0, settling = false) }

    private fun onAFirstStep() = state.value.step.first()

    override fun scan() = newInput(TransferInStep.SCAN)

    override fun paste() = newInput(TransferInStep.PASTE)

    /** A new scan or paste: a new input attempt. */
    private fun newInput(step: TransferInStep) {
        inputAttempt++
        state.update { it.copy(step = step, inputProblem = null, error = null) }
    }

    /** No cancel, Back or new code while the settlement window runs. */
    private fun settlingNow() = state.value.step == TransferInStep.COMPARE && state.value.settling

    override fun back(): Boolean {
        val s = state.value
        // During the window Back is consumed: nothing is abandoned, and leaving would only route straight back here
        // (the phase is still TRANSFER_WAITING). The settlement goes on in the manager's scope.
        // (ANDROID-PLAN 0.1.141) Also while the screen still reads back a transfer that may wait, or an abandon is on its
        // way: the move screen stays.
        val held = s.reading || s.abandoning || s.busy && s.step == TransferInStep.COMPARE
        if (s.cancelStopped && !held) {
            leaveStopped()
            return true
        }
        return when {
            settlingNow() || held -> true
            s.step.input() -> {
                backFromAFirstStep()
                true
            }
            s.step.connectingOrComparing() -> {
                cancel()
                true
            }
            // A drop's abandon still on its way: its end decides the screen (a stopped device, a restore), so Back waits for
            // it, at most its bound; then whether the cancel took is not known (the unknown state: Cancel tries again).
            s.step == TransferInStep.INTRO && drops.unresolved -> true.also {
                state.update { it.copy(backWaiting = true) }
                viewModelScope.launch { backAfterTheDrop() }
            }
            else -> false
        }
    }

    private suspend fun backAfterTheDrop() {
        val since = drops.count
        try {
            drops.awaitAbandon()
        } catch (_: VaultFailure) {
            // Not known only while the drop is still on its way (an end that landed meanwhile decides); only a shown unknown
            // state is this drop's.
            if (since == drops.count && drops.unresolved && unknownOnAFirstStep()) late.timedOut = since
        } finally {
            state.update { it.copy(backWaiting = false) }
        }
    }

    /**
     * A drop's end that came after Back's bound showed the unknown state ([backAfterTheDrop]): which drop that was, its end
     * kept while the retry's dialog is open, and how it settles the unknown state.
     */
    private inner class LateDrop {
        /** The drop whose end Back's bound did not wait for ([backAfterTheDrop]): its late end still settles the unknown state. */
        var timedOut = -1

        /**
         * The timed-out drop's end, come while the retry's "Cancel the move?" was open: kept for that dialog's "Not now"
         * ([dismissCancel]), dropped by its confirmation (the retry decides) and by a newer drop.
         */
        var kept: LateEnd? = null

        /** Confirmed cancels (the retry from the unknown state among them): a dismissal ("Not now") is not one. */
        var confirmed = 0

        /**
         * Whether [drop] is the end of the drop whose Back's bound showed the unknown state ([timedOut]), with no retry confirmed
         * since ([confirmed]; a dismissed retry dialog is no confirmation): then it is the unknown state's, settled now, or kept
         * for the retry dialog's answer while that is open ([dismissCancel]). The [timedOut] match is a guard: an unknown state
         * at a drop's end that its own bound did not show comes only from a stopped device ([toldStoppedDevice]), whose drop
         * ends STOPPED or with nothing listed, which both paths show alike. Only the unknown state takes it: [timedOut] is set
         * only when that state was shown, so the retry's dialog sits over it.
         */
        fun taken(drop: LateEnd, confirmed: Int): Boolean {
            val ui = state.value
            val ours = timedOut == drop.since && confirmed == this.confirmed
            if (!ours || ui.abandoning || !ui.cancelUnknown) return false
            if (ui.confirmCancel) kept = drop else settle(drop)
            return true
        }

        /**
         * A drop whose end came after Back's bound left the unknown state ([backAfterTheDrop]): while it is still the latest
         * drop and no confirmation came (Cancel's retry is one: [abandon]'s guards), its end says where the transfer stands. A
         * stopped device is told; a transfer still listed (paired meanwhile, or refused) comes back with its wait; one that
         * took, or one that did not go with nothing listed (read, not failed), leaves the first step.
         */
        fun settle(drop: LateEnd) {
            timedOut = -1
            readBackSkipped = drop.readFailed || drop.waiting != null
            when (drop.end) {
                DropEnd.STOPPED -> cancelUnknown()
                DropEnd.RESTORE, DropEnd.WAIT_BEHIND -> if (drop.waiting != null) {
                    resumeWaiting(drop.waiting)
                    state.update { it.copy(cancelNotice = drop.tried.notice ?: CancelNotice.REFUSED) }
                }
                DropEnd.TOOK -> cancelledOrFinished(drop)
                // Not a failed save: that stops the device (STOPPED), and nothing found after it stays unknown (#491).
                DropEnd.BACKS_WAY -> if (!drop.readFailed && drop.tried != Abandon.UNSAVED) cancelledOrFinished(drop)
                else -> Unit
            }
        }

        /**
         * Nothing listed after the drop: cancelled, unless the move completed meanwhile (a paired transfer's abandon answers
         * as done, and its completion clears the record): the phase, read again, says so, as for a confirmed cancel. The
         * read is judged only while no newer drop or confirmed cancel came (a dismissed retry dialog is none) and the unknown
         * state still shows; with the retry's dialog open its answer is kept for that dialog's "Not now", as a late end is.
         */
        private fun cancelledOrFinished(drop: LateEnd) {
            drop.finished?.let { return endsAs(it) }
            val confirmedAt = confirmed
            viewModelScope.launch {
                val finished = account.pairedMeanwhile()
                val ui = state.value
                if (drop.since != drops.count || confirmedAt != confirmed || !ui.cancelUnknown) return@launch
                if (!ui.confirmCancel) return@launch endsAs(finished)
                kept = drop.copy(finished = finished)
                timedOut = drop.since // still the unknown state's drop, settled by the dialog's answer
            }
        }

        private fun endsAs(finished: Boolean) {
            if (finished) return finishedMeanwhile()
            state.update { it.firstStep().copy(cancelNotice = null, cancelUnknown = false, cancelStopped = false) }
        }
    }

    private val late = LateDrop()

    /**
     * Whether the cancel took is not known: the unknown state, on a first step with no code check busy (it says its own).
     * The first-step condition is a guard: while a drop's abandon runs, every way off a first step is a code check, whose
     * read waits for that abandon (busy meanwhile), so no other step is reachable here.
     */
    private fun unknownOnAFirstStep(): Boolean = (onAFirstStep() && !state.value.busy).also { if (it) cancelUnknown() }

    private fun backFromAFirstStep() {
        inputAttempt++
        if (!readBackSkipped) {
            state.update { it.noProblem().copy(step = TransferInStep.INTRO) }
            // A stopped move a stale check left to this input is told now, unless a check is still running (it tells it).
            return if (state.value.busy) Unit else madeUpStoppedMove()
        }
        // (The #446 pair, L4) A waiting transfer the first read-back left to a code check (refused, or a code of the
        // wrong kind, with its text shown): Back goes to it, not to the first step. Back is held while it is read.
        state.update { it.copy(reading = true) }
        viewModelScope.launch {
            try {
                madeUpReadBack(orFirstStep = true)
            } finally {
                state.update { it.copy(reading = false) }
            }
            toldStoppedDevice() // read back to the first step after a drop's failed save stopped the device
        }
    }

    override fun scanned(text: String) {
        // A repeated camera frame while the code is being checked, or while it waits behind "Cancel the move?".
        if (state.value.step != TransferInStep.SCAN || state.value.busy || state.value.confirmCancel) return
        start(text)
    }

    override fun setInput(v: String) {
        // A changed text is a new input: a check of the old one writes nothing on it, nor starts the old code.
        if (v != state.value.input) inputAttempt++ // and no failure text of the old one stays on it
        state.update { if (v == it.input) it.copy(inputProblem = null) else it.noProblem().copy(input = v) }
    }

    override fun submitInput() = start(state.value.input)

    /** Checks the code locally first: nothing is fetched for a code of another kind or an expired one. */
    private fun start(text: String) {
        if (settlingNow()) return
        val attempt = inputAttempt // the attempt this code is checked for
        val problem = when (InviteLinks.parseTransfer(text, Instant.now(clock))) {
            is InviteLinks.TransferParsed.Ok -> null
            InviteLinks.TransferParsed.Expired -> FailureKind.INVITE_EXPIRED
            else -> FailureKind.INVITE_INVALID
        }
        when (problem) {
            // (VAULT-MESSAGING 0.88.4 §11.14.10 rule 5) The open transfer's own code outlives its 10 minutes: asked first,
            // so a re-scan of it goes back to that move, never "expired" (and then a new code that would drop it).
            FailureKind.INVITE_EXPIRED -> expiredUnlessOwn(text, attempt)
            null -> beginUnlessAnotherWaits(text, attempt)
            // A check refused here; a stopped device is told then too (nothing else would).
            else -> state.update { it.noProblem().copy(inputProblem = problem) }.also { checks++; toldStoppedDevice() }
        }
    }

    /** A code check starts (asked of the vault): it says its own text, so no older one, nor Back's, stays beside it. */
    private fun checkStarts() = state.update { it.noProblem().copy(busy = true) }.also { checks++ }

    /** An expired code: the open transfer's own goes back to its move; any other is "expired". */
    private fun expiredUnlessOwn(text: String, attempt: Int) {
        // Busy while asked: a repeated camera frame or a quick second scan does not start another (review of #334).
        if (state.value.busy) return
        checkStarts()
        val turn = confirmations
        val (mine, since) = ++busyCheck to drops.count // since: the drops before this check (a later one ends its waits)
        viewModelScope.launch {
            val own = try {
                move.isOpenTransferCode(text)
            } catch (_: VaultFailure) {
                false
            }
            val read = if (own) readWaitingResult() else null
            val waiting = read?.getOrNull()
            // Its own code with nothing read waiting: the move may be landing behind the text, as for a valid code.
            val stillLanding = read != null && stillLanding(read)
            // A confirmation decided meanwhile (an abandon on its way) owns the screen: nothing written.
            if (overtaken(turn, mine)) return@launch
            releaseBusy(mine)
            val step = state.value.step
            val current = attempt == inputAttempt
            when {
                !own -> expiredNotOwn(attempt, turn, since)
                !current -> staleMeanwhile(waiting, since)
                step != TransferInStep.SCAN && step != TransferInStep.PASTE -> leftMeanwhile(waiting, since)
                waiting != null -> resumeWaiting(waiting) // its own move, still waiting: no new connection
                stillLanding -> showSettling()
                else -> begin(text, attempt)
            }
        }
    }

    /**
     * An expired code that is not the open transfer's own: "expired", shown only on its own input attempt (Back goes to the
     * transfer); a waiting transfer is waited for behind it. A stale check on a new input's step makes no stopped move up
     * there: that input owns the screen.
     */
    private suspend fun expiredNotOwn(attempt: Int, turn: Int, since: Int) {
        if (attempt == inputAttempt) state.update { it.copy(inputProblem = FailureKind.INVITE_EXPIRED) }
        val w = readWaiting()
        if (turn != confirmations) return
        when {
            w != null -> supersedeStoppedMove() // a live transfer: no stopped move
            // Compared again after the read: an input started meanwhile owns the screen.
            attempt == inputAttempt || !onAnInputStep() -> madeUpStoppedMove()
        }
        waitBehind(w, since)
    }

    /**
     * (ANDROID-PLAN 0.1.142) A valid code while a transfer to this phone is live: the same one goes back to its move (as
     * [begin] does: the repository recognizes it). A different one, before minute 10, first opens "Cancel the move?" and
     * starts only after the waiting transfer is abandoned; from minute 10 it is refused, as any new code is then, and
     * nothing is dropped. A transfer this screen cannot read back is left to the repository, which refuses a new code
     * while one waits.
     */
    private fun beginUnlessAnotherWaits(text: String, attempt: Int) {
        if (state.value.busy) return
        checkStarts()
        val turn = confirmations
        val (mine, since) = ++busyCheck to drops.count // since: the drops before this check (a later one ends its waits)
        viewModelScope.launch {
            val read = readWaitingResult()
            val waiting = read.getOrNull()
            val own = waiting != null && isOwnCode(text)
            val stillLanding = stillLanding(read)
            if (overtaken(turn, mine)) return@launch // a confirmation decided meanwhile owns the screen
            releaseBusy(mine)
            if (waiting != null) supersedeStoppedMove() // a live transfer: no stopped move
            val step = state.value.step
            // An input attempt passed (a new scan or paste, Back, again), or the screen left: nothing written or started.
            if (attempt != inputAttempt) return@launch staleMeanwhile(waiting, since)
            if (step != TransferInStep.SCAN && step != TransferInStep.PASTE) return@launch leftMeanwhile(waiting, since)
            val tenMinutes = waiting?.startedAt?.plus(WINDOW)
            when {
                // (The #446 pair, L2) The waiting transfer's own code goes back to it, with no new connection (CONNECTING
                // would let Cancel drop it unconfirmed).
                own && waiting != null -> resumeWaiting(waiting)
                // The wait behind the text still runs (it outlived its bound, or the read failed): nothing is started over
                // it (a new code would cancel it as the move ends, and the repository refuses one while a transfer waits);
                // the busy text, as from minute 10, and it goes on.
                stillLanding -> showSettling()
                tenMinutes == null -> begin(text, attempt)
                Instant.now(clock).isBefore(tenMinutes) -> askBeforeAnotherCode(text, tenMinutes)
                // Shown with the busy text; Back goes to the waiting transfer ([back], [madeUpReadBack]).
                else -> {
                    showSettling()
                    waitBehind(waiting, since)
                }
            }
        }
    }

    /**
     * Whether the [confirmations] turn moved on since a code check took [turn]: then that check writes nothing. Its busy
     * mark ([mine]) goes only while it still holds it, no abandon runs and the screen is still on a first step (the
     * confirmation's own way on sets busy as it needs).
     */
    private fun overtaken(turn: Int, mine: Int): Boolean {
        if (turn == confirmations) return false
        if (!state.value.abandoning && onAFirstStep()) releaseBusy(mine)
        return true
    }

    /** The busy mark back, only from the check that holds it ([mine]): a newer check's stays. */
    private fun releaseBusy(mine: Int) {
        if (mine == busyCheck) state.update { it.copy(busy = false) }
    }

    /** Nothing [read] waiting: the move may be landing behind the text (a failed read may hide that too). */
    private suspend fun stillLanding(read: Result<TransferInWaiting?>): Boolean =
        read.getOrNull() == null && !letTheWaitBehindEnd(join = read.isSuccess)

    /** The busy text, as from minute 10: nothing is started over a move that may be landing. */
    private fun showSettling() = state.update {
        it.copy(error = FailureKind.BUSY, errorCode = MoveRepository.CODE_TRANSFER_SETTLING, errorShown = null)
    }

    /**
     * A code check whose screen was left meanwhile: a skipped read-back made up, a stopped move told, and a waiting transfer
     * it saw waited for (Back took the screen to the first step: nothing started, no confirmation).
     */
    private suspend fun leftMeanwhile(waiting: TransferInWaiting?, since: Int) {
        madeUpReadBack(since = since)
        if (waiting == null) madeUpStoppedMove() else supersedeStoppedMove()
        waitBehind(readWaiting(), since) // read again: the transfer the check saw may have ended meanwhile
    }

    /**
     * A code check whose input attempt passed. On a new input's step (a new scan or paste) it makes nothing up: that input,
     * and any check it starts, owns the screen, and the skipped read-back and a stopped move are left to it (or to Back). A
     * waiting transfer it saw is still waited for behind the screen. Elsewhere (Back to the first step) as [leftMeanwhile].
     */
    private suspend fun staleMeanwhile(waiting: TransferInWaiting?, since: Int) {
        if (!onAnInputStep()) return leftMeanwhile(waiting, since)
        // A transfer it saw waiting keeps Back's way to it from now (an edit or Back may come during the reread); only an
        // answer that nothing waits ends that way.
        if (waiting != null) supersedeStoppedMove().also { readBackSkipped = true }
        val read = readWaitingResult()
        if (read.isSuccess && read.getOrNull() == null) readBackSkipped = false
        waitBehind(read.getOrNull(), since)
        toldStoppedDevice()
    }

    private fun onAnInputStep() = state.value.step == TransferInStep.SCAN || state.value.step == TransferInStep.PASTE

    /** The waiting transfer, none, or the read's failure (none and a failure are told apart). */
    private suspend fun readWaitingResult() = drops.readResult()

    private suspend fun isOwnCode(text: String): Boolean = try {
        move.isOpenTransferCode(text)
    } catch (_: VaultFailure) {
        false
    }

    private suspend fun readWaiting() = drops.readResult().getOrNull()

    /**
     * (#18128) A waiting transfer [w] a code check saw, left behind that check's text: its approval is waited for
     * meanwhile, the text kept. Only while nothing else waits for it, and not under "Cancel the move?" (that confirmation
     * leads back to the waiting transfer or abandons it). Not only a skipped read-back's: the screen's own
     * read-back may have failed, or the transfer may have landed while another code connected. Either way Back then goes
     * to it, as after a skipped read-back ([backFromAFirstStep]).
     */
    private fun waitBehind(w: TransferInWaiting?, since: Int) {
        // Nor for a transfer dropped since the operation that saw it began (its abandon on its way).
        if (w == null || waiter?.isActive == true || since != drops.count) return
        // Nor during a confirmed abandon: its end decides the screen (the unknown state included).
        if (state.value.confirmCancel || state.value.abandoning || !onAFirstStep()) return
        readBackSkipped = true
        val deadline = w.startedAt.plus(WINDOW)
        state.update { it.copy(deadline = deadline) }
        // No countdown: nothing of it is on screen, and its end would close a confirmation the closer owns.
        waiter = viewModelScope.launch {
            try {
                waitForApproval(deadline, counted = false) { move.awaitTransferIn() }
            } finally {
                if (behind === coroutineContext[Job]) behind = null
            }
        }
        behind = waiter
    }

    /**
     * (#452's pair, L1) A check read that nothing waits any more while the wait behind the text runs: the move may be
     * landing (the pending transfer cleared, DONE not yet written). That wait ends first, so a new code cannot cancel it as
     * the move ends. True once no such wait runs (none, or, with [join], it ended within [BEHIND_ENDING_MS]).
     */
    private suspend fun letTheWaitBehindEnd(join: Boolean): Boolean {
        val b = behind ?: return true
        if (join && b.isActive && waiter === b) withTimeoutOrNull(BEHIND_ENDING_MS) { b.join() }
        return !(b.isActive && waiter === b)
    }

    /** (The #446 pair, L4) A code check that started nothing, after the first read-back left a waiting transfer to it. */
    private suspend fun madeUpReadBack(orFirstStep: Boolean = false, since: Int = drops.count) {
        // A wait already shown, or a confirmation, keeps the flag ([waitBehind]'s wait is not shown: Back goes on).
        val shownWait = waiter?.isActive == true && waiter !== behind
        if (!readBackSkipped || state.value.confirmCancel || shownWait) return
        readBackSkipped = false
        val turn = confirmations
        val attempt = inputAttempt to checks
        val read = readWaitingResult()
        val w = read.getOrNull()
        when {
            confirmationSince(turn) -> Unit
            // The answer unknown: Back's way is kept and the screen stays (Back tries again).
            read.isFailure -> readBackFailed(read.exceptionOrNull(), attempt.takeIf { orFirstStep })
            !onAFirstStep() -> Unit
            attempt != (inputAttempt to checks) || since != drops.count -> if (w != null) staleReadBack(w, dropped = since != drops.count)
            w != null -> state.update { it.noProblem() }.also { resumeWaiting(w) }
            orFirstStep -> state.update { it.noProblem().copy(step = TransferInStep.INTRO) }
        }
    }

    /**
     * Back's own failed read ([attempt] and the checks started then, else none) is said on its input attempt only: Back is
     * never silent. Nor over a check of a code started since, running or ended (it says its own). A check running when the
     * read began is stale (Back moved the attempt on) and says nothing, so Back's text is shown beside it. It replaces the
     * input's own text ("invalid", "expired"): the member pressed Back since.
     */
    private fun readBackFailed(e: Throwable?, attempt: Pair<Int, Int>?) {
        readBackSkipped = true
        val shown = attempt == (inputAttempt to checks) && onAFirstStep()
        if (e is VaultFailure && shown) state.update { it.noProblem().copy(error = e.kind, errorCode = e.code, errorShown = e.shownCode) }
    }

    /**
     * A read-back (Back's, or one a check made up) after a new input, a code check or a drop since it began: the screen is
     * theirs. A transfer it saw keeps Back's way to it (never cleared here: another check may have set it), and on an
     * input's step its approval is waited for behind that screen, superseding a stopped move not yet told. After a drop
     * since the read began (the transfer it saw is being abandoned), the way only, whatever the step. The supersede is a
     * guard: a stopped move can be owed here only when the screen's first read-back failed, so its stopped-move read
     * ([toldStoppedMove]) ran while a check had seen this transfer; then the supersede is what keeps that notice off.
     */
    private fun staleReadBack(w: TransferInWaiting, dropped: Boolean) {
        readBackSkipped = true
        if (!dropped && onAnInputStep()) supersedeStoppedMove().also { waitBehind(w, drops.count) }
    }

    /**
     * Whether a confirmation was opened or decided since [turn], or is open or on its way now: it owns the screen (an
     * abandon's unknown state included).
     */
    private fun confirmationSince(turn: Int) = turn != confirmations || state.value.confirmCancel || state.value.abandoning

    /** "Cancel the move?" for [text], closed by itself at [tenMinutes] (no abandon from then on). */
    private fun askBeforeAnotherCode(text: String, tenMinutes: Instant) {
        pendingFrom = state.value.step
        readBackSkipped = false // the confirmation leads back to the waiting transfer or abandons it
        supersedeStoppedMove()
        state.update { it.copy(confirmCancel = true, pendingCode = text, error = null) }
        val turn = ++confirmations
        pendingCloser?.cancel()
        pendingCloser = viewModelScope.launch {
            delay(Duration.between(Instant.now(clock), tenMinutes).toMillis().coerceAtLeast(0))
            if (state.value.pendingCode != null) backToTheWaitingTransfer(turn)
        }
    }

    private fun begin(text: String, attempt: Int = inputAttempt) {
        val (from, since) = state.value.step to drops.count
        supersedeStoppedMove() // a code started supersedes a stopped move not yet told
        behind = null
        state.update { it.copy(step = TransferInStep.CONNECTING, busy = true, inputProblem = null, error = null, sas = null) }
        waiter?.cancel()
        waiter = viewModelScope.launch {
            val deadline = Instant.now(clock).plus(WINDOW)
            // (The review of c58c8fc3, M1) No timer of the screen's own: the repository's 60 s for the hs.resp (§6.7.1
            // step 2) start only once the hs.init is sent, after a claim fetch and a deposit that are each bounded but may
            // take longer than any margin here, so a screen timer could abandon a transfer still waited for. The repository
            // decides "not answered" (CODE_HS_UNANSWERED, [connectFailed]); Cancel leaves meanwhile.
            val sas = try {
                move.transferIn(text)
            } catch (e: VaultFailure) {
                // Its refusal is written only on its own input attempt.
                if (attempt == inputAttempt) connectFailed(from, e)
                // (#18128) Refused while a transfer to this phone waits (a skipped read-back's, or one that landed while
                // this code connected): its approval is waited for behind the text.
                if (waiter === coroutineContext[Job]) waiter = null // this connection's own job, ending
                if (onAFirstStep()) waitBehind(readWaiting(), since)
                return@launch
            }
            // The countdown from the stored start (what the repository judges by), not from before the claim.
            val stored = try {
                move.transferInWaiting()?.startedAt?.plus(WINDOW)
            } catch (_: VaultFailure) {
                null
            }
            val shown = stored ?: deadline
            // (The #446 review, L4) Only a code that reached its comparison ends a skipped read-back: one refused by the
            // repository (a transfer still pinned) keeps it, so Back then goes to that transfer.
            readBackSkipped = false
            state.update { it.copy(step = TransferInStep.COMPARE, busy = false, sas = sas, deadline = shown) }
            waitForApproval(shown) { move.awaitTransferIn() }
        }
    }

    /**
     * Waits for the old phone's approval; [deadline] is the countdown shown (the vault's 10 minutes). The wait itself runs
     * to the one 11-minute deadline (A6 audit N1; VAULT-MESSAGING 0.56.2 §11.14.10 rule 5), where the repository
     * collects for about 90 s (the relay's visibility timeout + 25 s + 5 s) and then completes or drops; nothing here extends it.
     */
    private suspend fun waitForApproval(deadline: Instant, counted: Boolean = true, wait: suspend () -> Unit) {
        if (counted) startTicker(deadline)
        try {
            wait()
            if (counted) ticker?.cancel()
            val phoneSecret = vault.usesPhoneSecret
            state.update {
                // No code check's text over the move's end (the busy text behind which it was waited for).
                it.noProblem()
                    .copy(step = TransferInStep.DONE, sas = null, phoneSecret = phoneSecret, confirmCancel = false, pendingCode = null)
            }
        } catch (e: VaultFailure) {
            if (counted) ticker?.cancel()
            state.update {
                when (e.kind) {
                    FailureKind.REJECTED -> it.copy(step = TransferInStep.REJECTED, sas = null)
                    FailureKind.NO_RESPONSE -> it.copy(step = TransferInStep.TIMED_OUT, sas = null, secondsLeft = 0)
                    FailureKind.RETRY ->
                        if (e.code == MoveRepository.CODE_TRANSFER_SESSION_ENDED) {
                            it.copy(step = TransferInStep.SESSION_ENDED, sas = null, secondsLeft = 0, settling = false)
                        } else {
                            it.copy(step = TransferInStep.FINISHING_FAILED, error = e.kind, errorCode = e.code, errorShown = e.shownCode)
                        }
                    // The steps after the approval (the take-over): kept, and resumed (here, or at the next start).
                    else -> it.copy(step = TransferInStep.FINISHING_FAILED, error = e.kind, errorCode = e.code, errorShown = e.shownCode)
                }.let { ended ->
                    // (#18128) No dialog, and no code check's text, over an ending; a finishing failure keeps its own error.
                    val closed = ended.copy(confirmCancel = false, pendingCode = null, inputProblem = null)
                    if (ended.step == TransferInStep.FINISHING_FAILED) {
                        closed
                    } else {
                        closed.copy(error = null, errorCode = null, errorShown = null)
                    }
                }
            }
        }
    }

    override fun retryFinish() {
        val s = state.value
        if (s.step != TransferInStep.FINISHING_FAILED || waiter?.isActive == true) return
        state.update { it.copy(busy = true, error = null, errorCode = null, errorShown = null) }
        waiter = viewModelScope.launch {
            waitForApproval(s.deadline ?: Instant.now(clock)) { move.awaitTransferIn() }
            state.update { it.copy(busy = false) }
        }
    }

    /** The transfer could not start: a bad code, no `hs.resp` within 60 s (§6.7.1 step 2), or another failure. */
    private fun connectFailed(from: TransferInStep, e: VaultFailure) {
        val bad = e.kind == FailureKind.INVITE_INVALID || e.kind == FailureKind.INVITE_EXPIRED
        state.update {
            when {
                bad -> it.copy(step = from, busy = false, inputProblem = e.kind)
                e.code == MoveRepository.CODE_HS_UNANSWERED -> it.copy(step = TransferInStep.NOT_ANSWERED, busy = false)
                else -> it.copy(step = from, busy = false, error = e.kind, errorCode = e.code, errorShown = e.shownCode)
            }.copy(confirmCancel = false) // (#18128) a "Cancel the move?" of the connection ends with it
        }
    }

    private fun startTicker(deadline: Instant) {
        ticker?.cancel()
        ticker = viewModelScope.launch {
            while (true) {
                val left = Duration.between(Instant.now(clock), deadline).seconds.coerceAtLeast(0)
                state.update {
                    it.copy(secondsLeft = left, settling = left == 0L, confirmCancel = it.confirmCancel && left != 0L,
                        pendingCode = it.pendingCode.takeIf { left != 0L })
                }
                if (left == 0L) break
                delay(TICK_MS)
            }
        }
    }

    /**
     * Leaves a transfer in progress. Before the code was shown nothing can have been approved: dropped at once. (A6 audit
     * N1) Once it was shown, the old phone may have approved it, so the member confirms first ([confirmCancel]).
     */
    override fun cancel() {
        if (settlingNow() || state.value.abandoning) return
        when (state.value.step) {
            TransferInStep.COMPARE -> state.update { it.copy(confirmCancel = true) }
            TransferInStep.CONNECTING -> cancelConnecting()
            else -> drop()
        }
    }

    /**
     * (The #446 pair, L2) Cancel while connecting: a transfer to this phone that already waits with its code shown (a
     * read-back that failed let another code connect) is not dropped unconfirmed. Its code and countdown come back with
     * "Cancel the move?"; with none waiting, the connection is dropped as before.
     */
    private fun cancelConnecting() {
        viewModelScope.launch {
            val read = readWaitingResult()
            // (#452's pair, L2) A confirmed abandon started meanwhile (the step stays CONNECTING then) decides alone.
            if (state.value.abandoning) return@launch
            val w = read.getOrNull()
            val beforeTen = { t: TransferInWaiting? -> t == null || Instant.now(clock).isBefore(t.startedAt.plus(WINDOW)) }
            when (state.value.step) {
                // It reached the comparison meanwhile: the member's Cancel is that screen's (confirmed, before minute 10).
                TransferInStep.COMPARE -> if (!settlingNow() && beforeTen(w)) state.update { it.copy(confirmCancel = true) }
                TransferInStep.CONNECTING -> when {
                    // (The #446 review, L2) Not read back: one may wait. Confirmed first, nothing dropped unasked.
                    read.isFailure -> state.update { it.copy(confirmCancel = true) }
                    w == null -> drop()
                    else -> {
                        resumeWaiting(w)
                        // (L1) From minute 10 no cancel is offered: the checking screen alone.
                        if (beforeTen(w)) state.update { it.copy(confirmCancel = true) }
                    }
                }
                else -> Unit // it moved on meanwhile
            }
        }
    }

    override fun confirmCancel() {
        val s = state.value
        if (!s.confirmCancel || settlingNow()) return
        val next = s.pendingCode
        pendingCloser?.cancel()
        confirmations++
        late.confirmed++
        late.kept = null
        state.update { it.copy(confirmCancel = false, pendingCode = null) }
        // (#18128) A connection's confirmation (a transfer may wait, not read back) goes through the abandon as COMPARE's
        // does: refused from minute 10, it goes back to the waiting or checking screen, not the first step.
        if (next == null && s.step != TransferInStep.COMPARE && s.step != TransferInStep.CONNECTING) return drop()
        abandonThen(next)
    }

    /**
     * Keep waiting: the transfer goes on. A different code that waited behind the confirmation is not used, and the screen
     * goes back to the waiting transfer as it stands.
     */
    override fun dismissCancel() {
        pendingCloser?.cancel()
        val waited = state.value.pendingCode != null
        val turn = ++confirmations
        // The timed-out drop's end that came while the dialog was open, if that drop is still the latest: settled now.
        val kept = late.kept?.takeIf { it.since == drops.count && late.timedOut == it.since }
        late.kept = null
        state.update { it.copy(confirmCancel = false, pendingCode = null) }
        if (kept != null && state.value.cancelUnknown) late.settle(kept)
        if (waited) viewModelScope.launch { backToTheWaitingTransfer(turn) }
    }

    /**
     * (ANDROID-PLAN 0.1.141, 0.1.142) The confirmed cancel of a transfer whose code was shown: the screen leaves it only once
     * the abandon is done and saved, then shows the first step, or starts [next] (the different code that waited). An
     * abandon refused because minute 10 was reached meanwhile, or that failed, starts nothing and drops nothing: back to
     * the waiting or checking screen while the transfer is still live.
     */
    @Suppress("TooGenericExceptionCaught") // a fault past the repository's VaultFailure mapping is still a failed cancel
    private fun abandonThen(next: String?) {
        waiter?.cancel()
        ticker?.cancel()
        behind = null
        // (A retry from the unknown state stays unknown until it answers: no code comes back meanwhile.)
        state.update { it.copy(busy = true, abandoning = true, cancelNotice = null) }
        viewModelScope.launch {
            val result = move.tryAbandon()
            val failed = result.notice
            val done = result == Abandon.DONE
            // An approval that landed meanwhile is not dropped (the repository keeps a paired transfer): still there, so
            // the move goes on to its end rather than reading as cancelled.
            // (review M1) A read-back that fails is read once more: what that says decides (still waiting, or gone).
            val back = if (done) move.readBack().let { if (it.failed) move.readBack() else it } else ReadBack(null, failed = false)
            val left = back.waiting
            // (#491 pair, M2) A drop whose save failed is never read as cancelled: memory no longer holds the transfer, the file
            // still does (the next session resumes it), so whether it took is not known.
            val readFailed = back.failed || result == Abandon.UNSAVED
            val notice = cancelNotice(failed, readFailed, left != null)
            // (The #446 pair, L5) A transfer approved during the abandon may already be paired (no longer waiting): the phase,
            // read again, says so, and the move goes on to its end.
            if (done && left == null && account.pairedMeanwhile()) return@launch finishedMeanwhile()
            state.update { it.copy(abandoning = false, confirmCancel = false) }
            settleCancel(readFailed = readFailed, done = done, stillWaiting = left != null, notice = notice, next = next)
        }
    }

    /** The transfer was approved and the move completed while a cancel ran: the move goes on to its end. */
    private fun finishedMeanwhile() {
        val phoneSecret = vault.usesPhoneSecret
        state.update {
            it.copy(step = TransferInStep.DONE, busy = false, abandoning = false, confirmCancel = false, sas = null,
                pendingCode = null, phoneSecret = phoneSecret, cancelUnknown = false, cancelNotice = null, cancelStopped = false)
        }
    }

    /**
     * Where a confirmed cancel leaves the screen, once the abandon and its read-back have answered. (#491 pair) Only an abandon
     * that went and a read-back that found nothing is "cancelled" (the first step, or the code that waited). Otherwise a transfer
     * still waiting comes back with its code; anything else (a failed abandon, a failed read, nothing found after a failed
     * abandon: on the device a drop whose save failed reads exactly so) is the unknown state, never the first step.
     */
    private suspend fun settleCancel(readFailed: Boolean, done: Boolean, stillWaiting: Boolean, notice: CancelNotice?, next: String?) {
        when {
            !readFailed && done && !stillWaiting && next != null -> {
                state.update { it.copy(step = pendingFrom, busy = false, sas = null, deadline = null) }
                begin(next)
            }
            !readFailed && done && !stillWaiting -> state.update { it.firstStep() }
            readFailed -> cancelUnknown()
            else -> {
                val w = move.waitingOrNull()
                if (w == null) return cancelUnknown()
                state.update { it.copy(busy = false, confirmCancel = false, pendingCode = null) }
                resumeWaiting(w)
                // Said only where the move still waits (the comparison screen).
                if (notice != null) state.update { if (it.step == TransferInStep.COMPARE) it.copy(cancelNotice = notice) else it }
            }
        }
    }

    /**
     * (#491 pair, M1) Whether the cancel took is not known: the comparison screen says so, whatever step this was on, with no
     * code and no countdown (the waiter and its ticker are gone); Cancel tries again.
     */
    // (#491 pair) The unknown state says only its own notice, whatever brought it.
    private fun cancelUnknown() {
        val stopped = move.transferDeviceStopped
        if (stopped) stoppedTold = true // told here, whichever way: not again for this stopped session
        state.update {
            it.copy(
                step = TransferInStep.COMPARE, busy = false, cancelNotice = if (stopped) CancelNotice.STOPPED else CancelNotice.UNKNOWN,
                cancelUnknown = true, cancelStopped = stopped, sas = null,
            )
        }
    }

    /**
     * (#491 pair, the lead's ruling) Out of the unknown state once this phone's transfer device was stopped: the session ends
     * without forgetting the device, as the app's own stop does, so the file and the transfer it holds stay and the next start
     * or code reads them; the screen goes to the first step, claiming nothing (no "cancelled").
     */
    override fun leaveStopped() {
        if (!state.value.cancelStopped) return
        readBackSkipped = false
        stoppedMoveOwed = false
        viewModelScope.launch {
            runCatching { move.endStoppedTransferSession() }
            stoppedTold = false
        }
        state.update { it.firstStep().copy(cancelNotice = null, cancelUnknown = false, cancelStopped = false) }
    }

    /**
     * The waiting transfer again (its code and countdown, or the checking text from minute 10); the first step if none. Only
     * while the confirmation of [turn] is still the last one, and never over the move's end ([ended]): an approval that
     * landed during the read has already ended it.
     */
    private suspend fun backToTheWaitingTransfer(turn: Int) {
        val w = try {
            move.transferInWaiting()
        } catch (_: VaultFailure) {
            null
        }
        if (turn != confirmations || state.value.step.ended()) return
        state.update { it.copy(busy = false, confirmCancel = false, pendingCode = null) }
        if (w != null) resumeWaiting(w) else state.update { it.firstStep() }
    }

    private fun drop() {
        inputAttempt++ // a late refusal of the dropped connection writes nothing
        waiter?.cancel()
        ticker?.cancel()
        state.update { it.firstStep() }
        drops.drop { abandon() }
    }

    /**
     * A drop's abandon. Refused or failed (the move settling, minute 10, a failed save), the transfer may still wait: read
     * back (not through [readWaiting], which waits for this job), and only while neither another drop nor a confirmation
     * came meanwhile, it comes back on the first step with its wait and the notice that the cancel did not take, or behind
     * a new input Back's way to it is kept and its approval waited for; with the answer unknown, Back's way is kept. One
     * that went is read back too, as a confirmed cancel's is: an approval that landed meanwhile is kept (the repository
     * does not drop a paired transfer), so the transfer is still listed and is treated as a refused one. A drop whose save
     * failed stopped this phone's transfer device: memory no longer holds the transfer, so the read finds none (or fails),
     * and the screen says so as a confirmed cancel's unknown state does ([cancelUnknown]: the STOPPED notice, Back ending
     * the session without forgetting the file) once no code check is busy ([toldStoppedDevice]). A drop that went but whose
     * read failed keeps Back's way, as a refused one does.
     */
    private suspend fun abandon() {
        val (since, turn) = drops.count to confirmations
        val confirmed = late.confirmed
        val tried = move.tryAbandon()
        val read = move.readBackAfter(tried)
        val w = read.waiting
        val end = dropEnd(tried == Abandon.DONE, read, move.transferDeviceStopped, state.value)
        if (since != drops.count || late.taken(LateEnd(since, end, w, tried, read.failed), confirmed) || confirmationSince(turn)) return
        readBackSkipped = read.failed || w != null // a drop that took clears Back's way: the transfer it led to is gone
        // Done, yet still listed (RESTORE, WAIT_BEHIND): paired meanwhile, it can't be stopped now (REFUSED).
        when (end) {
            DropEnd.STOPPED -> toldStoppedDevice()
            // Went, but whether a transfer still waits is not known: the unknown state, as a confirmed cancel's.
            DropEnd.UNKNOWN -> unknownOnAFirstStep()
            DropEnd.RESTORE ->
                resumeWaiting(w ?: return).also { state.update { it.copy(cancelNotice = tried.notice ?: CancelNotice.REFUSED) } }
            DropEnd.WAIT_BEHIND -> waitBehind(w, since)
            else -> Unit
        }
    }

    /**
     * A drop's failed save stopped this phone's transfer device ([abandon]): told as a confirmed cancel's unknown state
     * ([cancelUnknown]) on a first step with no code check busy (a busy one closes it out when it starts nothing:
     * [madeUpStoppedMove], Back's read in [backFromAFirstStep]; one that starts a code makes a fresh device, the member's
     * own choice). True if told.
     */
    private fun toldStoppedDevice() =
        (move.transferDeviceStopped && !stoppedTold && onAFirstStep() && !state.value.busy).also {
            if (it) cancelUnknown()
        }

    /** The stopped device was told: not again for the same stopped session ([leaveStopped] ends it). */
    private var stoppedTold = false

    override fun again() {
        if (settlingNow()) return
        // A new start of the steps, not a restart: nothing is being read back ([TransferInUiState.reading] is the screen's
        // first read only), so Back works at once.
        readBackSkipped = false
        stoppedMoveOwed = false
        confirmations++ // a read or check from before writes nothing over the new start
        inputAttempt++ // nor a connection's refusal
        // [behind] is kept: one that still runs must stay known, so a new code does not start over a move that may be
        // landing ([letTheWaitBehindEnd]); one that ended has already forgotten itself.
        pendingFrom = TransferInStep.SCAN
        state.update { TransferInUiState(step = TransferInStep.SCAN, reading = false) }
    }

    override fun finish() {
        viewModelScope.launch { vault.finishSetup() }
    }

    // Last in the class: every property above is set before this runs (InitOrderSourceTest).
    init {
        // (GC #20806) The cancel's notice belongs to the comparison screen: it goes when the transfer ends (the step leaves it).
        viewModelScope.launch {
            state.collect {
                if ((it.cancelNotice != null || it.cancelUnknown) && it.step != TransferInStep.COMPARE) {
                    state.update { s -> s.copy(cancelNotice = null, cancelUnknown = false, cancelStopped = false) }
                }
                // (review L1) From the settlement window no cancel is offered: "try again" would be wrong, the move ends.
                if (it.cancelNotice == CancelNotice.NOT_REACHED && it.settling) {
                    state.update { s -> s.copy(cancelNotice = CancelNotice.REFUSED) }
                }
            }
        }
        // (A6 audit N1) A transfer that waits for the old phone (a restart, or the screen left): its code again, waiting.
        viewModelScope.launch {
            val (since, turn) = drops.count to confirmations
            val w = try {
                move.transferInWaiting()
            } catch (_: VaultFailure) {
                null
            }
            state.update { it.copy(reading = false) }
            // A drop or a confirmation (or a new start) since the read began owns the screen: what it saw writes nothing.
            if (since != drops.count || turn != confirmations) return@launch
            if (w == null) return@launch toldStoppedMove().also { toldStoppedDevice() }
            // (ANDROID-PLAN 0.1.141) Also when the member went on to scan or paste meanwhile, unless a code of theirs is being
            // checked or waits behind the confirmation (that path shows the waiting transfer itself).
            val s = state.value
            val first = s.step == TransferInStep.INTRO || s.step == TransferInStep.SCAN || s.step == TransferInStep.PASTE
            val theirs = s.busy || s.confirmCancel
            if (s.busy && first) readBackSkipped = true
            if (!first || theirs || waiter?.isActive == true) return@launch
            resumeWaiting(w)
        }
    }

    internal companion object {
        val WINDOW: Duration = com.vettid.core.data.vault.TransferInWait.VAULT_WINDOW
        const val TICK_MS = 1000L

        /** How long a new code waits for the wait behind the text to end, when nothing waits any more. */
        const val BEHIND_ENDING_MS = 5_000L
    }
}

/** The transfer that waits, or null when none is found or the read fails. */
@Suppress("TooGenericExceptionCaught")
private suspend fun MoveRepository.waitingOrNull(): TransferInWaiting? = try {
    transferInWaiting()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/**
 * The abandon: null once done, else why it did not cancel (GC #20806): from minute 10 the repository refuses it (the
 * settlement window), and any other failure (a drop whose save failed throws a state exception) did not get through.
 */
@Suppress("TooGenericExceptionCaught")
private suspend fun MoveRepository.tryAbandon(): Abandon = try {
    abandonTransferIn()
    Abandon.DONE
} catch (e: CancellationException) {
    throw e
} catch (e: VaultFailure) {
    if (e.code == MoveRepository.CODE_TRANSFER_SETTLING) Abandon.REFUSED else Abandon.NOT_REACHED
} catch (_: Exception) {
    // (#491 pair, M2) Anything else: the transfer may be gone from memory and still in the file. (Through VaultManager's
    // guard, a drop whose save failed, VaultDevice.saveDropOrStop, arrives as a VaultFailure: NOT_REACHED, with the
    // transfer device stopped, so its end reads STOPPED.)
    Abandon.UNSAVED
}

/** A drop's read-back: one that went ([tried]) is read once more when its read fails, as a confirmed cancel's is. */
private suspend fun MoveRepository.readBackAfter(tried: Abandon): ReadBack =
    readBack().let { if (tried == Abandon.DONE && it.failed) readBack() else it }

@Suppress("TooGenericExceptionCaught") // (#491 pair) any failure of the read (the session, the fallback read) says nothing
private suspend fun MoveRepository.readBack(): ReadBack = try {
    ReadBack(transferInWaiting(), failed = false)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    ReadBack(null, failed = true)
}

@Suppress("TooGenericExceptionCaught") // a refresh that fails says nothing: not paired, as before
private suspend fun AccountRepository.pairedMeanwhile(): Boolean {
    try {
        refresh()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return false
    }
    val p = phase.value
    return p is AppPhase.Setup && p.stage == SetupStage.FINISHING
}

/** What an abandon came to, and the notice it says. */
private enum class Abandon(val notice: CancelNotice?) {
    DONE(null),
    REFUSED(CancelNotice.REFUSED),
    NOT_REACHED(CancelNotice.NOT_REACHED),
    UNSAVED(CancelNotice.NOT_REACHED),
}

/** What still waits after an abandon; [failed] when that could not be read. */
private class ReadBack(val waiting: TransferInWaiting?, val failed: Boolean)

/** A timed-out drop's end ([since] is its number): what [TransferInViewModel]'s late path settles. */
private data class LateEnd(
    val since: Int,
    val end: DropEnd,
    val waiting: TransferInWaiting?,
    val tried: Abandon,
    val readFailed: Boolean,
    /** Whether the move completed meanwhile, once read (a kept answer); null: not read yet. */
    val finished: Boolean? = null,
)

/**
 * Where a drop's abandon leaves the screen, once read back. TOOK: it went and nothing waits. UNKNOWN: it went but the read
 * failed (twice). STOPPED: it did not go and the transfer device stopped (a failed save; nothing is listed then).
 * BACKS_WAY: it did not go and nothing is listed, or the read failed: only Back's way is kept. RESTORE: still listed, on
 * the first step with nothing busy: it comes back with its wait. WAIT_BEHIND:
 * still listed behind another screen: waited for there.
 */
private enum class DropEnd { TOOK, STOPPED, UNKNOWN, BACKS_WAY, RESTORE, WAIT_BEHIND }

private fun dropEnd(done: Boolean, read: ReadBack, stopped: Boolean, ui: TransferInUiState): DropEnd = when {
    read.waiting == null && done && !read.failed -> DropEnd.TOOK
    read.waiting == null && done -> DropEnd.UNKNOWN
    read.waiting == null && stopped -> DropEnd.STOPPED
    read.waiting == null -> DropEnd.BACKS_WAY
    ui.step == TransferInStep.INTRO && !ui.busy -> DropEnd.RESTORE
    else -> DropEnd.WAIT_BEHIND
}

/** A step the move does not leave by itself: its end, or a failure with its own way on. */
private fun TransferInStep.ended() = this != TransferInStep.INTRO && this != TransferInStep.SCAN &&
    this != TransferInStep.PASTE && this != TransferInStep.CONNECTING && this != TransferInStep.COMPARE

/** The step of an input (scan, paste). */
private fun TransferInStep.input() = this == TransferInStep.SCAN || this == TransferInStep.PASTE

private fun TransferInStep.connectingOrComparing() = this == TransferInStep.CONNECTING || this == TransferInStep.COMPARE

/** The first step, or one of an input (scan, paste). */
private fun TransferInStep.first() = this == TransferInStep.INTRO || this == TransferInStep.SCAN || this == TransferInStep.PASTE

/** No input problem or failure text. */
private fun TransferInUiState.noProblem() = copy(inputProblem = null, error = null, errorCode = null, errorShown = null)

/** The first step, with nothing of a transfer or of an input's failure left. */
private fun TransferInUiState.firstStep() =
    noProblem().copy(step = TransferInStep.INTRO, busy = false, sas = null, deadline = null, confirmCancel = false)

/**
 * (owner a, GC #20806) Why a confirmed cancel did not cancel: the abandon's own refusal or failure ([abandon]); a
 * read-back that failed cannot tell the cancel took (not reached); done but the transfer still waits (an approval
 * landed and is kept, the move goes on to its end): it can't be stopped now. Null: it took.
 */
private fun cancelNotice(abandon: CancelNotice?, readFailed: Boolean, stillWaiting: Boolean): CancelNotice? = when {
    abandon != null -> abandon
    readFailed -> CancelNotice.NOT_REACHED
    stillWaiting -> CancelNotice.REFUSED
    else -> null
}

/**
 * Transfers dropped to the first step and their abandons: [count] lets work begun before a drop wait for nothing it saw,
 * and [readResult] reads after an in-flight abandon, so that what is read after a drop sees it done (the abandon is
 * local: the device's lock and a save; one that does not end within [WAIT_MS] makes the read fail, as an unknown
 * answer does).
 */
internal class TransferDrops(private val scope: CoroutineScope, private val read: suspend () -> TransferInWaiting?) {
    var count = 0
        private set
    private var abandon: Job? = null

    /** The latest drop's abandon is still on its way. */
    val unresolved get() = abandon?.isActive == true

    fun drop(abandonIt: suspend () -> Unit) {
        count++
        abandon = scope.launch { abandonIt() }
    }

    suspend fun awaitAbandon() =
        abandon?.let { a -> withTimeoutOrNull(WAIT_MS) { a.join() } ?: throw VaultFailure(FailureKind.NO_RESPONSE) }

    /** The waiting transfer, none, or the read's failure (told apart), read after an in-flight drop's abandon. */
    suspend fun readResult(): Result<TransferInWaiting?> = try {
        Result.success(awaitAbandon().let { read() })
    } catch (e: VaultFailure) {
        Result.failure(e)
    }

    companion object {
        const val WAIT_MS = 5_000L
    }
}
