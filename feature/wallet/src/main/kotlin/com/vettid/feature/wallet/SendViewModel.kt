package com.vettid.feature.wallet

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.vettid.core.chain.ChainServer
import com.vettid.core.chain.Network
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.wallet.SendRoute
import com.vettid.core.wallet.CapReason
import com.vettid.core.wallet.DiscardResult
import com.vettid.core.wallet.ChainServerSettings
import com.vettid.core.wallet.FeeEstimates
import com.vettid.core.wallet.PrepareResult
import com.vettid.core.wallet.RecentReport
import com.vettid.core.wallet.RecentSends
import com.vettid.core.wallet.SendHold
import com.vettid.core.wallet.SendRequest
import com.vettid.core.wallet.SendResult
import com.vettid.core.wallet.WalletsManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Send (ANDROID-PLAN §4 "Sending"). Prints its type name only: an address, an amount, a fee and the password are in it.
 * The step is [step]: the form (who, how much, fee), the review (the vault's summary, then the password), and the result.
 */
@Suppress("LongParameterList")
data class SendUiState(
    val loading: Boolean = true,
    val network: Network? = null,
    /** The whole screen is a notice: Receive's holds, and [com.vettid.core.wallet.SendHold]. */
    val block: SendBlock? = null,
    val networkSaveFailed: Boolean = false,
    val step: SendStep = SendStep.FORM,
    // The form.
    /** The payee as accepted: leading and trailing spaces removed, a `bitcoin:` URI reduced to its address. */
    val address: String = "",
    val addressIssue: AddressIssue? = null,
    val amountText: String = "",
    val unit: AmountUnit = AmountUnit.BTC,
    val sendAll: Boolean = false,
    val feeChoice: FeeChoice = FeeChoice.NORMAL,
    val customFee: String = "",
    /** The server's fee rates (sat/vB by target); null until they are read, or when they could not be. */
    val estimates: Map<Int, Double>? = null,
    val estimatesFailed: Boolean = false,
    val includeUnconfirmed: Boolean = false,
    val scanning: Boolean = false,
    val scanUnavailable: Boolean = false,
    /** A fee guard is asked about ([BigFee]): the form's before Review, or the review's when the vault's own fee is over 10%. */
    val bigFeeAsk: BigFee? = null,
    /** The fee figure the question names, in sats. */
    val bigFeeSats: Long = 0,
    /**
     * What the 10% question was asked about, taken when it is asked: the typed amount on the form, the vault's `payeeSats` on the review,
     * null on the form with Send all. "Pay it anyway" records it as [tenConfirmedPayee].
     */
    val bigFeePayee: Long? = null,
    /** The fee (sats) the member answered "pay it anyway" to for the 10% question; null: not asked or reset by an edit. */
    val tenConfirmedFee: Long? = null,
    /**
     * The sats the payee gets in the payment [tenConfirmedFee] was agreed for (the vault's `payeeSats`
     * at the review, the typed amount from the form, null from the form with Send all: no basis yet). A review whose payee is lower while
     * the fee is still over 10% asks again: with Send all the payee is the balance less the fee and can shrink with the fee unchanged.
     */
    val tenConfirmedPayee: Long? = null,
    /** The last pasted or scanned `bitcoin:` link was refused whole; nothing was filled in from it. */
    val linkRefused: Boolean = false,
    /**
     * A payment the vault signed in the last 24 hours may still be on its way ([RecentSends]); a new one is prepared only after the member
     * says "Send anyway" ([acknowledgeRecent]). Null: nothing to say, or acknowledged. Memory only.
     */
    val recentNotice: RecentSends? = null,
    /** What the notice names: the newest payment (time, amount, payee) and how many more. */
    val recentReport: RecentReport? = null,
    /** The recent-payments check is out (at most 20 s): no payment is reviewed or prepared meanwhile. */
    val recentChecking: Boolean = false,
    val problem: SendProblem? = null,
    // The review and the approval.
    val review: Review? = null,
    val password: String = "",
    /** The password was not accepted, or the vault refused before signing. */
    val error: FailureKind? = null,
    /** The unlock window closed even after the app opened it: the password is asked once more. */
    val askAgain: Boolean = false,
    val busy: Boolean = false,
    // The result.
    val outcome: SendOutcome? = null,
    val discardAsk: Boolean = false,
    /**
     * A signed payment may be on the network and no server has said it is not (review note 2): Discard is off, and the chain server
     * is asked (`GET /tx/{txid}`). Enforced by the view model too, not only by the button.
     */
    val discardLocked: Boolean = false,
    /** The question above is out. */
    val checking: Boolean = false,
    val closed: Boolean = false,
    /** (Owner b, GC #20067) "Discard this payment?" for a typed, unsigned payment, before Back leaves Send. */
    val leaveAsk: Boolean = false,
    /**
     * (GC #22403, #22491, #22515) The payments that may have been signed in this Send ([payment]): each reviewed payment whose
     * signing reached an outcome other than the vault's refusal of it (its limit, an invalid payment), added when that outcome
     * comes, so that a later refusal on Try again does not undo it. While the form holds one of them the leave question
     * ("Nothing was signed or sent") is not asked.
     */
    val signedPayments: Set<List<Any?>> = emptySet(),
) {
    /**
     * (Owner b, GC #20067) A payment typed and not signed: leaving asks first. Also after a signing the vault refused (its
     * limit, an invalid payment: nothing was signed, and Start over keeps what was typed). Not once something may be signed
     * (the other outcomes keep their own Discard), nor while a signing is out (it goes on whatever happens to the screen); a
     * review being prepared is a draft still.
     */
    val holdsDraft: Boolean
        get() {
            val typed = address.isNotEmpty() || amountText.isNotEmpty() || customFee.isNotEmpty()
            val unsigned = when (step) {
                SendStep.DONE -> !busy && nothingSigned(outcome)
                SendStep.REVIEW -> !busy
                else -> true
            }
            return typed && unsigned && payment() !in signedPayments && block != SendBlock.SIGN_UNSETTLED
        }

    val amount: BtcFormat.Amount
        get() = when {
            amountText.isEmpty() -> BtcFormat.Amount.None
            unit == AmountUnit.BTC -> BtcFormat.parse(amountText)
            else -> amountText.toLongOrNull()?.takeIf { it in 1..BtcFormat.MAX_SATS }?.let { BtcFormat.Amount.Valid(it) }
                ?: BtcFormat.Amount.Invalid
        }

    /** The amount to send in sats; null for Send all, or while it is not a valid amount ([amountValid]). */
    val amountSats: Long? get() = if (sendAll) null else (amount as? BtcFormat.Amount.Valid)?.sats

    val amountValid: Boolean get() = sendAll || amount is BtcFormat.Amount.Valid

    /** The fee rate chosen, in sat/vB; null while it is not known (no estimates yet) or a custom one is not valid. */
    val feeRate: Double? get() = SendFees.rate(feeChoice, estimates, customFee)

    val customFeeBad: Boolean get() = feeChoice == FeeChoice.CUSTOM && customFee.isNotEmpty() && SendFees.customRate(customFee) == null

    /** Review can be asked for: a payee that passes the check, an amount, a fee rate. */
    val canReview: Boolean
        get() = address.isNotEmpty() && addressIssue == null && amountValid && feeRate != null && !busy && block == null &&
            !recentHold && !recentChecking && !linkRefused

    /** A recent payment waits, may have gone through or could not be read: acknowledged first ([RecentSends.CONFIRMED] is a note). */
    val recentHold: Boolean get() = recentNotice != null && recentNotice != RecentSends.CONFIRMED

    /** A request is out (approving, trying again, asking the server): back and the arrow do nothing, so the result is seen. */
    val swallowsBack: Boolean get() = busy || checking

    override fun toString(): String = "SendUiState"
}

/**
 * Send (ANDROID-PLAN §4 "Sending", W2): [load] applies Receive's holds (the phrase not backed up, a limit still to be set, settings that
 * cannot be read, the network, the chain server's note) and `SendHold`s (a signing that may still apply), then the fee rates. The
 * form is checked as it is typed ([SendInput]: **spaces at either end of the payee are trimmed**, a `bitcoin:` URI gives its address and
 * amount, the network is checked with the same rules as the build). [review] builds and inspects (nothing is signed) and shows the
 * **vault's** summary; [approve] types the password once, for `credential.unlock` when the window is shut and `wallet.sign`, and it is
 * wiped from the state as soon as it goes. Nothing is kept in saved state.
 */
// One function per action of the screen (they share its state).
@Suppress("TooManyFunctions", "LargeClass")
@HiltViewModel
class SendViewModel internal constructor(
    saved: SavedStateHandle,
    private val wallets: WalletsManager,
    private val settings: ChainServerSettings,
    private val engine: SendEngine,
) : ViewModel() {
    @Inject
    constructor(saved: SavedStateHandle, wallets: WalletsManager, settings: ChainServerSettings) :
        this(saved, wallets, settings, ManagerSendEngine(wallets))

    val walletId: String = saved.toRoute<SendRoute>().walletId
    private val mutable = MutableStateFlow(SendUiState())
    val state: StateFlow<SendUiState> = mutable.asStateFlow()

    /** How long the recent-payments check is waited for ([RECENT_WAIT_MS]); tests turn it off (null) against their virtual clock. */
    internal var recentWaitMs: Long? = RECENT_WAIT_MS

    /** The confirmed payment whose note was dismissed (memory only, for this visit). */
    private var dismissedConfirmed: String? = null

    /** (GC #22515) The payment of the review shown ([prepare]); added to [SendUiState.signedPayments] at a may-be-signed outcome. */
    private var reviewed: List<Any?>? = null

    private var started = false
    private var seen = false

    init {
        // (Owner b, GC #20067) The shell asks before a way out that would drop a typed, unsigned payment.
        viewModelScope.launch { state.collect { wallets.holdSendDraft(this@SendViewModel, it.holdsDraft) } }
        viewModelScope.launch {
            combine(wallets.wallets, wallets.listed, wallets.flagsChanged, wallets.capsPending) { list, listed, _, _ ->
                list.firstOrNull { it.id == walletId } to listed
            }.collect { (w, listed) ->
                if (w == null) {
                    if (seen || listed) clear()
                } else {
                    seen = true
                    val network = wallets.networkOf(w)
                    mutable.update { it.copy(network = network) }
                    if (!started) {
                        started = true
                        begin()
                    } else if (mutable.value.step == SendStep.FORM && mutable.value.block in GATES) {
                        // The phrase was checked, a limit set or the network chosen meanwhile.
                        gate()
                    }
                }
            }
        }
    }

    /** The wallet is gone (deleted, locked, held, wiped): nothing of it stays. */
    private fun clear() {
        engine.forget()
        reviewed = null
        mutable.update { SendUiState(loading = false, closed = true) }
    }

    override fun onCleared() {
        wallets.holdSendDraft(this, false)
        engine.forget()
        super.onCleared()
    }

    private suspend fun begin() {
        settle()
        gate()
        if (mutable.value.block == null && engine.hasUnsent(walletId)) {
            mutable.update { it.copy(step = SendStep.DONE, outcome = SendOutcome.Unsent) }
            settleDiscard()
        }
        if (mutable.value.block == null) loadFees()
    }

    /**
     * Before any new payment is prepared: what the vault signed in the last 24 hours, against the chain server. Run whenever a hold
     * clears (the first look, Try again, a hold lifting) and when the core asks for it. Nothing is reviewed or prepared while it runs; it
     * never blocks for ever (a limit on the wait: nothing known is [RecentSends.UNREADABLE]); either way the member can go on, after
     * acknowledging.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun checkRecent() {
        val unreadable = RecentReport(RecentSends.UNREADABLE)
        suspend fun ask(): RecentReport = try {
            engine.recentPayments(walletId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unreadable
        }
        val wait = recentWaitMs
        try {
            var r = (if (wait == null) ask() else withTimeoutOrNull(wait) { ask() }) ?: unreadable
            // A confirmed payment the member already dismissed does not come back in this session.
            if (r.kind == RecentSends.CONFIRMED && r.latest?.txid == dismissedConfirmed) r = RecentReport(RecentSends.CLEAR)
            mutable.update {
                it.copy(
                    recentNotice = r.kind.takeIf { n -> n != RecentSends.CLEAR },
                    recentReport = r.takeIf { _ -> r.kind != RecentSends.CLEAR },
                )
            }
        } finally {
            // A throw or a cancel must not leave Review off for good.
            mutable.update { it.copy(recentChecking = false) }
        }
    }

    /** Starts the check unless one is out; the flag is set before it returns, so Review is off from this moment. */
    private fun startRecentCheck() {
        if (mutable.value.recentChecking) return
        mutable.update { it.copy(recentChecking = true, recentNotice = null, recentReport = null) }
        viewModelScope.launch { checkRecent() }
    }

    /** Dismisses the note of a confirmed payment; it does not come back in this session (the same txid). */
    fun dismissRecentNote() {
        val s = mutable.value
        if (s.recentNotice != RecentSends.CONFIRMED) return
        dismissedConfirmed = s.recentReport?.latest?.txid
        mutable.update { it.copy(recentNotice = null, recentReport = null) }
    }

    /** "Send anyway": the notice is acknowledged (also in the core, which refuses a payment before). */
    fun acknowledgeRecent() {
        engine.acknowledgeRecent(walletId)
        mutable.update { it.copy(recentNotice = null, recentReport = null) }
    }

    /** "Try again" on a notice: the holds are read again. */
    fun load() {
        viewModelScope.launch {
            mutable.update { it.copy(loading = true) }
            settle()
            gate()
            if (mutable.value.block == null && mutable.value.estimates == null) loadFees()
        }
    }

    /** The limit the member chose is sent first, as before Receive; a failed send leaves it pending and the notice says so. */
    private suspend fun settle() {
        if (!WalletsManager.isPending(wallets.capsPending.value, walletId) || WalletsManager.UNKNOWN in wallets.capsPending.value) return
        try {
            wallets.settleCaps(walletId)
        } catch (_: VaultFailure) {
            // It stays pending.
        }
    }

    /** Receive's holds first (they need no chain server), then the network. */
    private suspend fun gate() {
        wallets.rereadSettings()
        val pending = wallets.capsPending.value
        val network = mutable.value.network
        val block = when {
            WalletsManager.UNKNOWN in pending -> SendBlock.SETTINGS_UNREADABLE
            !wallets.backedUp(walletId) -> SendBlock.NOT_BACKED_UP
            WalletsManager.isPending(pending, walletId) ->
                if (walletId in wallets.capsDuplicate.value) SendBlock.CAPS_DUPLICATE else SendBlock.CAPS_PENDING
            network == null -> SendBlock.NEEDS_NETWORK
            !wallets.offers(network) -> SendBlock.NOT_OFFERED
            // The note may have been shown on the detail screen meanwhile: Try again asks again.
            !wallets.privacyNoteShown(walletId) -> SendBlock.NOTE_NEEDED
            else -> null
        }
        mutable.update { it.copy(loading = false, block = block, problem = null) }
        if (block == null) startRecentCheck()
    }

    /** "Which test network is this wallet on?": kept on this phone, then the holds again. */
    fun chooseTestNetwork(network: Network) {
        if (mutable.value.block != SendBlock.NEEDS_NETWORK) return
        viewModelScope.launch {
            val kept = wallets.setTestNetwork(walletId, network)
            mutable.update { it.copy(networkSaveFailed = !kept) }
        }
    }

    private suspend fun loadFees() {
        when (val e = engine.feeEstimates(walletId)) {
            is FeeEstimates.Done -> mutable.update { it.copy(estimates = e.byTarget, estimatesFailed = false) }
            else -> mutable.update { it.copy(estimates = null, estimatesFailed = true) }
        }
    }

    /** "Try again" on the fee rates that could not be read. */
    fun retryFees() {
        viewModelScope.launch { loadFees() }
    }

    // --- Who and how much ---

    /** Typed or pasted: spaces at either end are removed; a `bitcoin:` URI gives its address and its amount. */
    fun setAddress(text: String) {
        val parsed = SendInput.parse(text)
        applyPayee(parsed)
    }

    /** A scanned QR code: an address, or a BIP21 URI with its address and amount (other parameters are ignored). */
    fun scanned(text: String) {
        mutable.update { it.copy(scanning = false) }
        applyPayee(SendInput.parse(text))
    }

    private fun applyPayee(p: SendInput.Parsed) {
        mutable.update { s ->
            val issue = s.network?.let { SendInput.issue(it, p.address) }
            when {
                // A link refused whole fills nothing in.
                // Both fields are cleared too, so that Review never goes to the payee that was there before.
                p.refused -> s.copy(
                    address = "", addressIssue = null, amountText = "", sendAll = false, linkRefused = true, problem = null,
                    tenConfirmedFee = null, tenConfirmedPayee = null, bigFeeAsk = null, bigFeePayee = null,
                )
                // A link with an amount sets it; a link without one clears the field (an earlier amount is not the link's).
                // Either way the amount changed, so a 10% fee agreed to for the earlier one no longer stands.
                p.isLink && p.amountSats == null -> s.copy(
                    address = p.address, addressIssue = issue, amountText = "", sendAll = false, linkRefused = false, problem = null,
                ).unagreed()
                else -> {
                    val withAmount = p.amountSats?.let {
                        s.copy(
                            amountText = BtcFormat.btc(it), unit = AmountUnit.BTC, sendAll = false,
                            tenConfirmedFee = null, tenConfirmedPayee = null, bigFeeAsk = null, bigFeePayee = null,
                        )
                    } ?: s
                    withAmount.copy(address = p.address, addressIssue = issue, linkRefused = false, problem = null)
                }
            }
        }
    }

    fun startScan() = mutable.update { it.copy(scanning = true, scanUnavailable = false) }

    fun stopScan() = mutable.update { it.copy(scanning = false) }

    fun scanUnavailable() = mutable.update { it.copy(scanUnavailable = true) }

    fun setAmount(text: String) = mutable.update {
        val filtered = if (it.unit == AmountUnit.BTC) BtcFormat.filter(text) else text.filter { c -> c in '0'..'9' }
        it.copy(amountText = filtered, problem = null).unagreed()
    }

    /** BTC or sats: a valid amount is rewritten in the other unit. */
    fun setUnit(unit: AmountUnit) = mutable.update { s ->
        if (s.unit == unit) return@update s
        val text = (s.amount as? BtcFormat.Amount.Valid)?.let { if (unit == AmountUnit.BTC) BtcFormat.btc(it.sats) else it.sats.toString() }
        s.copy(unit = unit, amountText = text ?: "")
    }

    fun setSendAll(on: Boolean) = mutable.update { it.copy(sendAll = on, problem = null).unagreed() }

    fun setFeeChoice(choice: FeeChoice) =
        mutable.update { it.copy(feeChoice = choice, problem = null).unagreed() }

    fun setCustomFee(text: String) =
        mutable.update {
            it.copy(customFee = SendFees.filterCustom(text), problem = null).unagreed()
        }

    fun setIncludeUnconfirmed(on: Boolean) =
        mutable.update { it.copy(includeUnconfirmed = on, problem = null).unagreed() }

    // --- Review ---

    /**
     * "Review": a fee above twice Fast, or one that the lowest possible size already puts above 10% of the amount, is asked about first
     * (one dialog; the 10% text when both apply, as it speaks of the member's money).
     */
    fun review() {
        val s = mutable.value
        if (!s.canReview) return
        val rate = s.feeRate ?: return
        val amount = s.amountSats
        val floor = Math.ceil(rate * SendFees.MIN_VSIZE).toLong()
        val ten = amount != null && SendFees.overTenPercent(floor, amount)
        when {
            ten -> mutable.update {
                it.copy(
                    bigFeeAsk = BigFee.TEN_PERCENT, bigFeeSats = floor, bigFeePayee = amount,
                    tenConfirmedFee = null, tenConfirmedPayee = null,
                )
            }
            SendFees.muchHigher(rate, s.estimates) -> mutable.update { it.copy(bigFeeAsk = BigFee.MUCH_HIGHER) }
            else -> prepare()
        }
    }

    /** "Pay it anyway": from the form the payment is prepared; from the review (the vault's own fee) it stays. */
    fun confirmBigFee() {
        val ask = mutable.value.bigFeeAsk ?: return
        val inReview = mutable.value.step == SendStep.REVIEW
        mutable.update {
            if (ask != BigFee.TEN_PERCENT) return@update it.copy(bigFeeAsk = null)
            it.copy(
                bigFeeAsk = null, tenConfirmedFee = it.bigFeeSats,
                tenConfirmedPayee = it.bigFeePayee,
            )
        }
        if (!inReview) prepare()
    }

    /** "Cancel": the form stays; from the review, back to the form. */
    fun cancelBigFee() {
        val inReview = mutable.value.step == SendStep.REVIEW
        mutable.update { it.copy(bigFeeAsk = null) }
        if (inReview) edit()
    }

    private fun prepare() {
        val s = mutable.value
        val rate = s.feeRate ?: return
        if (!s.canReview) return
        mutable.update { it.copy(busy = true, problem = null) }
        val request = SendRequest(s.address, s.amountSats, rate, s.includeUnconfirmed)
        // (GC #22515) The payment this review is of, from the state the request is built from: the form may change while the
        // prepare is out.
        val payment = s.payment()
        viewModelScope.launch {
            try {
                when (val p = engine.prepare(walletId, request)) {
                    is SendPrepared.Ready -> {
                        reviewed = payment
                        showReview(p.review)
                    }
                    is SendPrepared.Stopped -> stopped(p.result)
                }
            } catch (e: VaultFailure) {
                mutable.update { it.copy(busy = false, problem = SendProblem.Failed(e.kind)) }
            } catch (_: Exception) {
                // Nothing was signed by a prepare: whatever else went wrong, the form stays and says so.
                mutable.update { it.copy(busy = false, problem = SendProblem.Failed(FailureKind.OTHER)) }
            }
        }
    }

    private fun showReview(r: Review) {
        val w = wallets.wallets.value.firstOrNull { it.id == walletId }
        val period = w?.perPeriodSats
        val spent = w?.spentSats
        val limit = if (period != null && spent != null) {
            LimitLine(r.totalOutSats, (period - spent - r.totalOutSats).coerceAtLeast(0))
        } else {
            null
        }
        val cap = r.capRefusal?.let { withLimit(it) }
        // Asked unless this fee was agreed to; a fee well above the one agreed to (more than 1.5 times) is asked about again.
        val agreed = mutable.value.tenConfirmedFee
        val basis = mutable.value.tenConfirmedPayee
        // A payee below the one agreed to (Send all: the balance less the fee shrank) is asked about again too. An agreement made on the
        // form always has a basis now; an agreement with none is only a backstop, and it asks again (nothing is adopted silently).
        val again = agreed == null || basis == null || r.feeSats * AGAIN_NUM > agreed * AGAIN_DEN || r.payeeSats < basis
        val ten = SendFees.overTenPercent(r.feeSats, r.payeeSats) && again
        mutable.update {
            it.copy(busy = false, step = SendStep.REVIEW, review = Review(
                r.address, r.payeeSats, r.changeSats, r.feeSats, r.vsize, r.totalOutSats, r.toFeeSats, r.sendAll, r.leftBehind,
                cap, limit,
            ), password = "", error = null, askAgain = false, bigFeeAsk = if (ten) BigFee.TEN_PERCENT else null, bigFeeSats = r.feeSats,
                bigFeePayee = r.payeeSats,
            )
        }
    }

    /** A refusal the vault gave without the limit that stopped it: the wallet's own is named. */
    private fun withLimit(c: CapText): CapText {
        if (c.limitSats != null) return c
        val w = wallets.wallets.value.firstOrNull { it.id == walletId }
        return c.copy(limitSats = if (c.reason == CapReason.PER_TX) w?.perTxSats else w?.perPeriodSats)
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun stopped(r: PrepareResult) {
        fun problem(p: SendProblem) = mutable.update { it.copy(busy = false, problem = p) }

        fun block(b: SendBlock) = mutable.update { it.copy(busy = false, block = b) }
        when (r) {
            is PrepareResult.Ready -> Unit
            is PrepareResult.Held -> block(
                when (r.hold) {
                    SendHold.CAPS_PENDING -> SendBlock.CAPS_PENDING
                    SendHold.CAPS_DUPLICATE -> SendBlock.CAPS_DUPLICATE
                    SendHold.SETTINGS_UNREADABLE -> SendBlock.SETTINGS_UNREADABLE
                    SendHold.SIGN_UNSETTLED -> SendBlock.SIGN_UNSETTLED
                },
            )
            PrepareResult.NeedsNetwork -> block(SendBlock.NEEDS_NETWORK)
            PrepareResult.NotOffered -> block(SendBlock.NOT_OFFERED)
            PrepareResult.NoteNeeded -> block(SendBlock.NOTE_NEEDED)
            PrepareResult.AddressMismatch -> block(SendBlock.MISMATCH)
            is PrepareResult.BadAddress -> mutable.update {
                it.copy(busy = false, addressIssue = it.network?.let { n -> SendInput.issue(n, it.address) } ?: AddressIssue.NotAnAddress)
            }
            PrepareResult.SelfSend -> problem(SendProblem.SelfSend)
            PrepareResult.RecentUnchecked -> {
                // The core wants the check run (or acknowledged) first: run it now, the notice follows.
                mutable.update { it.copy(busy = false) }
                startRecentCheck()
            }
            PrepareResult.Unsent -> {
                // A signed payment (or a signing without its answer) is decided first: Try again, or Discard under B1's rule.
                mutable.update { it.copy(busy = false, step = SendStep.DONE, outcome = SendOutcome.Unsent, review = null) }
                settleDiscard()
            }
            PrepareResult.BadFeeRate -> problem(SendProblem.BadFee)
            PrepareResult.BadAmount -> problem(SendProblem.BadAmount)
            PrepareResult.TooManyInputs -> problem(SendProblem.TooManyInputs)
            is PrepareResult.NotEnough -> problem(SendProblem.NotEnough(r.availableSats, r.neededSats))
            is PrepareResult.NoChain -> problem(SendProblem.NoChain(r.open))
            is PrepareResult.ServerFailed -> problem(SendProblem.ServerFailed)
            is PrepareResult.Refused -> problem(SendProblem.Refused(r.reason, r.alarm, r.byVault))
            is PrepareResult.Different -> problem(SendProblem.Different)
            PrepareResult.Cleared -> clear()
        }
    }

    /** Back from the review to the form (the payment prepared is dropped; nothing was signed). */
    fun edit() {
        if (mutable.value.step != SendStep.REVIEW || mutable.value.busy) return
        engine.forget()
        mutable.update {
            it.copy(step = SendStep.FORM, review = null, password = "", error = null, askAgain = false).unagreedQuestion()
        }
    }

    // --- Approve ---

    fun setPassword(v: String) = mutable.update { it.copy(password = v, error = null, askAgain = false) }

    /** "Approve with password": the password is typed once and wiped from the state the moment it goes. */
    fun approve() {
        val s = mutable.value
        val review = s.review
        if (s.step != SendStep.REVIEW || review == null || review.capRefusal != null) return
        if (s.password.isEmpty() || s.busy || s.bigFeeAsk != null) return
        val pw = Taken.of(s.password)
        mutable.update { it.copy(busy = true, password = "", error = null, askAgain = false) }
        viewModelScope.launch {
            try {
                handle(engine.approve(pw))
            } catch (e: VaultFailure) {
                // A wrong password and the like: the payment stays prepared and can be approved again with a new password.
                mutable.update { it.copy(busy = false, error = e.kind) }
            } catch (_: Exception) {
                // Nothing that is not a failure of the vault may reach the app's top level: the request may have gone out.
                handle(SendResult.SignedUnreadable)
            }
        }.wipeWhenDone(pw)
    }

    /** "Try again": the same bytes to the chain server as it is now, else the same signing request to the vault. */
    fun retry() {
        val s = mutable.value
        if (s.step != SendStep.DONE || s.busy) return
        mutable.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                handle(engine.retry(walletId))
            } catch (e: VaultFailure) {
                mutable.update { it.copy(busy = false, error = e.kind) }
            } catch (_: Exception) {
                handle(SendResult.SignedUnreadable)
            }
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun handle(r: SendResult) {
        fun done(o: SendOutcome) = mutable.update { it.copy(busy = false, step = SendStep.DONE, outcome = o, error = null) }
        when (r) {
            is SendResult.Sent -> done(SendOutcome.Sent(timeNow()))
            is SendResult.BroadcastFailed -> done(SendOutcome.BroadcastFailed(hostNow(), BroadcastReason.of(r.cause)))
            is SendResult.CapExceeded -> done(
                SendOutcome.CapExceeded(withLimit(CapText(r.reason, r.limitSats, r.remainingSats, r.allowedAfter))),
            )
            is SendResult.Refused -> done(SendOutcome.InvalidPsbt(r.reason, r.alarm))
            SendResult.CredentialLocked -> mutable.update { it.copy(busy = false, askAgain = true) }
            SendResult.DuplicateWallet -> done(SendOutcome.DuplicateWallet)
            SendResult.Unanswered -> done(SendOutcome.Unanswered)
            SendResult.SignLapsed -> done(SendOutcome.Lapsed)
            SendResult.SignedDiffers -> done(SendOutcome.SignedDiffers)
            SendResult.SignedUnreadable -> done(SendOutcome.SignedUnreadable)
            SendResult.AlreadySigned -> done(SendOutcome.AlreadySigned)
            SendResult.Superseded -> done(SendOutcome.Superseded)
            SendResult.NotOnServer -> mutable.update { it.copy(busy = false) }
            SendResult.NothingToSend -> startOver()
            is SendResult.Held -> mutable.update { it.copy(busy = false, block = gateBlockOf(r.hold)) }
            SendResult.Cleared -> clear()
        }
        // (GC #22515) The reviewed payment may have been signed: kept, whatever comes after (a refusal on Try again included).
        val signed = reviewed
        if (signed != null && mutable.value.step == SendStep.DONE && !nothingSigned(mutable.value.outcome)) {
            mutable.update { it.copy(signedPayments = it.signedPayments + listOf(signed)) }
        }
        if (mutable.value.step == SendStep.DONE && mutable.value.outcome !is SendOutcome.Sent) settleDiscard()
    }

    private fun gateBlockOf(hold: SendHold) = when (hold) {
        SendHold.CAPS_PENDING -> SendBlock.CAPS_PENDING
        SendHold.CAPS_DUPLICATE -> SendBlock.CAPS_DUPLICATE
        SendHold.SETTINGS_UNREADABLE -> SendBlock.SETTINGS_UNREADABLE
        SendHold.SIGN_UNSETTLED -> SendBlock.SIGN_UNSETTLED
    }

    /**
     * Review note 2: a signed payment that may be on the network ([SendEngine.needsCheck]) is asked about at the chain server
     * (`GET /tx/<txid>`) before the member may discard it or send again: known there is Sent; "not there" opens Discard; a server that
     * cannot say leaves it locked.
     */
    private suspend fun settleDiscard() {
        val locked = engine.needsCheck(walletId)
        mutable.update { it.copy(discardLocked = locked) }
        if (!locked) return
        mutable.update { it.copy(checking = true) }
        when (val c = engine.checkSent(walletId)) {
            is SendResult.Sent -> mutable.update {
                it.copy(step = SendStep.DONE, outcome = SendOutcome.Sent(timeNow()), discardLocked = false, checking = false)
            }
            SendResult.NotOnServer -> mutable.update { it.copy(discardLocked = engine.needsCheck(walletId), checking = false) }
            SendResult.Cleared -> clear()
            else -> {
                val stillOpen = engine.needsCheck(walletId) || c is SendResult.BroadcastFailed
                mutable.update { it.copy(checking = false, discardLocked = stillOpen) }
            }
        }
    }

    private fun timeNow(): ConfirmTime {
        val s = mutable.value
        return when (s.feeChoice) {
            FeeChoice.SLOW -> ConfirmTime.DAY
            FeeChoice.NORMAL -> ConfirmTime.HOUR
            FeeChoice.FAST -> ConfirmTime.MINUTES_20
            FeeChoice.CUSTOM -> SendFees.timeFor(s.review?.feeRate ?: SendFees.customRate(s.customFee) ?: 1.0, s.estimates)
        }
    }

    private suspend fun hostNow(): String? {
        val network = mutable.value.network ?: return null
        return when (val s = settings.server(network)) {
            is ChainServer.Default -> s.url.host
            is ChainServer.Own -> s.url.host
            else -> null
        }
    }

    // --- Giving up, and starting again ---

    /** "Discard": asked first, and never while the payment may be on the network and no server has said it is not. */
    fun askDiscard() {
        val s = mutable.value
        if (s.step != SendStep.DONE || s.checking) return
        if (s.discardLocked || engine.needsCheck(walletId)) {
            viewModelScope.launch { settleDiscard() }
        } else {
            mutable.update { it.copy(discardAsk = true) }
        }
    }

    fun cancelDiscard() = mutable.update { it.copy(discardAsk = false) }

    /** (Owner b, GC #20067) Back from Send: with a typed, unsigned payment it asks first ([leaveAsk]); whether it may leave now. */
    fun askLeave(): Boolean {
        if (!mutable.value.holdsDraft) return true
        mutable.update { it.copy(leaveAsk = true) }
        return false
    }

    fun cancelLeave() = mutable.update { it.copy(leaveAsk = false) }

    fun discard() {
        val s = mutable.value
        if (!s.discardAsk || s.discardLocked || s.checking) return
        when (engine.discard(walletId)) {
            // The screen offers Discard only where something may have been signed (the view model does not enforce it); what
            // may be signed was kept when its outcome came (signedPayments), so Start over changes nothing of it.
            DiscardResult.DROPPED -> startOver()
            DiscardResult.MUST_CHECK -> {
                mutable.update { it.copy(discardAsk = false, discardLocked = true) }
                viewModelScope.launch { settleDiscard() }
            }
        }
    }

    /** Back to the form, keeping what was typed. Nothing of the review stays. */
    fun startOver() {
        engine.forget()
        mutable.update {
            it.copy(
                step = SendStep.FORM, review = null, outcome = null, password = "", error = null, askAgain = false, busy = false,
                discardAsk = false, problem = null, discardLocked = false, checking = false,
            )
        }
    }

    private companion object {
        /** The longest the recent-payments check is waited for. */
        const val RECENT_WAIT_MS = 20_000L

        /** A fee above 1.5 times the one agreed to (3/2) is asked about again. */
        const val AGAIN_NUM = 2L
        const val AGAIN_DEN = 3L

        /** The holds that Receive has too: they lift when the phrase is checked, the limit is set or the network is chosen. */
        val GATES = setOf(
            SendBlock.NOT_BACKED_UP, SendBlock.SETTINGS_UNREADABLE, SendBlock.CAPS_PENDING, SendBlock.CAPS_DUPLICATE,
            SendBlock.NEEDS_NETWORK, SendBlock.NOTE_NEEDED,
        )
    }
}

/** An edit of the payment: the 10% agreement and the question asked about it no longer stand. */
private fun SendUiState.unagreed(): SendUiState =
    copy(tenConfirmedFee = null, tenConfirmedPayee = null, bigFeeAsk = null, bigFeePayee = null)

/**
 * What would be paid: the payee, the amount (its value, whatever unit it is typed in; none under Send all, which pays the balance
 * less the fee), Send all, the fee (the chip, and under
 * Custom the rate: "7", "7." and "07" are one rate), unconfirmed coins.
 */
internal fun SendUiState.payment(): List<Any?> = listOf(
    address, if (sendAll) null else amount, sendAll, feeChoice,
    if (feeChoice == FeeChoice.CUSTOM) SendFees.customRate(customFee) ?: customFee else null,
    includeUnconfirmed,
)

/** (GC #22403) The vault refused the signing itself (its limit, an invalid payment): nothing was signed. */
internal fun nothingSigned(outcome: SendOutcome?): Boolean = outcome is SendOutcome.CapExceeded || outcome is SendOutcome.InvalidPsbt

/** Back to the form: an open question is dropped; the agreement is kept (nothing was edited). */
private fun SendUiState.unagreedQuestion(): SendUiState = copy(bigFeeAsk = null, bigFeePayee = null)
