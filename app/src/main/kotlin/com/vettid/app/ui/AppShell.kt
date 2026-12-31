package com.vettid.app.ui

import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.foundation.focusable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.vettid.app.BuildConfig
import com.vettid.app.R
import com.vettid.app.debug.DebugHost
import com.vettid.app.debug.debugTools
import com.vettid.core.data.feed.FeedTarget
import com.vettid.core.data.wallet.BackupRoute
import com.vettid.core.data.wallet.ImportWalletRoute
import com.vettid.core.data.wallet.SpendingLimitsRoute
import com.vettid.core.data.wallet.NewWalletRoute
import com.vettid.core.data.wallet.SendRoute
import com.vettid.core.data.wallet.TransactionRoute
import com.vettid.core.data.wallet.TransactionsRoute
import com.vettid.core.notify.NotificationOpenInbox
import com.vettid.core.notify.Visible
import com.vettid.core.ui.components.InfoBanner
import com.vettid.core.ui.components.LocalCallScreenShown
import com.vettid.core.ui.components.LocalCheckComing
import com.vettid.core.ui.components.LocalCheckCovered
import com.vettid.core.ui.components.LocalInputGuard
import com.vettid.feature.approvals.ApprovalsDeciding
import com.vettid.feature.settings.NotificationSettingsRoute
import androidx.navigation.NavBackStackEntry
import androidx.navigation.toRoute
import com.vettid.core.ui.components.DrawerItem
import com.vettid.core.ui.components.NotificationBell
import com.vettid.feature.approvals.ApprovalDetailRoute
import com.vettid.feature.approvals.ApprovalsRoute
import com.vettid.feature.connections.ConnectionsRoute
import com.vettid.feature.history.HistoryRoute
import com.vettid.feature.notifications.NotificationsHost
import com.vettid.feature.notifications.NotificationsRoute
import com.vettid.feature.notifications.notificationsDestination
import com.vettid.feature.settings.SettingsRoute
import com.vettid.feature.settings.AdvancedSecurityRoute
import com.vettid.feature.settings.VaultStatusRoute
import com.vettid.core.ui.components.ShellChrome
import com.vettid.core.ui.components.rememberProfilePhoto
import com.vettid.core.ui.components.VettIdDrawerSheet
import com.vettid.core.data.vault.AccountInfo
import com.vettid.core.data.vault.CredentialAlarm
import com.vettid.core.ui.components.UrgentBanner
import com.vettid.feature.credential.CredentialAlarmRoute
import com.vettid.feature.credential.CredentialPasswordRoute
import com.vettid.feature.credential.CredentialRotateRoute
import com.vettid.feature.credential.CredentialRoute
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import com.vettid.feature.approvals.approvalsDestination
import com.vettid.feature.approvals.isFrontEntry
import com.vettid.feature.connections.connectionsDestination
import com.vettid.feature.credential.credentialDestination
import com.vettid.feature.devices.DeviceRoute
import com.vettid.feature.devices.DevicesHost
import com.vettid.feature.devices.DevicesRoute
import com.vettid.feature.devices.PairRoute
import com.vettid.feature.devices.devicesDestination
import com.vettid.feature.votes.ConnectionVotesRoute
import com.vettid.feature.votes.VoteRoute
import com.vettid.feature.votes.VotesHost
import com.vettid.feature.votes.VotesRoute
import com.vettid.feature.votes.votesDestination
import com.vettid.app.walletui.WalletLeaveQuestion
import com.vettid.app.walletui.walletDestinations
import com.vettid.feature.history.ConnectionHistoryRoute
import com.vettid.feature.history.DeviceHistoryRoute
import com.vettid.feature.history.HistoryHost
import com.vettid.feature.history.historyDestination
import com.vettid.feature.items.ItemsHost
import com.vettid.feature.items.ItemDetailRoute
import com.vettid.feature.items.ConnectionSharingRoute
import com.vettid.feature.items.RuleEditRoute
import com.vettid.feature.items.SharedWithYouRoute
import com.vettid.feature.items.itemsDestination
import com.vettid.feature.connections.AcceptRoute
import com.vettid.feature.connections.ScanRoute
import com.vettid.feature.settings.TransferOutRoute
import com.vettid.feature.messages.PhotoViewerRoute
import com.vettid.feature.connections.ConnectionDetailRoute
import com.vettid.feature.connections.ConnectionsHost
import com.vettid.feature.connections.InviteRoute
import com.vettid.feature.messages.ConversationRoute
import com.vettid.feature.messages.MessagesHost
import com.vettid.feature.messages.MessagesRoute
import com.vettid.feature.messages.messagesDestination
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vettid.feature.settings.ChangeNameRoute
import com.vettid.feature.settings.SettingsHost
import com.vettid.feature.settings.SharedProfileRoute
import com.vettid.feature.settings.helpDestination
import com.vettid.feature.settings.settingsDestination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.vettid.core.ui.components.ApprovalsIndicator
import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.social.OpenApprovals
import com.vettid.core.ui.components.LocalApprovalsIndicator
import com.vettid.feature.onboarding.OwnerCheckMode
import com.vettid.feature.onboarding.OwnerCheckRoute
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.vettid.core.vault.VaultDevice

/**
 * App shell: navigation drawer (the only top-level navigation, no bottom tabs),
 * the type-safe NavHost, and the account sheet.
 */
@Suppress("CyclomaticComplexMethod", "LongMethod") // the shell: drawer, banners, NavHost, owner-check gate
@Composable
fun AppShell(
    launchRoute: Any?,
    accountName: String,
    account: AccountInfo?,
    portalUrl: String,
    alarm: CredentialAlarm?,
    onLockVault: () -> Unit,
    onEnableAppLock: (com.vettid.core.data.prefs.AppLockMethod) -> Unit,
    /** (#19922) The root's: the "Finish the move" dialog, drawn outside the shell, follows this guard too. */
    shellCover: ShellCover = remember { ShellCover() },
) {
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var showAccount by rememberSaveable { mutableStateOf(false) }
    val theme = LocalThemeController.current
    val uri = LocalUriHandler.current
    // Turning the app lock off in Settings first asks for the phone's biometric or screen lock (same texts as the lock's prompt).
    val presence = com.vettid.core.ui.components.LocalUserPresence.current
    val lockOffTitle = stringResource(com.vettid.feature.onboarding.R.string.app_lock_prompt_title)
    val lockOffSubtitle = stringResource(com.vettid.feature.onboarding.R.string.app_lock_prompt_subtitle)
    val portal = portalUrl
    val shell: ShellViewModel = hiltViewModel()
    val ownPhoto by shell.photo.collectAsStateWithLifecycle()
    val photo = rememberProfilePhoto(ownPhoto)
    val feedBadge by shell.feedBadge.collectAsStateWithLifecycle()

    val backStackEntry by navController.currentBackStackEntryAsState()
    val current = backStackEntry?.destination
    val badges by shell.badges.collectAsStateWithLifecycle()
    val debugItems = debugTools.drawerItems()
    val sections = drawerSections(badges) + listOfNotNull(debugItems.takeIf { it.isNotEmpty() })
    val navigate: (Any) -> Unit = { navController.navigate(it) }
    val back: () -> Unit = { navController.popBackStack() }

    // The daily owner check (VAULT-MESSAGING §3.6.5, owner decision 2026-11-03): past the deadline the check comes at
    // once, on every screen, including a read-only pushed one (nothing cached of the vault stays shown while held). It waits
    // only for what §3.6.5 says it must not interrupt: a call (until it ends), and input or an operation in progress (a screen
    // reports it with `HoldsInput` / `LocalInputGuard`: an editor with changes, a draft, an approval open for a decision, a
    // PIN or password prompt), until the member leaves that screen or the deadline plus 5 minutes ([OWNER_CHECK_DEFERRAL_S],
    // read from the vault's deadline in `gate.overdue`). A drawer screen never waits. The check is drawn over the shell
    // (below), which stays composed, so what was typed is still there when it passes; once shown it stays until it is passed.
    val deletionVm: PendingDeletionViewModel = hiltViewModel()
    val deletion by deletionVm.deletion.collectAsStateWithLifecycle()
    val deletionFailure by deletionVm.failure.collectAsStateWithLifecycle()
    val deletionPath = stringResource(R.string.deletion_path)
    val gateVm: OwnerCheckGateViewModel = hiltViewModel()
    val gate by gateVm.gate.collectAsStateWithLifecycle()
    val relayRefused by gateVm.relayRefused.collectAsStateWithLifecycle()
    val vaultKeys by gateVm.vaultKeys.collectAsStateWithLifecycle()
    // (#19721 step 4) "Your vault isn't answering", never during a call.
    val silentVm: VaultSilentViewModel = hiltViewModel()
    val silentShown by silentVm.shown.collectAsStateWithLifecycle()
    val inputGuard = shellCover.guard
    DisposableEffect(shellCover) {
        shellCover.shellIn()
        onDispose { shellCover.shellOut() }
    }
    // (Owner b, GC #20067) The ways out that would drop a typed, unsigned payment ask first; a draft that goes (a lock, the
    // payment signed) drops the question.
    val sendDraft by shell.sendDraft.collectAsStateWithLifecycle()
    val leaveGate = remember(shell) { LeaveGate { shell.sendDraft.value } }
    var asked by rememberSaveable { mutableStateOf<OwnerCheckMode?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        gateVm.onForeground()
        shell.setVisible(visibleOf(backStackEntry))
    }
    // What is on screen is not notified (ANDROID-PLAN 0.1.23, Notification modes 7); in the background, everything is.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { shell.setVisible(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { shell.resumed() }
    LaunchedEffect(backStackEntry?.id) { shell.setVisible(visibleOf(backStackEntry)) }
    // Notifications (0.1.23, §9 question 13): the permission asked once while a mode other than Off is in effect,
    // and the one-time note for installs that never chose a mode.
    val notifyPrompt by shell.notifyPrompt.collectAsStateWithLifecycle()
    val notifyContext = LocalContext.current
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { shell.permissionAsked() }
    LaunchedEffect(notifyPrompt.ask) {
        if (!notifyPrompt.ask) return@LaunchedEffect
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(notifyContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (granted) shell.permissionAsked() else askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    // Rule 3 (the release gate): while the vault's update is required, or its release is read, the gate replaces the shell
    // below, inside the owner check's layer. Read straight from the repository: the first frame after an opening is the gate's.
    val gateVmRelease: ReleaseGateViewModel = hiltViewModel()
    val releaseRequired by gateVmRelease.required.collectAsStateWithLifecycle()
    val releaseBehind by gateVmRelease.behind.collectAsStateWithLifecycle()
    val releaseFailure by gateVmRelease.failure.collectAsStateWithLifecycle()
    val openScreen = OpenAppScreen.of(releaseRequired, releaseBehind)
    val gated = openScreen != OpenAppScreen.SHELL
    // (§4 "The approvals indicator" 9) Every way to a request's screen: replaced for another request, kept for the same one.
    val gatedNow by rememberUpdatedState(gated)
    // A way out waiting on the question ends with the draft, and while the release gate replaces the shell (the tap is not
    // taken up again when it lifts).
    LaunchedEffect(sendDraft, gated, leaveGate.pending) { if (!sendDraft || gated) leaveGate.cancel() }
    val pendingApproval = rememberSaveable { mutableStateOf<String?>(null) }
    val stillOpen = { key: String -> shell.openAsks().any { it.key == key } }
    // (GC #21519) Whether the daily check covers the shell or is about to: an opening then settles (its cover is where the
    // member's finger is). Set after each composition from the check's cover, which is made below.
    val checkComing = remember { mutableStateOf(false) }
    val approvalOpener = remember(navController, scope) {
        ApprovalOpener(
            navController, scope, pendingApproval, stillOpen, covered = { checkComing.value }, gated = { gatedNow },
            leave = leaveGate::leave,
        )
    }
    // A request a recreated activity was still waiting to open is taken up again once the shell has its back stack.
    LaunchedEffect(approvalOpener) {
        navController.currentBackStackEntryFlow.first()
        approvalOpener.resume()
    }

    // The Notifications bell (ANDROID-PLAN 0.1.23) on every drawer screen; none while the vault is held or due (§3.6.3).
    val bell = if (gate.gated) {
        null
    } else {
        NotificationBell(feedBadge.unread, feedBadge.urgent) { navController.navigate(NotificationsRoute()) { launchSingleTop = true } }
    }
    // The approvals indicator (ANDROID-PLAN §4 "The approvals indicator", D9): every screen of the unlocked shell with a top
    // bar, detail screens too; not on Approvals or a request's screen, not over a camera or a photo, not while the vault is
    // held or the check due, not at 0.
    val open by shell.openApprovals.collectAsStateWithLifecycle()
    // Not under a call's screen either, which covers the shell. Remembered: the top bars recompose only when it changes.
    val callShown = LocalCallScreenShown.current
    // Always the list, never the single request, even at 1 (6).
    val openApprovalsList = remember(navController) { { leaveGate.leave { navController.navigateTopLevel(ApprovalsRoute) } } }
    val indicator = remember(open, gate.gated, current, callShown) {
        val on = indicatorHiddenBy(callShown) { route -> current?.hierarchy?.any { it.hasRoute(route) } == true }
        approvalsIndicator(open, gate.gated, on, openApprovalsList)
    }
    val chrome = remember(accountName, photo, bell?.unread, bell?.urgent, bell == null) {
        ShellChrome(
            accountName = accountName,
            onMenuClick = { scope.launch { drawerState.open() } },
            onAvatarClick = { showAccount = true },
            accountPhoto = photo,
            bell = bell,
        )
    }

    val onList = current?.let { d -> TopLevelDestination.entries.any { t -> d.hierarchy.any { it.hasRoute(t.routeClass) } } } ?: true
    // (ANDROID-PLAN 0.1.124) The check's "Check passed" tick is held: the check stays in front for it.
    var tickShowing by remember { mutableStateOf(false) }
    val cover = rememberOwnerCheckMode(gate, onList, inputGuard, asked, holds = { tickShowing }, heldOff = shellCover.finishing)
    SideEffect { checkComing.value = cover.coming }
    val checkMode = cover.mode
    // Release R: the owner check sent right after an unlock that cancelled a recovery did not pass; the check screen
    // shows its answer at once, so that the member's presence is recorded.
    val checkAfterCancel by gateVm.checkAfterCancel.collectAsStateWithLifecycle()
    LaunchedEffect(checkAfterCancel) {
        if (checkAfterCancel) {
            gateVm.consumeCheckAfterCancel()
            if (asked == null) asked = OwnerCheckMode.VOLUNTARY
        }
    }
    LaunchedEffect(checkMode) { if (checkMode == OwnerCheckMode.GATED) showAccount = false }
    // The check takes the focus and the keyboard from what is under it: a field that was focused (a composer, an editor)
    // must not receive what is typed for the check, nor keep the keyboard's connection (as the app lock does).
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val covered = cover.covered
    LaunchedEffect(covered) {
        if (covered) {
            // (GC #21550, 2) The daily check comes up: a request screen under it settles once it lifts.
            ApprovalsDeciding.coverUp()
            focus.clearFocus(force = true)
            keyboard?.hide()
        }
    }

    // While the check is shown, nothing of the vault under it is visible or reachable (§3.6.5).
    val underCheck = (if (checkMode != null || cover.undecided) Modifier.clearAndSetSemantics {} else Modifier)
        // A frame while it is not known whether the check waits (a new composition): nothing of the vault is drawn,
        // read out or touched.
        .then(if (cover.undecided) Modifier.alpha(0f).consumeAllPointers() else Modifier)
    // The covers the shell sees, then everything under them, the NavHost included (ShellCovers): the release gate replaces the
    // shell and lifts (#472 recheck 6, as the iPhone's #372), a call's screen comes up over it or closes (owner a, GC #21755, 1);
    // a request screen across either settles before its decisions go live, and one composed in the pass a cover goes too.
    com.vettid.feature.approvals.ShellCovers(gated = gated, call = callShown) {
        if (gated) {
            ReleaseRequiredGate(
                screen = openScreen,
                failure = releaseFailure,
                onTryAgain = gateVmRelease::tryAgain,
                onAccount = { showAccount = true },
                alarm = alarm,
                relayRefused = relayRefused,
                vaultKeys = vaultKeys,
                deletionBanner = { first ->
                    deletion?.let { d ->
                        PendingDeletionBanner(
                            d,
                            first = first,
                            onCancel = deletionVm::cancel,
                            onOpenSite = { uri.openUri(portal.trimEnd('/') + deletionPath) },
                            failure = deletionFailure,
                        )
                    }
                    deletion != null
                },
                modifier = underCheck,
            )
        } else ModalNavigationDrawer(
            drawerState = drawerState,
            modifier = underCheck,
            gesturesEnabled = drawerState.isOpen,
            drawerContent = {
                VettIdDrawerSheet(
                    sections = sections,
                    selectedKey = selectedKey(current, debugItems),
                    onItemClick = { item ->
                        scope.launch { drawerState.close() }
                        val route = TopLevelDestination.fromKey(item.key)?.route ?: debugTools.routeFor(item.key)
                        if (route != null) leaveGate.leave { navController.navigateTopLevel(route) }
                    },
                    versionLabel = stringResource(R.string.drawer_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                )
            },
        ) {
            Column(Modifier.fillMaxSize()) {
                // The clone alarm (§3.5.9): an urgent banner above every screen until it is resolved.
                val alarmShown = alarm != null && current?.hierarchy?.any { it.hasRoute(CredentialAlarmRoute::class) } != true
                if (alarmShown) {
                    UrgentBanner(
                        text = stringResource(com.vettid.feature.credential.R.string.credential_alarm_banner),
                        actionLabel = stringResource(com.vettid.feature.credential.R.string.credential_alarm_review),
                        onClick = { navController.navigate(CredentialAlarmRoute) { launchSingleTop = true } },
                        modifier = Modifier.testTag("alarm_banner"),
                    )
                }
                // A start-over requested on the portal (VAULT-MESSAGING 0.16.0 §11.11.9): until it runs or is cancelled.
                val deletionShown = deletion != null
                // Not on the screens where the member replaces the keys (or changes the credential): the notice would sit over them.
                val relayShown = relayNoticeShown(relayRefused || vaultKeys != VaultDevice.VaultKeys.FINE) { route ->
                    current?.hierarchy?.any { it.hasRoute(route) } == true
                }
                deletion?.let { d ->
                    PendingDeletionBanner(
                        d,
                        first = !alarmShown,
                        onCancel = deletionVm::cancel,
                        onOpenSite = { uri.openUri(portal.trimEnd('/') + deletionPath) },
                        failure = deletionFailure,
                    )
                }
                // Two copies of the vault may be in use, its keys can't be confirmed (§3.4.1), or the relay refused its new key
                // (0.84.0 §3.4): lasting, one at a time.
                if (relayShown) {
                    VaultKeysNotice(
                        vaultKeys,
                        relayRefused,
                        first = !alarmShown && !deletionShown,
                        onReplaceKeys = { navController.navigate(CredentialRotateRoute) { launchSingleTop = true } },
                    )
                }
                if (silentShown) {
                    VaultSilentNotice(first = !alarmShown && !deletionShown && !relayShown, onUnlockAgain = silentVm::unlockAgain)
                }
                val above = alarmShown || deletionShown || relayShown || silentShown
                OwnerCheckBanners(
                    gate,
                    first = !above,
                    onCheckNow = { asked = OwnerCheckMode.VOLUNTARY },
                    onHoldOn = gateVm::turnHoldOn,
                    onDismissNotices = gateVm::dismissNotices,
                )
                if (notifyPrompt.note) {
                    InfoBanner(
                        stringResource(R.string.notify_note),
                        Modifier.testTag("notify_note"),
                        stringResource(R.string.owner_check_notice_ok),
                        shell::noteShown,
                        statusBarPadding = !above && !gate.bannerShown(),
                    )
                }
                val bannerShown = above || gate.bannerShown() || notifyPrompt.note
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .then(if (bannerShown) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier),
                ) {
                    CompositionLocalProvider(
                        LocalInputGuard provides inputGuard,
                        LocalCheckCovered provides cover.covered,
                        LocalCheckComing provides cover.coming,
                        LocalApprovalsIndicator provides indicator,
                    ) {
                        NavHost(navController = navController, startDestination = MessagesRoute) {
                            messagesDestination(
                                chrome,
                                MessagesHost(
                                    navigate = navigate,
                                    onBack = back,
                                    onOpenConnection = { navController.navigate(ConnectionDetailRoute(it)) },
                                    onInvite = { navController.navigate(InviteRoute) },
                                ),
                            )
                            connectionsDestination(
                                chrome,
                                ConnectionsHost(
                                    navigate = navigate,
                                    onBack = back,
                                    replace = { route ->
                                        navController.popBackStack()
                                        navController.navigate(route)
                                    },
                                    onOpenConversation = { id ->
                                        navController.navigate(ConversationRoute(id)) { launchSingleTop = true }
                                    },
                                    onOpenHistory = { id -> navController.navigate(ConnectionHistoryRoute(id)) { launchSingleTop = true } },
                                    onOpenSharing = { id -> navController.navigate(ConnectionSharingRoute(id)) { launchSingleTop = true } },
                                    onOpenShared = { id -> navController.navigate(SharedWithYouRoute(id)) { launchSingleTop = true } },
                                    onNewShareRule = { id -> navController.navigate(RuleEditRoute(id)) { launchSingleTop = true } },
                                    onOpenShareRule = { id, rule ->
                                        navController.navigate(RuleEditRoute(id, rule)) { launchSingleTop = true }
                                    },
                                    onAskFor = { id ->
                                        navController.navigate(SharedWithYouRoute(id, ask = true)) { launchSingleTop = true }
                                    },
                                    onOpenVotes = { id -> navController.navigate(ConnectionVotesRoute(id)) { launchSingleTop = true } },
                                    onOpenApproval = approvalOpener::open,
                                ),
                            )
                            approvalsDestination(
                                chrome,
                                navigate = navigate,
                                onBack = back,
                                onLeaveDetail = navController::leaveApprovalDetail,
                                isFront = navController::isFrontEntry,
                                onOpenPairing = { navigate(PairRoute(held = true)) },
                                onShareLocation = { id, request ->
                                    navController.navigate(ConnectionDetailRoute(id, request)) { launchSingleTop = true }
                                },
                            )
                            walletDestinations(chrome, navigate = navigate, leave = navController::leaveEntry)
                            votesDestination(
                                chrome,
                                VotesHost(
                                    navigate = navigate,
                                    onBack = back,
                                    onOpenConnection = { navController.navigate(ConnectionDetailRoute(it)) { launchSingleTop = true } },
                                ),
                            )
                            itemsDestination(
                                chrome,
                                ItemsHost(
                                    navigate = navigate,
                                    onBack = back,
                                    replace = { route ->
                                        navController.popBackStack()
                                        navController.navigate(route)
                                    },
                                    onOpenAlarm = { navController.navigate(CredentialAlarmRoute) { launchSingleTop = true } },
                                    onOwnerCheck = { asked = OwnerCheckMode.VOLUNTARY },
                                ),
                            )
                            historyDestination(
                                chrome,
                                HistoryHost(
                                    navigate = navigate,
                                    onBack = back,
                                    onOpenConnection = { navController.navigate(ConnectionDetailRoute(it)) { launchSingleTop = true } },
                                    onOpenItem = { navController.navigate(ItemDetailRoute(it)) { launchSingleTop = true } },
                                    // A signed payment's entry opens its transaction (W2-3), while the wallet's entry is shown.
                                    onOpenTransaction = if (badges.walletShown) {
                                        { txid -> navController.openTransaction(txid) }
                                    } else {
                                        null
                                    },
                                    onOpenAlarm = { navController.navigate(CredentialAlarmRoute) { launchSingleTop = true } },
                                    onOwnerCheck = { asked = OwnerCheckMode.VOLUNTARY },
                                ),
                            )
                            devicesDestination(
                                chrome,
                                DevicesHost(
                                    navigate = navigate,
                                    onBack = back,
                                    onOpenHistory = { q -> navController.navigate(DeviceHistoryRoute(q)) { launchSingleTop = true } },
                                    onOwnerCheck = { asked = OwnerCheckMode.VOLUNTARY },
                                    onOpenAlarm = { navController.navigate(CredentialAlarmRoute) { launchSingleTop = true } },
                                ),
                            )
                            credentialDestination(
                                chrome,
                                navigate = { navController.navigate(it) },
                                onBack = { navController.popBackStack() },
                                onOwnerCheck = { asked = OwnerCheckMode.VOLUNTARY },
                            )
                            settingsDestination(
                                SettingsHost(
                                    onBack = { navController.popBackStack() },
                                    navigate = { navController.navigate(it) },
                                    // Not a drawer destination any more: Settings → Security → Credential, and back to Settings.
                                    onOpenCredential = { navController.navigate(CredentialRoute) { launchSingleTop = true } },
                                    onChangePassword = { navController.navigate(CredentialPasswordRoute) { launchSingleTop = true } },
                                    onEnableAppLock = onEnableAppLock,
                                    confirmAppLockOff = { presence.confirm(lockOffTitle, lockOffSubtitle) },
                                    onAccountClick = { showAccount = true },
                                    onOpenAccountSite = { uri.openUri(portal) },
                                    onOwnerCheck = { holdOff ->
                                        asked = if (holdOff) OwnerCheckMode.HOLD_OFF else OwnerCheckMode.VOLUNTARY
                                    },
                                    onOpenItem = { id -> navController.navigate(ItemDetailRoute(id)) { launchSingleTop = true } },
                                    onReplaceKeys = { navController.navigate(CredentialRotateRoute) { launchSingleTop = true } },
                                    bell = bell,
                                ),
                            )
                            helpDestination(onBack = { navController.popBackStack() }, bell = bell)
                            notificationsDestination(
                                NotificationsHost(
                                    onBack = back,
                                    onOpenArchived = {
                                        navController.navigate(NotificationsRoute(archived = true)) { launchSingleTop = true }
                                    },
                                    onOpen = { t ->
                                        val open = { navController.openFeedTarget(t, badges.walletShown, approvalOpener) }
                                        if (t.popsSend()) leaveGate.leave(open) else open()
                                    },
                                ),
                            )
                            debugTools.register(
                                this,
                                DebugHost(theme.mode, theme.set, onBack = { navController.popBackStack() }),
                            )
                        }
                        // (Owner b, GC #20067) A way out that would drop a typed, unsigned payment asks first.
                        if (leaveGate.pending != null && sendDraft && !callShown) {
                            WalletLeaveQuestion(onDiscard = leaveGate::discard, onCancel = leaveGate::cancel)
                        }
                    }
                }
            }
        }

        // Over the shell, never in place of it. Its own password fields are not input in progress, and its dialogs are its own.
        // A layer takes the focus and the keys it does not use, so nothing under it is typed into (as the app lock's layer);
        // Back passes, so that a check the member asked for can still be closed with it on Android 12 (API 31-32), and so do the
        // volume, headset, media and call keys (`ownerCheckLayerEats`).
        checkMode?.let { mode ->
            val layer = remember { FocusRequester() }
            CompositionLocalProvider(LocalInputGuard provides null, LocalCheckCovered provides false) {
                val keys = Modifier.focusRequester(layer).focusable().onKeyEvent { ownerCheckLayerEats(it.key) }
                Box(Modifier.fillMaxSize().testTag("owner_check_layer").then(keys)) {
                    OwnerCheckRoute(
                        mode = mode,
                        onDone = {
                            asked = null
                            cover.release()
                        },
                        onCancel = { asked = null },
                        backEnabled = !LocalCallScreenShown.current,
                        onTickShowing = { tickShowing = it },
                    )
                }
            }
            LaunchedEffect(Unit) { runCatching { layer.requestFocus() } }
        }
    }

    // Below, while the release gate replaces the shell (Rule 3), nothing navigates the shell (its NavHost is not there):
    // what waits for it waits until the gate lifts.
    LaunchedEffect(launchRoute, gated) {
        if (launchRoute != null && !gated) leaveGate.leave { navController.navigateTopLevel(launchRoute) }
    }

    // A notification's tap (ANDROID-PLAN 0.1.23): the item, read, then its target (or the list when it has none);
    // the on-phone service's own notification opens Settings → Notifications.
    val tap by shell.tap.collectAsStateWithLifecycle()
    // (GC #21550, 1) Any tap that had to wait for a screen to go away settles its request. The shell is not composed under
    // the app lock or the vault's unlock: a tap already waiting at its first take waited for one of them (or the app's
    // start); a tap that waited for the release gate is marked while the gate is up.
    val tapWait = remember { TapWait() }
    LaunchedEffect(tap, gated) {
        runTapEffect(
            tap, gated, tapWait,
            resolve = { id -> shell.openItem(id)?.let { shell.tapTarget(it) } },
            hasItem = shell::hasItem,
            consume = { shell.tapTaken(it) },
        ) { t, target, waited ->
            when (t) {
                NotificationOpenInbox.Open.Settings -> navController.navigate(NotificationSettingsRoute) { launchSingleTop = true }
                // A connection that is gone closes its own page back to where the member was.
                is NotificationOpenInbox.Open.Connection ->
                    navController.navigate(ConnectionDetailRoute(t.connectionId)) { launchSingleTop = true }
                is NotificationOpenInbox.Open.Item ->
                    if (target == null || target == FeedTarget.Sheet) {
                        navController.navigate(NotificationsRoute()) { launchSingleTop = true }
                    } else {
                        val open = { navController.openFeedTarget(target, badges.walletShown, approvalOpener, settle = waited) }
                        if (target.popsSend()) leaveGate.leave(open) else open()
                    }
            }
        }
    }

    // An invitation link the app was opened with (§6.4): the accept screen, where the member confirms.
    val inviteLink by shell.inviteLink.collectAsStateWithLifecycle()
    LaunchedEffect(inviteLink, gated) {
        if (gated) return@LaunchedEffect
        val link = inviteLink ?: return@LaunchedEffect
        shell.inviteLinkTaken()
        navController.navigate(AcceptRoute(link, opened = true)) { launchSingleTop = true }
    }

    // A scan-to-add link (GC #22684): the screen takes it from the inbox and asks before anything is fetched.
    val snackLink by shell.snackLink.collectAsStateWithLifecycle()
    LaunchedEffect(snackLink, gated) {
        if (gated || snackLink == null) return@LaunchedEffect
        navController.navigate(com.vettid.feature.items.SnackImportRoute) { launchSingleTop = true }
    }

    if (showAccount && !covered) {
        val presenceState by shell.presenceState.collectAsStateWithLifecycle()
        val presenceError by shell.presenceError.collectAsStateWithLifecycle()
        val presenceBusy by shell.presenceBusy.collectAsStateWithLifecycle()
        LaunchedEffect(Unit) { shell.presenceErrorSeen() }
        AccountSheet(
            account = account,
            portalUrl = portal,
            photo = photo,
            // Under the release gate (Rule 3) only Lock vault and what is read: no status to set, no name or profile screen.
            presence = presenceState?.takeIf { !gated }?.let { SheetPresence(it, presenceError, presenceBusy, shell::setPresenceState) },
            onDismiss = { showAccount = false },
            onLockVault = {
                showAccount = false
                onLockVault()
            },
            onChangeName = if (gated) {
                null
            } else {
                {
                    showAccount = false
                    navController.navigate(ChangeNameRoute) { launchSingleTop = true }
                }
            },
            onSharedProfile = if (gated) {
                null
            } else {
                {
                    showAccount = false
                    navController.navigate(SharedProfileRoute) { launchSingleTop = true }
                }
            },
        )
    }
}

@Composable
private fun drawerSections(badges: ShellBadges): List<List<DrawerItem>> =
    TopLevelDestination.entries
        .groupBy { it.group }
        .toSortedMap()
        .values
        .map { group ->
            group.map {
                val badge = when (it) {
                    TopLevelDestination.Approvals -> badges.approvals
                    TopLevelDestination.Messages -> badges.unread
                    TopLevelDestination.Votes -> badges.votes
                    else -> 0
                }
                DrawerItem(key = it.key, label = stringResource(it.label), icon = it.icon, badge = badge)
            }
                .filter { item -> shownInDrawer(item.key, badges) }
        }

/**
 * Whether the drawer lists the entry [key]. The Votes entry shows only with a vote or a connection to connect again
 * (ANDROID-PLAN 0.1.102: no empty screen); the Wallet entry only when the vault has wallets (never in a build without the
 * wallet). Every other entry, Location included, is always listed: the drawer exists only while the vault is open and no
 * release update is required, and the owner check covers it.
 */
internal fun shownInDrawer(key: String, badges: ShellBadges): Boolean = when (key) {
    TopLevelDestination.Votes.key -> badges.votesShown
    TopLevelDestination.Wallet.key -> badges.walletShown
    else -> true
}

private fun selectedKey(current: NavDestination?, debugItems: List<DrawerItem>): String? {
    if (current == null) return null
    fun isCurrent(routeClass: kotlin.reflect.KClass<*>) = current.hierarchy.any { it.hasRoute(routeClass) }
    val topLevel = TopLevelDestination.entries.firstOrNull { isCurrent(it.routeClass) }?.key
    return topLevel ?: debugItems.firstOrNull { item ->
        debugTools.routeFor(item.key)?.let { isCurrent(it::class) } ?: false
    }?.key
}

/** The screen in front as the notifications see it: the Notifications list, or a screen an item opens. */
private fun visibleOf(e: NavBackStackEntry?): Visible? {
    val d = e?.destination ?: return null
    return when {
        d.hasRoute(NotificationsRoute::class) -> Visible.Notifications
        d.hasRoute(ConversationRoute::class) -> Visible.Target(FeedTarget.Conversation(e.toRoute<ConversationRoute>().connectionId))
        d.hasRoute(ApprovalDetailRoute::class) -> Visible.Target(FeedTarget.ApprovalEntry(e.toRoute<ApprovalDetailRoute>().key))
        d.hasRoute(ConnectionDetailRoute::class) -> Visible.Target(FeedTarget.Connection(e.toRoute<ConnectionDetailRoute>().connectionId))
        d.hasRoute(VoteRoute::class) -> e.toRoute<VoteRoute>().let { Visible.Target(FeedTarget.Vote(it.connectionId, it.proposalId)) }
        else -> null
    }
}

/**
 * Opens a transaction. Not single-top: a second `wallet.signed` tap while another transaction is in front would reuse that screen's
 * view model (it is keyed by the back stack entry) and keep showing the first. The one in front is popped, and the new one gets its own
 * entry and view model.
 */
internal fun NavHostController.openTransaction(txid: String) {
    if (currentDestination?.hasRoute(TransactionRoute::class) == true) popBackStack()
    navigate(TransactionRoute(txid))
}

/**
 * Opens the request [key] (ANDROID-PLAN §4 "The approvals indicator" 9, "Navigation"). A request screen in front that shows the
 * same request is kept; one that shows another is replaced (one navigation that pops it, not single-top: single-top would keep
 * that screen's entry and view model, and so the request the member did not tap). Over a screen that holds taps
 * ([ApprovalsDeciding]: its answer is on its way) it opens once that answer has settled or the screen is no longer in front,
 * and only while the shell is not [gated] (else when it no longer is), through [scope]; then it decides again. A later open
 * replaces a waiting one. The waiting request is kept in [pending] (saved with the shell's state), so a recreation of the
 * activity does not drop it: [resume] takes it up again. Without a scope it opens at once.
 */
internal class ApprovalOpener(
    private val nav: NavHostController,
    private val scope: CoroutineScope?,
    private val pending: MutableState<String?> = mutableStateOf(null),
    /** Whether the request is still waiting (listed); a tap that waited opens the Approvals list instead when not. */
    private val stillOpen: (String) -> Boolean = { true },
    /** (GC #21519, #21550) Whether the daily check covers the shell or is about to: an opening then settles. */
    private val covered: () -> Boolean = { false },
    /** (Owner b, GC #20067) The list, a top-level route, pops Send: it goes through the shell's [LeaveGate]. */
    private val leave: (() -> Unit) -> Unit = { it() },
    /** Whether the release gate is up: nothing opens until it lifts (its NavHost is not there); then it settles (GC #21550). */
    private val gated: () -> Boolean = { false },
) {
    private var waiting: Job? = null

    /**
     * Takes up a request a recreated shell was still waiting to open: only if it is still waiting (§4 9 "Locked"), else the
     * Approvals list, as after a wait.
     */
    fun resume() {
        val key = pending.value ?: return
        val front = nav.approvalEntryInFront()
        when {
            // The screen in front still holds an answer on its way (or the shell is gated): wait as a tap does, and decide then.
            // The same request in front: kept as it is (its typed password and choices stay), settling or not.
            front != null && front.key == key && !gated() -> pending.value = null
            // (#472 recheck 3) A pending request has waited by definition (a held screen, the gate, the lock): it settles.
            front != null && front.key != key && ApprovalsDeciding.isHeld(front.key) || gated() -> open(key, swapped = true)
            stillOpen(key) -> open(key, swapped = true)
            else -> openList()
        }
    }

    /** The request is no longer waiting: the Approvals list, as the feed opens it. */
    private fun openList() {
        pending.value = null
        leave { nav.navigateTopLevel(ApprovalsRoute) }
    }

    /**
     * [swapped]: the new screen settles first (its decisions wait 1 s): it is opened after waiting for a held screen's
     * answer (GC #20745), or after waiting for the app lock or the daily check to lift (GC #21519), so it appears where
     * the member's finger may still be.
     */
    fun open(key: String, swapped: Boolean = false) {
        waiting?.cancel()
        waiting = null
        pending.value = null
        val front = nav.approvalEntryInFront()
        val holding = front?.takeIf { it.key != key && ApprovalsDeciding.isHeld(it.key) }
        // (GC #21550, 1) A wait for the daily check or the release gate settles the request it opens.
        val coveredAtTap = covered() || gated()
        if (scope == null || (holding == null && !gated())) {
            nav.openApprovalNow(key, swapped || coveredAtTap)
            return
        }
        pending.value = key
        waiting = scope.launch {
            if (holding != null) {
                // Until that screen no longer holds taps, or it is no longer in front: a top-level navigation saves its entry
                // rather than clearing it, and its hold would then outlast the screen the member can see.
                merge(
                    ApprovalsDeciding.held.filter { !ApprovalsDeciding.isHeld(holding.key) },
                    nav.currentBackStackEntryFlow.filter { it.id != holding.entryId },
                ).first()
            }
            snapshotFlow { gated() }.first { !it }
            waiting = null
            // §4 9 "Locked": after the wait, that request only if it is still open, else the list. Decided again with the screen
            // now in front, which may hold taps too.
            // It replaces the screen it waited for, or the lock or daily check that just lifted, under the member's finger: that
            // opening settles first.
            if (stillOpen(key)) open(key, swapped || holding != null || coveredAtTap) else openList()
        }
    }
}

/** A request's screen in front: its back stack entry and the request it shows. */
private data class ApprovalInFront(val entryId: String, val key: String, val swapped: Boolean = false)

/** The request screen in front, or null when the screen in front is not a request's. */
private fun NavHostController.approvalEntryInFront(): ApprovalInFront? =
    currentBackStackEntry?.takeIf { it.destination.hasRoute(ApprovalDetailRoute::class) }
        ?.let { e -> e.toRoute<ApprovalDetailRoute>().let { ApprovalInFront(e.id, it.key, it.swapped) } }

internal fun NavHostController.openApprovalNow(key: String, swapped: Boolean = false) {
    val front = approvalEntryInFront()
    when {
        front == null -> navigate(ApprovalDetailRoute(key, swapped))
        // The same request, kept; but one that must settle (its tap waited for a cover, GC #21519) replaces a live one,
        // never one whose answer is on its way, and goes over one that shows its outcome (as for another request).
        front.key == key -> when {
            !swapped || front.swapped || ApprovalsDeciding.isHeld(key) -> Unit
            ApprovalsDeciding.showsOutcome(key) -> navigate(ApprovalDetailRoute(key, true))
            else -> {
                val replaced = currentBackStackEntry?.destination?.id ?: return
                navigate(ApprovalDetailRoute(key, true)) { popUpTo(replaced) { inclusive = true } }
            }
        }
        // A screen that shows what its answer came to (a failure, a result) stays under the new one: Back shows it.
        ApprovalsDeciding.showsOutcome(front.key) -> navigate(ApprovalDetailRoute(key, swapped))
        else -> {
            val replaced = currentBackStackEntry?.destination?.id ?: return
            navigate(ApprovalDetailRoute(key, swapped)) { popUpTo(replaced) { inclusive = true } }
        }
    }
}

/**
 * The screen a notification opens (ANDROID-PLAN 0.1.23, 4); the sheet is the Notifications screen's own. [settle]: a
 * request it opens settles first (its tap waited for a screen to go away, GC #21550).
 */
internal fun NavHostController.openFeedTarget(
    t: FeedTarget,
    walletShown: Boolean = false,
    approvals: ApprovalOpener? = null,
    settle: Boolean = false,
) {
    when (t) {
        is FeedTarget.ApprovalEntry -> if (approvals != null) approvals.open(t.key, settle) else openApprovalNow(t.key, settle)
        FeedTarget.Connections -> navigateTopLevel(ConnectionsRoute)
        FeedTarget.History -> navigateTopLevel(HistoryRoute)
        FeedTarget.Security -> navigateTopLevel(SettingsRoute)
        // ANDROID-PLAN 0.1.124: Settings, then Advanced security at the row, and Back returns to Settings: whatever the Settings
        // tab's restored stack had over Settings (another Advanced security, Credential, ...) is popped first.
        is FeedTarget.AdvancedSecurity -> {
            navigateTopLevel(SettingsRoute)
            popBackStack<SettingsRoute>(inclusive = false)
            navigate(AdvancedSecurityRoute(t.row))
        }
        FeedTarget.Approvals -> navigateTopLevel(ApprovalsRoute)
        FeedTarget.VoteList -> navigateTopLevel(VotesRoute)
        is FeedTarget.WalletLimits, is FeedTarget.WalletTransaction -> openWalletTarget(t, walletShown)
        else -> feedRoute(t)?.let { navigate(it) { launchSingleTop = true } }
    }
}

/**
 * A wallet's Spending limits or a transaction: they exist only in a build with the wallet, and while its entry is shown; else
 * the Notifications list.
 */
private fun NavHostController.openWalletTarget(t: FeedTarget, walletShown: Boolean) {
    when {
        !walletShown -> navigate(NotificationsRoute()) { launchSingleTop = true }
        t is FeedTarget.WalletLimits -> navigate(SpendingLimitsRoute(t.walletId)) { launchSingleTop = true }
        t is FeedTarget.WalletTransaction -> openTransaction(t.txid)
    }
}

@Suppress("CyclomaticComplexMethod") // one route per target
private fun feedRoute(t: FeedTarget): Any? = when (t) {
    is FeedTarget.Connection -> ConnectionDetailRoute(t.connectionId)
    is FeedTarget.Conversation -> ConversationRoute(t.connectionId)
    is FeedTarget.SharedWithYou -> SharedWithYouRoute(t.connectionId)
    is FeedTarget.ShareRule -> RuleEditRoute(t.connectionId, t.ruleId)
    is FeedTarget.Item -> ItemDetailRoute(t.itemId)
    is FeedTarget.Vote -> VoteRoute(t.connectionId, t.proposalId)
    FeedTarget.Devices -> VaultStatusRoute
    FeedTarget.DeviceList -> DevicesRoute
    FeedTarget.Pairing -> PairRoute(held = true)
    is FeedTarget.Device -> DeviceRoute(t.deviceId)
    FeedTarget.Alarm -> CredentialAlarmRoute
    FeedTarget.Credential -> CredentialRoute
    else -> null
}

/**
 * Leaves the approval screen of the back stack entry [entryId] after a decision, an expiry or Back. Once per entry: a
 * second call (the top-bar arrow tapped while the popped screen still animates out, or the effect that closes a decided
 * screen) finds another entry in front and does nothing, instead of popping the screen below it (an empty NavHost is the
 * blank screen the owner saw after Deny, 2026-10-27). Normally it returns to the screen the member came from; with
 * nothing under the approval it is replaced by the Approvals list.
 */
internal fun NavHostController.leaveApprovalDetail(entryId: String) {
    val entry = currentBackStackEntry ?: return
    if (entry.id != entryId) return
    if (previousBackStackEntry == null) {
        navigate(ApprovalsRoute) {
            popUpTo(entry.destination.id) { inclusive = true }
            launchSingleTop = true
        }
    } else {
        popBackStack()
    }
}

/** Leaves the screen of the back stack entry [entryId] (once: a second call finds another entry in front and does nothing). */
internal fun NavHostController.leaveEntry(entryId: String) {
    if (currentBackStackEntry?.id == entryId) popBackStack()
}

/**
 * The wallet's screens that hold a recovery phrase or a password to spend ([NewWalletRoute], [ImportWalletRoute],
 * [BackupRoute], [SendRoute], and the memory-only [TransactionsRoute] and [TransactionRoute]) are never
 * saved with the stack: leaving them by the drawer or a notification pops them, so
 * their view model (and the words or the password) goes. Only where the graph has them: a build without the wallet has
 * neither, and popping a route the graph does not know throws.
 */
internal fun NavHostController.popWalletSecrets() {
    popIfInGraph<NewWalletRoute>()
    popIfInGraph<ImportWalletRoute>()
    popIfInGraph<BackupRoute>()
    popIfInGraph<SendRoute>()
    // Transactions are memory only (W2-3): no saved state keeps their view models alive behind another screen.
    popIfInGraph<TransactionsRoute>()
    popIfInGraph<TransactionRoute>()
}

private inline fun <reified T : Any> NavHostController.popIfInGraph() {
    if (graph.findNode<T>() != null) popBackStack<T>(inclusive = true)
}

/** Drawer navigation: one copy of each top-level screen, state saved per destination. */
internal fun NavHostController.navigateTopLevel(route: Any) {
    // The pairing is never saved with the stack (state saving keeps the screen's view model alive, and with it a pairing
    // nobody answers): leaving it by the drawer or a notification pops it, which rejects it.
    popBackStack<PairRoute>(inclusive = true)
    // Scan to add items holds secret values not yet added: never saved with the stack either.
    popIfInGraph<com.vettid.feature.items.SnackImportRoute>()
    popWalletSecrets()
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

/** Takes every touch before the content under it sees it (the hidden frame in which nothing is yet decided). */
private fun Modifier.consumeAllPointers(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
    }
}

/**
 * Where the approvals indicator is never shown (ANDROID-PLAN §4 "The approvals indicator" 2): Approvals and an entry, a
 * request being compared or answered (an accepted invitation's safety code, a pairing), the full-screen camera and photo,
 * and the flows its tap must not leave midway: the wallet's flows that [popWalletSecrets] pops (a wallet being made or
 * imported with its limit, a phrase being backed up, a payment being reviewed and signed, which Back is held for), and a
 * move to a new phone (every other way out of it rejects the transfer). A screen Send opens on top of itself (Backup,
 * the chain server, Spending limits) keeps it: its tap pops Send too, but the signing, the broadcast and a limit's raise or
 * lower (with the showing of the vault's answer) finish whatever happens to the screen, and a signed payment stays for the
 * next Send. The profile photo's camera,
 * inside its screen, clears it itself.
 */
internal val INDICATOR_HIDDEN_ON: List<kotlin.reflect.KClass<*>> = listOf(
    ApprovalsRoute::class,
    ApprovalDetailRoute::class,
    AcceptRoute::class,
    PairRoute::class,
    ScanRoute::class,
    PhotoViewerRoute::class,
    NewWalletRoute::class,
    ImportWalletRoute::class,
    BackupRoute::class,
    SendRoute::class,
    TransferOutRoute::class,
    // Scan to add items: the indicator's tap would pop it with values not yet added.
    com.vettid.feature.items.SnackImportRoute::class,
)

/**
 * Whether the indicator is to be hidden for a route ([approvalsIndicator]'s `on`): every route while a call's screen covers the
 * shell ([callShown]), else the current destination's own ([onRoute]).
 */
internal fun indicatorHiddenBy(
    callShown: Boolean,
    onRoute: (kotlin.reflect.KClass<*>) -> Boolean,
): (kotlin.reflect.KClass<*>) -> Boolean = { route -> callShown || onRoute(route) }

/**
 * The indicator the shell provides (2, 8): none while the vault is held or the check due ([gated]), on a screen of
 * [INDICATOR_HIDDEN_ON] ([on] tells whether the current destination is that route), or at 0.
 */
internal fun approvalsIndicator(
    open: OpenApprovals,
    gated: Boolean,
    on: (kotlin.reflect.KClass<*>) -> Boolean,
    onClick: () -> Unit,
): ApprovalsIndicator? =
    if (gated || open.count <= 0 || INDICATOR_HIDDEN_ON.any(on)) {
        null
    } else {
        ApprovalsIndicator(
            count = open.count,
            critical = open.critical != null,
            urgent = open.critical?.urgent == true,
            deadline = open.critical?.deadline,
            // A name the connection or device chose: isolated, as everywhere it is spoken (11).
            label = open.critical?.label?.let(AccountNames::isolate),
            onClick = onClick,
        )
    }
