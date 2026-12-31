package com.vettid.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import com.vettid.app.R
import com.vettid.core.ui.components.UrgentBanner
import com.vettid.core.vault.VaultDevice
import com.vettid.feature.credential.CredentialAlarmRoute
import com.vettid.feature.credential.CredentialNewRoute
import com.vettid.feature.credential.CredentialPasswordRoute
import com.vettid.feature.credential.CredentialRotateRoute
import kotlin.reflect.KClass

/**
 * The lasting notice of a relay key the relay refused (VAULT-MESSAGING 0.84.0 §3.4 "What the member sees", owner
 * decision a, 2026-11-05): shown while the latest `vault.status` has `relay: "refused"`, gone when a later one has no
 * `relay` (`OwnerCheckRepository.relayRefused`). An [UrgentBanner], as the clone alarm and the pending start-over, whose
 * surface fills the status bar: the vault may not receive messages and only the member can fix it. Title and body are two
 * lines of its text. Not dismissible, because it lasts while the field is present; announced politely, because it comes
 * back after every unlock. The action is the existing `credential.rotate` flow ([onReplaceKeys]). [first] says whether it
 * is the topmost banner (which pads for the status bar).
 */
@Composable
fun RelayRefusedNotice(first: Boolean, onReplaceKeys: () -> Unit) {
    UrgentBanner(
        text = stringResource(R.string.relay_refused_title) + "\n" + stringResource(R.string.relay_refused_body),
        actionLabel = stringResource(R.string.relay_refused_action),
        onClick = onReplaceKeys,
        modifier = Modifier.testTag("relay_refused_notice"),
        statusBarPadding = first,
        liveRegion = LiveRegionMode.Polite,
        actionBelow = true,
    )
}

/**
 * The one lasting notice about the vault's keys, the gravest first: two different new keys (VAULT-MESSAGING §3.4.1 rule C),
 * keys this phone can't confirm for a day, then the relay's refusal ([RelayRefusedNotice]). One at a time, because all but
 * the second end by the same action. Shown and hidden as that one ([relayNoticeShown]); keys that can't be confirmed have
 * no action here, as replacing them needs the session that fails.
 */
@Composable
fun VaultKeysNotice(keys: VaultDevice.VaultKeys, relayRefused: Boolean, first: Boolean, onReplaceKeys: () -> Unit) {
    val (title, body) = when (keys) {
        VaultDevice.VaultKeys.CONFLICT -> R.string.vault_keys_conflict_title to R.string.vault_keys_conflict_body
        VaultDevice.VaultKeys.UNCONFIRMED -> R.string.vault_keys_unconfirmed_title to R.string.vault_keys_unconfirmed_body
        VaultDevice.VaultKeys.FINE -> {
            if (relayRefused) RelayRefusedNotice(first, onReplaceKeys)
            return
        }
    }
    UrgentBanner(
        text = stringResource(title) + "\n" + stringResource(body),
        actionLabel = if (keys == VaultDevice.VaultKeys.CONFLICT) stringResource(R.string.relay_refused_action) else null,
        onClick = onReplaceKeys,
        modifier = Modifier.testTag("vault_keys_notice"),
        statusBarPadding = first,
        liveRegion = LiveRegionMode.Polite,
        actionBelow = true,
    )
}

/**
 * The screens the notice is hidden on: where the member replaces the keys or changes the credential (Rotate, New
 * credential, Password, Alarm), because it would sit over them. As vettid-ios #221's `RelayRefusedNotice.shown`.
 */
internal val relayNoticeHiddenOn: Set<KClass<out Any>> =
    setOf(CredentialRotateRoute::class, CredentialNewRoute::class, CredentialPasswordRoute::class, CredentialAlarmRoute::class)

/** Whether the shell shows the notice: while [refused], unless [onRoute] says the current screen is one it is hidden on. */
internal fun relayNoticeShown(refused: Boolean, onRoute: (KClass<out Any>) -> Boolean): Boolean =
    refused && relayNoticeHiddenOn.none(onRoute)
