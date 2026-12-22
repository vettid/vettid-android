package com.vettid.feature.calls

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.vettid.core.calls.CallDiagnostics
import com.vettid.core.calls.CallPathRecord
import com.vettid.core.calls.CallPaths
import com.vettid.core.calls.CallState
import com.vettid.core.calls.CallsController
import com.vettid.core.calls.CallsDiagnostics
import com.vettid.core.calls.MediaConfig
import com.vettid.core.ui.theme.Spacing
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * THE TWO-PHONE TESTS ONLY (CALLS-PLAN 0.1.1 C1): the switches that make this phone break one rule of
 * docs/calls/CALL-MEDIA.md §7 on purpose, and what a call measured, as plain text for `uiautomator dump`.
 *
 * It exists in a build made with `-PvettidCallsTest=true` (and in debuggable builds); in any other the app has no
 * way to it and R8 removes it. And it does something only while [CallsController.testsAllowed]: the vault has
 * said, since the last unlock, that this app is signed with a development key. Its texts are not translated and
 * not member-facing: they are labels for the test scripts, kept stable.
 */
object CallTest {
    /** The screen's title, and the string the APK check looks for: only a test build's dex has it. */
    const val MARKER = "VettID call tests (test build)"

    /** The switches, by their stable labels. */
    val SWITCHES: List<Pair<String, (MediaConfig) -> Boolean>> = listOf(
        "keepRemoteSsrc" to { c -> c.faults.keepRemoteSsrc },
        "misstateOwnSsrc" to { c -> c.faults.misstateOwnSsrc },
        "sendUnencrypted" to { c -> c.faults.sendUnencrypted },
        "wrongSendKey" to { c -> c.faults.wrongSendKey },
        "dtlsPqcTrial" to { c -> c.dtlsPqcTrial },
        "relayOnly" to { c -> c.relayOnly },
        // CALLS-PLAN §13.4 step 8: signalling that breaks the call shares' rules (VAULT-MESSAGING §10.10).
        "wrongConfirm" to { c -> c.share.wrongConfirm },
        "suitesAfterSigning" to { c -> c.share.suitesAfterSigning },
    )

    fun toggled(c: MediaConfig, label: String): MediaConfig {
        val f = c.faults
        return when (label) {
            "keepRemoteSsrc" -> c.copy(faults = f.copy(keepRemoteSsrc = !f.keepRemoteSsrc))
            "misstateOwnSsrc" -> c.copy(faults = f.copy(misstateOwnSsrc = !f.misstateOwnSsrc))
            "sendUnencrypted" -> c.copy(faults = f.copy(sendUnencrypted = !f.sendUnencrypted))
            "wrongSendKey" -> c.copy(faults = f.copy(wrongSendKey = !f.wrongSendKey))
            "dtlsPqcTrial" -> c.copy(dtlsPqcTrial = !c.dtlsPqcTrial)
            "relayOnly" -> c.copy(relayOnly = !c.relayOnly)
            "wrongConfirm" -> c.copy(share = c.share.copy(wrongConfirm = !c.share.wrongConfirm))
            "suitesAfterSigning" -> c.copy(share = c.share.copy(suitesAfterSigning = !c.share.suitesAfterSigning))
            else -> c
        }
    }

    /**
     * What the tests read, one `label: value` a line, the labels stable. Counts, states and types only: no
     * identifier, no address, nothing secret.
     */
    @Suppress("CyclomaticComplexMethod") // One flat list: a line per label, each with its "-" for "not known".
    fun lines(
        allowed: Boolean,
        config: MediaConfig,
        call: CallState,
        d: CallDiagnostics,
        all: CallsDiagnostics,
        paths: CallPaths = CallPaths(),
        unanswered: Map<String, Int>? = null,
        tapToRing: List<Long> = emptyList(),
        records: List<CallPathRecord> = emptyList(),
    ): List<Pair<String, String>> {
        val m = d.media
        val state = when (call) {
            CallState.Idle -> "idle"
            is CallState.Live -> "live ${call.phase}${if (call.reconnecting) " reconnecting" else ""}${if (call.muted) " muted" else ""}"
            is CallState.Ended -> "ended ${call.reason}"
        }
        return listOf(
            "testsAllowed" to allowed.toString(),
            "faults" to (SWITCHES.filter { it.second(config) }.joinToString(",") { it.first }.ifEmpty { "none" }),
            "call" to state,
            "sendCryptor" to (m?.sendCryptor?.name ?: "-"),
            "receiveCryptor" to (m?.receiveCryptor?.name ?: "-"),
            "cryptorsMoved" to (m?.cryptorsMoved?.toString() ?: "-"),
            "inboundAudioStreams" to (m?.inboundAudioStreams?.toString() ?: "-"),
            "packetsSent" to (m?.packetsSent?.toString() ?: "-"),
            "packetsReceived" to (m?.packetsReceived?.toString() ?: "-"),
            "micLevel" to (m?.micLevel?.let { "%.3f".format(java.util.Locale.ROOT, it) } ?: "-"),
            "remoteLevel" to (m?.remoteLevel?.let { "%.3f".format(java.util.Locale.ROOT, it) } ?: "-"),
            "codec" to (m?.let { "${it.sendCodec}/${it.receiveCodec}" } ?: "-"),
            "dtlsState" to (m?.transport?.get("dtlsState") ?: "-"),
            "tlsVersion" to (m?.transport?.get("tlsVersion") ?: "-"),
            "dtlsCipher" to (m?.transport?.get("dtlsCipher") ?: "-"),
            "srtpCipher" to (m?.transport?.get("srtpCipher") ?: "-"),
            "dtlsPqcTrialInProcess" to (m?.dtlsPqcTrial?.toString() ?: "-"),
            "path" to (m?.relayed?.let { if (it) "relayed" else "direct" } ?: "-"),
            "ice" to (d.ice ?: "-"),
            "localCandidate" to (m?.local?.toString() ?: "-"),
            "remoteCandidate" to (m?.remote?.toString() ?: "-"),
            "roundTripMs" to (m?.roundTripMs?.let { "%.0f".format(java.util.Locale.ROOT, it) } ?: "-"),
            "tapToPlacedMs" to (d.tapToPlacedMs?.toString() ?: "-"),
            "tapToRingingMs" to (d.tapToRingingMs?.toString() ?: "-"),
            "answerToMediaMs" to (d.answerToMediaMs?.toString() ?: "-"),
            "staleEnded" to all.staleEnded.toString(),
            "droppedForTime" to all.droppedForTime.toString(),
            "refused" to all.refused.toString(),
            "errors" to all.errors.toString(),
            "listenRestarts" to all.listenRestarts.toString(),
            "callsDirect" to paths.direct.toString(),
            "callsRelayed" to paths.relayed.toString(),
            "callsPathUnknown" to paths.unknown.toString(),
            "incomingUnanswered" to unansweredLine(unanswered),
            "tapToRingMs" to tapToRingLine(tapToRing),
            "pathRecords" to pathRecordsLine(records),
            "pathShare" to pathShareLine(records),
            "pathNote" to PATH_NOTE,
            "pathRecent" to pathRecentLine(records),
        )
    }

    /**
     * (C5) The kept calls' paths: `n=K direct a relayed b (forced f) unknown c`, where forced counts the relayed calls
     * this phone was made to relay ([CallPathRecord.relayOnly]), which do not count toward the share that needed TURN.
     */
    fun pathRecordsLine(records: List<CallPathRecord>): String {
        val relayed = records.count { it.relayed == true }
        val forced = records.count { it.relayed == true && it.relayOnly }
        return "n=${records.size} direct ${records.count { it.relayed == false }} relayed $relayed (forced $forced) " +
            "unknown ${records.count { it.relayed == null }}"
    }

    /**
     * (C5) The share that needed TURN, over the calls this phone placed (each call between two test phones is placed by
     * one of them, so adding up both phones' lines counts it once): `relayed x of y (z%), direct via prflx p; left out:
     * forced f, unknown u; answered a (forced here g)`. A forced relay (this phone's switch) and a path never said are
     * left out of y. Direct via prflx is uncertain: the other side's relay candidate may not have been signaled yet (or
     * at all), so such a call may have gone through its relay. g counts the answered calls this phone's switch forced:
     * the caller counts each of them as an ordinary relayed call in its own share ([PATH_NOTE]).
     */
    fun pathShareLine(records: List<CallPathRecord>): String {
        val out = records.filter { it.outgoing }
        val forced = out.count { it.relayed == true && it.relayOnly }
        val unknown = out.count { it.relayed == null }
        val counted = out.filter { it.relayed != null && !(it.relayed == true && it.relayOnly) }
        val relayed = counted.count { it.relayed == true }
        val prflx = counted.count { it.relayed == false && it.reason == "prflx" }
        val pct = if (counted.isEmpty()) "-" else "${(relayed * PERCENT + counted.size / 2) / counted.size}%"
        val answered = records.filter { !it.outgoing }
        val forcedHere = answered.count { it.relayed == true && it.relayOnly }
        return "relayed $relayed of ${counted.size} ($pct), direct via prflx $prflx; left out: forced $forced, " +
            "unknown $unknown; answered ${answered.size} (forced here $forcedHere)"
    }

    private const val PERCENT = 100

    /**
     * (C5) Shown on the screen: the other phone counts a call this phone forced through the relay as an ordinary relayed
     * one, so a run with the switch on skews its share until both phones forget it.
     */
    const val PATH_NOTE =
        "Clear paths on both phones after a run with relayOnly on: the other phone counts a forced call as relayed."

    /** (C5) The newest [PATH_RECENT] kept calls, newest first, separated by " ; "; "-" with none. */
    fun pathRecentLine(records: List<CallPathRecord>): String =
        if (records.isEmpty()) "-" else records.takeLast(PATH_RECENT).asReversed().joinToString(" ; ")

    /** (C5) How many calls [pathRecentLine] shows. */
    const val PATH_RECENT = 10

    /**
     * `N (timeout a, unavailable b, …)` by reason, among the last 200 calls of the vault's last `call.list` read; "-"
     * before one.
     */
    fun unansweredLine(by: Map<String, Int>?): String {
        if (by == null) return "-"
        val n = by.values.sum()
        return if (n == 0) "0" else "$n (" + by.entries.joinToString(", ") { "${it.key} ${it.value}" } + ")"
    }

    /** `n=K min a median b max c` over the kept outgoing calls; "-" with none. The median of an even count is the lower middle. */
    fun tapToRingLine(ms: List<Long>): String {
        if (ms.isEmpty()) return "-"
        val sorted = ms.sorted()
        return "n=${sorted.size} min ${sorted.first()} median ${sorted[(sorted.size - 1) / 2]} max ${sorted.last()}"
    }
}

data class CallTestUiState(
    val allowed: Boolean = false,
    val config: MediaConfig = MediaConfig(),
    val lines: List<Pair<String, String>> = emptyList(),
)

@HiltViewModel
class CallTestViewModel @Inject constructor(private val calls: CallsController) : ViewModel() {
    /** Bumped when a switch changed (the controller's configuration is not a flow). */
    private val changed = MutableStateFlow(0)

    val uiState: StateFlow<CallTestUiState> =
        combine(
            calls.testsAllowed,
            calls.state,
            calls.callDiagnostics,
            combine(calls.diagnostics, calls.callPaths, calls.incomingUnanswered, calls.tapToRing, calls.callPathRecords, ::Counts),
            changed,
        ) { allowed, call, d, c, _ ->
            val config = calls.mediaConfig
            CallTestUiState(allowed, config, CallTest.lines(allowed, config, call, d, c.all, c.paths, c.unanswered, c.tapToRing, c.records))
        }.stateIn(viewModelScope, SharingStarted.Eagerly, CallTestUiState())

    private data class Counts(
        val all: CallsDiagnostics,
        val paths: CallPaths,
        val unanswered: Map<String, Int>?,
        val tapToRing: List<Long>,
        val records: List<CallPathRecord>,
    )

    /** Reads the vault's call list again for the unanswered count (only while the tests are allowed). */
    fun recount() = calls.recountUnanswered()

    /** Flips one switch for the next call. Refused by the controller unless the tests are allowed. */
    fun toggle(label: String) {
        runCatching { calls.setMediaConfig(CallTest.toggled(calls.mediaConfig, label)) }
        changed.value++
    }

    /** (C5) Forgets the kept path records, to start a measurement. */
    fun clearPaths() = calls.clearCallPathRecords()

    fun reset() {
        calls.setMediaConfig(MediaConfig())
        changed.value++
    }
}

@Composable
fun CallTestScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: CallTestViewModel = hiltViewModel()
    val state by vm.uiState.collectAsStateWithLifecycle()
    CallTestContent(state, vm::toggle, vm::reset, onBack, modifier, onRecount = vm::recount, onClearPaths = vm::clearPaths)
}

@Composable
fun CallTestContent(
    state: CallTestUiState,
    onToggle: (String) -> Unit,
    onReset: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onRecount: () -> Unit = {},
    onClearPaths: () -> Unit = {},
) {
    Surface(modifier.fillMaxSize().testTag("calltest"), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(Spacing.l)) {
            Text(CallTest.MARKER, style = MaterialTheme.typography.titleLarge)
            Row {
                TextButton(onClick = onBack, modifier = Modifier.testTag("calltest_back")) { Text("Back") }
                TextButton(onClick = onReset, modifier = Modifier.testTag("calltest_reset")) { Text("All off") }
                // Reads the vault's call list again for incomingUnanswered (after a call the test made).
                TextButton(onClick = onRecount, enabled = state.allowed, modifier = Modifier.testTag("calltest_recount")) {
                    Text("Read calls")
                }
                // (C5) Forgets the kept path records (pathRecords, pathRecent) before a measurement.
                TextButton(onClick = onClearPaths, enabled = state.allowed, modifier = Modifier.testTag("calltest_clear_paths")) {
                    Text("Clear paths")
                }
            }
            for ((label, on) in CallTest.SWITCHES) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f))
                    Switch(
                        checked = on(state.config),
                        onCheckedChange = { onToggle(label) },
                        enabled = state.allowed,
                        modifier = Modifier.testTag("calltest_switch_$label"),
                    )
                }
            }
            for ((label, value) in state.lines) {
                Text("$label: $value", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("calltest_$label"))
            }
        }
    }
}
