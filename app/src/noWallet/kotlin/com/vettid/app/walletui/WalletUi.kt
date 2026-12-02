package com.vettid.app.walletui

import androidx.navigation.NavGraphBuilder
import com.vettid.core.ui.components.ShellChrome

/** A build without the wallet: no wallet screen (its drawer entry is never shown, `NoWalletAccess`). */
@Suppress("UnusedParameter", "UNUSED_PARAMETER")
fun NavGraphBuilder.walletDestinations(chrome: ShellChrome, navigate: (Any) -> Unit, leave: (String) -> Unit) = Unit

/** A build without the wallet holds no payment, so nothing asks (`NoWalletAccess.sendDraft` is never true). */
@Suppress("UnusedParameter", "UNUSED_PARAMETER")
@androidx.compose.runtime.Composable
fun WalletLeaveQuestion(onDiscard: () -> Unit, onCancel: () -> Unit) = Unit
