package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginemasterdns.deploy.MasterDnsDeployState
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.enginewarp.EndpointPresets
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpSettingsUiState
import ru.ozero.enginewarp.draftFromSlot
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1400dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineScreenRecompositionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun tag(id: String) = rule.onNodeWithTag(id)
    private fun label(id: Int) = rule.activity.getString(id)
    private fun text(id: Int) = rule.onNodeWithText(label(id))
    private fun update(action: () -> Unit) {
        rule.runOnIdle(action)
        rule.waitForIdle()
    }

    private fun replace(field: String, value: String) {
        tag(field).performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(value)) }
        rule.waitForIdle()
    }

    @Test
    fun byeDpiReloadRetargetsDnsAndNavigationAndHidesThePreviousDraftWhileLoading() {
        val settings = ByeDpiUiSettings.DEFAULT
        val content = ByeDpiSettingsUiState.Content(
            args = "-Ku",
            savedArgs = "-Ku",
            defaultArgs = "-An",
            defaultAccepted = false,
            dnsText = "192.0.2.1",
            savedDnsText = "192.0.2.1",
            useUiMode = false,
            savedUseUiMode = false,
            uiSettings = settings,
            savedUiSettings = settings,
        )
        val old = mockk<ByeDpiEngineSettingsViewModel>(relaxed = true)
        val next = mockk<ByeDpiEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow<ByeDpiSettingsUiState>(ByeDpiSettingsUiState.Loading)
        every { old.uiState } returns MutableStateFlow<ByeDpiSettingsUiState>(content)
        every { next.uiState } returns state
        val owner = mutableStateOf(old)
        val exits = mutableListOf<ByeDpiEngineSettingsViewModel>()
        val opens = mutableListOf<ByeDpiEngineSettingsViewModel>()
        rule.setContent {
            val current = owner.value
            OzeroTheme { ByeDpiEngineSettingsScreen({ exits += current }, { opens += current }, current) }
        }
        tag("byedpi_dns_field").assertTextContains("192.0.2.1")
        update { owner.value = next }
        tag("byedpi_dns_field").assertDoesNotExist()
        update { state.value = content.copy(dnsText = "192.0.2.2") }
        tag("byedpi_dns_field").assertTextContains("192.0.2.2")
        replace("byedpi_dns_field", "192.0.2.3")
        tag("byedpi_save_btn").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        tag("byedpi_open_strategy_test_btn").performSemanticsAction(SemanticsActions.OnClick)
        update { rule.activity.onBackPressedDispatcher.onBackPressed() }
        verify(exactly = 1) { next.onDnsChange("192.0.2.3") }
        verify(exactly = 1) { next.onSave() }
        verify(exactly = 0) { old.onSave() }
        assertEquals(listOf(next), exits)
        assertEquals(listOf(next), opens)
    }

    private fun slot(id: String, active: Boolean) = WarpConfigSlot(
        id = id,
        name = "Profile $id",
        isActive = active,
        config = WarpConfig(
            privateKey = "private",
            peerPublicKey = "peer",
            peerEndpoint = "$id.example:443",
            interfaceAddressV4 = "192.0.2.1/32",
            interfaceAddressV6 = "2001:db8::1/128",
        ),
    )

    private class WarpOwner(initial: WarpSettingsUiState) {
        val state = MutableStateFlow(initial)
        val cooldown = MutableStateFlow(0L)
        val model = mockk<WarpEngineSettingsViewModel>(relaxed = true)

        init {
            every { model.uiState } returns state
            every { model.cooldownRemainingMs } returns cooldown
            every { model.onEditDraftChange(any()) } answers {
                state.value = state.value.copy(editDraft = firstArg())
            }
            every { model.onEditCancel() } answers {
                state.value = state.value.copy(editDraft = null, errorMessage = null)
            }
        }
    }

    @Test
    fun warpReorderedSlotsAndGenerationControlsFollowTheCurrentStore() {
        val a = slot("alpha", true)
        val b = slot("beta", false)
        val first = WarpOwner(WarpSettingsUiState(slots = listOf(a, b), activeSlotId = a.id))
        val next = WarpOwner(first.state.value)
        val owner = mutableStateOf(first)
        rule.setContent {
            val current = owner.value
            OzeroTheme { WarpEngineSettingsScreen(onBack = {}, viewModel = current.model) }
        }
        val row = rule.onNodeWithText(b.name)
        val icons = rule.onAllNodes(hasAnyAncestor(hasText(b.name)) and hasClickAction())
        icons.assertCountEquals(2)
        row.assertIsNotSelected().performSemanticsAction(SemanticsActions.OnClick)
        icons[0].performClick()
        tag("warp_generate_button").performClick()
        update { owner.value = next }
        update {
            first.state.value = WarpSettingsUiState(errorMessage = "obsolete")
            first.cooldown.value = 82_000L
            next.state.value = next.state.value.copy(
                slots = listOf(b.copy(isActive = true, endpointList = listOf("one", "two")), a.copy(isActive = false)),
                activeSlotId = b.id,
            )
        }
        rule.onNodeWithText("obsolete").assertDoesNotExist()
        row.assertIsSelected()
        icons[0].performClick()
        icons[1].performClick()
        rule.onNodeWithText(a.name).assertIsNotSelected().performSemanticsAction(SemanticsActions.OnClick)
        tag("warp_generate_button").performClick()
        update { next.state.value = next.state.value.copy(isRegistering = true, progressMirror = "primary") }
        val cancel = tag("warp_cancel_button")
        cancel.assertExists()
        update {
            next.state.value =
                next.state.value.copy(progressMirror = "secondary", progressTotal = 8, progressCurrent = 3)
        }
        rule.onNodeWithText(rule.activity.getString(R.string.warp_progress_mirror_fmt, "secondary")).assertExists()
        cancel.performClick()
        update {
            next.state.value = WarpSettingsUiState(errorMessage = "Registration interrupted")
            next.cooldown.value = 59_000L
        }
        rule.onNodeWithText(rule.activity.getString(R.string.warp_next_generation_in_fmt, "0:59")).assertExists()
        row.assertDoesNotExist()
        update { next.cooldown.value = 0L }
        tag("warp_generate_button").performClick()
        verifyOrder {
            first.model.onSetActive(b.id)
            first.model.onStartEdit(b.id)
            first.model.onGenerate()
            next.model.onStartEdit(b.id)
            next.model.onDeleteSlot(b.id)
            next.model.onSetActive(a.id)
            next.model.onGenerate()
            next.model.onCancelGenerate()
            next.model.onGenerate()
        }
        verify(exactly = 0) { first.model.onDeleteSlot(any()) }
        verify(exactly = 0) { first.model.onCancelGenerate() }
    }

    @Test
    fun warpDraftReplacementRetargetsPresetsEditsSaveAndSystemBack() {
        val a = slot("alpha", true)
        val b = slot("beta", false)
        val first = WarpOwner(WarpSettingsUiState(slots = listOf(a), editDraft = draftFromSlot(a)))
        val next = WarpOwner(WarpSettingsUiState(slots = listOf(b), editDraft = draftFromSlot(b)))
        val owner = mutableStateOf(first)
        rule.setContent { OzeroTheme { WarpEngineSettingsScreen(onBack = {}, viewModel = owner.value.model) } }
        replace("warp_edit_name", "Original edit")
        val dns = DnsPresets.ALL.last()
        val endpoint = EndpointPresets.ALL.last()
        val preset = tag("warp_dns_preset_${dns.id}")
        preset.performSemanticsAction(SemanticsActions.OnClick)
        text(R.string.warp_edit_save).performClick()
        update { owner.value = next }
        tag("warp_edit_name").assertTextContains(b.name)
        preset.assertIsNotSelected()
        update { first.state.value = first.state.value.copy(errorMessage = "Old error") }
        rule.onNodeWithText("Old error").assertDoesNotExist()
        replace("warp_edit_name", "New edit")
        preset.performSemanticsAction(SemanticsActions.OnClick)
        tag("warp_tweaks_ep_${endpoint.id}").performSemanticsAction(SemanticsActions.OnClick)
        replace("warp_edit_mtu", "1420")
        replace("warp_edit_h4", "100")
        update { next.state.value = next.state.value.copy(errorMessage = "Retry") }
        rule.onNodeWithText("Retry").assertExists()
        text(R.string.warp_edit_save).performClick()
        assertEquals(
            draftFromSlot(b).copy(
                name = "New edit",
                dns = dns.servers.joinToString(", "),
                endpoint = endpoint.endpoint,
                mtu = "1420",
                h4 = "100",
            ),
            next.state.value.editDraft,
        )
        update { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText(b.name).assertExists()
        tag("warp_edit_name").assertDoesNotExist()
        assertEquals("Original edit", first.state.value.editDraft?.name)
        verify(exactly = 1) { first.model.onSaveEdit() }
        verify(exactly = 1) { next.model.onSaveEdit() }
        verify(exactly = 0) { first.model.onEditCancel() }
        verify(exactly = 1) { next.model.onEditCancel() }
    }

    @Test
    fun masterDnsReplacingTheControllerRetargetsResetAndSystemBack() {
        val first = mockk<MasterDnsSettingsViewModel>(relaxed = true)
        val next = mockk<MasterDnsSettingsViewModel>(relaxed = true)
        val error = MasterDnsSettingsState(deployState = MasterDnsDeployState.Error("connection_failed"))
        every { first.state } returns MutableStateFlow(error)
        every { next.state } returns MutableStateFlow(error.copy(deployState = MasterDnsDeployState.Removed))
        val owner = mutableStateOf(first)
        val exits = mutableListOf<MasterDnsSettingsViewModel>()
        rule.setContent {
            val current = owner.value
            OzeroTheme { MasterDnsSettingsScreen({ exits += current }, current) }
        }
        text(R.string.masterdns_deploy_retry_button).assertExists()
        update { owner.value = next }
        text(R.string.masterdns_deploy_state_removed).assertExists()
        text(R.string.masterdns_deploy_retry_button).performClick()
        update { rule.activity.onBackPressedDispatcher.onBackPressed() }
        verify(exactly = 1) { next.onDeployReset() }
        verify(exactly = 0) { first.onDeployReset() }
        assertEquals(listOf(next), exits)
    }

    private class SingboxOwner(initial: SingboxSettingsUiState) {
        val state = MutableStateFlow(initial)
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        init {
            every { model.state } returns state
        }
    }

    private fun profile(id: Long, name: String, group: Long = 1) =
        ProxyProfile(id, group, name, byteArrayOf(), 0, latencyMs = 22)

    @Test
    fun removedSelectionDisappearsAndThePickerAllowsProfilesWhenNoServerIsSelected() {
        val server = profile(1, "North")
        val group = SubscriptionGroup(id = 1, name = "Manual")
        val initial = SingboxSettingsUiState(
            groups = listOf(group),
            selectedProfileId = server.id,
            allProfiles = listOf(server),
        )
        val controller = SingboxOwner(initial)
        rule.setContent { OzeroTheme { SingboxEngineSettingsScreen({}, viewModel = controller.model) } }
        val current = rule.onNodeWithText(rule.activity.getString(R.string.singbox_current_server, server.name))
        current.assertExists()
        tag("singbox_chain_add").assertIsNotEnabled()
        update { controller.state.value = initial.copy(selectedProfileId = null) }
        current.assertDoesNotExist()
        tag("singbox_chain_add").assertIsEnabled().performClick()
        rule.onNode(hasText(server.name) and hasAnyAncestor(isDialog())).performClick()
        verify(exactly = 1) { controller.model.onChainProfileAdd(server) }
        verify(exactly = 0) { controller.model.onProfileSelect(any()) }
    }

    @Test
    fun singboxRefreshReplacesProfileDataWithoutRedirectingActionsToThePreviousGroup() {
        val remote = SubscriptionGroup(id = 1, name = "Remote", subscriptionUrl = "https://example.org/list")
        val local = SubscriptionGroup(id = 2, name = "Local")
        val old = profile(11, "Previous")
        val fresh = profile(11, "Replacement")
        val alternate = profile(12, "Alternative", local.id)
        val initial = SingboxSettingsUiState(
            groups = listOf(remote, local),
            expandedGroupId = remote.id,
            groupProfiles = mapOf(remote.id to listOf(old), local.id to listOf(alternate)),
            allProfiles = listOf(old, alternate),
            selectedProfileId = old.id,
        )
        val first = SingboxOwner(initial)
        val next = SingboxOwner(initial)
        val owner = mutableStateOf(first)
        val opens = mutableListOf<SingboxOwner>()
        rule.setContent {
            val current = owner.value
            OzeroTheme { SingboxEngineSettingsScreen({}, { opens += current }, current.model) }
        }
        val advanced = tag("singbox_advanced_settings_button")
        advanced.performClick()
        rule.onNodeWithText(old.name).performClick()
        rule.onNodeWithContentDescription(label(R.string.singbox_group_refresh)).performClick()
        update { owner.value = next }
        update {
            first.state.value = SingboxSettingsUiState()
            next.state.value = initial.copy(
                groups = listOf(local, remote),
                allProfiles = listOf(alternate, fresh),
                groupProfiles = initial.groupProfiles + (remote.id to listOf(fresh)),
                isRefreshing = setOf(remote.id),
                isPinging = setOf(local.id),
            )
        }
        advanced.performClick()
        rule.onNodeWithText(old.name).assertDoesNotExist()
        rule.onNodeWithText(fresh.name).performClick()
        tag("singbox_cancel_refresh_button").performClick()
        tag("singbox_cancel_ping_button").performClick()
        update {
            next.state.value = next.state.value.copy(
                isRefreshing = emptySet(),
                isPinging = emptySet(),
                expandedGroupId = local.id,
                selectedProfileId = alternate.id,
            )
        }
        rule.onNodeWithText(alternate.name).performClick()
        rule.onNode(hasText(label(R.string.singbox_group_ping)) and hasParent(hasText(local.name))).performClick()
        rule.onNodeWithContentDescription(label(R.string.singbox_group_refresh)).performClick()
        tag("singbox_delete_group_${local.id}").performClick()
        update { next.state.value = next.state.value.copy(groups = listOf(remote, local)) }
        rule
            .onNodeWithText(rule.activity.getString(R.string.singbox_group_delete_confirm_message, local.name))
            .assertExists()
        text(R.string.singbox_group_delete).performClick()
        assertEquals(listOf(first, next), opens)
        verifyOrder {
            first.model.onProfileSelect(old)
            first.model.onRefresh(remote.id)
            next.model.onProfileSelect(fresh)
            next.model.onCancel(refresh = true)
            next.model.onCancel(ping = true)
            next.model.onProfileSelect(alternate)
            next.model.onPing(local.id)
            next.model.onRefresh(remote.id)
            next.model.onDeleteGroup(local)
        }
        verify(exactly = 0) { first.model.onDeleteGroup(any()) }
    }

    @Test
    fun singboxOpenChainPickerTracksEligibilityAndRebindsActionsWhenTheStoreChanges() {
        val a = profile(1, "Alpha")
        val b = profile(2, "Beta")
        val c = profile(3, "Gamma")
        val d = profile(4, "Delta")
        val initial = SingboxSettingsUiState(
            allProfiles = listOf(a, b, c, d),
            selectedProfileId = a.id,
            chainProfileIds = listOf(b.id),
        )
        val first = SingboxOwner(initial)
        val next = SingboxOwner(initial.copy(selectedProfileId = c.id, chainProfileIds = listOf(d.id, b.id)))
        val owner = mutableStateOf(first)
        rule.setContent { OzeroTheme { SingboxEngineSettingsScreen({}, viewModel = owner.value.model) } }
        val add = tag("singbox_chain_add")
        val remove = rule.onAllNodesWithContentDescription(label(R.string.singbox_chain_remove))
        remove[0].performClick()
        add.performClick()
        fun candidate(name: String) = rule.onNode(hasText(name) and hasAnyAncestor(isDialog()))
        candidate(c.name).assertExists()
        candidate(d.name).assertExists()
        update { owner.value = next }
        candidate(c.name).assertDoesNotExist()
        candidate(d.name).assertDoesNotExist()
        candidate(a.name).performClick()
        verify(exactly = 1) { next.model.onChainProfileAdd(a) }
        verify(exactly = 0) { first.model.onChainProfileAdd(any()) }
        update { next.state.value = next.state.value.copy(chainProfileIds = listOf(a.id, b.id, d.id)) }
        add.assertIsNotEnabled()
        remove.assertCountEquals(3)
        remove[0].performClick()
        update { next.state.value = next.state.value.copy(chainProfileIds = listOf(d.id, b.id)) }
        add.assertIsEnabled()
        remove[0].performClick()
        verifyOrder {
            first.model.onChainProfileRemove(b.id)
            next.model.onChainProfileRemove(a.id)
            next.model.onChainProfileRemove(d.id)
        }
    }
}
