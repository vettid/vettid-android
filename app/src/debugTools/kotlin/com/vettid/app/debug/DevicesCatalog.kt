// Debug-only sample data for screenshots: long literal rows are clearer than wrapped ones.
@file:Suppress("MaxLineLength", "MagicNumber")

package com.vettid.app.debug

import androidx.compose.runtime.Composable
import com.vettid.core.data.devices.AgentGrant
import com.vettid.core.data.devices.DeviceInfo
import com.vettid.core.data.devices.GrantApproval
import com.vettid.core.data.items.ListLoad
import com.vettid.core.data.items.ShareMode
import com.vettid.core.data.items.ShareRule
import com.vettid.core.data.items.TagMatch
import com.vettid.core.data.vault.FailureKind
import com.vettid.core.ui.components.ShellChrome
import com.vettid.feature.devices.DeviceConfirm
import com.vettid.feature.devices.DeviceFailure
import com.vettid.core.data.devices.PairRole
import com.vettid.core.data.devices.PairingCode
import com.vettid.core.data.devices.PairingStage
import com.vettid.core.data.devices.PairingState
import com.vettid.core.data.devices.PendingPairing
import com.vettid.feature.devices.DevicePageActions
import com.vettid.feature.devices.PairActions
import com.vettid.feature.devices.PairScreen
import com.vettid.feature.devices.PairUiState
import com.vettid.feature.devices.DevicePageScreen
import com.vettid.feature.devices.DeviceUiState
import com.vettid.feature.devices.DevicesScreen
import com.vettid.feature.devices.DevicesUiState
import com.vettid.core.data.devices.HostProblem
import com.vettid.core.data.devices.ItemWay
import com.vettid.core.data.devices.FolderProblem
import com.vettid.core.data.devices.ItemWaysRules
import com.vettid.core.data.devices.ProgramProblem
import com.vettid.core.data.devices.RunSettings
import com.vettid.feature.devices.ItemWaysActions
import com.vettid.feature.devices.ItemWaysScreen
import com.vettid.feature.devices.ItemWaysUiState
import com.vettid.feature.devices.WayItemRow
import com.vettid.feature.devices.WaysConfirm
import com.vettid.feature.devices.WaysPrompt
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Devices & agents (ANDROID-PLAN 0.1.53 AA1): the list (empty, agents and desktops, a paused agent, failed), a device's
 * page with and without access, and each confirmation and notice.
 */
internal object DevicesCatalog {
    private val now = Instant.now()
    private val chrome = ShellChrome(accountName = "Sam Rivera", onMenuClick = {}, onAvatarClick = {})
    private const val IK = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    private val phone = DeviceInfo("me", "app", "Pixel 10 Pro", null, null, null, null, thisPhone = true)
    private val agent = DeviceInfo(
        "a1", "agent", "Claude on work laptop", IK, now.minus(3, ChronoUnit.DAYS), now.minus(10, ChronoUnit.MINUTES), now.plus(90, ChronoUnit.MINUTES),
    )
    private val paused = DeviceInfo("a2", "agent", "Research agent", IK, now.minus(9, ChronoUnit.DAYS), now.minus(2, ChronoUnit.HOURS), null, paused = true)
    private val desktop = DeviceInfo("d1", "desktop", "Office desktop", IK, now.minus(40, ChronoUnit.DAYS), null, null)
    private val unknown = DeviceInfo("x1", "kiosk", "Front desk", IK, now.minus(20, ChronoUnit.DAYS), now.minus(5, ChronoUnit.DAYS), null)

    private fun list(vararg d: DeviceInfo) = DevicesUiState(devices = d.toList(), load = ListLoad.LOADED)

    @Composable
    private fun Screen(s: DevicesUiState) = DevicesScreen(s, chrome)

    @Composable
    private fun Page(s: DeviceUiState) = DevicePageScreen(s, DevicePageActions())

    // AA7: how an agent may use an item (ANDROID-PLAN 0.1.137).
    private const val SHA = "1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e8f9a0b1c2d3e4f5a6b7c8d9e0f1a2b"
    private val allWays = """{"agent_id":"a1","item_id":"i1","version":3,"ways":["use","run","proxy","reveal"],""" +
        """"run":{"programs":[{"program":"/usr/bin/git","sha256":"$SHA","path":"/usr/bin/git","env":["GH_HOST"]},""" +
        """{"program":"C:\\tools\\build.cmd","env":[]},{"program":"gh","env":[]}],"each":false},""" +
        """"proxy":{"hosts":["api.github.com","uploads.github.com"],"header":"Authorization","prefix":"Bearer "}}"""
    private const val NO_WAYS = """{"agent_id":"a1","item_id":"i1","ways":["use"]}"""
    private const val UNKNOWN_WAYS = """{"agent_id":"a1","item_id":"i1","version":2,"ways":["use","reveal","stream"],"stream":{"rate":1}}"""

    /** AA9: a binding whose vault answers with `run.folders` (one read only, one that may change files). */
    private const val FOLDER_WAYS = """{"agent_id":"a1","item_id":"i1","version":5,"ways":["use","run"],""" +
        """"run":{"programs":[{"program":"/usr/bin/git","env":[]}],"each":true,""" +
        """"folders":[{"path":"/home/you/project","write":false},{"path":"C:\\Users\\you\\reports","write":true}]}}"""

    private fun ways(json: String, f: (ItemWaysUiState) -> ItemWaysUiState = { it }): ItemWaysUiState {
        val r = ItemWaysRules.one(json.toByteArray())!!
        return f(ItemWaysUiState(agentName = "Claude on work laptop", itemName = "GitHub token", read = r, draft = r.ways))
    }

    @Composable
    private fun Ways(s: ItemWaysUiState) = ItemWaysScreen(s, ItemWaysActions())

    private val wayRows = listOf(
        WayItemRow("i1", "GitHub token", true, listOf(ItemWay.USE, ItemWay.RUN, ItemWay.PROXY, ItemWay.REVEAL)),
        WayItemRow("i2", "Staging database", true, listOf(ItemWay.USE)),
        WayItemRow("i3", null, true, listOf(ItemWay.USE, ItemWay.RUN)),
    )

    // AA4: the agent's share rules (ANDROID-PLAN 0.1.116).
    private val askRule = ShareRule(
        "r1", 1, null, "a1", listOf("api"), perHour = 60, perDay = 1_000, expiresAt = now.plus(28, ChronoUnit.DAYS),
        included = listOf("i1", "i2"), pending = listOf("i3"), statusTtl = 900,
    )
    private val autoRule = ShareRule("r2", 1, null, "a1", listOf("keys", "ops"), TagMatch.ANY, ShareMode.AUTO, perHour = 5, perDay = 50, included = listOf("i4"))

    // AA3: the agent's other permissions (ANDROID-PLAN 0.1.116 §4 "An agent's permissions").
    private val askGrant = AgentGrant("g1", "connection.list", 1, GrantApproval.ASK, 60, 1_000, null, emptyList(), 900)
    private val autoGrant = AgentGrant(
        "g2", "message.send", 2, GrantApproval.AUTO, 60, 1_000, now.plus(28, ChronoUnit.DAYS), listOf("c1", "c2", "gone"), 3_600,
    )
    private val unknownGrant = AgentGrant("g3", "wallet.send", 1, GrantApproval.ASK, 60, 1_000, null, emptyList(), 900)
    private val names = mapOf("c1" to "Sam Lee", "c2" to "Ana Ruiz")

    private val code = PairingCode("p1", "eyJ2IjoyLCJ0IjoiYSIsInIiOiJodHRwczovL3JlbGF5LnZldHRpZC5vcmcifQ", now.plus(581, ChronoUnit.SECONDS))
    private val shortCode = PairingCode("p1", link = null, exp = now.plus(581, ChronoUnit.SECONDS), short = "7K3QM9P2")

    private fun PairingCode.withRelay(relay: String) = PairingCode(pairingId, link, exp, short, relay)
    private val pending = PendingPairing("p1", "Claude on work laptop", "123456", now.plus(10, ChronoUnit.MINUTES))

    @Composable
    private fun Pair(
        stage: PairingStage,
        sheet: Boolean = false,
        held: Boolean = false,
        error: FailureKind? = null,
        role: PairRole = PairRole.AGENT,
    ) = PairScreen(PairUiState(PairingState(stage, error = error, role = role), held = held, sheet = sheet), PairActions())

    val screens: Map<String, @Composable () -> Unit> = linkedMapOf(
        "devices" to { Screen(list(phone, agent, paused, desktop, unknown)) },
        "devices.empty" to { Screen(list(phone)) },
        "devices.loading" to { Screen(DevicesUiState(load = ListLoad.LOADING)) },
        "devices.failed" to { Screen(DevicesUiState(load = ListLoad.FAILED, error = FailureKind.NETWORK)) },
        "devices.removed" to { Screen(list(phone, agent).copy(removedDevice = agent.copy(name = "Old agent"))) },
        "devices.page_agent" to { Page(DeviceUiState(device = agent, loaded = true)) },
        "devices.page_no_access" to { Page(DeviceUiState(device = paused, loaded = true)) },
        "devices.page_desktop" to { Page(DeviceUiState(device = desktop, loaded = true)) },
        "devices.end_access_confirm" to { Page(DeviceUiState(device = agent, loaded = true, confirm = DeviceConfirm.END_ACCESS)) },
        "devices.remove_agent_confirm" to { Page(DeviceUiState(device = agent, loaded = true, confirm = DeviceConfirm.REMOVE, removalBoundSeconds = 960)) },
        "devices.remove_agent_no_permissions" to { Page(DeviceUiState(device = agent, loaded = true, confirm = DeviceConfirm.REMOVE)) },
        "devices.remove_desktop_confirm" to { Page(DeviceUiState(device = desktop, loaded = true, confirm = DeviceConfirm.REMOVE)) },
        "devices.end_failed" to { Page(DeviceUiState(device = agent, loaded = true, failure = DeviceFailure.END_ACCESS, error = FailureKind.NETWORK)) },
        "devices.remove_failed" to { Page(DeviceUiState(device = agent, loaded = true, failure = DeviceFailure.REMOVE, error = FailureKind.NETWORK)) },
        "devices.page_agent_rules" to { Page(DeviceUiState(device = agent, loaded = true, rules = listOf(askRule), rulesLoaded = true)) },
        "devices.page_agent_rules_ways" to {
            Page(DeviceUiState(device = agent, loaded = true, rules = listOf(askRule, autoRule), rulesLoaded = true, itemWays = true))
        },
        "devices.page_agent_rules_warning" to {
            Page(DeviceUiState(device = agent, loaded = true, rules = listOf(askRule, autoRule), rulesLoaded = true, itemWays = false))
        },
        "devices.page_agent_items" to {
            Page(DeviceUiState(device = agent, loaded = true, rules = listOf(askRule), rulesLoaded = true, itemWays = true, wayItems = wayRows, wayItemsLoaded = true))
        },
        "devices.page_agent_items_failed" to {
            Page(DeviceUiState(device = agent, loaded = true, rulesLoaded = true, itemWays = true, wayItemsError = FailureKind.NETWORK))
        },
        "devices.item_ways" to { Ways(ways(allWays)) },
        "devices.item_ways_none" to { Ways(ways(NO_WAYS)) },
        "devices.item_ways_read_only" to { Ways(ways(UNKNOWN_WAYS)) },
        "devices.item_ways_program" to { Ways(ways(allWays) { it.copy(openProgram = 0, editInput = "/usr/bin/git") }) },
        "devices.item_ways_folders" to { Ways(ways(FOLDER_WAYS)) },
        "devices.item_ways_folder" to { Ways(ways(FOLDER_WAYS) { it.copy(openFolder = 0) }) },
        "devices.item_ways_folder_refused" to {
            Ways(ways(FOLDER_WAYS) { it.copy(folderInput = "/home/you/project/src", folderProblem = FolderProblem.NESTED) })
        },
        "devices.item_ways_pin_full" to { Ways(ways(allWays) { it.copy(fullPin = SHA) }) },
        "devices.item_ways_reveal_on" to { Ways(ways(allWays) { it.copy(confirm = WaysConfirm.RevealOn) }) },
        "devices.item_ways_run_off" to { Ways(ways(allWays) { it.copy(confirm = WaysConfirm.RunOff) }) },
        "devices.item_ways_proxy_off" to { Ways(ways(allWays) { it.copy(confirm = WaysConfirm.ProxyOff) }) },
        "devices.item_ways_each_off" to { Ways(ways(allWays) { it.copy(confirm = WaysConfirm.EachOff) }) },
        "devices.item_ways_remove_last" to { Ways(ways(allWays) { it.copy(confirm = WaysConfirm.RemoveLastProgram(0)) }) },
        "devices.item_ways_forget_pin" to { Ways(ways(allWays) { it.copy(confirm = WaysConfirm.ForgetPin(0)) }) },
        "devices.item_ways_password" to { Ways(ways(allWays) { it.copy(prompt = WaysPrompt()) }) },
        "devices.item_ways_alarm" to { Ways(ways(allWays) { it.copy(prompt = WaysPrompt(error = FailureKind.CREDENTIAL_FROZEN)) }) },
        "devices.item_ways_program_refused" to {
            Ways(ways(NO_WAYS) { s -> s.copy(draft = s.draft?.copy(ways = s.draft!!.ways + ItemWay.RUN, run = RunSettings()), programInput = "bin/git", programProblem = ProgramProblem.NOT_PATH_OR_NAME) })
        },
        "devices.item_ways_host_refused" to {
            Ways(ways(allWays) { it.copy(hostInput = "10.0.0.1", hostProblem = HostProblem.IP_ADDRESS) })
        },
        "devices.item_ways_changed_elsewhere" to { Ways(ways(allWays) { it.copy(changedElsewhere = true) }) },
        "devices.item_ways_not_included" to { Ways(ways(allWays) { it.copy(notIncluded = true) }) },
        "devices.item_ways_bad_request" to { Ways(ways(allWays) { it.copy(refused = "run.programs[0].env[1]: VETTID_IN is reserved") }) },
        "devices.item_ways_bad_request_fallback" to { Ways(ways(allWays) { it.copy(refused = "") }) },
        "devices.page_agent_rules_none" to { Page(DeviceUiState(device = agent, loaded = true, rulesLoaded = true)) },
        "devices.page_agent_rules_failed" to { Page(DeviceUiState(device = agent, loaded = true, rulesError = FailureKind.NETWORK)) },
        "devices.page_agent_rules_limit" to {
            Page(DeviceUiState(device = agent, loaded = true, rulesLoaded = true, rules = (1..64).map { askRule.copy(ruleId = "r$it", tags = listOf("tag$it")) }))
        },
        "devices.page_agent_rule_saved" to { Page(DeviceUiState(device = agent, loaded = true, rules = listOf(askRule), rulesLoaded = true, ruleSaved = true)) },
        "devices.page_agent_permissions" to {
            Page(DeviceUiState(device = agent, loaded = true, permissions = listOf(askGrant, autoGrant, unknownGrant), permissionsLoaded = true, connectionNames = names))
        },
        "devices.page_agent_permissions_failed" to { Page(DeviceUiState(device = agent, loaded = true, permissionsError = FailureKind.NETWORK)) },
        "devices.page_agent_permissions_failed_rows" to {
            Page(DeviceUiState(device = agent, loaded = true, permissions = listOf(askGrant), permissionsLoaded = true, permissionsError = FailureKind.NETWORK))
        },
        "devices.page_agent_permissions_unreadable_grant" to {
            Page(
                DeviceUiState(
                    device = agent, loaded = true, permissionsLoaded = true,
                    permissions = listOf(AgentGrant(null, "", 0, GrantApproval.UNKNOWN, 60, 1_000, null, emptyList(), 3_600), askGrant),
                ),
            )
        },
        "devices.page_agent_paused" to {
            Page(DeviceUiState(device = agent.copy(paused = true), loaded = true, permissions = listOf(askGrant), permissionsLoaded = true))
        },
        "devices.page_agent_paused_failed" to {
            Page(DeviceUiState(device = agent.copy(paused = true), loaded = true, failure = DeviceFailure.RESUME, error = FailureKind.NETWORK))
        },
        "devices.page_agent_permission_remove" to {
            Page(
                DeviceUiState(
                    device = agent, loaded = true, permissions = listOf(autoGrant), permissionsLoaded = true, connectionNames = names,
                    confirm = DeviceConfirm.REMOVE_PERMISSION, confirmGrant = autoGrant,
                ),
            )
        },
        "devices.page_agent_permission_remove_unknown" to {
            Page(
                DeviceUiState(
                    device = agent, loaded = true, permissions = listOf(unknownGrant), permissionsLoaded = true,
                    confirm = DeviceConfirm.REMOVE_PERMISSION, confirmGrant = unknownGrant,
                ),
            )
        },
        "devices.page_agent_permission_remove_failed" to {
            Page(
                DeviceUiState(
                    device = agent, loaded = true, permissions = listOf(askGrant), permissionsLoaded = true,
                    failure = DeviceFailure.REMOVE_PERMISSION, error = FailureKind.NETWORK,
                ),
            )
        },
        "devices.pair_paired_unknown" to { Pair(PairingStage.Paired("Claude on work laptop", null)) },
        "devices.pair_code" to { Pair(PairingStage.Code(code)) },
        // (ANDROID-PLAN 0.1.143) The short code first; the relay line only for another relay than the app's own.
        "devices.pair_short_code" to { Pair(PairingStage.Code(shortCode)) },
        "devices.pair_short_code_relay" to { Pair(PairingStage.Code(shortCode.withRelay("relay.example.org:8443"))) },
        "devices.pair_desktop_short_code" to { Pair(PairingStage.Code(shortCode), role = PairRole.DESKTOP) },
        "devices.pair_expired" to { Pair(PairingStage.CodeExpired("p1", now)) },
        "devices.pair_failed" to { Pair(PairingStage.Idle, error = FailureKind.NETWORK) },
        "devices.pair_compare" to { Pair(PairingStage.Compare(pending)) },
        "devices.pair_compare_sheet" to { Pair(PairingStage.Compare(pending), sheet = true) },
        "devices.pair_cannot_compare" to { Pair(PairingStage.Compare(PendingPairing("p1", "Claude", null, pending.ends))) },
        "devices.pair_rejected" to { Pair(PairingStage.Rejected(told = true)) },
        "devices.pair_paired" to { Pair(PairingStage.Paired("Claude on work laptop", "a1")) },
        "devices.pair_ended" to { Pair(PairingStage.Ended) },
        "devices.pair_lost" to { Pair(PairingStage.Idle, held = true) },
        // Pair a desktop (owner decision 2026-11-05): the desktop's variants of the pairing screens.
        "devices.pair_desktop_code" to { Pair(PairingStage.Code(code), role = PairRole.DESKTOP) },
        "devices.pair_desktop_expired" to { Pair(PairingStage.CodeExpired("p1", now), role = PairRole.DESKTOP) },
        "devices.pair_desktop_failed" to { Pair(PairingStage.Idle, error = FailureKind.NETWORK, role = PairRole.DESKTOP) },
        "devices.pair_desktop_compare" to { Pair(PairingStage.Compare(pending), role = PairRole.DESKTOP) },
        "devices.pair_desktop_compare_sheet" to { Pair(PairingStage.Compare(pending), sheet = true, role = PairRole.DESKTOP) },
        "devices.pair_desktop_cannot_compare" to {
            Pair(PairingStage.Compare(PendingPairing("p1", "Work laptop", null, pending.ends)), role = PairRole.DESKTOP)
        },
        "devices.pair_desktop_rejected" to { Pair(PairingStage.Rejected(told = true), role = PairRole.DESKTOP) },
        "devices.pair_desktop_paired" to { Pair(PairingStage.Paired("Work laptop", "d1"), role = PairRole.DESKTOP) },
        "devices.pair_desktop_ended" to { Pair(PairingStage.Ended, role = PairRole.DESKTOP) },
    )
}
