package ru.ozero.app.ui

import ru.ozero.app.ui.settings.engines.MasqueSettingsUiState
import ru.ozero.app.ui.settings.engines.MasqueSettingsViewModel
import ru.ozero.app.ui.settings.engines.OperaEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficTestTags
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficViewModel
import ru.ozero.app.ui.settings.engines.WarpEngineSettingsViewModel
import ru.ozero.app.urnetwork.DayBytes
import ru.ozero.enginewarp.WarpSettingsUiState
import androidx.compose.runtime.mutableStateOf
import ru.ozero.app.ui.servers.ServersTestTags
import ru.ozero.app.ui.servers.ServersUiState
import ru.ozero.app.ui.servers.ServersViewModel
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.components.BOTTOM_DOCK_TAB_TEST_TAG_PREFIX
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.app.ui.settings.SettingsUiState
import ru.ozero.app.ui.settings.SettingsViewModel
import ru.ozero.app.ui.settings.engines.ByeDpiEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.ByeDpiSettingsUiState
import ru.ozero.app.ui.settings.engines.FptnEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.FptnSettingsUiState
import ru.ozero.app.ui.settings.engines.GfVpnSettingsViewModel
import ru.ozero.app.ui.settings.engines.MasterDnsSettingsState
import ru.ozero.app.ui.settings.engines.MasterDnsSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkLocationItem
import ru.ozero.app.ui.settings.engines.UrnetworkLocationsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsUiState
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge.LocationToken
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1100dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RootNavigationScreensFlowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
    private val events = mutableListOf<TopScreen>()
    private var backClicks = 0

    private inline fun <reified V : ViewModel> register(instance: V) {
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(instance))
        }
        rule.runOnUiThread { ViewModelProvider(owner, factory)[V::class.java] }
    }

    private fun render(screen: TopScreen, main: MainViewModel = mockk(relaxed = true)) {
        val destination = RootNavigationDestination(
            screen = screen,
            onBack = { backClicks++ },
            onConnectClick = { error("Unexpected connect") },
            onOpenEngineParams = { error("Unexpected engine") },
            destinations = TopScreen.entries.associateWith { target -> { events += target } },
        )
        val renderer = rootNavigationScreensRenderer(main)
        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                OzeroTheme { renderer(destination) }
            }
        }
    }

    private fun scroll(matcher: SemanticsMatcher) {
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(matcher)
    }

    private fun registerExpertSettings() {
        val settings = mockk<SettingsViewModel>(relaxed = true)
        val expert = SettingsModel.DEFAULT.copy(appMode = AppMode.EXPERT)
        every { settings.uiState } returns MutableStateFlow(SettingsUiState.Content(expert))
        register(settings)
    }

    private fun idleMain(): MainViewModel {
        val main = mockk<MainViewModel>(relaxed = true)
        every { main.state } returns MutableStateFlow(TunnelState.Idle)
        every { main.switching } returns MutableStateFlow<SwitchingTransition?>(null)
        every { main.isReconnecting } returns MutableStateFlow(false)
        every { main.appMode } returns MutableStateFlow(AppMode.EXPERT)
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
        register(model)
        render(TopScreen.UrnetworkSharedTraffic)
        rule.onNodeWithTag(UrnetworkSharedTrafficTestTags.LOADING).assertExists()
        rule.onNode(hasClickAction()).performClick()
        rule.runOnIdle { assertEquals(1, backClicks) }
    }

    @Test
    fun nestedAdvancedRouteReturnsToItsParentBeforeOtherSettingsCanOpen() {
        registerExpertSettings()
        val warp = mockk<WarpEngineSettingsViewModel>(relaxed = true)
        every { warp.uiState } returns MutableStateFlow(WarpSettingsUiState())
        every { warp.cooldownRemainingMs } returns MutableStateFlow(0L)
        register(warp)
        val masque = mockk<MasqueSettingsViewModel>(relaxed = true)
        every { masque.state } returns MutableStateFlow(MasqueSettingsUiState())
        register(masque)
        val opera = mockk<OperaEngineSettingsViewModel>(relaxed = true)
        every { opera.settings } returns MutableStateFlow(SettingsModel.DEFAULT)
        val servers = OperaEngineSettingsViewModel.ServerListState(region = SettingsModel.DEFAULT.operaRegion)
        every { opera.servers } returns MutableStateFlow(servers)
        register(opera)
        val singbox = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        every { singbox.state } returns MutableStateFlow(SingboxSettingsUiState())
        register(singbox)
        val main = idleMain()
        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                OzeroTheme { RootNavigation(main) { error("Unexpected connect") } }
            }
        }
        fun open(tag: String) {
            scroll(hasTestTag(tag))
            rule.onNodeWithTag(tag).performScrollTo().performClick()
        }
        rule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "settings").performClick()
        open("settings_singbox_row")
        rule.onNodeWithTag("singbox_advanced_settings_button").performClick()
        rule.onNodeWithText(rule.activity.getString(R.string.singbox_advanced_title)).assertExists()
        back()
        rule.onNodeWithTag("singbox_advanced_settings_button").assertExists()
        back()
        open("settings_warp_row")
        rule.onNodeWithTag("warp_settings").assertExists()
        back()
        open("settings_masque_row")
        rule.onNodeWithText(rule.activity.getString(R.string.masque_title)).assertExists()
        back()
        open("settings_opera_row")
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
        register(model)
        render(TopScreen.Servers)
        rule.onNodeWithTag(ServersTestTags.LOADING).assertExists()
        rule.runOnIdle { state.value = ServersUiState.Empty }
        rule.onNodeWithTag(ServersTestTags.EMPTY).assertExists()
        rule.onNodeWithTag(ServersTestTags.SAVE).assertDoesNotExist()
        rule.onNodeWithTag(ServersTestTags.BACK).performClick()
        rule.runOnIdle { assertEquals(1, backClicks) }
        verify(exactly = 0) { model.onSavePair() }
    }

    @Test
    fun automaticPriorityActionsFollowTheLatestOrderWhenManualModeEnds() {
        val settings = mockk<SettingsViewModel>(relaxed = true)
        val state = MutableStateFlow<SettingsUiState>(SettingsUiState.Loading)
        every { settings.uiState } returns state
        register(settings)
        render(TopScreen.AutoModeSettings)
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
        assertEquals(1, backClicks)
    }

    @Test
    fun realNavigationRestoresDeploymentDraftAndBackStackBeforeOpeningSelectedEngine() {
        registerExpertSettings()
        val dns = mockk<MasterDnsSettingsViewModel>(relaxed = true)
        every { dns.state } returns MutableStateFlow(MasterDnsSettingsState())
        register(dns)
        val fptn = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        every { fptn.uiState } returns MutableStateFlow(FptnSettingsUiState())
        register(fptn)
        val main = idleMain()
        var connects = 0
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                OzeroTheme { RootNavigation(main) { connects++ } }
            }
        }
        rule.onNodeWithTag("power_disc").performClick()
        rule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "settings").performClick()
        scroll(hasTestTag("settings_masterdns_row"))
        rule.onNodeWithTag("settings_masterdns_row").performScrollTo().performClick()
        val host = rule.onNodeWithText(rule.activity.getString(R.string.masterdns_deploy_host_label))
        host.performTextReplacement("draft.example")
        restoration.emulateSavedInstanceStateRestore()
        host.assertTextContains("draft.example")
        back()
        rule.onNodeWithTag(SettingsTestTags.BACK).assertExists().performClick()
        rule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "servers").performClick()
        rule.onNodeWithTag("fptn_token_field").assertExists()
        back()
        rule.onNodeWithTag("power_disc").assertExists()
        rule.runOnIdle { assertEquals(1, connects) }
        verify(exactly = 0) { dns.onDeployClick(any(), any(), any(), any()) }
    }

    @Test
    fun settingsShortcutsOpenTheirOwnTopLevelDestination() {
        registerExpertSettings()
        render(TopScreen.Settings)
        val targets = linkedMapOf(
            SettingsTestTags.SERVERS_ROW to TopScreen.Servers,
            SettingsTestTags.AUTO_MODE_OPEN_ROW to TopScreen.AutoModeSettings,
            "settings_byedpi_engine_row" to TopScreen.ByeDpiEngineSettings,
            "settings_urnetwork_row" to TopScreen.UrnetworkEngineSettings,
            "settings_warp_row" to TopScreen.WarpEngineSettings,
            "settings_masque_row" to TopScreen.MasqueSettings,
            "settings_singbox_row" to TopScreen.SingboxSettings,
            "settings_masterdns_row" to TopScreen.MasterDnsSettings,
            "settings_fptn_row" to TopScreen.FptnSettings,
            "settings_tgwss_row" to TopScreen.TelegramWssSettings,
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
            scroll(hasTestTag(tag))
            rule.onNodeWithTag(tag).performScrollTo().performClick()
        }
        rule.onNodeWithTag(SettingsTestTags.BACK).performClick()
        rule.runOnIdle {
            assertEquals(targets.values.toList(), events)
            assertEquals(1, backClicks)
        }
    }

    @Test
    fun telegramRouteForwardsBothShortcutsAndBack() {
        val main = mockk<MainViewModel>()
        every { main.state } returns MutableStateFlow(TunnelState.Idle)
        every { main.trafficMode } returns MutableStateFlow(TrafficMode.PROXY)
        render(TopScreen.TelegramWssSettings, main)
        rule.onNodeWithText(rule.activity.getString(R.string.tgwss_not_running)).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.settings_split_tunnel_title)).performClick()
        rule.onNodeWithText(rule.activity.getString(R.string.settings_warp_title)).performClick()
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.settings_back)).performClick()
        rule.runOnIdle {
            assertEquals(listOf(TopScreen.SplitTunnel, TopScreen.WarpEngineSettings), events)
            assertEquals(1, backClicks)
        }
    }

    @Test
    fun gfVpnSplitTunnelShortcutUnlocksOnDisconnect() {
        val editable = MutableStateFlow(false)
        val model = mockk<GfVpnSettingsViewModel>(relaxed = true)
        every { model.settings } returns MutableStateFlow(SettingsModel.DEFAULT)
        every { model.editable } returns editable
        register(model)
        render(TopScreen.GfVpnSettings)
        val shortcut = rule.onNodeWithText(rule.activity.getString(R.string.settings_split_tunnel_title))
        shortcut.assertIsNotEnabled()
        rule.onNodeWithText(rule.activity.getString(R.string.gfvpn_disconnect_to_edit)).assertExists()
        editable.value = true
        rule.onNodeWithText(rule.activity.getString(R.string.gfvpn_disconnect_to_edit)).assertDoesNotExist()
        shortcut.performClick()
        rule.runOnIdle { assertEquals(listOf(TopScreen.SplitTunnel), events) }
    }

    @Test
    fun singboxOpensAdvancedSettingsWithEmptyProfileList() {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        every { model.state } returns MutableStateFlow(SingboxSettingsUiState())
        register(model)
        render(TopScreen.SingboxSettings)
        rule.onNodeWithTag("singbox_advanced_settings_button").performClick()
        rule.runOnIdle { assertEquals(listOf(TopScreen.SingboxAdvancedSettings), events) }
    }

    @Test
    fun strategyTestShortcutBecomesAvailableWhenByeDpiSettingsLoad() {
        val model = mockk<ByeDpiEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow<ByeDpiSettingsUiState>(ByeDpiSettingsUiState.Loading)
        every { model.uiState } returns state
        register(model)
        render(TopScreen.ByeDpiEngineSettings)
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
        rule.runOnIdle { assertEquals(listOf(TopScreen.StrategyTest), events) }
    }

    private data class Location(
        override val countryCode: String,
        override val region: String? = null,
        override val city: String? = null,
        override val bestAvailable: Boolean = false,
    ) : LocationToken

    private fun item(name: String, location: Location, featured: Boolean = false) = UrnetworkLocationItem(
        location, name, name, location.countryCode, "🇺🇸", if (featured) 13 else 0,
        isStable = !featured,
        isStrongPrivacy = featured,
    )

    private fun registerSettings() {
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        every { settings.insufficientBalance } returns MutableStateFlow(false)
        every { settings.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(true)
        every { settings.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settings.sharedTrafficBytes } returns MutableStateFlow(2048L)
        register(settings)
    }

    @Test
    fun locationRowsSelectPreciseTokenAndSearchClearRestoresAutomaticChoice() {
        registerSettings()
        val country = item("United States", Location("US"))
        val region = item("Oregon", Location("US", "OR"))
        val city = item("Portland", Location("US", "OR", "Portland"))
        val match = item("Seattle", Location("US", "WA", "Seattle"), featured = true)
        val ready = UrnetworkSettingsUiState.Ready(
            listOf(country),
            listOf(region),
            listOf(city),
            listOf(match),
            selectedLocation = null,
            providePaused = false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(ready)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        val query = MutableStateFlow("")
        every { locations.uiState } returns state
        every { locations.searchQuery } returns query
        every { locations.setSearchQuery(any()) } answers { query.value = firstArg() }
        every { locations.selectLocation(any()) } answers { state.value = ready.copy(selectedLocation = firstArg()) }
        every { locations.selectLocation(null) } answers { state.value = ready }
        register(locations)
        render(TopScreen.UrnetworkEngineSettings)
        val shared = rule.activity.getString(R.string.urnetwork_shared_traffic_title)
        rule.onNodeWithText(shared).performClick()
        rule.runOnIdle { assertEquals(listOf(TopScreen.UrnetworkSharedTraffic), events) }
        val automatic = rule.activity.getString(R.string.urnetwork_location_best_available)
        scroll(hasText(automatic))
        rule.onNodeWithText(automatic).assertIsSelected()
        listOf(match, country, region, city).forEach { row ->
            scroll(hasText(row.name))
            rule.onNodeWithText(row.name).assertIsNotSelected().performClick()
            rule.onNodeWithText(row.name).assertIsSelected()
            verify(exactly = 1) { locations.selectLocation(row.location) }
        }
        scroll(hasText(match.name))
        rule.onNodeWithText(match.name).assertIsNotSelected().assertTextContains("13")
            .assertTextContains("☁️").assertTextContains("🕶️")
        scroll(hasText(automatic))
        rule.onNodeWithText(automatic).assertIsNotSelected().performClick()
        rule.onNodeWithText(automatic).assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(null) }
        scroll(hasSetTextAction())
        rule.onNode(hasSetTextAction()).performTextReplacement("Oregon")
        rule.onNodeWithText(automatic).assertDoesNotExist()
        rule.onNode(hasClickAction() and hasAnyAncestor(hasSetTextAction())).performClick()
        rule.runOnIdle { assertEquals("", query.value) }
        scroll(hasText(automatic))
        rule.onNodeWithText(automatic).assertIsSelected()
    }
}
