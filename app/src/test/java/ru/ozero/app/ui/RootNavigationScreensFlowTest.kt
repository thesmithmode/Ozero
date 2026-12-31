package ru.ozero.app.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.backup.BackupTestTags
import ru.ozero.app.ui.backup.BackupUiState
import ru.ozero.app.ui.backup.BackupViewModel
import ru.ozero.app.ui.components.BOTTOM_DOCK_TAB_TEST_TAG_PREFIX
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.servers.ServersTestTags
import ru.ozero.app.ui.servers.ServersUiState
import ru.ozero.app.ui.servers.ServersViewModel
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.app.ui.settings.SettingsUiState
import ru.ozero.app.ui.settings.SettingsViewModel
import ru.ozero.app.ui.settings.engines.ByeDpiEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.ByeDpiSettingsUiState
import ru.ozero.app.ui.settings.engines.GfVpnSettingsViewModel
import ru.ozero.app.ui.settings.engines.MasqueSettingsUiState
import ru.ozero.app.ui.settings.engines.MasqueSettingsViewModel
import ru.ozero.app.ui.settings.engines.OperaEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficTestTags
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficViewModel
import ru.ozero.app.ui.settings.engines.WarpEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.settings.engines.singboxChainTestViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.DayBytes
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.enginewarp.WarpSettingsUiState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1100dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RootNavigationScreensFlowTest {
    private val fixture = RootNavigationScreensFixture()

    @get:Rule val rule = fixture.rule

    private fun registerExpertSettings() {
        val settings = mockk<SettingsViewModel>(relaxed = true)
        val expert = SettingsModel.DEFAULT.copy(appMode = AppMode.EXPERT)
        every { settings.uiState } returns MutableStateFlow(SettingsUiState.Content(expert))
        fixture.register(settings)
    }

    private fun idleMain(): MainViewModel {
        val main = mockk<MainViewModel>(relaxed = true)
        every { main.state } returns MutableStateFlow(TunnelState.Idle)
        every { main.switching } returns MutableStateFlow<SwitchingTransition?>(null)
        every { main.isReconnecting } returns MutableStateFlow(false)
        every { main.manualEngine } returns MutableStateFlow(EngineId.FPTN)
        every { main.urnetworkPeerCount } returns MutableStateFlow(0)
        every { main.urnetworkPeerSearchSeconds } returns MutableStateFlow(0)
        every { main.stats } returns MutableStateFlow<TunnelStats?>(null)
        every { main.stagnant } returns MutableStateFlow(false)
        every { main.healthStatus } returns MutableStateFlow(HealthMonitor.Status.UNKNOWN)
        every { main.trafficMode } returns MutableStateFlow(TrafficMode.TUN)
        every { main.engineAutoPriority } returns MutableStateFlow(listOf(EngineId.FPTN))
        every { main.speedHistory } returns MutableStateFlow(emptyList<SpeedSample>())
        every { main.ipInfo } returns MutableStateFlow(IpInfoState.Idle)
        every { main.killswitchActive } returns MutableStateFlow(false)
        every { main.powerDiscState } returns MutableStateFlow(PowerDiscState.Off)
        return main
    }

    private fun back() {
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    @Test
    fun sharedTrafficAllowsReturningWhileUsageIsStillLoading() {
        val model = mockk<UrnetworkSharedTrafficViewModel>()
        every { model.unpaidBytes } returns MutableStateFlow(0L)
        every { model.isLoading } returns MutableStateFlow(true)
        every { model.dailyBytes } returns MutableStateFlow(emptyList<DayBytes>())
        fixture.register(model)
        fixture.render(TopScreen.UrnetworkSharedTraffic)
        rule.onNodeWithTag(UrnetworkSharedTrafficTestTags.LOADING).assertExists()
        rule.onNode(hasClickAction()).performClick()
        rule.runOnIdle { assertEquals(1, fixture.backClicks) }
    }

    @Test
    fun nestedAdvancedRouteReturnsToItsParentBeforeOtherSettingsCanOpen() {
        registerExpertSettings()
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        fixture.register(warp)
        val masque = mockk<MasqueSettingsViewModel>(relaxed = true)
        every { masque.state } returns MutableStateFlow(MasqueSettingsUiState())
        fixture.register(masque)
        val opera = mockk<OperaEngineSettingsViewModel>(relaxed = true)
        every { opera.settings } returns MutableStateFlow(SettingsModel.DEFAULT)
        val servers = OperaEngineSettingsViewModel.ServerListState(region = SettingsModel.DEFAULT.operaRegion)
        every { opera.servers } returns MutableStateFlow(servers)
        fixture.register(opera)
        val singbox = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        every { singbox.state } returns MutableStateFlow(SingboxSettingsUiState())
        fixture.register(singbox)
        fixture.register(singboxChainTestViewModel())
        val main = idleMain()
        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides fixture.owner) {
                OzeroTheme { RootNavigation(main) { error("Unexpected connect") } }
            }
        }
        fun openSettingsRow(tag: String) {
            fixture.scroll(hasTestTag(tag))
            rule.onNodeWithTag(tag).performScrollTo().performClick()
        }
        rule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "settings").performClick()
        openSettingsRow("settings_singbox_row")

        rule.onNode(
            hasTestTag("singbox_advanced_settings_button") and
                hasContentDescription(rule.activity.getString(R.string.settings_title)),
        ).assertExists().performClick()
        rule.onNodeWithText(rule.activity.getString(R.string.singbox_advanced_title)).assertExists()
        back()
        rule.onNodeWithTag("singbox_advanced_settings_button").assertExists()
        back()
        openSettingsRow("settings_warp_row")
        rule.onNodeWithTag("warp_settings").assertExists()
        rule.onNodeWithTag("settings_masque_row").assertDoesNotExist()
        rule.onNodeWithTag("warp_transport_awg").assertIsSelected()
        rule.onNodeWithTag("warp_transport_masque").performClick().assertIsSelected()
        back()
        openSettingsRow("settings_opera_row")
        rule.onNodeWithText(rule.activity.getString(R.string.settings_opera_summary)).assertExists()
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.settings_back)).performClick()
        rule.onNodeWithTag(SettingsTestTags.BACK).performClick()
        rule.onNodeWithTag("power_disc").assertExists()
        verify(exactly = 0) { opera.checkServers(any()) }
    }

    @Test
    fun mainWithOnlyRequiredActionsUsesTheLatestConnectHandler() {
        val main = idleMain()
        val calls = mutableListOf<Int>()
        val generation = mutableStateOf(1)
        rule.setContent {
            val current = generation.value
            OzeroTheme {
                MainScreen(
                    viewModel = main,
                    onConnectClick = { calls += current },
                    onOpenSettings = { error("Unexpected settings") },
                )
            }
        }
        rule.onNodeWithTag("power_disc").performClick()
        rule.runOnIdle { generation.value = 2 }
        rule.onNodeWithTag("power_disc").performClick()
        rule.runOnIdle { assertEquals(listOf(1, 2), calls) }
    }

    @Test
    fun serverRouteShowsEmptyStateAfterLoadingAndCanReturnWithoutSaving() {
        val model = mockk<ServersViewModel>(relaxed = true)
        val state = MutableStateFlow<ServersUiState>(ServersUiState.Loading)
        every { model.uiState } returns state
        fixture.register(model)
        fixture.render(TopScreen.Servers)
        rule.onNodeWithTag(ServersTestTags.LOADING).assertExists()
        rule.runOnIdle { state.value = ServersUiState.Empty }
        rule.onNodeWithTag(ServersTestTags.EMPTY).assertExists()
        rule.onNodeWithTag(ServersTestTags.SAVE).assertDoesNotExist()
        rule.onNodeWithTag(ServersTestTags.BACK).performClick()
        rule.runOnIdle { assertEquals(1, fixture.backClicks) }
        verify(exactly = 0) { model.onSavePair() }
    }

    @Test
    fun automaticPriorityActionsFollowTheLatestOrderWhenManualModeEnds() {
        val settings = mockk<SettingsViewModel>(relaxed = true)
        val state = MutableStateFlow<SettingsUiState>(SettingsUiState.Loading)
        every { settings.uiState } returns state
        fixture.register(settings)
        fixture.render(TopScreen.AutoModeSettings)
        rule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_SECTION).assertDoesNotExist()
        val order = listOf(EngineId.FPTN, EngineId.WARP, EngineId.URNETWORK)
        val manual = SettingsModel.DEFAULT.copy(manualEngine = EngineId.WARP, engineAutoPriority = order)
        rule.runOnIdle { state.value = SettingsUiState.Content(manual) }
        rule.onNodeWithTag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING).assertExists()
        val up = rule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_UP_PREFIX + EngineId.WARP.name)
        up.performClick()
        verify(exactly = 1) { settings.onMoveAutoPriority(order, EngineId.WARP, -1) }
        val updated = listOf(EngineId.WARP, EngineId.FPTN, EngineId.URNETWORK)
        rule.runOnIdle {
            state.value = SettingsUiState.Content(manual.copy(manualEngine = null, engineAutoPriority = updated))
        }
        rule.onNodeWithTag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING).assertDoesNotExist()
        up.assertIsNotEnabled()
        rule.onNodeWithTag(SettingsTestTags.AUTO_PRIORITY_DOWN_PREFIX + EngineId.WARP.name).performClick()
        verify(exactly = 1) { settings.onMoveAutoPriority(updated, EngineId.WARP, 1) }
        back()
        assertEquals(1, fixture.backClicks)
    }

    @Test
    fun backupReturnsThroughSettingsAfterPickerCancelAndRetainsAnUnreadableDocumentReceipt() {
        registerExpertSettings()
        val main = idleMain()
        val manager = mockk<AppBackupManager>(relaxed = true)
        val model = rule.runOnUiThread { BackupViewModel(manager, Dispatchers.Main.immediate) }
        fixture.register(model)
        val picker = RootBackupPicker(rule.activity)
        val resolver = shadowOf(rule.activity.contentResolver)
        val denied = Uri.parse("content://example.invalid/unreadable-backup")
        val reason = "local document unavailable"
        resolver.registerInputStreamSupplier(denied) { throw IOException(reason) }
        val valid = Uri.parse("content://example.invalid/valid-backup")
        val payload = """{"version":1,"settings":{"autoStart":true}}"""
        resolver.registerInputStreamSupplier(valid) { ByteArrayInputStream(payload.toByteArray()) }
        val selected = setOf(BackupCategory.GENERAL_SETTINGS)
        val expected = AppBackupSerializer.deserialize(payload)
        val notice = rule.activity.getString(R.string.backup_error, reason)
        val importLabel = rule.activity.getString(R.string.backup_import_button)
        try {
            rule.setContent {
                CompositionLocalProvider(
                    LocalViewModelStoreOwner provides fixture.owner,
                    LocalActivityResultRegistryOwner provides picker,
                ) {
                    OzeroTheme { RootNavigation(main) { error("Unexpected connect") } }
                }
            }
            rule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "settings").performClick()
            openBackupFromSettings()
            rule.onNodeWithText(importLabel).performClick()
            rule.runOnIdle { picker.respond(Activity.RESULT_CANCELED, null) }
            rule.waitForIdle()
            rule.runOnIdle { assertEquals(BackupUiState.Idle, model.uiState.value) }
            coVerify(exactly = 0) { manager.import(any(), any()) }
            back()
            openBackupFromSettings()
            rule.onNodeWithText(importLabel).performClick()
            rule.runOnIdle { picker.respond(Activity.RESULT_OK, denied) }
            rule.waitForIdle()
            rule.onNodeWithText(notice).assertExists()
            val receipt = rule.runOnIdle { checkNotNull(model.receipt.value) }
            assertEquals(BackupUiState.Error(reason), receipt.state)
            rule.onNodeWithContentDescription(rule.activity.getString(R.string.settings_back)).performClick()
            openBackupFromSettings()
            rule.onNodeWithText(notice).assertExists()
            rule.runOnIdle { assertEquals(receipt.id, model.receipt.value?.id) }
            coVerify(exactly = 0) { manager.import(any(), any()) }
            rule.mainClock.advanceTimeBy(6_000)
            rule.onNodeWithText(notice).assertDoesNotExist()
            rule.onNodeWithText(importLabel).assertIsEnabled().performClick()
            rule.runOnIdle { picker.respond(Activity.RESULT_OK, valid) }
            rule.waitForIdle()
            rule.onNodeWithTag(BackupTestTags.CATEGORY_CONFIRM).assertIsEnabled().performClick()
            rule.waitForIdle()
            coVerify(exactly = 1) { manager.import(expected, selected) }
            rule.onNodeWithText(rule.activity.getString(R.string.backup_import_success)).assertExists()
        } finally {
            rule.runOnUiThread { model.viewModelScope.cancel() }
        }
    }

    private fun openBackupFromSettings() {
        rule.onNodeWithTag(SettingsTestTags.BACK).assertExists()
        fixture.scroll(hasTestTag("settings_backup_row"))
        rule.onNodeWithTag("settings_backup_row").performScrollTo().performClick()
    }

    @Test
    fun settingsShortcutsOpenTheirOwnTopLevelDestination() {
        registerExpertSettings()
        fixture.render(TopScreen.Settings)
        val targets = linkedMapOf(
            SettingsTestTags.SERVERS_ROW to TopScreen.Servers,
            SettingsTestTags.AUTO_MODE_OPEN_ROW to TopScreen.AutoModeSettings,
            "settings_byedpi_engine_row" to TopScreen.ByeDpiEngineSettings,
            "settings_urnetwork_row" to TopScreen.UrnetworkEngineSettings,
            "settings_warp_row" to TopScreen.WarpEngineSettings,
            "settings_singbox_row" to TopScreen.SingboxSettings,
            "settings_fptn_row" to TopScreen.FptnSettings,
            "settings_opera_row" to TopScreen.OperaSettings,
            "settings_gfvpn_row" to TopScreen.GfVpnSettings,
            SettingsTestTags.ALLOWED_APPS_ROW to TopScreen.SplitTunnel,
            "settings_stats_history_row" to TopScreen.StatsHistory,
            "settings_backup_row" to TopScreen.Backup,
            SettingsTestTags.LANGUAGE_ROW to TopScreen.Language,
            SettingsTestTags.LOGS_ROW to TopScreen.Logs,
            "settings_about_row" to TopScreen.About,
        )
        targets.keys.forEach { tag ->
            fixture.scroll(hasTestTag(tag))
            rule.onNodeWithTag(tag).performScrollTo().performClick()
        }
        rule.onNodeWithTag(SettingsTestTags.BACK).performClick()
        rule.runOnIdle {
            assertEquals(targets.values.toList(), fixture.events)
            assertEquals(1, fixture.backClicks)
        }
    }

    @Test
    fun gfVpnSplitTunnelShortcutUnlocksOnDisconnect() {
        val editable = MutableStateFlow(false)
        val model = mockk<GfVpnSettingsViewModel>(relaxed = true)
        every { model.settings } returns MutableStateFlow(SettingsModel.DEFAULT)
        every { model.editable } returns editable
        fixture.register(model)
        fixture.render(TopScreen.GfVpnSettings)
        val shortcut = rule.onNodeWithText(rule.activity.getString(R.string.settings_split_tunnel_title))
        shortcut.assertIsNotEnabled()
        rule.onNodeWithText(rule.activity.getString(R.string.gfvpn_disconnect_to_edit)).assertExists()
        editable.value = true
        rule.onNodeWithText(rule.activity.getString(R.string.gfvpn_disconnect_to_edit)).assertDoesNotExist()
        shortcut.performClick()
        rule.runOnIdle { assertEquals(listOf(TopScreen.SplitTunnel), fixture.events) }
    }

    @Test
    fun singboxOpensAdvancedSettingsWithEmptyProfileList() {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        every { model.state } returns MutableStateFlow(SingboxSettingsUiState())
        fixture.register(model)
        fixture.render(TopScreen.SingboxSettings)

        rule.onNodeWithTag("singbox_advanced_settings_button").performClick()
        rule.runOnIdle { assertEquals(listOf(TopScreen.SingboxAdvancedSettings), fixture.events) }
    }

    @Test
    fun strategyTestShortcutBecomesAvailableWhenByeDpiSettingsLoad() {
        val model = mockk<ByeDpiEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow<ByeDpiSettingsUiState>(ByeDpiSettingsUiState.Loading)
        every { model.uiState } returns state
        fixture.register(model)
        fixture.render(TopScreen.ByeDpiEngineSettings)
        val shortcut = rule.onNodeWithTag("byedpi_open_strategy_test_btn")
        shortcut.assertDoesNotExist()
        state.value = ByeDpiSettingsUiState.Content(
            args = "",
            savedArgs = null,
            defaultArgs = "",
            defaultAccepted = true,
            dnsText = "",
            savedDnsText = "",
            useUiMode = false,
            savedUseUiMode = false,
            uiSettings = ByeDpiUiSettings(),
            savedUiSettings = ByeDpiUiSettings(),
        )
        shortcut.performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(TopScreen.StrategyTest), fixture.events) }
    }
}

private class RootBackupPicker(activity: ComponentActivity) : ActivityResultRegistryOwner {
    private var request: Int? = null
    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            check(request == null)
            check(contract.createIntent(activity, input).action == Intent.ACTION_OPEN_DOCUMENT)
            request = requestCode
        }
    }

    fun respond(resultCode: Int, uri: Uri?) {
        val code = checkNotNull(request)
        request = null
        val result = uri?.let { Intent().setData(it) }
        check(activityResultRegistry.dispatchResult(code, resultCode, result))
    }
}
