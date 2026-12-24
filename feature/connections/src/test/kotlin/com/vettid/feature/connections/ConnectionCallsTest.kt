// Test data: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength")

package com.vettid.feature.connections

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import com.vettid.core.data.calls.CallAvailability
import com.vettid.core.data.calls.CallPermissions
import com.vettid.core.data.calls.ConnectionCalls
import com.vettid.core.data.social.ConnectionInfo
import com.vettid.core.data.social.ConnectionState
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.data.vault.VaultFailure
import com.vettid.core.testing.FakeCalls
import com.vettid.core.testing.FakeSharing
import com.vettid.core.testing.FakeSocial
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** (C2, VAULT-MESSAGING §10.10 "Permission and limits") "Calls with <First>" on a connection's page. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h2400dp")
class ConnectionCallsTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val main = MainDispatcherRule()

    private val social = FakeSocial()
    private val calls = FakeCalls()

    private fun vm(id: String = "c1") = ConnectionDetailViewModel(SavedStateHandle(mapOf(ConnectionDetailRoute.ARG to id)), social, FakeSharing(), calls = calls)

    private fun read(vararg differing: Pair<String, ConnectionCalls>) {
        calls.permissions.value = CallPermissions(supported = true, known = true, differing = differing.toMap())
    }

    @Test
    fun theSwitchIsShownOnlyForAConnectedPersonOnceTheVaultSaid() = runTest {
        social.seed(listOf(FakeSocial.connection("c1", "Ada Lovelace")))
        val vm = vm()
        advanceUntilIdle()
        // Not read yet (or a vault before C2): no switch.
        assertNull(vm.uiState.value.calls)
        read()
        advanceUntilIdle()
        assertEquals(DetailCalls(allowed = true, limited = false), vm.uiState.value.calls)
        assertTrue(vm.uiState.value.canCall)
        // A closed vault: no switch.
        calls.availability.value = CallAvailability.CLOSED
        advanceUntilIdle()
        assertNull(vm.uiState.value.calls)
    }

    /**
     * Calls are in every build, release included (owner decision 2026-11-14): Call and the calls row follow whether the
     * vault is open alone. A closed vault and a build without calls show neither (also checked in the release's
     * configuration: ReleaseCallGateTest in `:app`).
     */
    @Test
    fun callAndTheRowShowOnlyWhileTheVaultIsOpen() = runTest {
        social.seed(listOf(FakeSocial.connection("c1", "Ada Lovelace")))
        read()
        val vm = vm()
        val shown = CallAvailability.entries.associateWith { a ->
            calls.availability.value = a
            advanceUntilIdle()
            vm.uiState.value.canCall to (vm.uiState.value.calls != null)
        }
        assertEquals(
            mapOf(
                CallAvailability.NOT_IN_BUILD to (false to false),
                CallAvailability.CLOSED to (false to false),
                CallAvailability.READY to (true to true),
                CallAvailability.IN_CALL to (false to true),
            ),
            shown,
        )
    }

    @Test
    fun neverForAService() = runTest {
        social.seed(listOf(ConnectionInfo("c1", "Example Cooperative", ConnectionState.ACTIVE, firstName = "Example", lastName = "Cooperative", service = true)))
        read()
        val vm = vm()
        advanceUntilIdle()
        assertNull(vm.uiState.value.calls)
    }

    @Test
    fun offTakesTheCallAwayAndLimitedIsSaid() = runTest {
        social.seed(listOf(FakeSocial.connection("c1", "Ada Lovelace")))
        read("c1" to ConnectionCalls(allowed = true, limited = true))
        val vm = vm()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.calls!!.limited)
        vm.setCallsAllowed(false)
        advanceUntilIdle()
        assertEquals(listOf("c1" to false), calls.allowedSet)
        assertFalse(vm.uiState.value.calls!!.allowed)
        assertFalse("no Call while calls are off", vm.uiState.value.canCall)
        assertTrue("shown disabled while calls are off", vm.uiState.value.callsOff)
        vm.call()
        assertTrue(calls.called.isEmpty())
        assertFalse(vm.uiState.value.callsChanging)
    }

    @Test
    fun aRefusalIsSaidAndChangesNothing() = runTest {
        social.seed(listOf(FakeSocial.connection("c1", "Ada Lovelace")))
        read()
        calls.setFailure = VaultFailure(FailureKind.NETWORK)
        val vm = vm()
        advanceUntilIdle()
        vm.setCallsAllowed(false)
        advanceUntilIdle()
        assertEquals(FailureKind.NETWORK, vm.uiState.value.error)
        assertTrue(vm.uiState.value.calls!!.allowed)
        assertFalse(vm.uiState.value.callsChanging)
    }

    @Test
    fun theCardSaysOffAndLimited() {
        rule.setContent { CallsCard(allowed = false, limited = false, first = "Ada", enabled = true, onChange = {}) }
        rule.onNodeWithText("Calls with Ada").assertIsDisplayed()
        rule.onNodeWithTag("detail_calls_note").assertIsDisplayed()
        rule.onNodeWithText("Off both ways. Ada can't call you and you can't call Ada. Ada isn't told: their calls just go unanswered.").assertIsDisplayed()
    }

    @Test
    fun theLimitedNote() {
        rule.setContent { CallsCard(allowed = true, limited = true, first = "Ada", enabled = true, onChange = {}) }
        rule.onNodeWithText("Ada called several times without an answer, so their calls won't ring for a while.").assertIsDisplayed()
    }

    /** (C2, owner decisions 2026-11-12) Calls off: the page's Call is disabled, with "Calls with <First> are off." above it. */
    @Test
    fun offShowsCallDisabledWithTheHint() {
        val ada = ConnectionInfo("c1", "Countess", ConnectionState.ACTIVE, firstName = "Ada", lastName = "Lovelace")
        rule.setContent {
            ConnectionDetailScreen(
                ConnectionDetailUiState(ada.id, ada, null, loading = false, callsOff = true, calls = DetailCalls(allowed = false, limited = false)),
                DetailActions(),
            )
        }
        rule.onNodeWithContentDescription("Call").assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Calls with \u2068Ada\u2069 are off."))
        rule.onNodeWithTag("pill_hint").assertIsDisplayed()
        rule.onNodeWithText("Calls with \u2068Ada\u2069 are off.").assertIsDisplayed()
    }

    /** (GC #33638) Out of reach, the page still opens the chat, to read it; there is no call. Not for the other states or a service. */
    @Test
    fun outOfReachKeepsTheChatAndNoCall() {
        val ada = ConnectionInfo("c1", "Countess", ConnectionState.STALE, firstName = "Ada", lastName = "Lovelace")
        var shown by mutableStateOf(ada)
        rule.setContent {
            ConnectionDetailScreen(ConnectionDetailUiState(shown.id, shown, null, loading = false, canCall = true), DetailActions())
        }
        val chat = rule.onNodeWithContentDescription("Message", substring = true)
        chat.assertIsEnabled()
        rule.onNodeWithContentDescription("Call").assertDoesNotExist()
        for (c in listOf(ada.copy(state = ConnectionState.PENDING), ada.copy(state = ConnectionState.BLOCKED), ada.copy(service = true))) {
            shown = c
            rule.waitForIdle()
            chat.assertDoesNotExist()
        }
    }

    @Test
    fun onShowsCallEnabledWithNoHint() {
        val ada = ConnectionInfo("c1", "Countess", ConnectionState.ACTIVE, firstName = "Ada", lastName = "Lovelace")
        rule.setContent {
            ConnectionDetailScreen(
                ConnectionDetailUiState(ada.id, ada, null, loading = false, canCall = true, calls = DetailCalls(allowed = true, limited = false)),
                DetailActions(),
            )
        }
        rule.onNodeWithContentDescription("Call").assertIsEnabled()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        rule.onNodeWithTag("pill_hint").assertDoesNotExist()
    }

    /** (C4, GC #21845 item 8) "Video call" goes on Call's terms, and only on a phone with a usable camera. */
    @Test
    fun theVideoCallGoesOnCallsTermsWithACamera() = runTest {
        social.seed(listOf(FakeSocial.connection("c1", "Ada Lovelace")))
        val vm = vm()
        read()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canCall && vm.uiState.value.videoCalls)
        vm.callVideo()
        assertEquals(listOf("c1"), calls.calledVideo)
        read("c1" to ConnectionCalls(allowed = false))
        advanceUntilIdle()
        vm.callVideo()
        assertEquals("calls off: none", listOf("c1"), calls.calledVideo)
        read()
        calls.videoCalls = false
        val noCamera = vm()
        advanceUntilIdle()
        assertFalse(noCamera.uiState.value.videoCalls)
        noCamera.callVideo()
        assertEquals("no camera: none", listOf("c1"), calls.calledVideo)
    }
}

