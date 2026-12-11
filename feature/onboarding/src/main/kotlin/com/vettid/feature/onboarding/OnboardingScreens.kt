package com.vettid.feature.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vettid.core.data.policy.PasswordRule
import com.vettid.core.data.policy.PinPolicy
import com.vettid.core.data.policy.hintRes
import com.vettid.core.data.policy.messageArg
import com.vettid.core.data.policy.messageRes
import com.vettid.core.data.vault.EnrollStep
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.messageRes
import com.vettid.core.data.vault.vaultCode
import com.vettid.core.ui.components.FormScaffold
import com.vettid.core.ui.components.GetTheUpdate
import com.vettid.core.ui.components.NoticeCard
import com.vettid.core.ui.components.NoticeKind
import com.vettid.core.ui.components.RookLogo
import com.vettid.core.ui.components.SecretField
import com.vettid.core.ui.components.StepList
import com.vettid.core.ui.components.PasswordRuleLine
import com.vettid.core.ui.components.NoKeyboardLearning
import com.vettid.core.ui.components.excludeFromAutofill
import com.vettid.core.ui.components.visibleSecretKeyboard
import com.vettid.core.ui.format.failureText
import com.vettid.core.ui.theme.Spacing
import com.vettid.core.ui.theme.VettIdShape

/** What the onboarding screens can ask for (the ViewModel; a no-op in previews and the screen catalog). */
@Suppress("TooManyFunctions")
interface OnboardingActions {
    fun start()
    fun startRecovery()
    fun startTransfer()
    fun recover()
    fun transfer()
    fun leaveMove()
    fun newVaultAfterMove()
    fun typeCode()
    fun scanned(text: String)
    fun setEmail(v: String)
    fun setCode(v: String)
    fun submitCode()
    fun confirmAccount()
    fun back(): Boolean
    fun useAnotherCode()
    fun enrollAnyway()
    fun setPin(v: String)
    fun submitPin()
    fun setPinConfirm(v: String)
    fun submitPinConfirm()
    fun setPassword(v: String)
    fun setPasswordConfirm(v: String)
    fun submitPassword()
    fun setBackup(on: Boolean)
    fun acknowledgeBackupOff(ack: Boolean)
    fun submitBackup()
    fun run()
    fun editAfterFailure()
    fun finish()
}

/** The onboarding flow, driven by [OnboardingViewModel]. [onOpenAccountSite] opens the account portal. */
@Composable
fun OnboardingFlow(onOpenAccountSite: () -> Unit, viewModel: OnboardingViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    OnboardingContent(state, viewModel, onOpenAccountSite)
}

private val BACKABLE = setOf(OnboardingStep.SETUP_SCAN, OnboardingStep.SETUP_TYPE, OnboardingStep.PIN_CONFIRM, OnboardingStep.BACKUP)

/** One onboarding step for [state] (stateless). */
@Suppress("CyclomaticComplexMethod")
@Composable
fun OnboardingContent(
    state: OnboardingUiState,
    actions: OnboardingActions,
    onOpenAccountSite: () -> Unit,
    recover: @Composable (onLeave: () -> Unit, onNewVault: () -> Unit, onOpenAccountSite: () -> Unit) -> Unit =
        { l, n, o -> RecoverFlow(l, n, o) },
    transferIn: @Composable (onLeave: () -> Unit) -> Unit = { l -> TransferInFlow(l, onRecover = actions::recover) },
    camera: (@Composable (Modifier) -> Unit)? = null,
) {
    val canBack = state.step in BACKABLE || (state.step == OnboardingStep.PASSWORD && !state.credentialOnly)
    BackHandler(enabled = canBack) { actions.back() }
    val back: (() -> Unit)? = if (canBack) ({ actions.back(); Unit }) else null
    when (state.step) {
        OnboardingStep.WELCOME -> WelcomeScreen(actions::start, actions::startTransfer, actions::startRecovery)
        OnboardingStep.SETUP_SCAN -> SetupScanScreen(state, actions, back, onOpenAccountSite, camera)
        OnboardingStep.SETUP_TYPE -> SetupTypeScreen(state, actions, back)
        OnboardingStep.CONFIRM_ACCOUNT -> ConfirmAccountScreen(state, actions)
        OnboardingStep.VAULT_ELSEWHERE -> VaultElsewhereScreen(state, actions, onOpenAccountSite)
        OnboardingStep.PIN_CREATE -> PinCreateScreen(state, actions)
        OnboardingStep.PIN_CONFIRM -> PinConfirmScreen(state, actions, back)
        OnboardingStep.PASSWORD -> PasswordScreen(state, actions, back)
        OnboardingStep.BACKUP -> BackupScreen(state, actions, back)
        OnboardingStep.PROGRESS -> ProgressScreen(state, actions)
        OnboardingStep.DONE -> when {
            // After a direct transfer (also after a restart): the move's own last screen, never the enrollment's.
            state.movedIn && state.finishMovePending -> {
                val finish: FinishMoveViewModel = hiltViewModel()
                val finishState by finish.uiState.collectAsStateWithLifecycle()
                FinishMovePane(finishState, finish, actions::finish)
            }
            state.movedIn -> MovedScreen(
                stringResource(if (state.phoneSecret) R.string.onboarding_finish_move_done else R.string.onboarding_moved_transferred_body),
                actions::finish,
            )
            else -> DoneScreen(actions)
        }
        OnboardingStep.RECOVER -> recover(actions::leaveMove, actions::newVaultAfterMove, onOpenAccountSite)
        OnboardingStep.TRANSFER_IN -> transferIn(actions::leaveMove)
    }
}

@Composable
private fun ErrorText(state: OnboardingUiState, override: FailureKind? = null, overrideText: String? = null) {
    val kind = state.error ?: return
    val text = if (override != null && kind == override && overrideText != null) {
        overrideText
    } else {
        failureText(kind.messageRes(), kind.vaultCode(state.errorShown))
    }
    Spacer(Modifier.height(Spacing.l))
    NoticeCard(NoticeKind.URGENT, stringResource(R.string.onboarding_progress_failed), text, Modifier.testTag("error"))
    if (kind == FailureKind.RELEASE_LOG_UPDATE_APP) {
        Spacer(Modifier.height(Spacing.s))
        GetTheUpdate()
    }
}

@Composable
private fun DevHint(state: OnboardingUiState) {
    val hint = state.devHint ?: return
    Spacer(Modifier.height(Spacing.l))
    NoticeCard(NoticeKind.INFO, stringResource(R.string.onboarding_dev_title), hint)
}

@Composable
fun WelcomeScreen(onStart: () -> Unit, onTransfer: () -> Unit, onRecover: () -> Unit) {
    FormScaffold(
        title = stringResource(R.string.onboarding_welcome_title),
        body = stringResource(R.string.onboarding_welcome_body),
        primaryLabel = stringResource(R.string.onboarding_welcome_start),
        onPrimary = onStart,
        secondaryLabel = stringResource(R.string.onboarding_welcome_transfer),
        onSecondary = onTransfer,
        header = {
            Spacer(Modifier.height(Spacing.xxl))
            RookLogo(height = 88.dp)
            Spacer(Modifier.height(Spacing.xl))
        },
    ) {
        Point(Icons.Outlined.Key, stringResource(R.string.onboarding_welcome_point_keys))
        Spacer(Modifier.height(Spacing.l))
        Point(Icons.Outlined.VerifiedUser, stringResource(R.string.onboarding_welcome_point_member))
        Spacer(Modifier.height(Spacing.l))
        MoveLink(stringResource(R.string.onboarding_welcome_recover), onRecover, "welcome_recover")
    }
}

@Composable
private fun Point(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(Spacing.l))
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

/** Why the scan was refused, if it was. */
@Composable
private fun ScanRefusalNotice(state: OnboardingUiState) {
    val r = state.scanRefusal ?: return
    val text = when (r) {
        ScanRefusal.NOT_A_CODE -> stringResource(R.string.onboarding_setup_not_code)
        ScanRefusal.RECOVERY_CODE -> stringResource(R.string.onboarding_setup_recovery_code)
        ScanRefusal.OTHER_ENVIRONMENT -> stringResource(R.string.onboarding_setup_other_environment, state.otherApi ?: "")
    }
    Spacer(Modifier.height(Spacing.l))
    NoticeCard(NoticeKind.WARNING, stringResource(R.string.onboarding_setup_refused_title), text, Modifier.testTag("scan_refused"))
}

/** The setup QR from the account portal (VAULT-MESSAGING §11.12.1); typing the code is the fallback. */
@Composable
fun SetupScanScreen(
    state: OnboardingUiState,
    actions: OnboardingActions,
    onBack: (() -> Unit)?,
    onOpenAccountSite: () -> Unit,
    camera: (@Composable (Modifier) -> Unit)? = null,
) {
    FormScaffold(
        title = stringResource(R.string.onboarding_setup_scan_title),
        body = stringResource(R.string.onboarding_setup_scan_body),
        primaryLabel = null,
        onPrimary = {},
        busy = state.busy,
        secondaryLabel = stringResource(R.string.onboarding_setup_type),
        onSecondary = actions::typeCode,
        onBack = onBack,
    ) {
        if (state.busy) {
            NoticeCard(
                NoticeKind.INFO,
                stringResource(R.string.onboarding_setup_redeeming),
                stringResource(R.string.onboarding_setup_redeeming_body),
            )
        } else {
            ScannerBox(actions::scanned, camera)
        }
        ScanRefusalNotice(state)
        ErrorText(state, FailureKind.SETUP_CODE_INVALID, stringResource(R.string.onboarding_setup_invalid))
        Spacer(Modifier.height(Spacing.l))
        TextLink(stringResource(R.string.onboarding_setup_open_site), onOpenAccountSite)
        DevHint(state)
    }
}

/** The short code typed with the account's email (never the code alone, §11.12.1). */
@Composable
fun SetupTypeScreen(state: OnboardingUiState, actions: OnboardingActions, onBack: (() -> Unit)?) {
    FormScaffold(
        title = stringResource(R.string.onboarding_setup_type_title),
        body = stringResource(R.string.onboarding_setup_type_body),
        primaryLabel = stringResource(R.string.onboarding_continue),
        onPrimary = actions::submitCode,
        primaryEnabled = state.email.isNotBlank() && state.codeInput.isNotBlank(),
        busy = state.busy,
        onBack = onBack,
    ) {
        OutlinedTextField(
            value = state.email,
            onValueChange = actions::setEmail,
            label = { Text(stringResource(R.string.onboarding_setup_email_label)) },
            singleLine = true,
            isError = state.emailInvalid,
            supportingText = if (state.emailInvalid) ({ Text(stringResource(R.string.onboarding_setup_email_invalid)) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().testTag("setup_email"),
        )
        Spacer(Modifier.height(Spacing.m))
        NoKeyboardLearning {
            OutlinedTextField(
                value = state.codeInput,
                onValueChange = actions::setCode,
                label = { Text(stringResource(R.string.onboarding_setup_code_label)) },
                placeholder = { Text("XXXX-XXXX") },
                singleLine = true,
                isError = state.codeInvalid,
                supportingText = {
                    val hint = if (state.codeInvalid) R.string.onboarding_setup_code_invalid else R.string.onboarding_setup_code_hint
                    Text(stringResource(hint))
                },
                textStyle = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                // The setup code is typed on a keyboard that does not suggest or learn it (A6 audit S2); it stays visible.
                keyboardOptions = visibleSecretKeyboard(KeyboardCapitalization.Characters, ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { actions.submitCode() }),
                modifier = Modifier.fillMaxWidth().excludeFromAutofill().testTag("setup_code"),
            )
        }
        ErrorText(state, FailureKind.SETUP_CODE_INVALID, stringResource(R.string.onboarding_setup_invalid))
        DevHint(state)
    }
}

/** "Setting up a vault for m***@example.com": the member checks the account before a PIN is asked for. */
@Composable
fun ConfirmAccountScreen(state: OnboardingUiState, actions: OnboardingActions) {
    FormScaffold(
        title = stringResource(R.string.onboarding_confirm_account_title),
        body = stringResource(R.string.onboarding_confirm_account_body, state.emailHint),
        primaryLabel = stringResource(R.string.onboarding_confirm_account_yes),
        onPrimary = actions::confirmAccount,
        secondaryLabel = stringResource(R.string.onboarding_confirm_account_no),
        onSecondary = actions::useAnotherCode,
        busy = state.busy,
        modifier = Modifier.testTag("confirm_account"),
    ) {
        NoticeCard(
            NoticeKind.INFO,
            stringResource(R.string.onboarding_confirm_account_hint_title),
            state.emailHint,
            Modifier.testTag("email_hint"),
        )
        ErrorText(state)
    }
}

@Composable
private fun TextLink(label: String, onClick: () -> Unit) {
    androidx.compose.material3.TextButton(onClick = onClick, modifier = Modifier.heightIn(min = Spacing.touchTarget)) {
        Text(label, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
fun VaultElsewhereScreen(state: OnboardingUiState, actions: OnboardingActions, onOpenAccountSite: () -> Unit) {
    FormScaffold(
        title = stringResource(R.string.onboarding_elsewhere_title),
        body = stringResource(R.string.onboarding_elsewhere_body),
        primaryLabel = stringResource(R.string.onboarding_elsewhere_transfer),
        onPrimary = actions::transfer,
        secondaryLabel = stringResource(R.string.onboarding_elsewhere_recover),
        onSecondary = actions::recover,
        busy = state.busy,
    ) {
        NoticeCard(
            NoticeKind.INFO,
            stringResource(R.string.onboarding_elsewhere_transfer_title),
            stringResource(R.string.onboarding_elsewhere_transfer_body),
            modifier = Modifier.testTag("elsewhere_transfer"),
        )
        Spacer(Modifier.height(Spacing.m))
        NoticeCard(
            NoticeKind.WARNING,
            stringResource(R.string.onboarding_elsewhere_recovery_title),
            // No vault on this screen yet, so no time scale: the real wait.
            stringResource(R.string.onboarding_elsewhere_recovery_body),
            modifier = Modifier.testTag("elsewhere_recovery"),
            actions = {
                androidx.compose.material3.TextButton(onClick = onOpenAccountSite) {
                    Text(stringResource(R.string.onboarding_elsewhere_open))
                }
            },
        )
        Spacer(Modifier.height(Spacing.l))
        TextLink(stringResource(R.string.onboarding_elsewhere_anyway), actions::enrollAnyway)
        TextLink(stringResource(R.string.onboarding_other_code), actions::useAnotherCode)
    }
}

/** The message for a PIN that breaks [PinPolicy]. */
@Composable
fun pinProblemText(p: PinPolicy.Problem): String = p.messageArg()?.let { stringResource(p.messageRes(), it) }
    ?: stringResource(p.messageRes())

@Composable
fun PinCreateScreen(state: OnboardingUiState, actions: OnboardingActions) {
    FormScaffold(
        title = stringResource(R.string.onboarding_pin_title),
        body = stringResource(R.string.onboarding_pin_body),
        primaryLabel = stringResource(R.string.onboarding_continue),
        onPrimary = actions::submitPin,
        primaryEnabled = state.pin.isNotEmpty(),
    ) {
        SecretField(
            value = state.pin,
            onValueChange = actions::setPin,
            label = stringResource(R.string.onboarding_pin_label),
            isPin = true,
            error = state.pinProblem?.let { pinProblemText(it) },
            onImeAction = actions::submitPin,
            modifier = Modifier.testTag("pin"),
        )
        ErrorText(state)
    }
}

@Composable
fun PinConfirmScreen(state: OnboardingUiState, actions: OnboardingActions, onBack: (() -> Unit)?) {
    FormScaffold(
        title = stringResource(R.string.onboarding_pin_confirm_title),
        body = stringResource(R.string.onboarding_pin_confirm_body),
        primaryLabel = stringResource(R.string.onboarding_continue),
        onPrimary = actions::submitPinConfirm,
        primaryEnabled = state.pinConfirm.isNotEmpty(),
        onBack = onBack,
    ) {
        SecretField(
            value = state.pinConfirm,
            onValueChange = actions::setPinConfirm,
            label = stringResource(R.string.onboarding_pin_confirm_label),
            isPin = true,
            error = if (state.pinMismatch) stringResource(R.string.onboarding_pin_mismatch) else null,
            onImeAction = actions::submitPinConfirm,
            modifier = Modifier.testTag("pin_confirm"),
        )
    }
}

/** The line under a new password for [rule]: the rule it breaks, or "Strong enough." ([refused]: the vault's verdict). */
@Composable
fun PasswordRuleText(rule: PasswordRule, refused: Boolean, modifier: Modifier = Modifier) {
    PasswordRuleLine(
        stringResource(rule.messageRes()),
        passes = rule.passes && !refused,
        hint = rule.hintRes()?.let { stringResource(it) },
        refused = refused,
        modifier = modifier,
    )
}

/**
 * A new credential password with its confirmation and, under it, the password rules of release R as the member types
 * (ANDROID-PLAN "Passwords"; the credential feature has its own copy for password changes).
 */
@Composable
fun NewPasswordFields(
    password: String,
    confirm: String,
    rule: PasswordRule,
    refused: Boolean,
    mismatch: Boolean,
    onPassword: (String) -> Unit,
    onConfirm: (String) -> Unit,
    onDone: () -> Unit,
) {
    SecretField(
        value = password,
        onValueChange = onPassword,
        label = stringResource(R.string.onboarding_password_label),
        imeAction = ImeAction.Next,
        modifier = Modifier.testTag("password"),
    )
    Spacer(Modifier.height(Spacing.s))
    PasswordRuleText(rule, refused, Modifier.testTag("password_rule"))
    Spacer(Modifier.height(Spacing.l))
    SecretField(
        value = confirm,
        onValueChange = onConfirm,
        label = stringResource(R.string.onboarding_password_confirm_label),
        error = if (mismatch) stringResource(R.string.onboarding_password_mismatch) else null,
        onImeAction = onDone,
        modifier = Modifier.testTag("password_confirm"),
    )
}

@Composable
fun PasswordScreen(state: OnboardingUiState, actions: OnboardingActions, onBack: (() -> Unit)?) {
    FormScaffold(
        title = stringResource(R.string.onboarding_password_title),
        body = stringResource(R.string.onboarding_password_body),
        primaryLabel = stringResource(R.string.onboarding_continue),
        onPrimary = actions::submitPassword,
        primaryEnabled = state.canSubmitPassword,
        onBack = onBack,
    ) {
        if (state.askPin) {
            // Release R (§11.14.9): the vault verifies its PIN when the credential is created.
            SecretField(
                value = state.pin,
                onValueChange = actions::setPin,
                label = stringResource(R.string.unlock_pin_label),
                isPin = true,
                // (A6 audit N3) After a resumed enrollment the vault holds the PIN chosen when it was started.
                supporting = if (state.pinFromBefore) stringResource(R.string.onboarding_pin_from_before) else null,
                imeAction = ImeAction.Next,
                modifier = Modifier.testTag("credential_pin"),
            )
            Spacer(Modifier.height(Spacing.m))
        }
        NewPasswordFields(
            state.password, state.passwordConfirm, state.passwordRule, state.passwordRefused, state.passwordMismatch,
            actions::setPassword, actions::setPasswordConfirm, actions::submitPassword,
        )
        ErrorText(state)
    }
}

@Composable
private fun ChoiceCard(selected: Boolean, title: String, body: String, onSelect: () -> Unit, tag: String) {
    Surface(
        shape = VettIdShape.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = if (selected) androidx.compose.foundation.BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .testTag(tag),
    ) {
        Row(Modifier.padding(Spacing.l), verticalAlignment = Alignment.Top) {
            RadioButton(selected = selected, onClick = null)
            Spacer(Modifier.width(Spacing.m))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(Spacing.xs))
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** The backup choice cards and, when off, the warning with its acknowledgement (§3.5.6). Shared with Credential. */
@Composable
fun BackupChoice(backup: Boolean, acknowledged: Boolean, onBackup: (Boolean) -> Unit, onAcknowledge: (Boolean) -> Unit) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        ChoiceCard(
            backup,
            stringResource(R.string.onboarding_backup_on),
            stringResource(R.string.onboarding_backup_on_body),
            { onBackup(true) },
            "backup_on",
        )
        ChoiceCard(
            !backup,
            stringResource(R.string.onboarding_backup_off),
            stringResource(R.string.onboarding_backup_off_body),
            { onBackup(false) },
            "backup_off",
        )
    }
    if (!backup) {
        Spacer(Modifier.height(Spacing.l))
        NoticeCard(
            NoticeKind.URGENT,
            stringResource(R.string.onboarding_backup_off_warning_title),
            stringResource(R.string.onboarding_backup_off_warning_body),
        )
        Spacer(Modifier.height(Spacing.s))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Spacing.touchTarget)
                .toggleable(value = acknowledged, role = Role.Checkbox, onValueChange = onAcknowledge)
                .testTag("backup_off_ack"),
        ) {
            Checkbox(checked = acknowledged, onCheckedChange = null)
            Spacer(Modifier.width(Spacing.s))
            Text(stringResource(R.string.onboarding_backup_off_ack), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
fun BackupScreen(state: OnboardingUiState, actions: OnboardingActions, onBack: (() -> Unit)?) {
    FormScaffold(
        title = stringResource(R.string.onboarding_backup_title),
        body = stringResource(R.string.onboarding_backup_body),
        primaryLabel = stringResource(R.string.onboarding_backup_submit),
        onPrimary = actions::submitBackup,
        primaryEnabled = state.canContinueBackup,
        onBack = onBack,
    ) {
        BackupChoice(state.backup, state.backupOffAcknowledged, actions::setBackup, actions::acknowledgeBackupOff)
    }
}

@Composable
private fun stepLabel(s: EnrollStep): String = stringResource(
    when (s) {
        EnrollStep.ENROLL -> R.string.onboarding_step_enroll
        EnrollStep.WAIT_FOR_VAULT -> R.string.onboarding_step_wait
        EnrollStep.HANDSHAKE -> R.string.onboarding_step_handshake
        EnrollStep.CREATE_CREDENTIAL -> R.string.onboarding_step_credential
        EnrollStep.BACKUP -> R.string.onboarding_step_backup
        EnrollStep.CONFIRM -> R.string.onboarding_step_confirm
    },
)

@Composable
fun ProgressScreen(state: OnboardingUiState, actions: OnboardingActions) {
    val failed = state.progressFailed || (state.error != null && !state.busy)
    // A pending app key lasts an hour (MEMBER-API 2.0.0): after a 401 only a new setup code helps. (Review M3) A vault
    // that was made but has not answered yet: try again, or use another code.
    val expired = state.error == FailureKind.UNAUTHORIZED && !state.credentialOnly
    val otherCode = failed && (expired || state.error == FailureKind.ENROLL_WAITING)
    FormScaffold(
        title = stringResource(R.string.onboarding_progress_title),
        body = stringResource(R.string.onboarding_progress_body),
        primaryLabel = if (failed) stringResource(R.string.onboarding_progress_retry) else null,
        onPrimary = actions::run,
        secondaryLabel = when {
            !failed -> null
            otherCode -> stringResource(R.string.onboarding_other_code)
            else -> stringResource(R.string.onboarding_progress_edit)
        },
        onSecondary = if (otherCode) actions::useAnotherCode else actions::editAfterFailure,
    ) {
        StepList(state.progress.map { (s, st) -> stepLabel(s) to st }, Modifier.testTag("progress"))
        ErrorText(state)
    }
}

@Composable
fun DoneScreen(actions: OnboardingActions) {
    FormScaffold(
        title = stringResource(R.string.onboarding_done_title),
        body = stringResource(R.string.onboarding_done_body),
        primaryLabel = stringResource(R.string.onboarding_done_go),
        onPrimary = actions::finish,
        header = {
            Spacer(Modifier.height(Spacing.xl))
            RookLogo(height = 72.dp)
            Spacer(Modifier.height(Spacing.l))
        },
    ) {
        NoticeCard(NoticeKind.INFO, stringResource(R.string.onboarding_done_next_title), stringResource(R.string.onboarding_done_next_body))
    }
}
