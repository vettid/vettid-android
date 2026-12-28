package com.vettid.feature.messages

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.automirrored.outlined.CallMade
import androidx.compose.material.icons.automirrored.outlined.CallReceived
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.vettid.core.data.account.AccountNames
import com.vettid.core.data.social.AuthContext
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.data.social.ConversationSummary
import com.vettid.core.data.social.MessageInfo
import com.vettid.core.data.social.MessageOutcome
import com.vettid.core.data.vault.CredentialRequired
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.messageRes
import com.vettid.core.data.vault.vaultCode
import com.vettid.core.ui.components.HoldsInput
import com.vettid.core.ui.components.LocalCallScreenShown
import com.vettid.core.ui.components.LocalCheckComing
import com.vettid.core.ui.components.BottomFloatingControls
import com.vettid.core.data.presence.PresenceReading
import com.vettid.core.data.presence.PresenceText
import com.vettid.core.ui.components.CenteredTitle
import com.vettid.core.ui.components.ConfirmDialog
import com.vettid.core.ui.components.DayDivider
import com.vettid.core.ui.components.DetailScaffold
import com.vettid.core.ui.components.DropdownMenu
import com.vettid.core.ui.components.EmptyState
import com.vettid.core.ui.components.FloatingFilterChip
import com.vettid.core.ui.components.MessageBubble
import com.vettid.core.ui.components.NoticeCard
import com.vettid.core.ui.components.NoticeKind
import com.vettid.core.ui.components.ShellChrome
import com.vettid.core.ui.components.TileStyle
import com.vettid.core.ui.components.TopLevelScaffold
import com.vettid.core.ui.components.WithoutApprovalsIndicatorWhile
import com.vettid.core.ui.components.rememberTopBarSearch
import com.vettid.core.ui.components.VettIdFab
import com.vettid.core.ui.components.VettIdListRow
import com.vettid.core.data.calls.CallHistoryEntry
import com.vettid.core.ui.format.Times
import com.vettid.core.ui.format.failureText
import com.vettid.core.ui.theme.Spacing
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

/** Type-safe navigation route of the Messages screen. */
@Serializable
data object MessagesRoute

/** A conversation with one connection. */
@Serializable
data class ConversationRoute(val connectionId: String) {
    companion object {
        /** The SavedStateHandle key of [connectionId]. */
        const val ARG = "connectionId"
    }
}

/** The compose button's connection picker. */
@Serializable
data object NewMessageRoute

/** What the Messages screens ask the app shell for. */
data class MessagesHost(
    val navigate: (Any) -> Unit,
    val onBack: () -> Unit,
    /** The connection's detail screen (connections feature). */
    val onOpenConnection: (String) -> Unit,
    /** Invite a connection (connections feature). */
    val onInvite: () -> Unit,
)

/** Registers the Messages destinations. */
fun NavGraphBuilder.messagesDestination(chrome: ShellChrome, host: MessagesHost) {
    composable<MessagesRoute> {
        val vm: MessagesViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        MessagesScreen(
            state = state,
            chrome = chrome,
            onUnreadOnly = vm::setUnreadOnly,
            onQuery = vm::setQuery,
            onOpen = { host.navigate(ConversationRoute(it)) },
            onCompose = { host.navigate(NewMessageRoute) },
            onInvite = host.onInvite,
            onRetry = vm::refresh,
        )
    }
    composable<ConversationRoute> {
        val vm: ConversationViewModel = hiltViewModel()
        // Presence is asked only while the conversation is shown (a question counts as activity).
        LifecycleEventEffect(Lifecycle.Event.ON_START) { vm.setVisible(true) }
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.setVisible(false) }
        val state by vm.uiState.collectAsStateWithLifecycle()
        ConversationScreen(
            state = state,
            actions = ConversationActions(
                onBack = host.onBack,
                onDraft = vm::setDraft,
                onSend = vm::send,
                onLongPress = vm::askDelete,
                onConfirmDelete = vm::confirmDelete,
                onDisplayed = vm::onDisplayed,
                onSeeable = vm::setSeeable,
                onLookedAt = vm::onLookedAt,
                onDeleteAll = vm::askDeleteAll,
                onConfirmDeleteAll = vm::confirmDeleteAll,
                onCancelDeleteAll = vm::cancelDeleteAll,
                onDismissError = vm::dismissError,
                onDetails = { host.onOpenConnection(state.connectionId) },
                onCall = vm::call,
                onVideoCall = vm::callVideo,
                onLoadOlder = vm::loadOlder,
                photos = PhotoActions(
                    onTakePhoto = vm::startCapture,
                    onPicked = vm::onPicked,
                    onShot = vm::onShot,
                    onCloseCamera = vm::stopCapture,
                    onCaption = vm::setPhotoCaption,
                    onSend = vm::sendPhotos,
                    onCancel = vm::cancelPhotos,
                    onDismissProblem = vm::dismissPhotoProblem,
                    onOpen = { host.navigate(PhotoViewerRoute(state.connectionId, it)) },
                    thumbnail = vm::thumbnail,
                    generation = state.photoGeneration,
                ),
            ),
        )
    }
    composable<PhotoViewerRoute> {
        val vm: PhotoViewerViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        PhotoViewerScreen(state, onBack = host.onBack, onRetry = vm::load)
    }
    composable<NewMessageRoute> {
        val vm: NewMessageViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        NewMessageScreen(state, onBack = host.onBack, onPick = { host.navigate(ConversationRoute(it)) }, onInvite = host.onInvite)
    }
}

/** Messages (ANDROID-PLAN §4, Proton's inbox): one row per connection with its latest message. */
@Composable
@Suppress("CyclomaticComplexMethod") // one branch per list state
fun MessagesScreen(
    state: MessagesUiState,
    chrome: ShellChrome,
    modifier: Modifier = Modifier,
    onUnreadOnly: (Boolean) -> Unit = {},
    onOpen: (String) -> Unit = {},
    onCompose: () -> Unit = {},
    onInvite: () -> Unit = {},
    onRetry: () -> Unit = {},
    onQuery: (String) -> Unit = {},
) {
    val search = rememberTopBarSearch(
        state.query,
        onQuery,
        label = stringResource(R.string.messages_search_open),
        placeholder = stringResource(R.string.messages_search),
    )
    TopLevelScaffold(
        title = stringResource(R.string.messages_title),
        chrome = chrome,
        modifier = modifier,
        search = search.takeIf { state.searchable },
        overlay = {
            BottomFloatingControls(
                start = {
                    FloatingFilterChip(
                        label = stringResource(R.string.messages_filter),
                        selected = state.unreadOnly,
                        onSelectedChange = onUnreadOnly,
                    )
                },
                end = {
                    VettIdFab(
                        icon = if (state.noConnections) Icons.Outlined.PersonAdd else Icons.Outlined.Edit,
                        contentDescription = stringResource(if (state.noConnections) R.string.messages_invite else R.string.messages_add),
                        onClick = if (state.noConnections) onInvite else onCompose,
                    )
                },
            )
        },
    ) {
        val error = state.error
        when {
            state.loading && state.conversations.isEmpty() -> Loading()
            error != null && state.conversations.isEmpty() -> ErrorState(error, onRetry, state.errorCode)
            state.conversations.isEmpty() && state.query.isNotBlank() -> EmptyState(
                icon = Icons.Outlined.Search,
                title = stringResource(R.string.messages_no_match_title),
                body = stringResource(R.string.messages_no_match_body),
                modifier = Modifier.testTag("messages_no_match"),
            )
            state.conversations.isEmpty() -> EmptyState(
                icon = Icons.Outlined.ChatBubbleOutline,
                title = stringResource(if (state.unreadOnly) R.string.messages_empty_unread_title else R.string.messages_empty_title),
                body = stringResource(
                    when {
                        state.unreadOnly -> R.string.messages_empty_unread_body
                        state.noConnections -> R.string.messages_empty_no_connections
                        else -> R.string.messages_empty_body
                    },
                ),
            )
            else -> Column(Modifier.fillMaxSize()) {
                // Above the list, not in it: an item inserted above a scrolled LazyColumn lands off screen, and a hidden
                // failure is a silent one.
                // A reload runs and rows exist: loading, not failed.
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("messages_reloading"))
                // The daily check is due: the rows are what this phone knows; the list reads again when it passes.
                if (error == FailureKind.OWNER_CHECK_REQUIRED) {
                    MessagesHeldNotice(Modifier.padding(horizontal = Spacing.gutter, vertical = Spacing.s))
                }
                // Some threads could not be read: the rows are what this phone has, and the failure has its retry.
                // Not while a retry runs: the bar shows instead of the old failure.
                if (error != null && error != FailureKind.OWNER_CHECK_REQUIRED && !state.loading) {
                    ErrorNotice(error, onRetry, state.errorCode, Modifier.padding(horizontal = Spacing.gutter, vertical = Spacing.s))
                }
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth().testTag("conversations"),
                    contentPadding = PaddingValues(bottom = LIST_BOTTOM),
                ) {
                    items(state.conversations, key = { it.connection.id }) { c ->
                        ConversationRow(c, onClick = { onOpen(c.connection.id) })
                    }
                }
            }
        }
    }
}

/**
 * A conversation row's preview (§10.8 step 6): the first line that shows something, cleaned and isolated; "Photo" for a
 * photo with nothing to show; otherwise nothing, and then not even the "You: " label ([you] adds it).
 */
internal fun previewLine(text: String, outgoing: Boolean, hasPhoto: Boolean, photo: String, you: (String) -> String): String {
    val line = AccountNames.firstLineIsolated(text) ?: photo.takeIf { hasPhoto } ?: return ""
    return if (outgoing) you(line) else line
}

@Composable
private fun ConversationRow(c: ConversationSummary, onClick: () -> Unit) {
    val name = AccountNames.isolateOrNull(c.connection.displayName) ?: stringResource(R.string.messages_name_not_shared)
    // The first line that shows something, cleaned and isolated (§10.8 "Showing received text", step 6); "You: " is ours.
    // A photo with nothing to show says "Photo"; any other text with nothing to show leaves out the line and its "You: ".
    val photo = stringResource(R.string.messages_preview_photo)
    val context = androidx.compose.ui.platform.LocalResources.current
    val preview = c.last?.let { m ->
        previewLine(m.text, m.outgoing, m.attachment != null, photo) { context.getString(R.string.messages_preview_you, it) }
    } ?: if (c.loaded) stringResource(R.string.messages_preview_none) else "" // not read yet: nothing, never "No messages yet"
    val unread = c.unread > 0
    VettIdListRow(
        title = name,
        supporting = if (unread) {
            if (preview.isEmpty()) {
                pluralStringResource(R.plurals.messages_row_unread_bare, c.unread, c.unread)
            } else {
                pluralStringResource(R.plurals.messages_row_unread, c.unread, c.unread, preview)
            }
        } else {
            preview
        },
        meta = c.last?.let { Times.short(it.sentAt) },
        tileName = AccountNames.cleaned(name) ?: name,
        tileStyle = if (c.connection.favorite) TileStyle.Favorite else TileStyle.Connection,
        emphasized = unread,
        onClick = onClick,
        modifier = Modifier.testTag("conversation_${c.connection.id}"),
        tilePhoto = com.vettid.core.ui.components.rememberProfilePhoto(c.connection.photo),
    )
}

/** An empty chat with someone out of reach: opened from their page, to read only. */
@Composable
private fun NoMessagesYet() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(stringResource(R.string.messages_preview_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Loading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun ErrorState(kind: FailureKind, onRetry: () -> Unit, shownCode: String? = null) {
    Column(Modifier.fillMaxSize().padding(Spacing.xl), verticalArrangement = Arrangement.Center) {
        if (kind == FailureKind.OWNER_CHECK_REQUIRED) {
            MessagesHeldNotice()
        } else {
            ErrorNotice(kind, onRetry, shownCode)
        }
    }
}

@Composable
private fun ErrorNotice(kind: FailureKind, onRetry: () -> Unit, shownCode: String?, modifier: Modifier = Modifier) {
    NoticeCard(
        kind = NoticeKind.WARNING,
        title = stringResource(R.string.messages_error_title),
        body = failureText(kind.messageRes(), kind.vaultCode(shownCode)),
        modifier = modifier.testTag("messages_error"),
        actions = { TextButton(onClick = onRetry) { Text(stringResource(R.string.messages_retry)) } },
    )
}

/** The vault holds requests while the daily owner check is due: said to be held, not failed; nothing to retry. */
@Composable
internal fun MessagesHeldNotice(modifier: Modifier = Modifier) {
    NoticeCard(
        kind = NoticeKind.INFO,
        title = stringResource(R.string.messages_held_title),
        body = stringResource(R.string.messages_held_body),
        actions = null,
        modifier = modifier.testTag("messages_held_notice"),
    )
}

/** What the conversation screen can ask for. */
data class ConversationActions(
    val onBack: () -> Unit = {},
    val onDraft: (String) -> Unit = {},
    val onSend: () -> Unit = {},
    val onLongPress: (MessageInfo?) -> Unit = {},
    val onConfirmDelete: () -> Unit = {},
    /** The rows on the screen now, by key (a message's is its id): what the member has seen of the conversation. */
    val onDisplayed: (List<String>) -> Unit = {},
    /** Whether the chat can be seen: on the screen, the app in the foreground, nothing over it. */
    val onSeeable: (Boolean) -> Unit = {},
    /** The list has scrolled to [ConversationUiState.lookAt]. */
    val onLookedAt: (String) -> Unit = {},
    /** The menu's "Delete conversation", and the answers to its question. */
    val onDeleteAll: () -> Unit = {},
    val onConfirmDeleteAll: () -> Unit = {},
    val onCancelDeleteAll: () -> Unit = {},
    val onDismissError: () -> Unit = {},
    val onDetails: () -> Unit = {},
    /** The call button (builds and vaults with calls). */
    val onCall: () -> Unit = {},
    /** (C4) The video call button, beside the call button. */
    val onVideoCall: () -> Unit = {},
    /** The list reached its top while older messages remain (§10.5.2). */
    val onLoadOlder: () -> Unit = {},
    /** Photo attachments (ANDROID-PLAN 0.1.39). */
    val photos: PhotoActions = PhotoActions(),
)

/** A conversation (ANDROID-PLAN §4): bubbles by day, the reply field at the bottom. */
@Composable
@Suppress("CyclomaticComplexMethod") // one branch per notice of the conversation
fun ConversationScreen(state: ConversationUiState, actions: ConversationActions, modifier: Modifier = Modifier) {
    val name = AccountNames.isolateOrNull(state.connection?.displayName) ?: stringResource(R.string.messages_name_not_shared)
    val listState = rememberLazyListState()
    val hidden = underACover(state)
    TellSeeable(hidden, actions.onSeeable)
    // To the newest entry when one is added at the end, a message or a call (calls are their own list, and may load
    // after the messages), not when an older page is added at the top (§10.5.2): the list keeps its place then, by
    // the items' keys.
    LaunchedEffect(state.messages.lastOrNull()?.messageId, state.calls.maxByOrNull { it.startedAt }?.callId) {
        val last = listState.layoutInfo.totalItemsCount - 1
        if (last > 0) listState.animateScrollToItem(last)
    }
    // "Calls may be out of date" comes as the list's last item: into view when it comes, if the member was at the end
    // (once the frame with it has been laid out); a member reading further up keeps their place. Only when it comes, not
    // when the screen comes back with it already there (a rotation, a return from a call).
    var staleSeen by rememberSaveable { mutableStateOf(state.callsStale) }
    LaunchedEffect(state.callsStale) {
        val came = CallsStaleScroll.came(staleSeen, state.callsStale)
        staleSeen = state.callsStale
        if (!came) return@LaunchedEffect
        val before = listState.layoutInfo
        val atEnd = CallsStaleScroll.atEnd(before.visibleItemsInfo.lastOrNull()?.index, before.totalItemsCount)
        withFrameNanos { }
        val last = listState.layoutInfo.totalItemsCount - 1
        if (atEnd && last > 0) listState.animateScrollToItem(last)
    }
    // The line of a connection out of reach, or of messages held, takes room from the list: the newest message's status, which
    // it speaks of, stays in view the same way.
    val line = state.outOfReachLine || state.relayHeldLine
    var lineSeen by rememberSaveable { mutableStateOf(line) }
    // Judged as the line comes, before the list is laid out smaller.
    val endInView = remember(line) { Snapshot.withoutReadObservation { listState.layoutInfo.endInView() } }
    LaunchedEffect(line) {
        val came = CallsStaleScroll.came(lineSeen, line)
        lineSeen = line
        if (!came || !endInView) return@LaunchedEffect
        withFrameNanos { }
        val last = listState.layoutInfo.totalItemsCount - 1
        // To the end of the last item, not its start: a tall photo or a long text can be higher than the list.
        if (last >= 0) listState.animateScrollToItem(last, PAST_THE_END)
    }
    // The camera and the photo draft cover the conversation: no approvals indicator under them (ANDROID-PLAN §4
    // "The approvals indicator" 2).
    val covered = state.capturing || state.photoDraft != null
    WithoutApprovalsIndicatorWhile(hidden = covered) {
        DetailScaffold(
            onBackClick = actions.onBack,
            modifier = modifier.imePadding(),
            actions = {
                if (state.callShown) {
                    // Calls off: TalkBack reads why on the button itself, as the line under the name says.
                    val off = (AccountNames.isolateOrNull(state.connection?.firstName) ?: name)
                        .let { stringResource(R.string.messages_calls_off, it) }
                        .takeIf { state.callsOff }
                    IconButton(
                        onClick = actions.onCall,
                        enabled = state.callEnabled,
                        modifier = Modifier
                            .testTag("conversation_call")
                            .semantics { off?.let { stateDescription = it } },
                    ) {
                        Icon(Icons.Outlined.Call, contentDescription = stringResource(R.string.messages_call))
                    }
                    // (GC #21845 item 4) Only on a phone with a usable camera.
                    if (state.videoCalls) {
                        IconButton(
                            onClick = actions.onVideoCall,
                            enabled = state.callEnabled,
                            modifier = Modifier
                                .testTag("conversation_video_call")
                                .semantics { off?.let { stateDescription = it } },
                        ) {
                            Icon(Icons.Outlined.Videocam, contentDescription = stringResource(R.string.messages_video_call))
                        }
                    }
                }
                IconButton(onClick = actions.onDetails) {
                    Icon(Icons.Outlined.Info, contentDescription = stringResource(R.string.messages_cd_details, name))
                }
                if (state.canDeleteAll) ConversationMenu(actions.onDeleteAll)
            },
            overlay = {
                // Photos picked or taken, then the camera (ANDROID-PLAN 0.1.39): over the whole conversation.
                val draft = state.photoDraft
                when {
                    draft != null -> PhotoDraftOverlay(draft, name, actions.photos)
                    state.capturing -> PhotoCaptureOverlay(actions.photos)
                }
            },
        ) {
            Column(Modifier.fillMaxSize()) {
                CenteredTitle(name)
                // The same line as the connection's page, smaller (ANDROID-PLAN §4 "Presence"); asked when the conversation opens.
                state.presence?.let { ConversationPresenceLine(it) }
                if (state.callShown && state.callsOff) {
                    // (C2) The call button is disabled: why, and where to turn calls on, under the title, without a tap.
                    val first = AccountNames.isolateOrNull(state.connection?.firstName) ?: name
                    Text(
                        stringResource(R.string.messages_calls_off, first),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.gutter, vertical = Spacing.xs)
                            .testTag("conversation_calls_off"),
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        state.loading && state.messages.isEmpty() -> Loading()
                        // Nothing can be sent: no "Say hello", and nothing at all over a failed load (its notice says so).
                        state.messages.isEmpty() && state.calls.isEmpty() && state.connection?.state == ConnectionState.STALE ->
                            if (state.error == null) NoMessagesYet()
                        state.messages.isEmpty() && state.calls.isEmpty() -> EmptyState(
                            icon = Icons.Outlined.ChatBubbleOutline,
                            title = stringResource(R.string.messages_conversation_empty_title),
                            body = stringResource(R.string.messages_conversation_empty_body, name),
                        )
                        else -> MessageList(state, name, listState, hidden, actions)
                    }
                }
                val error = state.error
                if (error != null) {
                    // "Services can't do that." stands alone, without the screen's generic title.
                    val refused = error == com.vettid.core.data.vault.FailureKind.SERVICE_FORBIDDEN
                    NoticeCard(
                        kind = if (refused) NoticeKind.INFO else NoticeKind.WARNING,
                        title = if (refused) "" else stringResource(R.string.messages_error_title),
                        body = failureText(error.messageRes(), error.vaultCode(state.errorCode)),
                        modifier = Modifier.padding(horizontal = Spacing.gutter, vertical = Spacing.s).testTag("conversation_error"),
                        actions = { TextButton(onClick = actions.onDismissError) { Text(stringResource(R.string.messages_ok)) } },
                    )
                }
                if (!state.noComposer) Composer(state, name, actions)
            }
        }
    }
    if (state.deleting != null) {
        ConfirmDialog(
            title = stringResource(R.string.messages_delete_title),
            text = stringResource(R.string.messages_delete_body, name),
            confirmLabel = stringResource(R.string.messages_delete_confirm),
            onConfirm = actions.onConfirmDelete,
            onDismiss = { actions.onLongPress(null) },
            destructive = true,
        )
    }
    if (state.deletingAll != null) {
        ConfirmDialog(
            title = stringResource(R.string.messages_delete_all_title),
            text = stringResource(R.string.messages_delete_all_body, name),
            confirmLabel = stringResource(R.string.messages_delete_confirm),
            onConfirm = actions.onConfirmDeleteAll,
            onDismiss = actions.onCancelDeleteAll,
            destructive = true,
        )
    }
}

/** The chat's ⋯ menu: "Delete conversation". */
@Composable
private fun ConversationMenu(onDeleteAll: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag("conversation_more")) {
            Icon(Icons.Outlined.MoreVert, contentDescription = stringResource(R.string.messages_more))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.messages_delete_all)) },
                onClick = {
                    open = false
                    onDeleteAll()
                },
                modifier = Modifier.testTag("conversation_delete"),
            )
        }
    }
}

/** (GC #7718) One short line: some of the vault's calls with this connection did not read. */
@Composable
private fun CallsNotShownLine() {
    Text(
        stringResource(R.string.messages_calls_not_shown),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.gutter, vertical = Spacing.xs).testTag("calls_not_shown"),
    )
}

/** A scroll offset (px) larger than any message (16 KB of one-character lines: about 1 million): the list stops at its end. */
private const val PAST_THE_END = 10_000_000

/** The end of the last item is in view, or nearly (within [NEAR_THE_END] px of the bottom): not the start of a tall message. */
private fun LazyListLayoutInfo.endInView(): Boolean {
    val last = visibleItemsInfo.lastOrNull() ?: return false
    return last.index == totalItemsCount - 1 && last.offset + last.size - viewportEndOffset <= NEAR_THE_END
}

private const val NEAR_THE_END = 100

/** When "Calls may be out of date" brings the list to its end (pure rules); [came] serves the lines above the composer too. */
internal object CallsStaleScroll {
    /** The note came: it was not up before (as last seen, kept across a rotation) and is now. */
    fun came(wasStale: Boolean, stale: Boolean): Boolean = stale && !wasStale

    /** The member was at the end: the last visible item is the last or the one before it; an empty layout is not. */
    fun atEnd(lastVisible: Int?, total: Int): Boolean = total > 0 && lastVisible != null && lastVisible >= total - 2
}

/** (Owner-approved 2026-11-15) The last read of the calls failed: the lines shown may be out of date. */
@Composable
private fun CallsStaleLine() {
    Text(
        stringResource(R.string.messages_calls_stale),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.gutter, vertical = Spacing.xs).testTag("calls_stale"),
    )
}

/** The keys of the rows on the screen; one of which only an edge shows (less than half of it, or of the list) is not displayed yet. */
private fun LazyListLayoutInfo.displayed(): List<String> = visibleItemsInfo.filter {
    val visible = minOf(it.offset + it.size, viewportEndOffset) - maxOf(it.offset, viewportStartOffset)
    visible > 0 && visible * 2 >= minOf(it.size, viewportEndOffset - viewportStartOffset)
}.mapNotNull { it.key as? String }

/**
 * Whether something is over the chat, so that nothing of it is seen though it is laid out: the camera, the photo draft, a call's
 * screen, the daily check or the frames before it, "This phone can't use your vault". Under the app lock and the release gate
 * nothing is composed.
 */
@Composable
private fun underACover(state: ConversationUiState): Boolean {
    val refused by CredentialRequired.state.collectAsState()
    return state.capturing || state.photoDraft != null || LocalCallScreenShown.current || LocalCheckComing.current || refused != null
}

/**
 * Tells [onSeeable] whether the chat can be seen, and that it can't when it leaves the composition (another screen, a lock).
 *
 * The app's window has the focus too: the notification shade and the system's sheets and dialogs lie over the chat with the app
 * still started, and take the focus. Beside another app (split screen) or under a dialog of its own the chat may be in view
 * without it; what comes then is marked at the next touch, or once the dialog goes: late rather than unseen.
 */
@Composable
private fun TellSeeable(hidden: Boolean, onSeeable: (Boolean) -> Unit) {
    val away = hidden || !LocalWindowInfo.current.isWindowFocused
    val tell by rememberUpdatedState(onSeeable)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, away) {
        // Told the state it is in as it is added, and each change after it.
        val observer = LifecycleEventObserver { _, _ -> tell(!away && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            tell(false)
        }
    }
}

@Suppress("CyclomaticComplexMethod") // messages, calls and photo bubbles of one list
@Composable
private fun MessageList(
    state: ConversationUiState,
    name: String,
    listState: LazyListState,
    /** Under a cover ([underACover]). */
    hidden: Boolean,
    actions: ConversationActions,
) {
    val onLongPress = actions.onLongPress
    val rows = CallEntries.rows(
        state.messages,
        state.calls,
        if (state.olderAvailable) state.messages.firstOrNull()?.sentAt else null,
    )
    val byDay = rows.groupBy { Times.day(it.at) }
    val older by rememberUpdatedState(state.olderAvailable)
    val onLoadOlder by rememberUpdatedState(actions.onLoadOlder)
    LaunchedEffect(listState) {
        // Armed by the member's first drag (not the scroll to the end on opening): a short conversation that shows
        // its top at once does not load by itself.
        listState.interactionSource.interactions.filterIsInstance<DragInteraction.Start>().first()
        // "Load older" on reaching the top (§10.5.2): the first item visible while the vault announced older messages.
        snapshotFlow { listState.firstVisibleItemIndex == 0 && listState.layoutInfo.totalItemsCount > 0 }
            .distinctUntilChanged()
            .filter { it && older }
            .collect { onLoadOlder() }
    }
    val onDisplayed by rememberUpdatedState(actions.onDisplayed)
    // Laid out under a cover is not seen: the rows count once it goes, which starts this again.
    LaunchedEffect(listState, hidden) {
        if (hidden) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.displayed() }
            .distinctUntilChanged()
            .collect { onDisplayed(it) }
    }
    // The list's items in order, as below: only their count before a row matters.
    val onLookedAt by rememberUpdatedState(actions.onLookedAt)
    LaunchedEffect(state.lookAt) {
        val id = state.lookAt ?: return@LaunchedEffect
        withFrameNanos { } // after the frame that has the row
        val top = (if (state.olderAvailable) 1 else 0) + if (state.callsNotShown) 1 else 0
        val row = byDay.values.flatMap { listOf(null) + it.map { r -> r.key } }.indexOf(id)
        try {
            if (row >= 0) listState.animateScrollToItem(top + row)
        } finally {
            onLookedAt(id)
        }
    }
    LazyColumn(Modifier.fillMaxSize().testTag("messages"), state = listState, contentPadding = PaddingValues(vertical = Spacing.s)) {
        if (state.olderAvailable) {
            item(key = "older") { OlderRow(state.loadingOlder, actions.onLoadOlder) }
        }
        if (state.callsNotShown) item(key = "calls_not_shown") { CallsNotShownLine() }
        byDay.forEach { (day, list) ->
            item(key = "day-$day") { DayDivider(Times.dayLabel(day)) }
            items(list, key = { it.key }) { row ->
                if (row is ConversationRow.Call) {
                    CallEntry(row.call)
                    return@items
                }
                val m = (row as ConversationRow.Message).message
                if (m.attachment != null) {
                    PhotoBubble(m, name, actions.photos, onLongPress, unconfirmed = state.unconfirmedSends)
                    return@items
                }
                val time = Times.time(m.sentAt)
                val status = messageStatus(m, state.unconfirmedSends)?.let { stringResource(it) }
                val shown = AuthContext.bubble(m.text)
                val label = if (status != null) {
                    stringResource(R.string.messages_cd_outgoing, AccountNames.cleanedMessage(m.text), time, status)
                } else {
                    stringResource(R.string.messages_cd_incoming, name, AccountNames.cleanedMessage(m.text), time)
                }
                MessageBubble(
                    text = shown,
                    outgoing = m.outgoing,
                    meta = status?.let { "$time · $it" } ?: time,
                    accessibilityLabel = label,
                    onLongClick = { onLongPress(m) },
                )
            }
        }
        // The newest end of the list, just above the composer, where the newest call would be (both apps).
        if (state.callsStale) item(key = "calls_stale") { CallsStaleLine() }
    }
}

/**
 * The status of a text message of the member's; null for one of theirs. In the order of VAULT-MESSAGING 0.101.4 §8.3 "What is
 * shown": a receipt, the message's own outcome, what the connection's state gives ([unconfirmed]), then sent.
 */
@StringRes
internal fun messageStatus(m: MessageInfo, unconfirmed: Boolean): Int? = when {
    !m.outgoing -> null
    m.read -> R.string.messages_status_read
    m.delivered -> R.string.messages_status_delivered
    m.outcome == MessageOutcome.NOT_DELIVERED -> R.string.messages_status_not_delivered
    m.outcome == MessageOutcome.NOT_CONFIRMED || unconfirmed -> R.string.messages_status_not_confirmed
    else -> R.string.messages_status_sent
}

/** A call in the conversation: what became of it, and when (the vault's history; no content). */
@Composable
private fun CallEntry(call: CallHistoryEntry) {
    val text = CallEntries.text(call.outcome) ?: return
    val duration = call.duration?.let { d ->
        val p = CallEntries.parts(d)
        when {
            p.hours > 0 -> stringResource(CallEntries.durationFormat(p), p.hours, p.minutes)
            p.minutes > 0 -> stringResource(CallEntries.durationFormat(p), p.minutes, p.seconds)
            else -> stringResource(CallEntries.durationFormat(p), p.seconds)
        }
    }.orEmpty()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.gutter, vertical = Spacing.s).testTag("conversation_call_entry"),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (call.outgoing) Icons.AutoMirrored.Outlined.CallMade else Icons.AutoMirrored.Outlined.CallReceived,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.size(Spacing.xs))
        Text(
            "${stringResource(text, duration)} · ${Times.time(call.startedAt)}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The top of a conversation with older messages in the vault: loading, or a button to load them. */
@Composable
private fun OlderRow(loading: Boolean, onLoad: () -> Unit) {
    val loadingLabel = stringResource(R.string.messages_loading_older)
    Box(Modifier.fillMaxWidth().padding(Spacing.s).testTag("older"), contentAlignment = Alignment.Center) {
        if (loading) {
            CircularProgressIndicator(
                Modifier.size(24.dp).semantics { contentDescription = loadingLabel },
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
        } else {
            TextButton(onClick = onLoad) { Text(stringResource(R.string.messages_load_older)) }
        }
    }
}

@Composable
private fun Composer(state: ConversationUiState, name: String, actions: ConversationActions) {
    // An unsent message or photos: the daily owner check waits for them (with a time limit), VAULT-MESSAGING §3.6.5.
    HoldsInput(state.draft.isNotEmpty() || state.photoDraft != null)
    if (state.connection != null && !state.active) {
        Text(
            // Out of reach, with messages that may not have arrived (VAULT-MESSAGING 0.100.30 §10.4).
            stringResource(if (state.outOfReachLine) R.string.messages_out_of_reach else R.string.messages_inactive, name),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(Spacing.l).testTag("inactive"),
        )
        return
    }
    if (state.relayHeldLine) {
        Text(
            stringResource(R.string.messages_relay_held, name),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.gutter, vertical = Spacing.xs).testTag("relay_held"),
        )
    }
    Row(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = Spacing.gutter, end = Spacing.s, top = Spacing.s, bottom = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = state.draft,
            onValueChange = actions.onDraft,
            placeholder = { Text(stringResource(R.string.messages_reply_hint, name)) },
            isError = state.tooLong,
            supportingText = if (state.tooLong) ({ Text(stringResource(R.string.messages_too_long)) }) else null,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            maxLines = COMPOSER_LINES,
            modifier = Modifier.weight(1f).testTag("composer"),
        )
        // Every vault the app talks to has photos (Rule 3): the button is always offered with the composer.
        PhotoButton(actions.photos, enabled = state.photoDraft == null)
        Spacer(Modifier.width(Spacing.s))
        FilledIconButton(
            onClick = actions.onSend,
            enabled = state.canSend,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            modifier = Modifier.size(Spacing.touchTarget).testTag("send"),
        ) {
            if (state.sending) {
                // Named like the button it replaces, not a bare spinner (A6 audit A12).
                val sending = stringResource(R.string.messages_send)
                CircularProgressIndicator(
                    Modifier.size(20.dp).semantics { contentDescription = sending }.testTag("sending"),
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = stringResource(R.string.messages_send))
            }
        }
    }
}

/** The compose button's picker: active connections, favourites first. */
@Composable
fun NewMessageScreen(
    state: NewMessageUiState,
    onBack: () -> Unit,
    onPick: (String) -> Unit,
    onInvite: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DetailScaffold(onBackClick = onBack, modifier = modifier) {
        Column(Modifier.fillMaxSize()) {
            CenteredTitle(stringResource(R.string.messages_new_title))
            when {
                state.loading && state.connections.isEmpty() -> Loading()
                state.connections.isEmpty() -> Box(Modifier.fillMaxSize()) {
                    EmptyState(
                        icon = Icons.Outlined.PersonAdd,
                        title = stringResource(R.string.messages_new_empty_title),
                        body = stringResource(R.string.messages_empty_no_connections),
                    )
                    TextButton(
                        onClick = onInvite,
                        modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(Spacing.xl),
                    ) { Text(stringResource(R.string.messages_invite)) }
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(state.connections, key = { it.id }) { c -> PickRow(c) { onPick(c.id) } }
                }
            }
        }
    }
}

@Composable
private fun PickRow(c: ConnectionInfo, onClick: () -> Unit) {
    val name = AccountNames.isolateOrNull(c.displayName) ?: stringResource(R.string.messages_name_not_shared)
    VettIdListRow(
        title = name,
        supporting = c.secondaryName, // cleaned by the model
        tileName = AccountNames.cleaned(name) ?: name,
        tileStyle = if (c.favorite) TileStyle.Favorite else TileStyle.Connection,
        onClick = onClick,
        tilePhoto = com.vettid.core.ui.components.rememberProfilePhoto(c.photo),
    )
}

private val LIST_BOTTOM = 96.dp
private const val COMPOSER_LINES = 5

/** "Available · active 10 min ago", "Checking…" or "Status unknown", under the conversation's title. */
@Composable
internal fun ConversationPresenceLine(reading: PresenceReading) {
    // Our own failure is said with the failure's text; "Status unknown" is only a timeout.
    val text = if (reading is PresenceReading.Failed) {
        failureText(reading.kind.messageRes(), reading.kind.vaultCode(reading.code))
    } else {
        PresenceText.line(androidx.compose.ui.platform.LocalResources.current, reading, java.time.Instant.now())
    }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.s).testTag("conversation_presence"),
    )
}
