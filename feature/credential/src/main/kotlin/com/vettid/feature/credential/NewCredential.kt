package com.vettid.feature.credential

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vettid.core.data.policy.PasswordPolicy
import com.vettid.core.data.policy.PasswordRule
import com.vettid.core.data.policy.PinPolicy
import com.vettid.core.data.policy.hintRes
import com.vettid.core.data.policy.labelRes
import com.vettid.core.data.policy.messageRes
import com.vettid.core.data.vault.ChangeCheck
import com.vettid.core.data.vault.ChangeKind
import com.vettid.core.data.vault.CredentialRepository
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.data.vault.VaultRepository
import com.vettid.core.data.vault.messageRes
import com.vettid.core.data.vault.vaultCode
import com.vettid.core.ui.components.ConfirmDialog
import com.vettid.core.ui.components.FormScaffold
import com.vettid.core.ui.components.NoticeCard
import com.vettid.core.ui.components.NoticeKind
import com.vettid.core.ui.components.PasswordRuleLine
import com.vettid.core.ui.components.SecretField
import com.vettid.core.ui.components.StrengthMeter
import com.vettid.core.ui.format.failureText
import com.vettid.core.ui.theme.Spacing
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Immutable UI state of the new-credential form. */
data class NewCredentialUiState(
    val pin: String = "",
    val current: String = "",
    val password: String = "",
    val confirm: String = "",
    val strength: PasswordPolicy.Strength = PasswordPolicy.Strength.TOO_SHORT,
    val problem: PasswordPolicy.Problem? = null,
    /** (Release R) The vault is of release R: its password rules as the member types ([rule]) instead of the meter. */
    val newRules: Boolean = false,
    val rule: PasswordRule = PasswordRule.SHORT,
    /** [rule] is the vault's verdict (`weak_password{reason}`). */
    val refused: Boolean = false,
    val mismatch: Boolean = false,
    /** The member read that every critical item is destroyed. */
    val acknowledged: Boolean = false,
    val confirming: Boolean = false,
    /** (#17934) Confirm closed with nothing sent: the daily check had cleared an entry while it was open. Said until typing. */
    val entriesCleared: Boolean = false,
    val busy: Boolean = false,
    val error: FailureKind? = null,
    /** (ANDROID-PLAN 0.1.57 (2)) The code `error_vault_code` names with [error], or null. */
    val errorCode: String? = null,
    val done: Boolean = false,
    /**
     * (VAULT-MESSAGING 0.48.0 §11.14.9 "A lost answer to `credential.reset`") The reset got no answer and VettID is deciding
     * it ([ChangeCheck.Checking], [ChangeCheck.Unreachable]), or decided that it was not made ([ChangeCheck.NotApplied]), or
     * could not decide ([ChangeCheck.Ended], [ChangeCheck.Moved]). The entries are kept.
     */
    val check: ChangeCheck? = null,
) {
    /** The reset is being decided, or its check ended without a decision: nothing is sent from this screen (no retry). */
    val checking: Boolean get() = check?.open == true || check is ChangeCheck.Ended || check is ChangeCheck.Moved

    val filled: Boolean
        get() = PinPolicy.wellFormed(pin) && current.isNotEmpty() && password.isNotEmpty() && confirm.isNotEmpty() && acknowledged &&
            !refused && (!newRules || rule.passes) && !checking

    override fun toString(): String = "NewCredentialUiState(busy=$busy, error=$error, done=$done, check=$check)"
}

/**
 * A new credential (VAULT-MESSAGING 0.15.2 §3.5.5, `credential.reset`): the PIN, the current password and a new
 * one; the old credential and every critical item are destroyed. Wrong entries count as failed owner checks.
 */
@HiltViewModel
class NewCredentialViewModel @Inject constructor(private val repo: CredentialRepository, private val vault: VaultRepository) : ViewModel() {
    private val state = MutableStateFlow(NewCredentialUiState(newRules = vault.usesPhoneSecret))
    val uiState: StateFlow<NewCredentialUiState> = state.asStateFlow()

    /** This screen follows a reset: one it sent, or one being decided when it opened (an old decision is the shell's notice). */
    private var following = false

    init {
        viewModelScope.launch {
            vault.changeCheck.collect { c -> if (c != null && c.kind == ChangeKind.RESET) onCheck(c) }
        }
    }

    private fun onCheck(c: ChangeCheck) {
        if (c.open) following = true
        if (!following || !c.open && state.value.busy) return
        when (c) {
            is ChangeCheck.Checking, is ChangeCheck.Unreachable, is ChangeCheck.NotApplied ->
                state.update { it.copy(busy = false, error = null, check = c) }
            // Nothing can be sent from here again, and the typed secrets are not kept on a form that stays open.
            is ChangeCheck.Ended, is ChangeCheck.Moved ->
                state.update { it.copy(busy = false, error = null, check = c, pin = "", current = "", password = "", confirm = "") }
            is ChangeCheck.Applied -> state.value = NewCredentialUiState(newRules = state.value.newRules, done = true)
            // A refusal decided later: the PIN and the current password are not kept after an answer, as in [confirm].
            is ChangeCheck.Refused -> state.update {
                it.copy(busy = false, check = null, error = c.failure, errorCode = c.shownCode, pin = "", current = "")
            }
        }
        if (!c.open) {
            following = false
            vault.acknowledgeChangeCheck()
        }
    }

    fun setPin(v: String) = state.update {
        val pin = PinPolicy.digits(v)
        val rule = if (it.newRules && !it.refused && it.password.isNotEmpty()) PasswordRule.check(it.password, pin) else it.rule
        it.copy(pin = pin, rule = rule, error = null, entriesCleared = false)
    }

    fun setCurrent(v: String) = state.update { it.copy(current = v, error = null, entriesCleared = false) }

    fun setPassword(v: String) = state.update {
        if (it.newRules) {
            it.copy(password = v, rule = PasswordRule.check(v, it.pin), refused = false, mismatch = false, entriesCleared = false)
        } else {
            it.copy(
                password = v, strength = PasswordPolicy.strength(v), problem = null, refused = false, mismatch = false,
                entriesCleared = false,
            )
        }
    }

    fun setConfirm(v: String) = state.update { it.copy(confirm = v, mismatch = false, entriesCleared = false) }

    fun setAcknowledged(v: Boolean) = state.update { it.copy(acknowledged = v) }

    /** Checks the form, then asks for the final confirmation. */
    fun submit() {
        val s = state.value
        if (!s.filled || s.busy) return
        val p = if (s.newRules) null else PasswordPolicy.check(s.password)
        when {
            p != null -> state.update { it.copy(problem = p) }
            s.confirm != s.password -> state.update { it.copy(mismatch = true) }
            else -> state.update { it.copy(confirming = true) }
        }
    }

    fun cancelConfirm() = state.update { it.copy(confirming = false) }

    fun confirm() {
        val s = state.value
        if (!s.confirming) return
        // The entries again, at the send: the daily check may have wiped them while the confirmation was open (it comes back
        // after the check), and nothing is sent without them. Not [filled], which a change being decided turns off.
        if (!PinPolicy.wellFormed(s.pin) || s.current.isEmpty() || s.password.isEmpty()) {
            state.update { it.copy(confirming = false, entriesCleared = true) }
            return
        }
        state.update { it.copy(confirming = false, busy = true, error = null, check = null) }
        following = true
        viewModelScope.launch {
            try {
                repo.newCredential(s.pin, s.current, s.password)
                state.value = NewCredentialUiState(newRules = s.newRules, done = true)
                following = false
                vault.acknowledgeChangeCheck() // said here: not again by the shell
            } catch (e: VaultFailure) {
                if (e.kind == FailureKind.CHANGE_CHECKING) {
                    // No answer is not a failure: the entries stay and the check's state follows.
                    state.update { it.copy(busy = false, error = null) }
                    vault.changeCheck.value?.takeIf { it.kind == ChangeKind.RESET }?.let(::onCheck)
                    return@launch
                }
                following = false
                vault.acknowledgeChangeCheck()
                // The PIN and the current password are not kept after an answer. weak_password (§11.14.7): its reason
                // under the new password, in the same words as the app's.
                val rule = if (e.kind == FailureKind.WEAK_PASSWORD) PasswordRule.fromVault(e.weakPasswordReason) else null
                state.update {
                    if (rule != null) {
                        it.copy(busy = false, error = null, rule = rule, refused = true, pin = "", current = "")
                    } else if (e.kind in NOTHING_SENT) {
                        // Refused with nothing sent (an earlier request undecided): every entry stays.
                        it.copy(busy = false, error = e.kind, errorCode = e.shownCode)
                    } else {
                        it.copy(busy = false, error = e.kind, errorCode = e.shownCode, pin = "", current = "")
                    }
                }
            }
        }
    }
}

/** Failures that mean nothing of the reset was sent: the typed entries are not spent, so they stay. */
private val NOTHING_SENT = setOf(
    FailureKind.CHANGE_UNRESOLVED, FailureKind.CHANGE_UNDECIDED, FailureKind.CHANGE_UNDECIDED_PASSWORD, FailureKind.RESET_UNDECIDED,
    FailureKind.PIN_UNCERTAIN, FailureKind.CREDENTIAL_UNSETTLED, FailureKind.RENEW_UNCONFIRMED,
)

/** What the new-credential form can ask for. */
data class NewCredentialActions(
    val setPin: (String) -> Unit = {},
    val setCurrent: (String) -> Unit = {},
    val setPassword: (String) -> Unit = {},
    val setConfirm: (String) -> Unit = {},
    val setAcknowledged: (Boolean) -> Unit = {},
    val submit: () -> Unit = {},
    val cancelConfirm: () -> Unit = {},
    val confirm: () -> Unit = {},
    val back: () -> Unit = {},
)

/** The new-credential form (stateless). */
@Suppress("LongMethod")
@Composable
fun NewCredentialContent(state: NewCredentialUiState, actions: NewCredentialActions) {
    FormScaffold(
        title = stringResource(if (state.done) R.string.credential_new_done else R.string.credential_new_title),
        body = if (state.done) stringResource(R.string.credential_new_done_body) else stringResource(R.string.credential_new_body),
        primaryLabel = stringResource(if (state.done) R.string.credential_done else R.string.credential_new_submit),
        onPrimary = if (state.done) actions.back else actions.submit,
        primaryEnabled = state.done || state.filled,
        busy = state.busy,
        destructive = !state.done,
        onBack = actions.back,
        modifier = Modifier.testTag("new_credential"),
    ) {
        if (state.done) return@FormScaffold
        NewCredentialCheckNotice(state.check)
        EntriesClearedNotice(state.entriesCleared)
        NoticeCard(
            NoticeKind.URGENT,
            stringResource(R.string.credential_new_warning_title),
            stringResource(R.string.credential_new_warning),
        )
        Spacer(Modifier.height(Spacing.l))
        SecretField(state.pin, actions.setPin, stringResource(R.string.credential_new_pin), isPin = true, imeAction = ImeAction.Next)
        Spacer(Modifier.height(Spacing.l))
        SecretField(state.current, actions.setCurrent, stringResource(R.string.credential_password_current), imeAction = ImeAction.Next)
        Spacer(Modifier.height(Spacing.l))
        SecretField(
            state.password, actions.setPassword, stringResource(R.string.credential_password_new),
            error = if (state.newRules) null else state.problem?.let { failureText(it.messageRes()) },
            imeAction = ImeAction.Next,
        )
        Spacer(Modifier.height(Spacing.s))
        if (state.newRules || state.refused) {
            NewPasswordRule(state.rule, state.refused)
        } else {
            StrengthMeter(level = state.strength.ordinal, label = stringResource(state.strength.labelRes()))
        }
        Spacer(Modifier.height(Spacing.l))
        SecretField(
            state.confirm, actions.setConfirm, stringResource(R.string.credential_password_confirm),
            error = if (state.mismatch) stringResource(R.string.credential_password_mismatch) else null,
            // Done hides the keyboard and sends nothing (#323): the acknowledgement and the button below still have to be used.
            modifier = Modifier.testTag("new_credential_confirm"),
        )
        Spacer(Modifier.height(Spacing.m))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Spacing.touchTarget)
                .toggleable(value = state.acknowledged, role = Role.Checkbox, onValueChange = actions.setAcknowledged)
                .testTag("new_credential_ack"),
        ) {
            Checkbox(checked = state.acknowledged, onCheckedChange = null)
            Spacer(Modifier.width(Spacing.s))
            Text(stringResource(R.string.credential_new_ack), style = MaterialTheme.typography.bodyMedium)
        }
        state.error?.let {
            Spacer(Modifier.height(Spacing.l))
            val title = stringResource(R.string.credential_new_title)
            NoticeCard(NoticeKind.URGENT, title, failureText(it.messageRes(), it.vaultCode(state.errorCode)), Modifier.testTag("error"))
        }
    }
    if (state.confirming) {
        ConfirmDialog(
            title = stringResource(R.string.credential_new_confirm_title),
            text = stringResource(R.string.credential_new_warning),
            confirmLabel = stringResource(R.string.credential_new_submit),
            onConfirm = actions.confirm,
            onDismiss = actions.cancelConfirm,
            destructive = true,
        )
    }
}

/** The line under a new password on a vault of release R (ANDROID-PLAN "Passwords"); [refused]: the vault's verdict. */
@Composable
internal fun NewPasswordRule(rule: PasswordRule, refused: Boolean) {
    PasswordRuleLine(
        stringResource(rule.messageRes()),
        passes = rule.passes && !refused,
        hint = rule.hintRes()?.let { stringResource(it) },
        refused = refused,
        modifier = Modifier.testTag("password_rule"),
    )
}

/** VAULT-MESSAGING 0.48.0 §11.14.9: a reset whose answer was lost is decided, not repeated (texts: drafts, ANDROID-PLAN 0.1.51). */
@Composable
private fun NewCredentialCheckNotice(c: ChangeCheck?) {
    val text = when (c) {
        is ChangeCheck.Checking -> R.string.credential_new_checking
        is ChangeCheck.Unreachable -> R.string.credential_new_unreachable
        is ChangeCheck.NotApplied -> R.string.credential_new_not_made
        is ChangeCheck.Ended -> R.string.credential_new_ended
        // (ANDROID-PLAN 0.1.55) "Your vault moved to a new phone", no "Try again".
        is ChangeCheck.Moved -> com.vettid.core.data.R.string.data_feed_device_replaced
        else -> return
    }
    NoticeCard(
        if (c is ChangeCheck.NotApplied || c is ChangeCheck.Ended || c is ChangeCheck.Moved) NoticeKind.WARNING else NoticeKind.INFO,
        stringResource(R.string.credential_new_title),
        stringResource(text),
        Modifier.testTag("new_credential_check"),
    )
    Spacer(Modifier.height(Spacing.l))
}

/** (#17934) Confirm closed with nothing sent: the daily check had cleared an entry (owner-approved text, 2026-11-28). */
@Composable
private fun EntriesClearedNotice(shown: Boolean) {
    if (!shown) return
    NoticeCard(
        NoticeKind.WARNING,
        stringResource(R.string.credential_new_title),
        stringResource(R.string.credential_new_entries_cleared),
        Modifier.testTag("new_credential_entries_cleared"),
        // Announced: it reports an outcome the member did not expect (Confirm closed and nothing was sent).
        announce = LiveRegionMode.Polite,
    )
    Spacer(Modifier.height(Spacing.l))
}
