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

    /** "Add these items?": nothing is added before Add to vault. */
    data class Preview(val items: List<SnackPreviewItem>) : SnackStep

    data object Adding : SnackStep

    /** [added] items were created; [failure] stopped the rest. */
    data class Done(val added: Int, val failure: FailureKind? = null) : SnackStep

    data class Failed(val problem: SnackProblem) : SnackStep
}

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

    init {
        viewModelScope.launch {
            inbox.link.filterNotNull().collect {
                // A link opened while a claim is under way waits for this one to end; one opened at the scanner is taken.
                if (state.value is SnackStep.Scanning) inbox.take()?.let(::scanned)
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
                    SnackStep.Preview(r.bundle.items.map { i -> SnackPreviewItem(i.name, i.tags, i.fields.map { it.label }) })
                }
                ClaimResult.Spent -> SnackStep.Failed(SnackProblem.SPENT)
                ClaimResult.Network -> SnackStep.Failed(SnackProblem.NETWORK)
                ClaimResult.Refused -> SnackStep.Failed(SnackProblem.REFUSED)
            }
        }
    }

    /** Add to vault: each item in turn; the first failure stops the rest. */
    fun add() {
        val b = bundle ?: return
        if (state.value !is SnackStep.Preview) return
        state.value = SnackStep.Adding
        viewModelScope.launch {
            var added = 0
            var failure: FailureKind? = null
            try {
                for (d in b.drafts().orEmpty()) {
                    items.create(d)
                    added++
                }
            } catch (e: VaultFailure) {
                failure = e.kind
            } finally {
                drop()
            }
            state.value = SnackStep.Done(added, failure)
        }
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
