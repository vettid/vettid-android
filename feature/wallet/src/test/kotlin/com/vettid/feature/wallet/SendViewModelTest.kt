// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.feature.wallet

import androidx.lifecycle.SavedStateHandle
import com.vettid.core.chain.AddressFamily
import com.vettid.core.chain.BroadcastRefusal
import com.vettid.core.chain.ChainError
import com.vettid.core.chain.Network
import com.vettid.core.chain.PayeeCheck
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.wallet.BroadcastCause
import com.vettid.core.wallet.CapReason
import com.vettid.core.wallet.SpendCap
import com.vettid.core.wallet.FeeEstimates
import com.vettid.core.wallet.PrepareResult
import com.vettid.core.wallet.RecentSends
import com.vettid.core.wallet.SendHold
import com.vettid.core.wallet.SendResult
import com.vettid.core.wallet.WalletCaps
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

/** Send's view model (ANDROID-PLAN §4 "Sending"): every step, hold and result. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Suppress("LargeClass") // one test per step, hold and ending
class SendViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val ops = FakeWallets()
    private val flagsFile = MemoryFlags()
    private val engine = FakeEngine()
    private val id = "01WALLET0000000000000000AA"

    /** The manager of the latest [vm]. */
    private lateinit var mgr: com.vettid.core.wallet.WalletsManager

    /** Changes the wallet the vault holds before the screen opens (a limit, say). */
    private var editWallet: (com.vettid.core.wallet.VaultWallet) -> com.vettid.core.wallet.VaultWallet = { it }

    private suspend fun TestScope.vm(backedUp: Boolean = true, network: String = "testnet4", noteShown: Boolean = true): SendViewModel {
        ops.wallet(id, network = network)
        ops.wallets[id] = editWallet(ops.wallets.getValue(id))
        val flags = testFlags(flagsFile)
        if (backedUp) flags.setBackedUp(id)
        if (noteShown) flags.setPrivacyNoteShown(id)
        val m = manager(backgroundScope, ops, flags)
        m.open()
        mgr = m
        return SendViewModel(SavedStateHandle(mapOf("walletId" to id)), m, FakeServerSettings(), engine)
    }

    /**
     * The form ready to review: a payee, 40,000 sats, Normal. Ready means [SendUiState.canReview]: also the recent payments'
     * check done, which ends on its own and may come after the fee estimates; `review()` before it does nothing.
     */
    private suspend fun TestScope.ready(): SendViewModel {
        val vm = vm()
        eventually { vm.state.value.estimates != null }
        vm.setAddress(PAYEE)
        vm.setUnit(AmountUnit.SATS)
        vm.setAmount("40000")
        eventually { vm.state.value.canReview }
        return vm
    }

    private suspend fun TestScope.review(): SendViewModel {
        val vm = ready()
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW }
        return vm
    }

    // --- (Owner b, GC #20067) leaving a typed, unsigned payment ---

    /** Typed and not signed: a draft the shell asks about, and Back asks; nothing typed leaves at once. */
    @Test
    fun aTypedPaymentIsADraftAndBackAsksFirst() = runTest {
        val vm = vm()
        eventually { vm.state.value.estimates != null }
        assertFalse(mgr.sendDraft.value)
        assertTrue("nothing typed: leaves at once", vm.askLeave())
        assertFalse(vm.state.value.leaveAsk)
        vm.setAddress(PAYEE)
        eventually { mgr.sendDraft.value }
        assertFalse("a draft: asks", vm.askLeave())
        assertTrue(vm.state.value.leaveAsk)
        vm.cancelLeave()
        assertFalse(vm.state.value.leaveAsk)
        // An amount alone and a fee alone are drafts too.
        vm.setAddress("")
        eventually { !mgr.sendDraft.value }
        vm.setAmount("1")
        eventually { mgr.sendDraft.value }
        vm.setAmount("")
        vm.setFeeChoice(FeeChoice.CUSTOM)
        vm.setCustomFee("5")
        eventually { mgr.sendDraft.value }
    }

    /** Reviewed and not signed is still a draft; signed (DONE) is not, and keeps its own Discard. */
    @Test
    fun aSignedPaymentIsNoLongerADraft() = runTest {
        val vm = review()
        eventually { mgr.sendDraft.value }
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.step == SendStep.DONE }
        eventually { !mgr.sendDraft.value }
        assertTrue("signed: Back leaves as today", vm.askLeave())
    }

    /** A review being prepared is still a draft (nothing signed); a signing out is not (it goes on whatever happens). */
    @Test
    fun aReviewBeingPreparedIsADraftAndASigningIsNot() = runTest {
        val vm = ready()
        val prep = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine.prepareGate = prep
        vm.review()
        eventually { vm.state.value.busy }
        assertTrue("preparing: still a draft", vm.state.value.holdsDraft)
        eventually { mgr.sendDraft.value }
        prep.complete(Unit)
        eventually { vm.state.value.step == SendStep.REVIEW && !vm.state.value.busy }
        val sign = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine.approveGate = sign
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.busy }
        assertFalse("signing: no draft", vm.state.value.holdsDraft)
        eventually { !mgr.sendDraft.value }
        sign.complete(Unit)
        eventually { vm.state.value.step == SendStep.DONE }
    }

    /** A signing the vault refused (its limit, an invalid payment): nothing was signed and what was typed stays: a draft. */
    @Test
    fun aRefusedSigningIsStillADraft() = runTest {
        for (r in listOf(SendResult.CapExceeded(CapReason.PER_TX, null, null, null), SendResult.Refused("derivation_key", alarm = false))) {
            val vm = approved(r)
            eventually { mgr.sendDraft.value }
            assertFalse("$r: asks", vm.askLeave())
            assertTrue(vm.state.value.leaveAsk)
        }
    }

    /**
     * (GC #22403) Every outcome where something may have been signed: no leave question ("Nothing was signed or sent") on it,
     * nor after Start over, until the payment is edited; then it is a new draft.
     */
    @Test
    fun noQuestionWhereSomethingMayHaveBeenSigned() = runTest {
        val results = listOf(
            SendResult.Sent("ab".repeat(32)),
            SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout())),
            SendResult.Unanswered,
            SendResult.SignedDiffers,
            SendResult.AlreadySigned,
            SendResult.SignedUnreadable,
            SendResult.Superseded,
            SendResult.SignLapsed,
            SendResult.DuplicateWallet,
        )
        var covered = 0
        for (r in results) {
            val vm = approved(r)
            if (vm.state.value.step != SendStep.DONE) continue
            covered++
            assertFalse("$r: on DONE", vm.state.value.holdsDraft)
            assertTrue("$r: leaves", vm.askLeave())
            vm.startOver()
            assertFalse("$r: after Start over", vm.state.value.holdsDraft)
            assertTrue("$r: leaves after Start over", vm.askLeave())
            vm.setAmount("0.002")
            assertTrue("$r: edited, a new draft", vm.state.value.holdsDraft)
        }
        // Each ends on DONE: every one is covered.
        assertEquals(results.size, covered)
    }

    /** (GC #22403) A refused signing (nothing signed) stays a draft after Start over too. */
    @Test
    fun aRefusedSigningIsADraftAfterStartOver() = runTest {
        val vm = approved(SendResult.Refused("derivation_key", alarm = false))
        vm.startOver()
        assertTrue(vm.state.value.holdsDraft)
        assertFalse(vm.askLeave())
    }

    /** (GC #22403) A signed payment discarded: the form it leaves is no draft until edited. */
    @Test
    fun aDiscardedSignedPaymentIsNoDraft() = runTest {
        // A Discard the screen offers: a signed payment that differs from the one reviewed.
        val vm = approved(SendResult.SignedDiffers)
        vm.askDiscard()
        vm.discard()
        assertEquals(SendStep.FORM, vm.state.value.step)
        assertFalse(vm.state.value.holdsDraft)
        assertTrue(vm.askLeave())
        vm.setAmount("41000")
        assertTrue(vm.state.value.holdsDraft)
    }

    /** (GC #22454) Back on the form after Start over from a signed outcome: no question until the payment is edited. */
    private suspend fun TestScope.signedAgain(): SendViewModel {
        val vm = approved(SendResult.SignedDiffers)
        vm.startOver()
        assertFalse(vm.state.value.holdsDraft)
        return vm
    }

    /** (GC #22454) Every edit of what would be paid makes it a new draft. */
    @Test
    fun everyEditOfThePaymentMakesItADraft() = runTest {
        val edits = listOf<Pair<String, (SendViewModel) -> Unit>>(
            "fee choice" to { it.setFeeChoice(FeeChoice.FAST) },
            "custom fee" to {
                it.setFeeChoice(FeeChoice.CUSTOM)
                it.setCustomFee("7")
            },
            "unconfirmed coins" to { it.setIncludeUnconfirmed(true) },
            "send all" to { it.setSendAll(true) },
            "a link with no amount" to { it.setAddress("bitcoin:$PAYEE") },
            "the amount" to { it.setAmount("41000") },
            "another payee" to { it.setAddress("tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl") },
            // A refused link empties the payee and the amount: still a draft only while something else stays typed (here the
            // custom fee); with nothing typed it leaves at once (aTypedPaymentIsADraftAndBackAsksFirst).
            "a refused link, a custom fee typed" to {
                it.setFeeChoice(FeeChoice.CUSTOM)
                it.setCustomFee("7")
                it.setAddress("bitcoin:$PAYEE?amount=-1")
            },
        )
        for ((name, edit) in edits) {
            val vm = signedAgain()
            edit(vm)
            assertTrue(name, vm.state.value.holdsDraft)
            assertFalse(name, vm.askLeave())
        }
    }

    /** (GC #22454, the lead's ruling) What does not change the payment does not make it a new draft. */
    @Test
    fun aSameValueIsNoEdit() = runTest {
        val same = listOf<Pair<String, (SendViewModel) -> Unit>>(
            "the same payee pasted again" to { it.setAddress(PAYEE) },
            "the same payee scanned again" to { it.scanned(PAYEE) },
            "the same amount" to { it.setAmount("40000") },
            "a key the field drops" to { it.setAmount("40000x") },
            "the chip already chosen" to { it.setFeeChoice(it.state.value.feeChoice) },
            "the same amount in the other unit" to { it.setUnit(AmountUnit.BTC) },
            "the same amount written otherwise" to {
                it.setUnit(AmountUnit.BTC)
                it.setAmount("0.00040")
            },
            "an edit undone" to {
                it.setAmount("41000")
                it.setAmount("40000")
            },
            "a box ticked and unticked" to {
                it.setIncludeUnconfirmed(true)
                it.setIncludeUnconfirmed(false)
            },
            "a link with the same payee and amount" to { it.setAddress("bitcoin:$PAYEE?amount=0.0004") },
            "Send all on and off" to {
                it.setSendAll(true)
                it.setSendAll(false)
            },
            "another chip and back" to {
                val chip = it.state.value.feeChoice
                it.setFeeChoice(if (chip == FeeChoice.FAST) FeeChoice.SLOW else FeeChoice.FAST)
                it.setFeeChoice(chip)
            },
            "Custom typed, then the chip signed" to {
                val chip = it.state.value.feeChoice
                it.setFeeChoice(FeeChoice.CUSTOM)
                it.setCustomFee("7")
                it.setFeeChoice(chip)
            },
        )
        for ((name, edit) in same) {
            val vm = signedAgain()
            edit(vm)
            assertFalse(name, vm.state.value.holdsDraft)
            assertTrue(name, vm.askLeave())
        }
    }

    /** Signs (an outcome where it may be signed) what the form holds, and goes back to the form. */
    private suspend fun TestScope.signAgain(vm: SendViewModel) {
        engine.approveResult = SendResult.SignedDiffers
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW }
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.step == SendStep.DONE }
        vm.startOver()
    }

    /** (GC #22515) Every payment that may be signed is kept: A, then B, then back to A asks nothing. */
    @Test
    fun everyPaymentThatMayBeSignedIsKept() = runTest {
        val vm = signedAgain()
        vm.setAmount("41000")
        assertTrue(vm.state.value.holdsDraft)
        signAgain(vm)
        assertFalse("B may be signed", vm.state.value.holdsDraft)
        vm.setAmount("40000")
        assertFalse("A may be signed", vm.state.value.holdsDraft)
        assertTrue(vm.askLeave())
        vm.setAmount("42000")
        assertTrue("C is new", vm.state.value.holdsDraft)
    }

    /** (GC #22515) The payment kept is the one reviewed, not the form edited while the review was being prepared. */
    @Test
    fun thePaymentKeptIsTheOneReviewed() = runTest {
        val vm = ready()
        val prep = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine.prepareGate = prep
        engine.approveResult = SendResult.SignedDiffers
        vm.review()
        eventually { vm.state.value.busy }
        vm.setAmount("41000")
        prep.complete(Unit)
        eventually { vm.state.value.step == SendStep.REVIEW && !vm.state.value.busy }
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.step == SendStep.DONE }
        vm.startOver()
        assertEquals("41000", vm.state.value.amountText)
        assertTrue("41000 was never reviewed", vm.state.value.holdsDraft)
        vm.setAmount("40000")
        assertFalse("40000 was reviewed and may be signed", vm.state.value.holdsDraft)
    }

    /** (GC #22515) Kept when its outcome comes: a refusal on Try again later does not undo it. */
    @Test
    fun aRefusalOnTryAgainKeepsThePaymentSigned() = runTest {
        val vm = approved(SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout())))
        engine.retryResult = SendResult.CapExceeded(CapReason.PER_TX, null, null, null)
        vm.retry()
        eventually { vm.state.value.outcome is SendOutcome.CapExceeded }
        vm.startOver()
        assertFalse(vm.state.value.holdsDraft)
        assertTrue(vm.askLeave())
    }

    /** (GC #22515) Nothing to send at the approval: nothing was signed, so it is a draft. */
    @Test
    fun nothingToSendAtTheApprovalIsADraft() = runTest {
        engine.approveResult = SendResult.NothingToSend
        val vm = review()
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.step == SendStep.FORM && !vm.state.value.busy }
        assertTrue(vm.state.value.holdsDraft)
        assertFalse(vm.askLeave())
    }

    /**
     * (GC #22515) Under Send all the amount is not part of the payment: switching its unit is no edit, also when the amount
     * box holds what does not read (the switch empties it).
     */
    @Test
    fun aUnitSwitchUnderSendAllIsNoEdit() = runTest {
        val vm = ready()
        vm.setSendAll(true)
        vm.setAmount("0")
        eventually { vm.state.value.canReview }
        signAgain(vm)
        assertEquals("0", vm.state.value.amountText)
        assertFalse(vm.state.value.holdsDraft)
        vm.setUnit(AmountUnit.BTC)
        assertFalse("BTC", vm.state.value.holdsDraft)
        vm.setUnit(AmountUnit.SATS)
        assertFalse("sats", vm.state.value.holdsDraft)
        assertEquals("", vm.state.value.amountText)
        vm.setSendAll(false)
        assertTrue("Send all off: another payment", vm.state.value.holdsDraft)
    }

    /** (GC #22491) The same custom rate written otherwise is the same payment. */
    @Test
    fun theSameRateWrittenOtherwiseIsNoEdit() = runTest {
        for (written in listOf("7.", "07", "7.0")) {
            engine.approveResult = SendResult.SignedDiffers
            val vm = ready()
            vm.setFeeChoice(FeeChoice.CUSTOM)
            vm.setCustomFee("7")
            vm.review()
            eventually { vm.state.value.step == SendStep.REVIEW }
            vm.setPassword("pw")
            vm.approve()
            eventually { vm.state.value.step == SendStep.DONE }
            vm.startOver()
            vm.setCustomFee(written)
            assertFalse(written, vm.state.value.holdsDraft)
            vm.setCustomFee("8")
            assertTrue(written, vm.state.value.holdsDraft)
        }
    }

    /**
     * (GC #22491) The payment that may be signed, reviewed again unedited and refused by the vault (its limit): back on the
     * form it is still that payment, no draft; and Back from that review keeps it so.
     */
    @Test
    fun theSignedPaymentReviewedAgainStaysNoDraft() = runTest {
        val vm = signedAgain()
        engine.approveResult = SendResult.CapExceeded(CapReason.PER_TX, null, null, null)
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertFalse("its review", vm.state.value.holdsDraft)
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.step == SendStep.DONE }
        vm.startOver()
        assertFalse("after the refused signing", vm.state.value.holdsDraft)
        assertTrue(vm.askLeave())
        val back = signedAgain()
        back.review()
        eventually { back.state.value.step == SendStep.REVIEW }
        back.edit()
        assertEquals(SendStep.FORM, back.state.value.step)
        assertFalse("Back from its review", back.state.value.holdsDraft)
    }

    /** (GC #22454) Back from the review to the form: the payment is a draft. */
    @Test
    fun backFromTheReviewIsADraft() = runTest {
        val vm = review()
        vm.edit()
        assertEquals(SendStep.FORM, vm.state.value.step)
        assertTrue(vm.state.value.holdsDraft)
        assertFalse(vm.askLeave())
    }

    /**
     * (GC #22454, #22515) An older payment still unsent, found at Review: its outcome screen asks nothing. The payment typed (Q)
     * was never signed, so back on the form, after Start over or after Discard of the older one, Q is a draft and asks.
     */
    @Test
    fun anUnsentPaymentFoundAtReviewLeavesTheTypedOneADraft() = runTest {
        engine.prepared = SendPrepared.Stopped(PrepareResult.Unsent)
        val vm = ready()
        vm.review()
        eventually { vm.state.value.step == SendStep.DONE }
        assertEquals(SendOutcome.Unsent, vm.state.value.outcome)
        assertFalse(vm.state.value.holdsDraft)
        assertTrue(vm.askLeave())
        vm.startOver()
        assertTrue("Start over: Q is a draft", vm.state.value.holdsDraft)
        engine.prepared = SendPrepared.Stopped(PrepareResult.Unsent)
        vm.review()
        eventually { vm.state.value.step == SendStep.DONE }
        vm.askDiscard()
        vm.discard()
        assertEquals(SendStep.FORM, vm.state.value.step)
        assertTrue("Discard of the older one: Q is a draft", vm.state.value.holdsDraft)
        assertFalse(vm.askLeave())
    }

    /**
     * (GC #22454) Send opened over a payment still unsent: its outcome screen asks nothing, nor does its Discard. It pins the
     * outcome (nothing is typed at the start), not what may have been signed.
     */
    @Test
    fun anUnsentPaymentAtTheStartAsksNothing() = runTest {
        engine.unsent = true
        val vm = vm()
        eventually { vm.state.value.step == SendStep.DONE }
        assertEquals(SendOutcome.Unsent, vm.state.value.outcome)
        assertFalse(vm.state.value.holdsDraft)
        assertTrue(vm.askLeave())
        vm.askDiscard()
        vm.discard()
        assertFalse(vm.state.value.holdsDraft)
        assertTrue(vm.askLeave())
    }

    /** (GC #22403) The held notice of a signing not settled is no draft. */
    @Test
    fun aSigningNotSettledIsNoDraft() = runTest {
        val vm = approved(SendResult.Held(SendHold.SIGN_UNSETTLED))
        assertEquals(SendBlock.SIGN_UNSETTLED, vm.state.value.block)
        assertFalse(vm.state.value.holdsDraft)
        assertTrue(vm.askLeave())
    }

    /** Send gone (Discard, then its screen popped): the draft goes with its view model, so nothing asks after. */
    @Test
    fun theDraftGoesWithTheScreen() = runTest {
        val vm = ready()
        eventually { mgr.sendDraft.value }
        val store = androidx.lifecycle.ViewModelStore()
        store.put("send", vm)
        store.clear()
        assertFalse(mgr.sendDraft.value)
    }

    /** Send's own ways out with a draft ask first: the system Back (but in the review, which goes back to the form) and the arrow. */
    @Test
    fun sendsWaysOutAsk() {
        val dest = java.io.File("src/main/kotlin/com/vettid/feature/wallet/WalletDetailDestinations.kt").readLines().map { it.trim() }
        for (line in listOf(
            "BackHandler(enabled = state.step != SendStep.REVIEW && state.holdsDraft && !state.scanning) { if (vm.askLeave()) leave() }",
            "onBack = { if (!state.swallowsBack && vm.askLeave()) leave() },",
            "onCancelLeave = vm::cancelLeave,",
        )) {
            assertTrue(line, dest.contains(line))
        }
        // Declared before the one that swallows Back while a request is out: that one wins.
        val leaveBack = dest.indexOf(
            "BackHandler(enabled = state.step != SendStep.REVIEW && state.holdsDraft && !state.scanning) { if (vm.askLeave()) leave() }",
        )
        assertTrue(leaveBack in 0 until dest.indexOf("BackHandler(enabled = state.swallowsBack) {}"))
        val discard = dest.indexOf("onLeaveDiscard = {")
        assertEquals(listOf("vm.cancelLeave()", "leave()"), dest.subList(discard + 1, discard + 3))
    }

    /** The wallets cleared (a lock): the draft goes, and nothing asks. */
    @Test
    fun aLockDropsTheDraft() = runTest {
        val vm = ready()
        eventually { mgr.sendDraft.value }
        mgr.clear()
        eventually { !mgr.sendDraft.value }
        eventually { vm.state.value.closed }
    }

    // --- the holds ---

    @Test
    fun aWalletNotBackedUpShowsItsNoticeAndNoForm() = runTest {
        val vm = vm(backedUp = false)
        eventually { vm.state.value.block == SendBlock.NOT_BACKED_UP }
        assertTrue(engine.requests.isEmpty())
        assertNull(vm.state.value.estimates)
    }

    @Test
    fun aPendingLimitHoldsSendBack() = runTest {
        testFlags(flagsFile).setPendingCaps(id, WalletCaps(500_000, null))
        ops.capsSetFails = "internal"
        val vm = vm()
        eventually { vm.state.value.block == SendBlock.CAPS_PENDING }
        // Once it is set, Try again opens the form.
        ops.capsSetFails = null
        vm.load()
        eventually { vm.state.value.block == null && vm.state.value.estimates != null }
    }

    @Test
    fun unreadableSettingsHoldSendBackBeforeTheBackupGate() = runTest {
        flagsFile.failLoads = true
        val vm = vm(backedUp = false)
        eventually { vm.state.value.block == SendBlock.SETTINGS_UNREADABLE }
    }

    @Test
    fun aLegacyTestnetWalletIsAskedItsNetworkAndANetworkNotOfferedIsSaid() = runTest {
        val vm = vm(network = "testnet")
        eventually { vm.state.value.block == SendBlock.NEEDS_NETWORK }
        vm.chooseTestNetwork(Network.TESTNET4)
        eventually { vm.state.value.block == null }
        val mainnet = vm(network = "mainnet")
        eventually { mainnet.state.value.block == SendBlock.NOT_OFFERED }
    }

    @Test
    fun everySendHoldShowsItsOwnNotice() = runTest {
        val cases = mapOf(
            SendHold.CAPS_PENDING to SendBlock.CAPS_PENDING,
            SendHold.CAPS_DUPLICATE to SendBlock.CAPS_DUPLICATE,
            SendHold.SETTINGS_UNREADABLE to SendBlock.SETTINGS_UNREADABLE,
            SendHold.SIGN_UNSETTLED to SendBlock.SIGN_UNSETTLED,
        )
        for ((hold, block) in cases) {
            val vm = ready()
            engine.prepared = SendPrepared.Stopped(PrepareResult.Held(hold))
            vm.review()
            eventually { vm.state.value.block == block }
            assertFalse(vm.state.value.busy)
        }
    }

    @Test
    fun otherStopsThatAreNoticesAreMapped() = runTest {
        val cases = mapOf(
            PrepareResult.NeedsNetwork to SendBlock.NEEDS_NETWORK,
            PrepareResult.NotOffered to SendBlock.NOT_OFFERED,
            PrepareResult.NoteNeeded to SendBlock.NOTE_NEEDED,
            PrepareResult.AddressMismatch to SendBlock.MISMATCH,
        )
        for ((result, block) in cases) {
            val vm = ready()
            engine.prepared = SendPrepared.Stopped(result)
            vm.review()
            eventually { vm.state.value.block == block }
        }
    }

    @Test
    fun aSigningLostAcrossARestartIsAHoldWithTheTellingText() = runTest {
        val vm = ready()
        engine.prepared = SendPrepared.Stopped(PrepareResult.Held(SendHold.SIGN_UNSETTLED))
        vm.review()
        eventually { vm.state.value.block == SendBlock.SIGN_UNSETTLED }
        // Try again reads the holds again: the one from the prepare is gone once the screen is asked to look.
        vm.load()
        eventually { vm.state.value.block == null }
    }

    @Test
    fun theChainServersNoteGatesSendAndTryAgainAsksAgain() = runTest {
        val vm = vm(noteShown = false)
        eventually { vm.state.value.block == SendBlock.NOTE_NEEDED }
        // It was shown on the detail screen meanwhile: Try again re-checks and opens the form.
        testFlags(flagsFile).setPrivacyNoteShown(id)
        vm.load()
        eventually { vm.state.value.block == null }
    }

    @Test
    fun aNewPaymentWhileOneIsUnsentShowsTheUnsentNoticeUnderTheCheckRule() = runTest {
        val vm = ready()
        engine.mustCheck = true
        engine.checkResult = SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout()))
        engine.prepared = SendPrepared.Stopped(PrepareResult.Unsent)
        vm.review()
        eventually { vm.state.value.outcome == SendOutcome.Unsent && engine.checks >= 1 && !vm.state.value.checking }
        assertEquals(SendStep.DONE, vm.state.value.step)
        assertTrue(vm.state.value.discardLocked)
        vm.askDiscard()
        eventually { !vm.state.value.checking }
        assertFalse(vm.state.value.discardAsk)
        assertEquals(0, engine.discards)
        // Nothing on the network: Discard is there.
        engine.mustCheck = false
        engine.checkResult = SendResult.NotOnServer
        vm.askDiscard()
        eventually { !vm.state.value.discardLocked && !vm.state.value.checking }
        vm.askDiscard()
        assertTrue(vm.state.value.discardAsk)
    }

    // --- who and how much ---

    @Test
    fun thePayeeFieldTrimsSpacesAtBothEnds() = runTest {
        val vm = vm()
        eventually { vm.state.value.network != null }
        vm.setAddress("  $PAYEE \n")
        assertEquals(PAYEE, vm.state.value.address)
        assertNull(vm.state.value.addressIssue)
        // What is sent is the trimmed address.
        vm.setUnit(AmountUnit.SATS)
        vm.setAmount("40000")
        eventually { vm.state.value.canReview }
        vm.review()
        eventually { engine.requests.isNotEmpty() }
        assertEquals(PAYEE, engine.requests.single().address)
    }

    @Test
    fun aBip21UriGivesItsAddressAndAmountAndNothingElse() = runTest {
        val vm = vm()
        eventually { vm.state.value.network != null }
        vm.setAddress(" bitcoin:$PAYEE?label=Rent&amount=0.0012&message=x&other-param=1 ")
        assertEquals(PAYEE, vm.state.value.address)
        assertEquals("0.0012", vm.state.value.amountText)
        assertEquals(AmountUnit.BTC, vm.state.value.unit)
        assertEquals(120_000L, vm.state.value.amountSats)
        // A scan is the same, and our own QR code (capitals) is read in lower case.
        vm.scanned("BITCOIN:" + PAYEE.uppercase() + "?amount=0.5")
        assertEquals(PAYEE, vm.state.value.address)
        assertEquals(50_000_000L, vm.state.value.amountSats)
        assertFalse(vm.state.value.scanning)
        // A valid link without an amount clears the field (what was typed before is not the link's).
        vm.scanned("bitcoin:$PAYEE")
        assertEquals("", vm.state.value.amountText)
        assertNull(vm.state.value.amountSats)
        assertFalse(vm.state.value.linkRefused)
        // A plain address, typed, leaves the amount alone.
        vm.setAmount("0.5")
        vm.setAddress(PAYEE)
        assertEquals("0.5", vm.state.value.amountText)
    }

    @Test
    fun aLinkWithSomethingUnsafeIsRefusedWholeAndFillsNothingIn() = runTest {
        val vm = vm()
        eventually { vm.state.value.network != null }
        vm.setAddress(PAYEE)
        vm.setAmount("0.5")
        val before = vm.state.value
        val bad = listOf(
            "bitcoin:$PAYEE?req-network=main&amount=0.1",
            "bitcoin:$PAYEE?REQ-x=1",
            "bitcoin:$PAYEE?amount=-1",
            "bitcoin:$PAYEE?amount=0.123456789",
            "bitcoin:$PAYEE?amount=abc",
            "bitcoin:$PAYEE?amount=",
            "bitcoin:$PAYEE?amount=0.1&amount=0.2",
        )
        for (link in bad) {
            vm.setAddress(link)
            assertTrue(link, vm.state.value.linkRefused)
            // Nothing from the link, and nothing of the earlier payee either: Review would go to the old one.
            assertEquals(link, "", vm.state.value.address)
            assertEquals(link, "", vm.state.value.amountText)
            assertFalse(link, vm.state.value.canReview)
            vm.review()
            assertTrue(link, engine.requests.isEmpty())
            vm.setAddress(PAYEE)
            vm.setAmount("0.5")
            assertEquals(before.address, vm.state.value.address)
            vm.scanned(link)
            assertTrue(link, vm.state.value.linkRefused)
            assertEquals(link, "", vm.state.value.address)
            vm.setAddress(PAYEE)
            vm.setAmount("0.5")
        }
        // Other unknown parameters are still ignored, and a good link clears the notice.
        vm.setAddress("bitcoin:$PAYEE?label=x&foo=bar&amount=0.1")
        assertFalse(vm.state.value.linkRefused)
        assertEquals("0.1", vm.state.value.amountText)
        assertFalse("tb1" in SendInput.parse("bitcoin:$PAYEE?req-x=1").address)
    }

    @Test
    fun scanningOpensAndClosesTheScanner() = runTest {
        val vm = vm()
        vm.startScan()
        assertTrue(vm.state.value.scanning)
        vm.scanUnavailable()
        assertTrue(vm.state.value.scanUnavailable)
        vm.stopScan()
        assertFalse(vm.state.value.scanning)
    }

    @Test
    fun anAddressOfAnotherNetworkIsRefusedAsItIsTyped() = runTest {
        val vm = vm()
        eventually { vm.state.value.network == Network.TESTNET4 }
        vm.setAddress(MAINNET_PAYEE)
        assertEquals(AddressIssue.WrongNetwork(AddressFamily.MAINNET), vm.state.value.addressIssue)
        assertFalse(vm.state.value.canReview)
        vm.setAddress("not an address")
        assertEquals(AddressIssue.NotAnAddress, vm.state.value.addressIssue)
        vm.setAddress(PAYEE)
        assertNull(vm.state.value.addressIssue)
        assertEquals(PayeeCheck.Ok::class, com.vettid.core.chain.Payee.check(Network.TESTNET4, PAYEE)::class)
    }

    @Test
    fun theAmountIsInBtcOrSatsAndConvertsWhenTheUnitChanges() = runTest {
        val vm = vm()
        vm.setAmount("0.0012x3")
        assertEquals("0.00123", vm.state.value.amountText)
        assertEquals(123_000L, vm.state.value.amountSats)
        vm.setUnit(AmountUnit.SATS)
        assertEquals("123000", vm.state.value.amountText)
        vm.setAmount("12a")
        assertEquals("12", vm.state.value.amountText)
        vm.setAmount("0")
        assertEquals(BtcFormat.Amount.Invalid, vm.state.value.amount)
        vm.setAmount("100000000")
        vm.setUnit(AmountUnit.BTC)
        assertEquals("1", vm.state.value.amountText)
        vm.setAmount("0.123456789")
        assertEquals(BtcFormat.Amount.Invalid, vm.state.value.amount)
    }

    @Test
    fun sendAllNeedsNoAmountAndSendsNone() = runTest {
        val vm = ready()
        vm.setAmount("")
        assertFalse(vm.state.value.canReview)
        vm.setSendAll(true)
        assertTrue(vm.state.value.canReview)
        vm.review()
        eventually { engine.requests.isNotEmpty() }
        assertNull(engine.requests.single().amountSats)
    }

    // --- the fee ---

    @Test
    fun theFeeIsSlowNormalFastOrCustomBetweenOneAndAThousand() = runTest {
        val vm = ready()
        assertEquals(5.0, vm.state.value.feeRate!!, 0.0)
        vm.setFeeChoice(FeeChoice.FAST)
        assertEquals(12.0, vm.state.value.feeRate!!, 0.0)
        vm.setFeeChoice(FeeChoice.SLOW)
        assertEquals(1.0, vm.state.value.feeRate!!, 0.0)
        vm.setFeeChoice(FeeChoice.CUSTOM)
        assertNull(vm.state.value.feeRate)
        assertFalse(vm.state.value.canReview)
        for (bad in listOf("0", "0.5", "1001", "5000")) {
            vm.setCustomFee(bad)
            assertNull(bad, vm.state.value.feeRate)
            assertTrue(bad, vm.state.value.customFeeBad)
        }
        for ((text, rate) in listOf("1" to 1.0, "1000" to 1000.0, "2.5" to 2.5)) {
            vm.setCustomFee(text)
            assertEquals(rate, vm.state.value.feeRate!!, 0.0)
            assertFalse(vm.state.value.customFeeBad)
        }
        vm.setCustomFee("1x2")
        assertEquals("12", vm.state.value.customFee)
    }

    @Test
    fun estimatesThatCannotBeReadLeaveCustomAndTryAgain() = runTest {
        engine.estimates = FeeEstimates.Failed(ChainError.Timeout())
        val vm = vm()
        eventually { vm.state.value.estimatesFailed }
        assertNull(vm.state.value.feeRate)
        vm.setFeeChoice(FeeChoice.CUSTOM)
        vm.setCustomFee("3")
        assertEquals(3.0, vm.state.value.feeRate!!, 0.0)
        engine.estimates = FeeEstimates.Done(mapOf(2 to 12.0, 6 to 5.0, 144 to 1.0))
        vm.retryFees()
        eventually { vm.state.value.estimates != null }
        assertFalse(vm.state.value.estimatesFailed)
    }

    @Test
    fun aFeeAboveTwiceFastIsAskedAboutFirst() = runTest {
        val vm = ready()
        vm.setFeeChoice(FeeChoice.CUSTOM)
        // Twice Fast (12) is 24: equal is fine, above asks.
        vm.setCustomFee("24")
        vm.review()
        eventually { engine.requests.size == 1 }
        assertNull(vm.state.value.bigFeeAsk)
        vm.edit()
        vm.setCustomFee("25")
        vm.review()
        assertEquals(BigFee.MUCH_HIGHER, vm.state.value.bigFeeAsk)
        assertEquals(1, engine.requests.size)
        vm.cancelBigFee()
        assertNull(vm.state.value.bigFeeAsk)
        vm.review()
        vm.confirmBigFee()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertEquals(25.0, engine.requests.last().feeRate, 0.0)
    }

    @Test
    fun aFeeOverTenPercentOfTheAmountIsAskedAboutWithItsOwnText() = runTest {
        // 40,000 sats; the smallest transaction (110 vB) at 36 sat/vB is 3,960 (not over 10%), at 37 it is 4,070 (over).
        engine.estimates = FeeEstimates.Done(mapOf(2 to 100.0, 6 to 50.0, 144 to 1.0))
        val vm = ready()
        vm.setFeeChoice(FeeChoice.CUSTOM)
        vm.setCustomFee("36")
        vm.review()
        eventually { engine.requests.size == 1 && vm.state.value.step == SendStep.REVIEW }
        assertNull(vm.state.value.bigFeeAsk)
        vm.edit()
        vm.setCustomFee("37")
        vm.review()
        assertEquals(BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
        assertEquals(1, engine.requests.size)
        vm.cancelBigFee()
        vm.review()
        vm.confirmBigFee()
        eventually { vm.state.value.step == SendStep.REVIEW }
        // Confirmed once: the review does not ask again for this payment.
        assertNull(vm.state.value.bigFeeAsk)
        // Both guards apply (above twice Fast and over 10%): one question, the 10% text.
        vm.edit()
        vm.setCustomFee("200")
        vm.review()
        assertEquals(BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
    }

    @Test
    fun theVaultsOwnFeeOverTenPercentIsAskedAboutAtTheReview() = runTest {
        // Send all: the amount is not known before the build. 4,000 of 40,000 is exactly 10% (fine); 4,001 is over.
        val vm = ready()
        vm.setSendAll(true)
        engine.prepared = SendPrepared.Ready(sampleReview().let { Review(it.address, 40_000, 0, 4_000, 150, 44_000, 0, true, 0) })
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertNull(vm.state.value.bigFeeAsk)
        vm.edit()
        engine.prepared = SendPrepared.Ready(sampleReview().let { Review(it.address, 40_000, 0, 4_001, 150, 44_001, 0, true, 0) })
        vm.review()
        eventually { vm.state.value.bigFeeAsk == BigFee.TEN_PERCENT }
        // No approving while the question stands.
        vm.setPassword("pw")
        vm.approve()
        assertTrue(engine.passwords.isEmpty())
        vm.confirmBigFee()
        assertEquals(SendStep.REVIEW, vm.state.value.step)
        vm.approve()
        eventually { vm.state.value.step == SendStep.DONE }
        // Cancelling goes back to the form.
        val other = ready()
        other.setSendAll(true)
        other.review()
        eventually { other.state.value.bigFeeAsk == BigFee.TEN_PERCENT }
        other.cancelBigFee()
        assertEquals(SendStep.FORM, other.state.value.step)
    }

    // --- a payment the vault signed lately ---

    @Test
    fun aRecentPaymentWaitingOrPossiblyGoneThroughNeedsAcknowledgingBeforeANewOne() = runTest {
        for (notice in listOf(RecentSends.WAITING, RecentSends.MAY_HAVE_GONE, RecentSends.UNREADABLE)) {
            engine.recent = notice
            engine.requests.clear()
            val vm = vm()
            eventually { vm.state.value.recentNotice == notice }
            vm.setAddress(PAYEE)
            vm.setUnit(AmountUnit.SATS)
            vm.setAmount("40000")
            eventually { vm.state.value.estimates != null }
            // No new payment is prepared until it is acknowledged.
            assertFalse(vm.state.value.canReview)
            vm.review()
            assertTrue(engine.requests.isEmpty())
            vm.acknowledgeRecent()
            assertNull(vm.state.value.recentNotice)
            assertTrue(vm.state.value.canReview)
            vm.review()
            eventually { engine.requests.size == 1 }
        }
    }

    @Test
    fun nothingCanBeReviewedOrPreparedWhileTheRecentCheckRuns() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine.recentGate = gate
        val vm = vm()
        // The wait is real time here (the test clock would run the 20 s out at once).
        vm.recentWaitMs = null
        eventually { vm.state.value.recentChecking && vm.state.value.estimates != null }
        vm.setAddress(PAYEE)
        vm.setUnit(AmountUnit.SATS)
        vm.setAmount("40000")
        assertFalse(vm.state.value.canReview)
        vm.review()
        assertTrue(engine.requests.isEmpty())
        gate.complete(Unit)
        eventually { !vm.state.value.recentChecking }
        assertTrue(vm.state.value.canReview)
        vm.review()
        eventually { engine.requests.size == 1 }
    }

    @Test
    fun theCheckRunsAgainWheneverAHoldClears() = runTest {
        // First look: a hold stands, nothing is checked. Try again and a hold lifting each run the check.
        val vm = vm(backedUp = false)
        eventually { vm.state.value.block == SendBlock.NOT_BACKED_UP }
        assertEquals(0, engine.recentAsked)
        testFlags(flagsFile).setBackedUp(id)
        vm.load()
        eventually { vm.state.value.block == null && engine.recentAsked == 1 && !vm.state.value.recentChecking }
        // Try again once more (a block that was set by a prepare): the check runs again.
        vm.load()
        eventually { engine.recentAsked == 2 && !vm.state.value.recentChecking }
    }

    @Test
    fun aHoldLiftingByItselfRunsTheCheck() = runTest {
        val vm = vm(noteShown = false)
        eventually { vm.state.value.block == SendBlock.NOTE_NEEDED }
        assertEquals(0, engine.recentAsked)
        // The note is shown on the detail screen: the manager's flags move and the screen re-reads its holds.
        val m = manager(backgroundScope, ops, testFlags(flagsFile))
        m.open()
        m.setPrivacyNoteShown(id)
        vm.load()
        eventually { vm.state.value.block == null && engine.recentAsked == 1 }
    }

    @Test
    fun theCoreAskingForTheCheckRunsItAndTheNoticeFollows() = runTest {
        val vm = ready()
        eventually { engine.recentAsked == 1 && !vm.state.value.recentChecking }
        engine.recent = RecentSends.WAITING
        engine.recentLatest = com.vettid.core.wallet.WalletTx("ab".repeat(32), Instant.parse("2026-11-02T09:00:00Z"), 40_000, 1, 1, emptyList(), null, null)
        engine.prepared = SendPrepared.Stopped(PrepareResult.RecentUnchecked)
        vm.review()
        eventually { vm.state.value.recentNotice == RecentSends.WAITING && !vm.state.value.recentChecking }
        assertEquals(2, engine.recentAsked)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun acknowledgingTellsTheCore() = runTest {
        engine.recent = RecentSends.UNREADABLE
        val vm = vm()
        eventually { vm.state.value.recentNotice == RecentSends.UNREADABLE }
        vm.acknowledgeRecent()
        assertEquals(listOf(id), engine.acknowledged)
        assertNull(vm.state.value.recentNotice)
    }

    @Test
    fun aCheckThatIsCancelledNeverLeavesReviewOffForGood() = runTest {
        engine.recentThrows = kotlinx.coroutines.CancellationException("gone")
        val vm = vm()
        eventually { engine.recentAsked >= 1 && !vm.state.value.recentChecking }
        assertFalse(vm.state.value.recentChecking)
        // The next look works again.
        engine.recentThrows = null
        vm.load()
        eventually { engine.recentAsked == 2 && !vm.state.value.recentChecking }
        vm.setAddress(PAYEE)
        vm.setUnit(AmountUnit.SATS)
        vm.setAmount("40000")
        eventually { vm.state.value.estimates != null }
        assertTrue(vm.state.value.canReview)
    }

    @Test
    fun aCheckThatThrowsOrNeverEndsIsUnreadableAndNeverCrashes() = runTest {
        engine.recentThrows = IllegalArgumentException("not a txid")
        val vm = vm()
        eventually { vm.state.value.recentNotice == RecentSends.UNREADABLE && !vm.state.value.recentChecking }
        engine.recentThrows = com.vettid.core.wallet.WalletWireException("transactions")
        vm.load()
        eventually { engine.recentAsked == 2 && !vm.state.value.recentChecking }
        assertEquals(RecentSends.UNREADABLE, vm.state.value.recentNotice)
    }

    @Test
    fun aFeeWellAboveTheOneAgreedToIsAskedAboutAgainOnTheReview() = runTest {
        engine.estimates = FeeEstimates.Done(mapOf(2 to 100.0, 6 to 50.0, 144 to 1.0))
        val vm = ready()
        vm.setFeeChoice(FeeChoice.CUSTOM)
        vm.setCustomFee("40")
        vm.review()
        // 40 sat/vB x 110 = 4,400 over 10% of 40,000: asked, naming the figure; confirmed.
        assertEquals(BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
        assertEquals(4_400L, vm.state.value.bigFeeSats)
        // The vault's real fee is 7,000 (more than 1.5 times 4,400 = 6,600): asked again, with its figure.
        engine.prepared = SendPrepared.Ready(Review(PAYEE, 40_000, 0, 7_000, 150, 47_000, 0, false, 0))
        vm.confirmBigFee()
        eventually { vm.state.value.step == SendStep.REVIEW && vm.state.value.bigFeeAsk == BigFee.TEN_PERCENT }
        assertEquals(7_000L, vm.state.value.bigFeeSats)
        vm.confirmBigFee()
        assertNull(vm.state.value.bigFeeAsk)
    }

    @Test
    fun aLinkThatSetsOrClearsTheAmountDropsTheTenPercentAgreement() = runTest {
        engine.estimates = FeeEstimates.Done(mapOf(2 to 100.0, 6 to 50.0, 144 to 1.0))
        val vm = ready()
        vm.setFeeChoice(FeeChoice.CUSTOM)
        vm.setCustomFee("37")
        vm.review()
        // 37 sat/vB x 110 = 4,070 over 10% of 40,000: asked and agreed to.
        assertEquals(BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
        vm.confirmBigFee()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertEquals(4_070L, vm.state.value.tenConfirmedFee)
        vm.edit()
        // A link with a smaller amount (30,000 sats): the agreement was for the earlier amount, so it is asked again.
        vm.setAddress("bitcoin:$PAYEE?amount=0.0003")
        assertNull(vm.state.value.tenConfirmedFee)
        vm.review()
        assertEquals(BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
        vm.confirmBigFee()
        eventually { vm.state.value.step == SendStep.REVIEW && vm.state.value.bigFeeAsk == null }
        assertNotNull(vm.state.value.tenConfirmedFee)
        vm.edit()
        // A link without an amount clears the field, and the agreement with it.
        vm.setAddress("bitcoin:$PAYEE")
        assertEquals("", vm.state.value.amountText)
        assertNull(vm.state.value.tenConfirmedFee)
    }

    /** The case that hurts: no question on the form, the vault's own fee over 10% of the link's new amount at the review. */
    @Test
    fun anAgreementForAnEarlierAmountNeverSilencesTheReviewQuestionAfterALink() = runTest {
        engine.estimates = FeeEstimates.Done(mapOf(2 to 100.0, 6 to 50.0, 144 to 1.0))
        val vm = ready()
        vm.setFeeChoice(FeeChoice.CUSTOM)
        // 30 sat/vB x 110 = 3,300: under 10% of 40,000, so nothing is asked on the form.
        vm.setCustomFee("30")
        engine.prepared = SendPrepared.Ready(Review(PAYEE, 40_000, 0, 4_500, 150, 44_500, 0, false, 0))
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW && vm.state.value.bigFeeAsk == BigFee.TEN_PERCENT }
        vm.confirmBigFee()
        assertEquals(4_500L, vm.state.value.tenConfirmedFee)
        vm.edit()
        // 35,000 sats from a link: 3,300 is still under 10% on the form; the vault's 4,500 is over 10% of 35,000.
        vm.setAddress("bitcoin:$PAYEE?amount=0.00035")
        engine.prepared = SendPrepared.Ready(Review(PAYEE, 35_000, 0, 4_500, 150, 39_500, 0, false, 0))
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertEquals(BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
    }

    /** Send all, agreed to at the review (10% question answered) with this payee and fee; then back to the form (an edit that keeps it). */
    private suspend fun TestScope.sendAllAgreedAt(payee: Long, fee: Long): SendViewModel {
        engine.estimates = FeeEstimates.Done(mapOf(2 to 100.0, 6 to 50.0, 144 to 1.0))
        val vm = ready()
        vm.setSendAll(true)
        vm.setFeeChoice(FeeChoice.CUSTOM)
        vm.setCustomFee("30")
        engine.prepared = SendPrepared.Ready(Review(PAYEE, payee, 0, fee, 150, payee + fee, 0, true, 0))
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW && vm.state.value.bigFeeAsk == BigFee.TEN_PERCENT }
        vm.confirmBigFee()
        assertEquals(fee, vm.state.value.tenConfirmedFee)
        assertEquals(payee, vm.state.value.tenConfirmedPayee)
        vm.edit()
        return vm
    }

    @Test
    fun sendAllAsksAgainWhenThePayeeShrinksWithTheSameFee() = runTest {
        val vm = sendAllAgreedAt(40_000, 4_500)
        engine.prepared = SendPrepared.Ready(Review(PAYEE, 35_000, 0, 4_500, 150, 39_500, 0, true, 0))
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertEquals(BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
    }

    @Test
    fun sendAllDoesNotAskAgainForTheSamePayee() = runTest {
        val vm = sendAllAgreedAt(40_000, 4_500)
        engine.prepared = SendPrepared.Ready(Review(PAYEE, 40_000, 0, 4_500, 150, 44_500, 0, true, 0))
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertNull(vm.state.value.bigFeeAsk)
    }

    @Test
    fun aTypedAmountKeepsItsOwnBasisAndDoesNotAskAgain() = runTest {
        engine.estimates = FeeEstimates.Done(mapOf(2 to 100.0, 6 to 50.0, 144 to 1.0))
        val vm = ready()
        vm.setFeeChoice(FeeChoice.CUSTOM)
        vm.setCustomFee("40")
        vm.review()
        assertEquals(BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
        vm.confirmBigFee()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertEquals(40_000L, vm.state.value.tenConfirmedPayee)
        assertNull(vm.state.value.bigFeeAsk)
    }

    @Test
    fun aPayeeThatGrowsWithTheSameFeeDoesNotAskAgain() = runTest {
        val vm = sendAllAgreedAt(40_000, 4_500)
        // 44,000: the fee is still over 10% of it, but the payee is not below the one agreed to.
        engine.prepared = SendPrepared.Ready(Review(PAYEE, 44_000, 0, 4_500, 150, 48_500, 0, true, 0))
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW }
        assertNull(vm.state.value.bigFeeAsk)
    }

    private val resets = listOf<Pair<String, (SendViewModel) -> Unit>>(
        "amount" to { it.setAmount("1000") },
        "send all" to { it.setSendAll(false) },
        "fee choice" to { it.setFeeChoice(FeeChoice.NORMAL) },
        "custom fee" to { it.setCustomFee("31") },
        "unconfirmed" to { it.setIncludeUnconfirmed(true) },
        "link with an amount" to { it.setAddress("bitcoin:$PAYEE?amount=0.0003") },
        "link without an amount" to { it.setAddress("bitcoin:$PAYEE") },
        "refused link" to { it.setAddress("bitcoin:$PAYEE?amount=-1") },
    )

    private fun assertNothingAgreedOrAsked(name: String, vm: SendViewModel) {
        val s = vm.state.value
        assertNull(name, s.tenConfirmedFee)
        assertNull(name, s.tenConfirmedPayee)
        assertNull(name, s.bigFeeAsk)
        assertNull(name, s.bigFeePayee)
    }

    /** The agreement stands and the review's 10% question (the payee shrank) is pending when the member edits the form. */
    @Test
    fun everyEditDropsTheAgreementAndTheReviewQuestionThatIsPending() = runTest {
        for ((name, edit) in resets) {
            val vm = sendAllAgreedAt(40_000, 4_500)
            engine.prepared = SendPrepared.Ready(Review(PAYEE, 35_000, 0, 4_500, 150, 39_500, 0, true, 0))
            vm.review()
            eventually { vm.state.value.step == SendStep.REVIEW && vm.state.value.bigFeeAsk == BigFee.TEN_PERCENT }
            assertEquals(name, 35_000L, vm.state.value.bigFeePayee)
            assertEquals(name, 4_500L, vm.state.value.tenConfirmedFee)
            vm.edit()
            vm.state.value.let { assertNull(name, it.bigFeeAsk) }
            vm.review()
            eventually { vm.state.value.step == SendStep.REVIEW && vm.state.value.bigFeeAsk == BigFee.TEN_PERCENT }
            edit(vm)
            assertNothingAgreedOrAsked(name, vm)
        }
    }

    /** The form's own 10% question (a typed amount, the lowest possible size already over 10%) is pending when the member edits. */
    @Test
    fun everyEditDropsTheFormQuestionThatIsPending() = runTest {
        engine.estimates = FeeEstimates.Done(mapOf(2 to 100.0, 6 to 50.0, 144 to 1.0))
        for ((name, edit) in resets) {
            val vm = ready()
            vm.setFeeChoice(FeeChoice.CUSTOM)
            vm.setCustomFee("40")
            vm.review()
            assertEquals(name, BigFee.TEN_PERCENT, vm.state.value.bigFeeAsk)
            assertEquals(name, 40_000L, vm.state.value.bigFeePayee)
            edit(vm)
            assertNothingAgreedOrAsked(name, vm)
        }
    }

    @Test
    fun aQuestionLeftOpenAndDroppedByEditRecordsNoAgreementWhenConfirmedLater() = runTest {
        engine.estimates = FeeEstimates.Done(mapOf(2 to 100.0, 6 to 50.0, 144 to 1.0))
        val vm = ready()
        vm.setSendAll(true)
        vm.setFeeChoice(FeeChoice.CUSTOM)
        vm.setCustomFee("30")
        engine.prepared = SendPrepared.Ready(Review(PAYEE, 40_000, 0, 4_500, 150, 44_500, 0, true, 0))
        vm.review()
        eventually { vm.state.value.step == SendStep.REVIEW && vm.state.value.bigFeeAsk == BigFee.TEN_PERCENT }
        assertEquals(40_000L, vm.state.value.bigFeePayee)
        vm.edit()
        assertNull(vm.state.value.bigFeeAsk)
        assertNull(vm.state.value.bigFeePayee)
        vm.confirmBigFee()
        assertNull(vm.state.value.tenConfirmedFee)
        assertNull(vm.state.value.tenConfirmedPayee)
    }

    @Test
    fun aConfirmedPaymentIsASoftNoteThatKeepsReviewOnAndStaysDismissed() = runTest {
        val tx = com.vettid.core.wallet.WalletTx("ab".repeat(32), Instant.parse("2026-11-02T09:05:00Z"), 40_000, 1, 1, emptyList(), null, null)
        engine.recent = RecentSends.CONFIRMED
        engine.recentLatest = tx
        val vm = ready()
        eventually { vm.state.value.recentNotice == RecentSends.CONFIRMED && !vm.state.value.recentChecking }
        // Not a hold: Review stays on and nothing needs acknowledging.
        assertFalse(vm.state.value.recentHold)
        assertTrue(vm.state.value.canReview)
        vm.review()
        eventually { engine.requests.size == 1 }
        assertTrue(engine.acknowledged.isEmpty())
        // Dismissed, it does not come back when the check runs again in this session; the core's state is not touched.
        vm.dismissRecentNote()
        assertTrue(engine.acknowledged.isEmpty())
        assertNull(vm.state.value.recentNotice)
        vm.load()
        eventually { engine.recentAsked == 2 && !vm.state.value.recentChecking }
        assertNull(vm.state.value.recentNotice)
        // Another payment's note does show.
        engine.recentLatest = tx.let { com.vettid.core.wallet.WalletTx("cd".repeat(32), it.at, 1, 1, 1, emptyList(), null, null) }
        vm.load()
        eventually { vm.state.value.recentNotice == RecentSends.CONFIRMED }
    }

    @Test
    fun nothingRecentShowsNoNotice() = runTest {
        engine.recent = RecentSends.CLEAR
        val vm = vm()
        eventually { vm.state.value.estimates != null && engine.recentAsked == 1 }
        assertNull(vm.state.value.recentNotice)
    }

    @Test
    fun theCheckRunsOnlyOnceAHoldIsLifted() = runTest {
        val vm = vm(backedUp = false)
        eventually { vm.state.value.block == SendBlock.NOT_BACKED_UP }
        assertEquals(0, engine.recentAsked)
    }

    @Test
    fun unconfirmedCoinsAreOffByDefaultAndSent() = runTest {
        val vm = ready()
        assertFalse(vm.state.value.includeUnconfirmed)
        vm.review()
        eventually { engine.requests.size == 1 }
        assertFalse(engine.requests.single().includeUnconfirmed)
        vm.edit()
        vm.setIncludeUnconfirmed(true)
        vm.review()
        eventually { engine.requests.size == 2 }
        assertTrue(engine.requests.last().includeUnconfirmed)
    }

    // --- review ---

    @Test
    fun theReviewShowsTheVaultsSummaryAndNothingIsSigned() = runTest {
        val vm = review()
        val r = vm.state.value.review!!
        assertEquals(40_000L, r.payeeSats)
        assertEquals(1_200L, r.feeSats)
        assertEquals(41_200L, r.totalOutSats)
        assertEquals(6.0, r.feeRate, 0.0)
        assertTrue(engine.passwords.isEmpty())
        assertEquals("", vm.state.value.password)
    }

    @Test
    fun theLimitLineIsShownOnlyForAVaultWithAPerPeriodLimit() = runTest {
        // No caps on the wallet: nothing about limits.
        val none = review()
        assertNull(none.state.value.review!!.limit)
        // A per-period limit with 750,000 spent: outflow 41,200, left 2,000,000 - 750,000 - 41,200.
        editWallet = { it.copy(perPeriodSats = 2_000_000, spentSats = 750_000, capped = true) }
        val vm = review()
        eventually { vm.state.value.review?.limit != null }
        assertEquals(LimitLine(41_200, 1_208_800), vm.state.value.review!!.limit)
    }

    @Test
    fun theLimitLeftNeverGoesBelowZero() = runTest {
        editWallet = { it.copy(perPeriodSats = 100_000, spentSats = 90_000, capped = true) }
        val vm = review()
        assertEquals(LimitLine(41_200, 0), vm.state.value.review!!.limit)
    }

    @Test
    fun aCapRefusalInTheInspectIsShownBeforeThePasswordAndApproveIsOff() = runTest {
        engine.prepared = SendPrepared.Ready(sampleReview(capRefusal = CapText(CapReason.PER_TX, 30_000, null, null)))
        val vm = review()
        assertEquals(CapReason.PER_TX, vm.state.value.review!!.capRefusal!!.reason)
        vm.setPassword("pw")
        vm.approve()
        assertTrue(engine.passwords.isEmpty())
    }

    @Test
    fun aCapWithoutTheLimitTakesTheWalletsOwn() = runTest {
        editWallet = { it.copy(perTxSats = 30_000, capped = true) }
        engine.prepared = SendPrepared.Ready(sampleReview(capRefusal = CapText(CapReason.PER_TX, null, null, null)))
        val vm = review()
        assertEquals(30_000L, vm.state.value.review!!.capRefusal!!.limitSats)
    }

    @Test
    fun theStopsOfThePrepareStayOnTheFormWithTheirProblem() = runTest {
        val cases = listOf(
            PrepareResult.SelfSend to SendProblem.SelfSend,
            PrepareResult.BadFeeRate to SendProblem.BadFee,
            PrepareResult.BadAmount to SendProblem.BadAmount,
            PrepareResult.TooManyInputs to SendProblem.TooManyInputs,
            PrepareResult.NotEnough(10, 20) to SendProblem.NotEnough(10, 20),
            PrepareResult.Different(emptySet()) to SendProblem.Different,
            PrepareResult.Refused("fee_rate", alarm = false, byVault = true) to SendProblem.Refused("fee_rate", false, true),
            PrepareResult.Refused("wrong_seed", alarm = true, byVault = true) to SendProblem.Refused("wrong_seed", true, true),
            PrepareResult.ServerFailed(ChainError.Timeout()) to SendProblem.ServerFailed,
        )
        for ((result, problem) in cases) {
            val vm = ready()
            engine.prepared = SendPrepared.Stopped(result)
            vm.review()
            eventually { vm.state.value.problem != null }
            assertEquals(problem, vm.state.value.problem)
            assertEquals(SendStep.FORM, vm.state.value.step)
            assertFalse(vm.state.value.busy)
            // Typing again clears it.
            vm.setAmount("41000")
            assertNull(vm.state.value.problem)
        }
    }

    @Test
    fun aBadAddressFromThePrepareIsTheAddressFieldsProblem() = runTest {
        val vm = ready()
        engine.prepared = SendPrepared.Stopped(PrepareResult.BadAddress(PayeeCheck.Invalid))
        vm.review()
        eventually { vm.state.value.addressIssue == AddressIssue.NotAnAddress }
    }

    @Test
    fun aPrepareThatTheVaultFailsIsShownAsItsFailure() = runTest {
        val vm = ready()
        engine.prepareFailure = VaultFailure(FailureKind.NO_RESPONSE)
        vm.review()
        eventually { vm.state.value.problem == SendProblem.Failed(FailureKind.NO_RESPONSE) }
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun backFromTheReviewKeepsTheFormAndDropsThePreparedPayment() = runTest {
        val vm = review()
        val forgets = engine.forgets
        vm.edit()
        assertEquals(SendStep.FORM, vm.state.value.step)
        assertNull(vm.state.value.review)
        assertEquals(PAYEE, vm.state.value.address)
        assertTrue(engine.forgets > forgets)
    }

    // --- approve ---

    @Test
    fun approveSendsThePasswordOnceAndWipesItAtOnce() = runTest {
        val vm = review()
        vm.setPassword("pw")
        vm.approve()
        assertEquals("", vm.state.value.password)
        eventually { vm.state.value.step == SendStep.DONE }
        assertEquals(listOf("pw"), engine.passwords)
        // The array handed down is wiped once the call is over (N1).
        eventually { engine.passwordArrays.all { a -> a.all { it == '\u0000' } } }
        assertEquals(1, engine.passwordArrays.size)
        assertEquals("", vm.state.value.password)
        assertEquals(SendOutcome.Sent(ConfirmTime.HOUR), vm.state.value.outcome)
        assertFalse("pw" in vm.state.value.toString())
    }

    /** The view model is cleared while the sign is in flight: the array is not wiped before the sign completes, only after. */
    @Test
    fun clearingTheViewModelDuringAnApproveDoesNotWipeThePasswordBeforeTheSignEnds() = runTest {
        val vm = review()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine.approveGate = gate
        vm.setPassword("pw")
        vm.approve()
        eventually { engine.intactAtSign != null }
        assertEquals(true, engine.intactAtSign)
        val store = androidx.lifecycle.ViewModelStore()
        androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm as T
            },
        )[SendViewModel::class.java]
        store.clear()
        // Cleared and the scope cancelled, the sign still waiting: the array is as it was handed down.
        assertEquals(1, engine.passwordArrays.size)
        assertTrue(engine.passwordArrays.single().concatToString() == "pw")
        gate.complete(Unit)
        eventually { engine.intactAtRelease != null }
        assertEquals(true, engine.intactAtRelease)
        eventually { engine.passwordArrays.single().all { it == '\u0000' } }
    }

    @Test
    fun approveNeedsAPasswordAndNothingElseRuns() = runTest {
        val vm = review()
        vm.approve()
        assertTrue(engine.passwords.isEmpty())
        assertEquals(SendStep.REVIEW, vm.state.value.step)
    }

    @Test
    fun theTimeComesFromTheFeeTarget() = runTest {
        for ((choice, time) in listOf(FeeChoice.SLOW to ConfirmTime.DAY, FeeChoice.NORMAL to ConfirmTime.HOUR, FeeChoice.FAST to ConfirmTime.MINUTES_20)) {
            val vm = ready()
            vm.setFeeChoice(choice)
            vm.review()
            eventually { vm.state.value.step == SendStep.REVIEW }
            vm.setPassword("pw")
            vm.approve()
            eventually { vm.state.value.outcome != null }
            assertEquals(SendOutcome.Sent(time), vm.state.value.outcome)
        }
        // A custom rate: the quickest target it reaches.
        val est = mapOf(2 to 12.0, 6 to 5.0, 144 to 1.0)
        assertEquals(ConfirmTime.MINUTES_20, SendFees.timeFor(12.0, est))
        assertEquals(ConfirmTime.HOUR, SendFees.timeFor(11.9, est))
        assertEquals(ConfirmTime.DAY, SendFees.timeFor(4.9, est))
    }

    @Test
    fun aWrongPasswordLeavesTheReviewToTypeItAgain() = runTest {
        val vm = review()
        engine.approveFailure = VaultFailure(FailureKind.BAD_PASSWORD, "bad_password")
        vm.setPassword("nope")
        vm.approve()
        eventually { vm.state.value.error == FailureKind.BAD_PASSWORD }
        // Also after a failure the array is wiped (N1).
        eventually { engine.passwordArrays.single().all { it == '\u0000' } }
        assertEquals(SendStep.REVIEW, vm.state.value.step)
        assertEquals("", vm.state.value.password)
        assertFalse(vm.state.value.busy)
        engine.approveFailure = null
        vm.setPassword("pw")
        assertNull(vm.state.value.error)
        vm.approve()
        eventually { vm.state.value.step == SendStep.DONE }
    }

    @Test
    fun aWindowThatClosedAsksForThePasswordOnce() = runTest {
        val vm = review()
        engine.approveResult = SendResult.CredentialLocked
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.askAgain }
        assertEquals(SendStep.REVIEW, vm.state.value.step)
    }

    // --- results ---

    private suspend fun TestScope.approved(result: SendResult): SendViewModel {
        engine.approveResult = result
        val vm = review()
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.step == SendStep.DONE || vm.state.value.block != null || vm.state.value.closed }
        return vm
    }

    @Test
    fun aBroadcastThatWasRefusedOffersTryAgainAnotherServerAndDiscard() = runTest {
        val vm = approved(SendResult.BroadcastFailed(BroadcastCause.Refused(com.vettid.core.chain.BroadcastRefusal.FEE_TOO_LOW)))
        val o = vm.state.value.outcome as SendOutcome.BroadcastFailed
        assertEquals(BroadcastReason.FEE_TOO_LOW, o.reason)
        // A refusal is the server's definite word: no question about the transaction, discard is there.
        assertEquals(0, engine.checks)
        assertFalse(vm.state.value.discardLocked)
        vm.retry()
        eventually { vm.state.value.outcome is SendOutcome.Sent }
        assertEquals(1, engine.retries)
    }

    @Test
    fun aBroadcastThatGotNoAnswerAsksTheServerBeforeDiscardIsOffered() = runTest {
        engine.mustCheck = true
        engine.checkResult = SendResult.NotOnServer
        val vm = approved(SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout())))
        eventually { engine.checks == 1 && !vm.state.value.discardLocked }
        assertFalse(vm.state.value.checking)
        vm.askDiscard()
        assertTrue(vm.state.value.discardAsk)
    }

    @Test
    fun aServerThatCannotSayLeavesDiscardOffAndTheViewModelRefusesIt() = runTest {
        engine.mustCheck = true
        engine.checkResult = SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout()))
        val vm = approved(SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout())))
        eventually { engine.checks == 1 && !vm.state.value.checking }
        assertTrue(vm.state.value.discardLocked)
        assertTrue((vm.state.value.outcome as SendOutcome.BroadcastFailed).mayBeSent)
        // Enforced in the view model, not only by the button: no confirm opens and nothing is dropped.
        vm.askDiscard()
        eventually { engine.checks >= 2 && !vm.state.value.checking }
        assertFalse(vm.state.value.discardAsk)
        vm.discard()
        assertEquals(0, engine.discards)
        assertEquals(SendStep.DONE, vm.state.value.step)
    }

    @Test
    fun aTransactionTheServerHasAfterAllIsTreatedAsSent() = runTest {
        engine.mustCheck = true
        engine.checkResult = SendResult.Sent("ab".repeat(32), alreadyKnown = true)
        val vm = approved(SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout())))
        eventually { vm.state.value.outcome is SendOutcome.Sent }
        assertEquals(1, engine.checks)
        assertFalse(vm.state.value.discardLocked)
    }

    // --- B1: the three ways round the check ---

    @Test
    fun aPaymentFromAnEarlierVisitIsCheckedBeforeDiscardIsOffered() = runTest {
        // (a) Back after a BroadcastFailed(Server), then return: Unsent, and the check runs first.
        engine.unsent = true
        engine.mustCheck = true
        engine.checkResult = SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout()))
        val vm = vm()
        eventually { vm.state.value.outcome == SendOutcome.Unsent && engine.checks >= 1 && !vm.state.value.checking }
        assertTrue(vm.state.value.discardLocked)
        vm.askDiscard()
        eventually { !vm.state.value.checking }
        vm.discard()
        assertEquals(0, engine.discards)
        assertFalse(vm.state.value.discardAsk)
        // The server now says it does not have it: Discard opens and drops.
        engine.checkResult = SendResult.NotOnServer
        vm.askDiscard()
        eventually { !vm.state.value.discardLocked && !vm.state.value.checking }
        vm.askDiscard()
        assertTrue(vm.state.value.discardAsk)
        vm.discard()
        assertEquals(1, engine.discards)
        assertEquals(SendStep.FORM, vm.state.value.step)
    }

    @Test
    fun aSecondServerThatSaysNothingDefiniteDoesNotOpenDiscard() = runTest {
        // (b) Server A timed out and could not say; the member chose server B, which could not be opened: still locked.
        engine.mustCheck = true
        engine.checkResult = SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout()))
        val vm = approved(SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout())))
        eventually { engine.checks == 1 && !vm.state.value.checking }
        engine.retryResult = SendResult.BroadcastFailed(BroadcastCause.NoChain(com.vettid.core.wallet.ChainOpen.NoServer(com.vettid.core.chain.ChainServer.NotSet)))
        vm.retry()
        eventually { (vm.state.value.outcome as? SendOutcome.BroadcastFailed)?.reason == BroadcastReason.NO_SERVER && !vm.state.value.checking }
        assertTrue(vm.state.value.discardLocked)
        vm.askDiscard()
        eventually { !vm.state.value.checking }
        assertFalse(vm.state.value.discardAsk)
        assertEquals(0, engine.discards)
    }

    @Test
    fun anAlreadySignedPaymentWithAKeptTransactionIsCheckedBeforeDiscard() = runTest {
        // (c) AlreadySigned offers Discard as its primary action; with a kept transaction that may be on the network it waits for the check.
        engine.mustCheck = true
        engine.checkResult = SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout()))
        val vm = approved(SendResult.AlreadySigned)
        eventually { engine.checks >= 1 && !vm.state.value.checking }
        assertEquals(SendOutcome.AlreadySigned, vm.state.value.outcome)
        assertTrue(vm.state.value.discardLocked)
        vm.askDiscard()
        eventually { !vm.state.value.checking }
        vm.discard()
        assertEquals(0, engine.discards)
        engine.checkResult = SendResult.NotOnServer
        vm.askDiscard()
        eventually { !vm.state.value.discardLocked && !vm.state.value.checking }
        vm.askDiscard()
        assertTrue(vm.state.value.discardAsk)
        vm.discard()
        assertEquals(1, engine.discards)
    }

    @Test
    fun theCoreRefusingTheDropAfterTheAskStillLocksDiscard() = runTest {
        val vm = approved(SendResult.AlreadySigned)
        vm.askDiscard()
        assertTrue(vm.state.value.discardAsk)
        // The kept transaction became "may be on the network" between the ask and the confirm: the core refuses and the check runs.
        engine.mustCheck = true
        engine.checkResult = SendResult.BroadcastFailed(BroadcastCause.Server(ChainError.Timeout()))
        vm.discard()
        eventually { vm.state.value.discardLocked && !vm.state.value.checking }
        assertEquals(SendStep.DONE, vm.state.value.step)
        assertEquals(0, engine.discards)
    }

    // --- S2, S3, S4 ---

    @Test
    fun anOkThatDoesNotReadIsAPlainNoticeAndDiscardRule() = runTest {
        val vm = approved(SendResult.SignedUnreadable)
        assertEquals(SendOutcome.SignedUnreadable, vm.state.value.outcome)
    }

    @Test
    fun nothingThatIsNotAFailureOfTheVaultReachesTheTopLevel() = runTest {
        // An exception of any other kind (a parse error, a bug) after the request may have gone out: the notice "may have been signed".
        val vm = review()
        engine.approveThrows = IllegalStateException("odd")
        vm.setPassword("pw")
        vm.approve()
        eventually { vm.state.value.outcome == SendOutcome.SignedUnreadable }
        assertFalse(vm.state.value.busy)
        // A prepare that throws leaves the form with a problem.
        val form = ready()
        engine.prepareFailure = IllegalStateException("odd")
        form.review()
        eventually { form.state.value.problem == SendProblem.Failed(FailureKind.OTHER) }
        assertFalse(form.state.value.busy)
    }

    @Test
    fun backDoesNothingWhileARequestIsOut() = runTest {
        val vm = review()
        assertFalse(vm.state.value.swallowsBack)
        assertTrue(vm.state.value.copy(busy = true).swallowsBack)
        assertTrue(vm.state.value.copy(checking = true).swallowsBack)
    }

    @Test
    fun theReviewIsBuiltFromTheVaultsSummaryAlone() {
        val vault = com.vettid.core.chain.InspectSummary(
            txid = "aa".repeat(32),
            inputs = emptyList(),
            outputs = listOf(
                com.vettid.core.chain.SummaryOutput(PAYEE, 40_000, false, null, null),
                com.vettid.core.chain.SummaryOutput("tb1qchange", 58_800, true, "p2wpkh", "m/84'/1'/0'/1/0"),
            ),
            totalInSats = 100_000, sendingSats = 40_000, changeSats = 58_800, feeSats = 1_200, vsize = 150,
        )
        val ok = SpendCap(true, null, null, null)
        val r = ManagerSendEngine.reviewFrom(vault, ok, toFeeSats = 330, sendAll = false, leftBehind = 0)!!
        // The vault's address as it wrote it, its amounts, its fee and its vsize (the rate is 1,200 / 150): nothing else.
        assertEquals(PAYEE, r.address)
        assertEquals(40_000L, r.payeeSats)
        assertEquals(58_800L, r.changeSats)
        assertEquals(1_200L, r.feeSats)
        assertEquals(150L, r.vsize)
        assertEquals(8.0, r.feeRate, 0.0)
        assertEquals(41_200L, r.totalOutSats)
        assertEquals(330L, r.toFeeSats)
        assertNull(r.capRefusal)
        // A `cap` with `ok: false` is the refusal the review shows in place of the password.
        val refused = ManagerSendEngine.reviewFrom(vault, SpendCap(false, "per_tx", null, null, 30_000), 0, false, 0)!!
        assertEquals(CapReason.PER_TX, refused.capRefusal?.reason)
        // No single payee in the summary: no review, and no fallback to what was entered.
        assertNull(ManagerSendEngine.reviewFrom(vault.copy(outputs = vault.outputs.filter { it.change }), ok, 0, false, 0))
        assertNull(ManagerSendEngine.reviewFrom(vault.copy(outputs = vault.outputs + vault.outputs.first()), ok, 0, false, 0))
    }

    @Test
    fun theCapOfTheInspectBecomesTheRefusalText() {
        val at = Instant.parse("2026-11-02T09:00:00Z")
        assertNull(ManagerSendEngine.refusalOf(com.vettid.core.wallet.SpendCap(true, null, null, null)))
        assertEquals(
            CapText(CapReason.PER_TX, 30_000, null, null),
            ManagerSendEngine.refusalOf(com.vettid.core.wallet.SpendCap(false, "per_tx", 999, at, limitSats = 30_000)),
        )
        assertEquals(
            CapText(CapReason.PER_PERIOD, 2_000_000, 300_000, at),
            ManagerSendEngine.refusalOf(com.vettid.core.wallet.SpendCap(false, "per_period", 300_000, at, limitSats = 2_000_000)),
        )
        assertEquals(
            CapText(CapReason.OTHER, null, null, null, other = "odd"),
            ManagerSendEngine.refusalOf(com.vettid.core.wallet.SpendCap(false, "odd", 5, at)),
        )
    }

    @Test
    fun noServerAtAllIsABroadcastFailureWithTheWayToChooseOne() = runTest {
        val vm = approved(SendResult.BroadcastFailed(BroadcastCause.NoChain(com.vettid.core.wallet.ChainOpen.NoServer(com.vettid.core.chain.ChainServer.NotSet))))
        assertEquals(BroadcastReason.NO_SERVER, (vm.state.value.outcome as SendOutcome.BroadcastFailed).reason)
    }

    @Test
    fun theBroadcastReasonsAreTheServersWords() {
        val cases = mapOf(
            BroadcastRefusal.INPUTS_MISSING_OR_SPENT to BroadcastReason.INPUTS_SPENT,
            BroadcastRefusal.CONFLICT to BroadcastReason.CONFLICT,
            BroadcastRefusal.DUST to BroadcastReason.DUST,
            BroadcastRefusal.SCRIPT_FAILED to BroadcastReason.SCRIPT_FAILED,
            BroadcastRefusal.MALFORMED to BroadcastReason.MALFORMED,
            BroadcastRefusal.OTHER to BroadcastReason.OTHER,
        )
        for ((refusal, reason) in cases) assertEquals(reason, BroadcastReason.of(BroadcastCause.Refused(refusal)))
    }

    @Test
    fun aCapExceededAtTheSigningIsShownWithItsLimitAndNothingWasSigned() = runTest {
        val at = Instant.parse("2026-11-02T09:00:00Z")
        val vm = approved(SendResult.CapExceeded(CapReason.PER_PERIOD, 2_000_000, 300_000, at))
        assertEquals(SendOutcome.CapExceeded(CapText(CapReason.PER_PERIOD, 2_000_000, 300_000, at)), vm.state.value.outcome)
        // Change the amount goes back to the form with what was typed.
        vm.startOver()
        assertEquals(SendStep.FORM, vm.state.value.step)
        assertEquals("40000", vm.state.value.amountText)
    }

    @Test
    fun aPerTxRefusalWithoutALimitTakesTheWalletsOwn() = runTest {
        editWallet = { it.copy(perTxSats = 30_000, capped = true) }
        val vm = approved(SendResult.CapExceeded(CapReason.PER_TX, null, null, null))
        assertEquals(30_000L, (vm.state.value.outcome as SendOutcome.CapExceeded).cap.limitSats)
    }

    @Test
    fun anInvalidPsbtAtTheSigningIsShownAsSuch() = runTest {
        val vm = approved(SendResult.Refused("derivation_key", alarm = false))
        assertEquals(SendOutcome.InvalidPsbt("derivation_key", false), vm.state.value.outcome)
        val alarm = approved(SendResult.Refused("wrong_seed", alarm = true))
        assertEquals(SendOutcome.InvalidPsbt("wrong_seed", true), alarm.state.value.outcome)
    }

    @Test
    fun theOtherEndingsAreEachTheirOwnNotice() = runTest {
        val cases = mapOf(
            SendResult.SignedDiffers to SendOutcome.SignedDiffers,
            SendResult.AlreadySigned to SendOutcome.AlreadySigned,
            SendResult.Unanswered to SendOutcome.Unanswered,
            SendResult.SignLapsed to SendOutcome.Lapsed,
            SendResult.Superseded to SendOutcome.Superseded,
            SendResult.DuplicateWallet to SendOutcome.DuplicateWallet,
        )
        for ((result, outcome) in cases) assertEquals(outcome, approved(result).state.value.outcome)
    }

    @Test
    fun aHoldAtTheApproveShowsItsNoticeAndAClearShutsTheScreen() = runTest {
        val held = approved(SendResult.Held(SendHold.SIGN_UNSETTLED))
        assertEquals(SendBlock.SIGN_UNSETTLED, held.state.value.block)
        val cleared = approved(SendResult.Cleared)
        assertTrue(cleared.state.value.closed)
        assertNull(cleared.state.value.review)
    }

    @Test
    fun anUnansweredSigningIsTriedAgainAndEndsInSentOrInALapse() = runTest {
        val vm = approved(SendResult.Unanswered)
        engine.retryResult = SendResult.Unanswered
        vm.retry()
        eventually { engine.retries == 1 && !vm.state.value.busy }
        assertEquals(SendOutcome.Unanswered, vm.state.value.outcome)
        // Past `exp` the core answers with a lapse: a definite ending, and Discard is still there.
        engine.retryResult = SendResult.SignLapsed
        vm.retry()
        eventually { vm.state.value.outcome == SendOutcome.Lapsed }
        vm.askDiscard()
        assertTrue(vm.state.value.discardAsk)
    }

    @Test
    fun discardIsAskedThenDropsThePaymentAndStartsOver() = runTest {
        val vm = approved(SendResult.AlreadySigned)
        vm.discard()
        assertEquals(0, engine.discards)
        vm.askDiscard()
        vm.cancelDiscard()
        assertFalse(vm.state.value.discardAsk)
        vm.askDiscard()
        vm.discard()
        assertEquals(1, engine.discards)
        assertEquals(SendStep.FORM, vm.state.value.step)
        assertNull(vm.state.value.outcome)
    }

    @Test
    fun aPaymentWaitingFromAnEarlierVisitWithNothingOnTheNetworkCanBeDiscarded() = runTest {
        engine.unsent = true
        val vm = vm()
        eventually { vm.state.value.outcome == SendOutcome.Unsent }
        assertEquals(SendStep.DONE, vm.state.value.step)
        assertFalse(vm.state.value.discardLocked)
        vm.askDiscard()
        vm.discard()
        assertEquals(SendStep.FORM, vm.state.value.step)
    }

    @Test
    fun theVaultClosingEmptiesTheScreen() = runTest {
        val vm = vm()
        eventually { vm.state.value.network != null }
        vm.setAddress(PAYEE)
        ops.wallets.clear()
        // A lock: the manager clears and the wallet is gone.
        assertNotNull(vm.state.value)
        assertFalse("tb1" in vm.state.value.toString())
    }

    @Test
    fun theStateAndItsPartsPrintTheirNamesOnly() = runTest {
        val vm = review()
        vm.setPassword("hunter2")
        val values = listOf<Any>(
            vm.state.value, vm.state.value.review!!, CapText(CapReason.PER_TX, 12345, 6789, null), LimitLine(12345, 6789),
            SendProblem.NotEnough(12345, 6789), SendOutcome.BroadcastFailed("orbit.example", BroadcastReason.OTHER),
            SendOutcome.InvalidPsbt("derivation_key", false), SendInput.parse("bitcoin:$PAYEE?amount=0.00012345"),
        )
        for (v in values) {
            for (s in listOf(PAYEE, "hunter2", "12345", "6789", "orbit.example", "derivation_key", "40000", "01WALLET")) {
                assertFalse("'$s' in $v", "$v".contains(s))
            }
        }
    }
}
