// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.feature.approvals

import androidx.lifecycle.SavedStateHandle
import com.vettid.core.data.devices.DeviceInfo
import com.vettid.core.data.items.Sensitivity
import com.vettid.core.data.social.Approval
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeDevices
import com.vettid.core.testing.FakeItems
import com.vettid.core.testing.FakePairing
import com.vettid.core.testing.FakeSocial
import com.vettid.core.testing.FakeVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

/** (#17832) How a request's screen tells the shell to hold, or to keep it under, a request tapped meanwhile. */
@OptIn(ExperimentalCoroutinesApi::class)
class ApprovalTapHoldTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val now = Instant.now()
    private val social = FakeSocial()
    private val devices = FakeDevices()
    private val pairing = FakePairing()
    private val vault = FakeVault()
    private val items = FakeItems().apply { add(FakeItems.item("i1", "Bank PIN", Sensitivity.SECRET, fields = listOf("PIN" to "1234"))) }

    private fun agent(session: Instant? = null) = DeviceInfo("A", "agent", "Build bot", null, null, null, session)

    private fun session(seconds: Int? = 5_400, fromFeed: Boolean = false, role: String? = "agent") =
        Approval.DeviceRequest(
            "device.session.pending", "s1", if (fromFeed) null else "Build bot", role, null, now, now.plusSeconds(600),
            deviceId = "A", seconds = seconds.takeIf { !fromFeed }, fromFeed = fromFeed,
        )

    private fun vm(
        a: Approval.DeviceRequest,
        list: List<DeviceInfo> = listOf(agent()),
        ways: com.vettid.core.data.devices.ItemWaysRepository = com.vettid.core.data.devices.NoItemWays,
    ): ApprovalDetailViewModel {
        social.approvals.value = listOf(a)
        devices.devices.value = list
        return ApprovalDetailViewModel(
            SavedStateHandle(mapOf(ApprovalDetailRoute.ARG to a.key)), social, items, devices, vault, social, pairing, itemWays = ways,
        )
    }

    /** The tap holds are process-wide and these tests clear no view model: each test starts with none. */
    @org.junit.Before
    fun noHolds() {
        ApprovalsDeciding.held.value.forEach { (k, n) -> repeat(n) { ApprovalsDeciding.release(k) } }
        listOf("device:device.session.pending:s1", "device:approval.pending:h1").forEach { k ->
            while (ApprovalsDeciding.showsOutcome(k)) ApprovalsDeciding.outcomeShown(k, false)
        }
    }

    /**
     * (#17832) While its answer is on its way the screen holds a tap for another request; once the answer has settled it holds
     * nothing (the tap goes ahead, as the plan says), and a screen cleared mid-answer releases its hold.
     */
    @Test
    fun aScreenHoldsTapsWhileItsAnswerIsOnItsWay() = runTest {
        val store = androidx.lifecycle.ViewModelStore()
        fun made(a: Approval.DeviceRequest) = androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm(a) as T
            },
        )[ApprovalDetailViewModel::class.java]
        val a = made(session())
        runCurrent()
        val key = a.uiState.value.key
        assertFalse("nothing answered yet", ApprovalsDeciding.isHeld(key))
        var gate = CompletableDeferred<Unit>()
        social.deviceApprovalGate = gate
        a.approve()
        runCurrent()
        assertTrue("on its way", ApprovalsDeciding.isHeld(key))
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse("settled", ApprovalsDeciding.isHeld(key))
        // A screen that goes while its answer is on its way gives its hold back.
        store.clear()
        val b = made(session())
        runCurrent()
        gate = CompletableDeferred()
        social.deviceApprovalGate = gate
        b.approve()
        runCurrent()
        assertTrue(ApprovalsDeciding.isHeld(key))
        store.clear()
        assertFalse("cleared mid-answer", ApprovalsDeciding.isHeld(key))
        gate.complete(Unit)
    }

    /** (#17832) A failed answer is on screen: the shell opens a request tapped then over this screen, so Back shows it. */
    @Test
    fun aFailedAnswerIsAnOutcomeTheShellKeepsUnderATappedRequest() = runTest {
        val store = androidx.lifecycle.ViewModelStore()
        val a = androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm(session()) as T
            },
        )[ApprovalDetailViewModel::class.java]
        runCurrent()
        val key = a.uiState.value.key
        social.fail["approveDeviceRequest"] = VaultFailure(FailureKind.NETWORK)
        a.approve()
        advanceUntilIdle()
        assertTrue(a.uiState.value.showsOutcome)
        assertTrue(ApprovalsDeciding.showsOutcome(key))
        store.clear()
        assertFalse(ApprovalsDeciding.showsOutcome(key))
    }

    /**
     * (#466 round) What counts as an outcome on screen: an answer was sent, it is no longer on its way, and the screen has not
     * closed. Every ending counts; a failure with no answer sent (a payload that did not load) does not.
     */
    @Test
    fun anOutcomeIsAnAnswerSentThatHasNotClosed() {
        val answered = ApprovalDetailUiState("k", answered = true)
        val endings = mapOf(
            "a failed answer" to answered.copy(error = FailureKind.NETWORK),
            "a critical use's result" to answered.copy(criticalResult = "ok"),
            "a device request's outcome" to answered.copy(outcome = DeviceOutcome.Allowed(null)),
            "a failed end of access" to answered.copy(endFailure = EndFailure(FailureKind.NETWORK, null)),
            "a failed mute" to answered.copy(muteError = FailureKind.NETWORK),
            "a withdrawn request" to answered.copy(withdrawn = true),
            "a document change" to answered,
            "Share once's issue" to answered.copy(locationIssue = com.vettid.core.data.location.SendIssue.LOCATION_OFF),
            "a refused permission" to answered.copy(locationIssue = com.vettid.core.data.location.SendIssue.NO_PERMISSION),
        )
        for ((name, state) in endings) assertTrue(name, state.showsOutcome)
        assertFalse("still on its way", answered.copy(busy = true).showsOutcome)
        assertFalse("closed", answered.copy(done = true).showsOutcome)
        assertFalse("no answer sent: a payload that did not load", ApprovalDetailUiState("k", error = FailureKind.NETWORK).showsOutcome)
    }

    /** (#466 round) A plain success closes the screen (a Deny): no outcome, so a request tapped then replaces it. */
    @Test
    fun aPlainSuccessIsNoOutcome() = runTest {
        val store = androidx.lifecycle.ViewModelStore()
        val a = androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm(session()) as T
            },
        )[ApprovalDetailViewModel::class.java]
        runCurrent()
        val key = a.uiState.value.key
        a.deny()
        advanceUntilIdle()
        val s = a.uiState.value
        assertTrue("setup: answered and closed", s.answered && s.done)
        assertFalse(s.showsOutcome)
        assertFalse(ApprovalsDeciding.showsOutcome(key))
        store.clear()
    }

    /**
     * (#466 round) The outcome is flagged before the hold goes: a tap waiting for the hold (an immediate collector) sees the
     * outcome already, so it opens over this screen, not in its place.
     */
    @Test
    fun theOutcomeIsFlaggedBeforeTheHoldGoes() = runTest {
        val store = androidx.lifecycle.ViewModelStore()
        val a = androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm(session()) as T
            },
        )[ApprovalDetailViewModel::class.java]
        runCurrent()
        val key = a.uiState.value.key
        val seen = mutableListOf<Boolean>()
        val watcher = backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            var held = false
            ApprovalsDeciding.held.collect {
                val now = ApprovalsDeciding.isHeld(key)
                if (held && !now) seen += ApprovalsDeciding.showsOutcome(key) // the moment the hold goes
                held = now
            }
        }
        social.fail["approveDeviceRequest"] = VaultFailure(FailureKind.NETWORK)
        a.approve()
        advanceUntilIdle()
        assertTrue("setup: the hold went", seen.isNotEmpty())
        assertTrue("the outcome was not flagged when the hold went", seen.all { it })
        watcher.cancel()
        store.clear()
    }
}
