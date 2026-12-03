package com.vettid.feature.items

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.data.items.ClaimResult
import com.vettid.core.data.items.ItemsRepository
import com.vettid.core.data.items.SnackBundle
import com.vettid.core.data.items.SnackClaim
import com.vettid.core.data.items.SnackClaims
import com.vettid.core.data.items.SnackLinkInbox
import com.vettid.core.data.items.SnackLinks
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import javax.inject.Inject

/** Scan to add items (GC #22684). The claim comes from the scanner or from [SnackLinkInbox], never as an argument. */
@Serializable
data object SnackImportRoute

/** An item as the preview shows it: never a value. */
data class SnackPreviewItem(val name: String, val tags: List<String>, val labels: List<String>)

/** Why a claim ended without items. */
enum class SnackProblem { SPENT, NETWORK, REFUSED }

sealed interface SnackStep {
    /** The scanner; [notAllowed] after a code that is not snacks.vettid.org's (nothing was fetched for it). */
    data class Scanning(val notAllowed: Boolean = false) : SnackStep

    /** "Add items from snacks.vettid.org?": nothing is fetched before Get items. */
    data object Confirm : SnackStep

    data object Fetching : SnackStep

    /**
     * "Add these items?": nothing is added before Add to vault. After a create failed, [items] are the ones not added
     * yet, [added] how many already are, [failure] why it stopped; Add to vault tries the rest again (the code is spent:
     * nothing else could bring them back).
     */
    data class Preview(val items: List<SnackPreviewItem>, val failure: FailureKind? = null, val added: Int = 0) : SnackStep

    data object Adding : SnackStep

    /**
     * [added] items were created. [incomplete]: the values went before every item was added (a cover, the screen hidden,
     * a failure then); [failure] is why, when one is known. The screen then says the rest weren't added.
     */
    data class Done(val added: Int, val failure: FailureKind? = null, val incomplete: Boolean = false) : SnackStep

    data class Failed(val problem: SnackProblem) : SnackStep
}

/** True while the screen holds a decision or work the member started: the daily owner check waits (with its limit). */
val SnackStep.holdsInput: Boolean get() = this !is SnackStep.Scanning && this !is SnackStep.Done && this !is SnackStep.Failed

/** A claim or a create is under way: Back waits for it (leaving would end it midway, the code spent). */
val SnackStep.busy: Boolean get() = this == SnackStep.Fetching || this == SnackStep.Adding

/** A new code may start the flow over: at the scanner, or once a claim has ended. */
private val SnackStep.idle: Boolean get() = this is SnackStep.Scanning || this is SnackStep.Done || this is SnackStep.Failed

/**
 * The flow: a code (scanned or opened) is checked against [SnackLinks] with nothing sent; Get items claims it (which
 * spends it); the bundle is shown without its values; Add to vault creates each item through [ItemsRepository.create].
 * The values are wiped after the creates, on Don't add, when the daily check covers and when the screen goes (a claim
 * answered after that is wiped as it arrives).
 */
@HiltViewModel
class SnackImportViewModel @Inject constructor(
    private val items: ItemsRepository,
    private val claims: SnackClaims,
    private val inbox: SnackLinkInbox,
) : ViewModel() {
    private val state = MutableStateFlow<SnackStep>(SnackStep.Scanning())
    val step: StateFlow<SnackStep> = state.asStateFlow()

    private var claim: SnackClaim? = null
    private var bundle: SnackBundle? = null

    /** How many of [bundle]'s items are created: a retry goes on from there. */
    private var created = 0

    /** The last create's failure: after a lost answer a retry first looks for an item it may have made. */
    private var lastFailure: FailureKind? = null

    /**
     * The vault's item ids, read fresh before the first create: only an item added since can be one this flow made.
     * Null until read; empty-and-unknown ([snapped] false) when that read failed, and then no item is ever skipped.
     */
    private var before: Set<String>? = null
    private var snapped = false

    /** The check covered while the claim was on its way: its answer is wiped as it arrives. */
    private var coveredWhileFetching = false

    /** The screen is not shown (another was pushed over it): values that would sit out of the cover's reach are wiped. */
    private var hidden = false

    init {
        viewModelScope.launch {
            inbox.link.filterNotNull().collect { takeLink() }
        }
    }

    /**
     * A waiting link: taken whatever the step while the screen is shown, so none is left waiting: at the scanner, or
     * after a claim has ended, it starts the flow (again); while a claim is under way (Confirm to Adding) it is dropped.
     * While the screen is hidden it stays in the inbox: the shell brings the screen back and it is taken then.
     */
    private fun takeLink() {
        if (hidden) return
        inbox.take()?.let { t -> if (state.value.idle) restart(t) }
    }

    private fun restart(t: SnackLinkInbox.Taken) {
        claim = null
        state.value = SnackStep.Scanning()
        // A link that waited past its claim's life: said, and nothing is sent for it.
        if (t.expired) state.value = SnackStep.Failed(SnackProblem.SPENT) else scanned(t.raw)
    }

    /** A code from the scanner or a link. Refused codes keep the scanner up with the error line. */
    fun scanned(raw: String) {
        if (state.value !is SnackStep.Scanning) return
        val c = SnackLinks.parse(raw)
        if (c == null) {
            state.value = SnackStep.Scanning(notAllowed = true)
            return
        }
        claim = c
        state.value = SnackStep.Confirm
    }

    /** Get items: the only place a request is made. */
    fun getItems() {
        val c = claim ?: return
        if (state.value != SnackStep.Confirm) return
        claim = null
        coveredWhileFetching = false
        state.value = SnackStep.Fetching
        viewModelScope.launch {
            // The answer is always taken, so a bundle that arrives after the screen went (or the check covered) is wiped.
            val r = withContext(NonCancellable) { claims.claim(c) }
            if (r is ClaimResult.Got && (!isActive || outOfReach())) {
                r.bundle.wipe()
                if (isActive) state.value = SnackStep.Failed(SnackProblem.SPENT)
                return@launch
            }
            state.value = when (r) {
                is ClaimResult.Got -> {
                    bundle = r.bundle
                    created = 0
                    lastFailure = null
                    before = null
                    snapped = false
                    preview(r.bundle, null)
                }
                ClaimResult.Spent -> SnackStep.Failed(SnackProblem.SPENT)
                ClaimResult.Network -> SnackStep.Failed(SnackProblem.NETWORK)
                ClaimResult.Refused -> SnackStep.Failed(SnackProblem.REFUSED)
            }
        }
    }

    private fun preview(b: SnackBundle, failure: FailureKind?) = SnackStep.Preview(
        b.items.drop(created).map { i -> SnackPreviewItem(i.name, i.tags, i.fields.map { it.label }) },
        failure,
        created,
    )

    /**
     * Add to vault: each item not created yet, in turn. A failure stops there and shows the rest again with why, values
     * kept, so Add to vault can try them again; a retry first reads the vault's list and skips an item already there by
     * its name (a create whose answer was lost). Once all are created the values are wiped.
     */
    fun add() {
        val b = bundle ?: return
        if (state.value !is SnackStep.Preview) return
        state.value = SnackStep.Adding
        viewModelScope.launch {
            val drafts = b.drafts()
            if (drafts == null) {
                state.value = ended(null)
                return@launch
            }
            try {
                // The creates are short: once started they finish (or fail) even if the screen goes meanwhile.
                withContext(NonCancellable) {
                    if (before == null) snapshot()
                    if (lastFailure == FailureKind.NO_RESPONSE) skipMade(drafts.map { it.name })
                    while (created < drafts.size) {
                        items.create(drafts[created])
                        created++
                    }
                }
            } catch (e: VaultFailure) {
                lastFailure = e.kind
                // Wiped meanwhile (the check covered), or the screen hidden (out of the cover's reach): the values go,
                // what was added is said, the rest went with them.
                if (bundle === b && !hidden) {
                    state.value = preview(b, e.kind)
                } else {
                    drop()
                    state.value = ended(e.kind)
                }
                return@launch
            } catch (e: kotlinx.coroutines.CancellationException) {
                drop()
                state.value = ended(null)
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") // any other error: the values go, the step never stays at Adding
                _: Exception,
            ) {
                drop()
                state.value = ended(null)
                return@launch
            }
            drop()
            state.value = SnackStep.Done(created)
        }
    }

    private suspend fun snapshot() {
        snapped = try {
            items.refresh()
            true
        } catch (_: VaultFailure) {
            false
        }
        before = items.items.value.map { it.itemId }.toSet()
    }

    /**
     * After a lost answer (`no_response`): the one item whose create failed counts as created when an item of its name
     * was added since the first create. Never an older item of the same name (an earlier run's), never an item not yet
     * tried; names are unique within a bundle ([com.vettid.core.data.items.SnackBundles]). Best effort: a failed read
     * skips none.
     */
    private suspend fun skipMade(names: List<String>) {
        if (!snapped) return
        try {
            items.refresh()
        } catch (_: VaultFailure) {
            return
        }
        val old = before.orEmpty()
        val made = items.items.value.filter { it.itemId !in old }.map { it.name }.toSet()
        if (created < names.size && names[created] in made) created++
    }

    /** The values are gone before every item was added: what was, or the code is spent. */
    private fun ended(failure: FailureKind?): SnackStep =
        if (created > 0) SnackStep.Done(created, failure, incomplete = true) else SnackStep.Failed(SnackProblem.SPENT)

    /**
     * The daily owner check covers the shell (the zeroize rule): values not added yet are wiped, and the screen says what
     * was added, or that the code is spent. A claim on its way is wiped when it arrives; a code not claimed yet (Confirm)
     * holds no value and stays.
     */
    fun covered() {
        if (state.value == SnackStep.Fetching) coveredWhileFetching = true
        if (bundle == null) return
        drop()
        // The check ended it: said as the check (whatever failure was shown before).
        if (state.value is SnackStep.Preview) state.value = ended(FailureKind.OWNER_CHECK_REQUIRED)
    }

    /** A claim answered now could not be wiped by the cover: the check covered meanwhile, or the screen is hidden. */
    private fun outOfReach(): Boolean = coveredWhileFetching || hidden

    /**
     * The screen left the composition ([shown] false: a notification's or the drawer's screen pushed over it; not a
     * rotation) or came back. Its cover wipe is registered only while it is composed, so a preview's values are wiped
     * when it goes, ending as the cover does. While a claim or create runs they finish; a claim answered while hidden is
     * wiped as it arrives.
     */
    fun shown(shown: Boolean) {
        hidden = !shown
        if (shown) takeLink()
        if (shown || bundle == null || state.value !is SnackStep.Preview) return
        drop()
        state.value = ended(lastFailure)
    }

    /** Don't add, or Cancel: the values go (a claimed code stays spent). */
    fun dontAdd() {
        claim = null
        drop()
    }

    private fun drop() {
        bundle?.wipe()
        bundle = null
    }

    override fun onCleared() {
        drop()
    }
}
