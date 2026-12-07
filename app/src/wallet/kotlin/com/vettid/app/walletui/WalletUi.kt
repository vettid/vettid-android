package com.vettid.app.walletui

import androidx.navigation.NavGraphBuilder
import com.vettid.core.ui.components.ShellChrome
import com.vettid.feature.wallet.WalletHost
import com.vettid.feature.wallet.walletDestination

/** The wallet's screens in the builds that have the wallet (`app/src/noWallet` has none). */
fun NavGraphBuilder.walletDestinations(chrome: ShellChrome, navigate: (Any) -> Unit, leave: (String) -> Unit) =
    walletDestination(chrome, WalletHost(navigate = navigate, leave = leave))

/** (Owner b, GC #20067) "Discard this payment?" before a way out of the shell drops a typed, unsigned payment. */
@androidx.compose.runtime.Composable
fun WalletLeaveQuestion(onDiscard: () -> Unit, onCancel: () -> Unit) =
    com.vettid.feature.wallet.SendLeaveQuestion(onDiscard = onDiscard, onCancel = onCancel)
