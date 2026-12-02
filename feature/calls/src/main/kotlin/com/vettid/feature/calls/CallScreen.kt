package com.vettid.feature.calls

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import com.vettid.core.ui.components.SecureWindow
import com.vettid.core.calls.CallVideo
import com.vettid.core.calls.CallNotice
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.foundation.background
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.CallEnd
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vettid.core.calls.CallEnd
import com.vettid.core.calls.CallDirection
import com.vettid.core.calls.CallPhase
import com.vettid.core.calls.CallState
import com.vettid.core.data.account.AccountNames
import com.vettid.core.ui.components.LocalCallScreenShown
import com.vettid.core.ui.components.AlertDialog
import com.vettid.core.ui.components.ConfirmDialog
import com.vettid.core.ui.components.InitialTile
import com.vettid.core.ui.components.PrimaryButton
import com.vettid.core.ui.theme.Spacing
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant

/** What the call screen can do. */
data class CallActions(
    val onAnswer: () -> Unit,
    val onDecline: () -> Unit,
    val onHangUp: () -> Unit,
    val onMute: () -> Unit,
    val onSpeaker: () -> Unit,
    val onDismiss: () -> Unit,
    /** (C4) "Answer with video". */
    val onAnswerVideo: () -> Unit = {},
    /** (C4) "Video" in a voice call. */
    val onVideo: () -> Unit = {},
    /** (C4) "Voice only" in a video call. */
    val onVoiceOnly: () -> Unit = {},
    /** (C4) "Camera". */
    val onCamera: () -> Unit = {},
    /** (C4) "Switch camera". */
    val onSwitchCamera: () -> Unit = {},
    /** (C4) "Turn on video" (true) or "Not now" (false) to the other side's offer. */
    val onVideoOffer: (Boolean) -> Unit = {},
)

/**
 * Puts a call over the open vault's screens: whenever a call is live or has just ended, the call screen covers
 * [content]; otherwise [content] is all there is. It belongs inside the part of the app that exists only while
 * the vault is open and the app lock is passed, so a call screen is never in front of a locked app, and Answer
 * never gets past the unlock (a call rings only once the vault is open on this phone).
 */
@Composable
fun CallOverlay(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val vm: CallViewModel = hiltViewModel()
    val state by vm.uiState.collectAsStateWithLifecycle()
    Box(modifier.fillMaxSize()) {
        // The shell under it knows a call screen is over it: the owner check's Back stays off then (the call screen's Back wins).
        CompositionLocalProvider(LocalCallScreenShown provides (state.call !is CallState.Idle)) { content() }
        val ended = state.call as? CallState.Ended
        if (ended != null && !CallTexts.staysOpen(ended.reason)) {
            // An ending that only reports goes straight back: the conversation's call line says how it ended (owner
            // decision 2026-10-27). One that says what to do, or that something was wrong, keeps the screen.
            LaunchedEffect(ended) { vm.dismiss() }
        } else if (state.call !is CallState.Idle) {
            // Back does not leave a call behind: it does nothing while one is live, and closes an ended one.
            BackHandler { if (state.call is CallState.Ended) vm.dismiss() }
            CallScreen(
                state,
                CallActions(
                    vm::answer, vm::decline, vm::hangUp, vm::toggleMute, vm::toggleSpeaker, vm::dismiss,
                    onAnswerVideo = vm::answerVideo,
                    onVideo = vm::addVideo,
                    onVoiceOnly = vm::voiceOnly,
                    onCamera = vm::toggleCamera,
                    onSwitchCamera = vm::switchCamera,
                    onVideoOffer = vm::answerVideoOffer,
                ),
            )
        }
        if (state.microphone != null) MicrophonePrompt(state.name, onAnswered = vm::microphoneAnswered)
        if (state.camera != null) CameraPrompt(onAnswered = vm::cameraAnswered, onDismiss = vm::cameraDismissed)
    }
}

/**
 * Why the microphone is asked for, then Android's own question. When Android refuses without asking (the member
 * denied it twice, or chose "Don't allow" for good), the prompt says so and offers the app's page in the phone's
 * settings: otherwise "Allow" would do nothing, every time. [blocked] starts in that second state (the catalog).
 */
@Composable
fun MicrophonePrompt(name: String?, blocked: Boolean = false, onAnswered: (Boolean) -> Unit) {
    val context = LocalContext.current
    var refused by remember { mutableStateOf(blocked) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Refused, and Android would not explain a further request: it did not ask, and will not.
        val silent = !granted && context.activity()?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == false
        if (silent) refused = true else onAnswered(granted)
    }
    if (refused) {
        ConfirmDialog(
            title = stringResource(R.string.calls_microphone_blocked_title),
            text = stringResource(R.string.calls_microphone_blocked_body),
            confirmLabel = stringResource(R.string.calls_microphone_settings),
            onConfirm = {
                onAnswered(false)
                val page = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                runCatching { context.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            },
            onDismiss = { onAnswered(false) },
            modifier = Modifier.testTag("call_microphone_blocked"),
            dismissLabel = stringResource(R.string.calls_microphone_not_now),
        )
        return
    }
    ConfirmDialog(
        title = stringResource(R.string.calls_microphone_title),
        text = stringResource(
            R.string.calls_microphone_body,
            AccountNames.isolateOrNull(name) ?: stringResource(R.string.calls_name_unknown),
        ),
        confirmLabel = stringResource(R.string.calls_microphone_allow),
        onConfirm = { launcher.launch(Manifest.permission.RECORD_AUDIO) },
        onDismiss = { onAnswered(false) },
        modifier = Modifier.testTag("call_microphone"),
        dismissLabel = stringResource(R.string.calls_microphone_not_now),
    )
}

/**
 * (C4, ANDROID-PLAN 0.1.148 "The camera permission") Why the camera is asked for, then Android's own question. Asked only
 * when video is first used. A refusal, "Not now", or Android refusing without asking all leave a voice call (the
 * controller says "The camera isn't allowed. This is a voice call."): the app never sends the member to the settings for it.
 */
@Composable
fun CameraPrompt(onAnswered: (Boolean) -> Unit, onDismiss: () -> Unit = {}) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> onAnswered(granted) }
    AlertDialog(
        // (GC #21845 item 5) Back or a tap outside only closes it: nothing is placed, answered or refused.
        onDismissRequest = onDismiss,
        text = { Text(stringResource(R.string.calls_camera_body)) },
        confirmButton = {
            TextButton(onClick = { launcher.launch(Manifest.permission.CAMERA) }, modifier = Modifier.testTag("call_camera_allow")) {
                Text(stringResource(R.string.calls_microphone_allow))
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswered(false) }, modifier = Modifier.testTag("call_camera_not_now")) {
                Text(stringResource(R.string.calls_microphone_not_now))
            }
        },
        modifier = Modifier.testTag("call_camera"),
    )
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/** The call, full screen: who, what is happening, and what can be done about it. */
@Composable
fun CallScreen(state: CallUiState, actions: CallActions, modifier: Modifier = Modifier, now: () -> Instant = Instant::now) {
    val name = AccountNames.isolateOrNull(state.name) ?: stringResource(R.string.calls_name_unknown)
    val live = state.call as? CallState.Live
    // (C4, owner decision a, #21358) While video is on the call screen is kept out of screenshots, whatever "Allow
    // screenshots" says; the hold goes when video does.
    if (live?.video == true) SecureWindow()
    if (live != null && live.video && live.phase == CallPhase.ACTIVE) {
        VideoCall(live, state, name, actions, modifier, now)
        return
    }
    Surface(modifier.fillMaxSize().testTag("call_screen"), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = Spacing.xl, vertical = Spacing.xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(Spacing.xxxl))
            InitialTile(name = AccountNames.cleaned(state.name) ?: name, size = AVATAR_DP)
            Spacer(Modifier.height(Spacing.l))
            Text(
                name,
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() }.testTag("call_name"),
            )
            Spacer(Modifier.height(Spacing.s))
            when (val call = state.call) {
                is CallState.Live -> LiveCall(call, state, name, actions, now)
                is CallState.Ended -> EndedCall(call, endedName(call, state, name), actions.onDismiss)
                CallState.Idle -> Unit
            }
        }
    }
}

@Composable
private fun ColumnScope.LiveCall(call: CallState.Live, state: CallUiState, name: String, actions: CallActions, now: () -> Instant) {
    val line = if (call.phase == CallPhase.INCOMING && call.videoCall) {
        R.string.calls_video_incoming
    } else {
        CallTexts.phase(call.phase, call.reconnecting)
    }
    val clock = if (line == null) elapsed(call.activeSince, now) else null
    val spoken = clock?.let { stringResource(R.string.calls_cd_duration, it) }
    Text(
        text = if (line != null) stringResource(line, name) else clock.orEmpty(),
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        // What is happening is read out when it changes (calling, ringing, connecting, reconnecting). The ticking
        // time is not: it would speak every second. It is read as "Call time …" when the member moves to it.
        modifier = Modifier.semantics {
            if (spoken != null) contentDescription = spoken else liveRegion = LiveRegionMode.Polite
        }.testTag("call_status"),
    )
    if (call.phase == CallPhase.ACTIVE) {
        Spacer(Modifier.height(Spacing.l))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("call_encryption")) {
            Icon(Icons.Outlined.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(Spacing.s))
            Text(
                stringResource(R.string.calls_encryption, name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.weight(1f))
    VideoLines(call, state, name, actions)
    if (call.phase == CallPhase.INCOMING) {
        IncomingButtons(call, state.videoCalls, actions)
    } else {
        if (call.phase == CallPhase.ACTIVE) VideoButton(call, state.videoCalls, actions)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Toggle(
                Icons.Outlined.MicOff,
                stringResource(R.string.calls_mute),
                stringResource(R.string.calls_muted_on),
                call.muted,
                actions.onMute,
                tag = "call_mute",
                // (C2) The answering phone's microphone is held back until the encryption is confirmed: a tap still
                // takes effect, and the wait is shown, so a mute that changes nothing audible yet does not look dropped.
                // Only while unmuted: a muted microphone sends nothing anyway.
                waiting = if (call.microphoneHeld && !call.muted) stringResource(R.string.calls_microphone_waiting) else null,
                // Its room is kept for the whole of a call that can hold (answered in form 2), so the buttons do not
                // move when the wait ends, just as the member reaches for them.
                reserve = if (call.direction == CallDirection.INCOMING && call.formTwo) {
                    stringResource(R.string.calls_microphone_waiting)
                } else {
                    null
                },
            )
            val hangUp = stringResource(R.string.calls_hang_up)
            RoundAction(Icons.Outlined.CallEnd, hangUp, actions.onHangUp, "call_hang_up", destructive = true)
            Toggle(
                Icons.Outlined.VolumeUp,
                stringResource(R.string.calls_speaker),
                stringResource(R.string.calls_speaker_on),
                state.speaker,
                actions.onSpeaker,
                enabled = state.canSpeaker,
                tag = "call_speaker",
            )
        }
    }
}

/** The time since media first flowed, ticking. */
@Composable
private fun elapsed(since: Instant?, now: () -> Instant): String {
    var seconds by remember(since) { mutableLongStateOf(since?.let { Duration.between(it, now()).seconds } ?: 0L) }
    LaunchedEffect(since) {
        while (since != null) {
            seconds = Duration.between(since, now()).seconds
            delay(TICK_MS)
        }
    }
    return CallTexts.clock(seconds)
}

/** (C2) "Calls with <First> are off." takes the first name, as the owner approved it; every other ending the full one. */
internal fun endedName(call: CallState.Ended, state: CallUiState, name: String): String =
    if (call.reason == CallEnd.CALLS_OFF) AccountNames.isolateOrNull(state.firstName) ?: name else name

@Composable
private fun ColumnScope.EndedCall(call: CallState.Ended, name: String, onDismiss: () -> Unit) {
    Text(
        stringResource(CallTexts.ended(call.reason), name),
        style = MaterialTheme.typography.titleMedium,
        color = if (call.reason == CallEnd.NOT_ENCRYPTED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("call_ended"),
    )
    Spacer(Modifier.weight(1f))
    PrimaryButton(stringResource(R.string.calls_close), onDismiss, Modifier.testTag("call_close"))
}

@Composable
private fun RoundAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    tag: String,
    destructive: Boolean = false,
    enabled: Boolean = true,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(ACTION_DP.dp).testTag(tag),
            colors = if (destructive) {
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                )
            } else {
                IconButtonDefaults.filledIconButtonColors()
            },
        ) { Icon(icon, contentDescription = label) }
        Spacer(Modifier.height(Spacing.xs))
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun Toggle(
    icon: ImageVector,
    label: String,
    onLabel: String,
    on: Boolean,
    onClick: () -> Unit,
    tag: String,
    enabled: Boolean = true,
    /** Shown under the label, and spoken as the button's state, while what the button controls waits. */
    waiting: String? = null,
    /** A text whose room is kept under the label when nothing is waiting (drawn invisible, not spoken). */
    reserve: String? = null,
    /** (C4) The spoken label while off, when it says more than [label] ("Camera, off"). */
    offLabel: String = label,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconToggleButton(
            checked = on,
            onCheckedChange = { onClick() },
            enabled = enabled,
            modifier = Modifier.size(ACTION_DP.dp).testTag(tag).semantics {
                contentDescription = if (on) onLabel else offLabel
                if (waiting != null) stateDescription = waiting
            },
        ) { Icon(icon, contentDescription = null) }
        Spacer(Modifier.height(Spacing.xs))
        Text(label, style = MaterialTheme.typography.labelMedium)
        val line = waiting ?: reserve
        if (line != null) {
            Text(
                line,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = WAITING_DP.dp).alpha(if (waiting != null) 1f else 0f)
                    .testTag(if (waiting != null) "${tag}_waiting" else "${tag}_room").clearAndSetSemantics { },
            )
        }
    }
}

private const val AVATAR_DP = 96
private const val ACTION_DP = 64
private const val WAITING_DP = 96
private const val TICK_MS = 1_000L

/**
 * (C4) The lines about video above a call's buttons: the wait for the other side's answer, its question to this member
 * ("Turn on video" / "Not now", never the camera without that tap), and the one-time line ([CallUiState.notice]).
 */
@Composable
private fun VideoLines(call: CallState.Live, state: CallUiState, name: String, actions: CallActions) {
    val first = AccountNames.isolateOrNull(state.firstName) ?: name
    if (call.askingVideo) {
        Text(
            stringResource(R.string.calls_video_asking, first),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("call_video_asking"),
        )
        Spacer(Modifier.height(Spacing.l))
    }
    if (call.videoAsked) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth().testTag("call_video_asked"),
        ) {
            Column(Modifier.padding(Spacing.l), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    stringResource(R.string.calls_video_asked, first),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                )
                Spacer(Modifier.height(Spacing.m))
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    TextButton(onClick = { actions.onVideoOffer(false) }, modifier = Modifier.testTag("call_video_not_now")) {
                        Text(stringResource(R.string.calls_video_not_now))
                    }
                    PrimaryButton(
                        stringResource(R.string.calls_video_turn_on),
                        { actions.onVideoOffer(true) },
                        Modifier.testTag("call_video_turn_on"),
                    )
                }
            }
        }
        Spacer(Modifier.height(Spacing.l))
    }
    state.notice?.let { n ->
        Text(
            noticeText(n, first),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("call_notice"),
        )
        Spacer(Modifier.height(Spacing.l))
    }
}

@Composable
private fun noticeText(n: CallNotice, first: String): String = when (n) {
    CallNotice.KEPT_VOICE_ONLY -> stringResource(R.string.calls_video_kept_voice, first)
    CallNotice.SWITCHED_TO_VOICE -> stringResource(R.string.calls_video_switched_voice, first)
    CallNotice.CHANGE_FAILED -> stringResource(R.string.calls_change_failed)
    CallNotice.CAMERA_REFUSED -> stringResource(R.string.calls_camera_refused)
    CallNotice.CAMERA_STOPPED -> stringResource(R.string.calls_camera_stopped)
}

/**
 * (C4, ANDROID-PLAN 0.1.148 "What the member sees") A video call: the other side's video fills the screen, this phone's
 * camera is a small self-view in a corner while it is on (mirrored for the front camera), and the buttons are Mute,
 * Speaker, Camera, Switch camera, Voice only and End. The name, the time and the encryption line stay.
 */
@Composable
private fun VideoCall(
    call: CallState.Live,
    state: CallUiState,
    name: String,
    actions: CallActions,
    modifier: Modifier,
    now: () -> Instant,
) {
    // (GC #21845 item 2) The display stays on in a video call (else it times out and the camera stops).
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    Box(modifier.fillMaxSize().background(Color.Black).testTag("call_screen")) {
        CallPicture(CallVideo.Picture.REMOTE, mirror = false, Modifier.fillMaxSize().testTag("call_video_remote"))
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = Spacing.l, vertical = Spacing.l),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(color = SCRIM, contentColor = Color.White, shape = MaterialTheme.shapes.medium) {
                Column(Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        name,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() }.testTag("call_name"),
                    )
                    val clock = elapsed(call.activeSince, now)
                    val spoken = stringResource(R.string.calls_cd_duration, clock)
                    Text(
                        if (call.reconnecting) stringResource(R.string.calls_state_reconnecting) else clock,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics {
                            if (call.reconnecting) liveRegion = LiveRegionMode.Polite else contentDescription = spoken
                        }.testTag("call_status"),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("call_encryption")) {
                        Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(Spacing.xs))
                        Text(stringResource(R.string.calls_encryption, name), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Surface(color = SCRIM, contentColor = Color.White, shape = MaterialTheme.shapes.large) {
                Column(Modifier.padding(Spacing.m), horizontalAlignment = Alignment.CenterHorizontally) {
                    VideoLines(call, state, name, actions)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Toggle(
                            Icons.Outlined.MicOff,
                            stringResource(R.string.calls_mute),
                            stringResource(R.string.calls_muted_on),
                            call.muted,
                            actions.onMute,
                            tag = "call_mute",
                            // (C2) As the voice layout: the answering phone's microphone held until the encryption is confirmed.
                            waiting = if (call.microphoneHeld && !call.muted) stringResource(R.string.calls_microphone_waiting) else null,
                            reserve = if (call.direction == CallDirection.INCOMING && call.formTwo) {
                                stringResource(R.string.calls_microphone_waiting)
                            } else {
                                null
                            },
                        )
                        Toggle(
                            Icons.Outlined.Videocam,
                            stringResource(R.string.calls_camera),
                            stringResource(R.string.calls_cd_camera_on),
                            call.cameraOn,
                            actions.onCamera,
                            tag = "call_camera_toggle",
                            offLabel = stringResource(R.string.calls_cd_camera_off),
                        )
                        // (GC #21845 item 4) Only on a phone with a camera facing each way, and only a running camera.
                        if (call.canSwitchCamera) {
                            RoundAction(
                                Icons.Outlined.Cameraswitch, stringResource(R.string.calls_switch_camera), actions.onSwitchCamera,
                                tag = "call_switch_camera",
                                enabled = call.cameraRunning,
                            )
                        }
                    }
                    Spacer(Modifier.height(Spacing.m))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Toggle(
                            Icons.Outlined.VolumeUp,
                            stringResource(R.string.calls_speaker),
                            stringResource(R.string.calls_speaker_on),
                            state.speaker,
                            actions.onSpeaker,
                            enabled = state.canSpeaker,
                            tag = "call_speaker",
                        )
                        RoundAction(
                            Icons.Outlined.Call, stringResource(R.string.calls_voice_only), actions.onVoiceOnly, tag = "call_voice_only",
                        )
                        val hangUp = stringResource(R.string.calls_hang_up)
                        RoundAction(Icons.Outlined.CallEnd, hangUp, actions.onHangUp, "call_hang_up", destructive = true)
                    }
                }
            }
        }
        // The self-view only while the camera runs (not during the decrypt hold, nor when the member turned it off).
        if (call.cameraRunning) {
            CallPicture(
                CallVideo.Picture.SELF,
                mirror = call.frontCamera,
                Modifier.align(Alignment.TopEnd).systemBarsPadding().padding(Spacing.l)
                    .size(width = SELF_W_DP.dp, height = SELF_H_DP.dp).testTag("call_video_self"),
            )
        }
    }
}

/** One of the call's pictures, drawn by the media stack's own view; it says nothing to TalkBack (the buttons do). */
@Composable
private fun CallPicture(which: CallVideo.Picture, mirror: Boolean, modifier: Modifier) {
    AndroidView(
        factory = { CallVideo.view(it, which) },
        update = { CallVideo.mirror(it, mirror) },
        onRelease = { CallVideo.release(it, which) },
        modifier = modifier.clearAndSetSemantics { },
    )
}

private val SCRIM = Color(0x99000000)
private const val SELF_W_DP = 96
private const val SELF_H_DP = 144

/** The ringing call's buttons; (C4) a video call is answered with video or voice only (no one-way video). */
@Composable
private fun IncomingButtons(call: CallState.Live, videoCalls: Boolean, actions: CallActions) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        val decline = stringResource(R.string.calls_decline)
        RoundAction(Icons.Outlined.CallEnd, decline, actions.onDecline, "call_decline", destructive = true)
        // (GC #21845 item 4) Without a usable camera here, a video call is answered as voice: no "Answer with video".
        if (call.videoCall && videoCalls) {
            RoundAction(Icons.Outlined.Call, stringResource(R.string.calls_voice_only), actions.onAnswer, tag = "call_answer")
            RoundAction(
                Icons.Outlined.Videocam, stringResource(R.string.calls_answer_video), actions.onAnswerVideo, tag = "call_answer_video",
            )
        } else {
            RoundAction(Icons.Outlined.Call, stringResource(R.string.calls_answer), actions.onAnswer, tag = "call_answer")
        }
    }
}

/** (C4) The voice call's "Video": asks the other side to turn video on; off while an ask is open either way. */
@Composable
private fun VideoButton(call: CallState.Live, videoCalls: Boolean, actions: CallActions) {
    if (!videoCalls) return // (GC #21845 item 4) no usable camera here
    Toggle(
        Icons.Outlined.Videocam,
        stringResource(R.string.calls_video),
        stringResource(R.string.calls_video),
        on = false,
        onClick = actions.onVideo,
        tag = "call_video",
        enabled = !call.askingVideo && !call.videoAsked,
        offLabel = stringResource(R.string.calls_cd_video_off),
    )
    Spacer(Modifier.height(Spacing.l))
}
