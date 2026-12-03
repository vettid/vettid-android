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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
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
     * yet, [failure] says why, and Add to vault tries them again (the code is spent: nothing else could bring them back).
     */
    data class Preview(val items: List<SnackPreviewItem>, val failure: FailureKind? = null) : SnackStep

    data object Adding : SnackStep

    /** Every item was created: [added] of them. */
    data class Done(val added: Int) : SnackStep

    data class Failed(val problem: SnackProblem) : SnackStep
}

/** True while the screen holds a decision or work the member started: the daily owner check waits (with its limit). */
val SnackStep.holdsInput: Boolean get() = this !is SnackStep.Scanning && this !is SnackStep.Done && this !is SnackStep.Failed

/** A claim or a create is under way: Back waits for it (leaving would end it midway, the code spent). */
val SnackStep.busy: Boolean get() = this == SnackStep.Fetching || this == SnackStep.Adding

/**
 * The flow: a code (scanned or opened) is checked against [SnackLinks] with nothing sent; Get items claims it (which
 * spends it); the bundle is shown without its values; Add to vault creates each item through [ItemsRepository.create].
 * The values are wiped after the create, on Don't add, and when the screen goes.
 */
@HiltViewModel
class SnackImportViewModel @Inject constructor(
    private val items: ItemsRepository,
    private val claims: SnackClaims,
    inbox: SnackLinkInbox,
) : ViewModel() {
    private val state = MutableStateFlow<SnackStep>(SnackStep.Scanning())
    val step: StateFlow<SnackStep> = state.asStateFlow()

    private var claim: SnackClaim? = null
    private var bundle: SnackBundle? = null

    /** How many of [bundle]'s items are created: a retry goes on from there. */
    private var created = 0

    init {
        viewModelScope.launch {
            inbox.link.filterNotNull().collect {
                // Taken whatever the step, so none is left waiting: at the scanner it is used, during a claim it is
                // dropped (the member scans or opens it again once this one has ended).
                inbox.take()?.let { raw -> if (state.value is SnackStep.Scanning) scanned(raw) }
            }
        }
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
        state.value = SnackStep.Fetching
        viewModelScope.launch {
            state.value = when (val r = claims.claim(c)) {
                is ClaimResult.Got -> {
                    bundle = r.bundle
                    created = 0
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
    )

    /**
     * Add to vault: each item not created yet, in turn. A failure stops there and shows the rest again with why, values
     * kept, so Add to vault can try them again; once all are created the values are wiped.
     */
    fun add() {
        val b = bundle ?: return
        if (state.value !is SnackStep.Preview) return
        state.value = SnackStep.Adding
        viewModelScope.launch {
            val drafts = b.drafts()
            if (drafts == null) {
                state.value = SnackStep.Failed(SnackProblem.SPENT)
                return@launch
            }
            try {
                while (created < drafts.size) {
                    items.create(drafts[created])
                    created++
                }
            } catch (e: VaultFailure) {
                // Wiped meanwhile (the check covered): the rest are gone with the values.
                state.value = if (bundle === b) preview(b, e.kind) else SnackStep.Failed(SnackProblem.SPENT)
                return@launch
            }
            val n = created
            drop()
            state.value = SnackStep.Done(n)
        }
    }

    /**
     * The daily owner check covers the shell (the zeroize rule): values not added yet are wiped, and since the code is
     * spent the screen says so. A code not claimed yet (Confirm) holds no value and stays.
     */
    fun covered() {
        if (bundle == null) return
        drop()
        if (state.value is SnackStep.Preview) state.value = SnackStep.Failed(SnackProblem.SPENT)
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
