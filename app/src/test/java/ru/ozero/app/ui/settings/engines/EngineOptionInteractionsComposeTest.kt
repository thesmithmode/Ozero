package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.WithSettingsLocale
import ru.ozero.app.ui.settings.activateNextWithEnter
import ru.ozero.app.ui.settings.engines.singbox.SingboxAdvancedSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.settings.engines.singbox.SortOrder
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.enginemasque.MasqueTransport
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaServerSelection
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType
import ru.ozero.enginewarp.DnsPresets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w600dp-h1300dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineOptionInteractionsComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun text(id: Int, vararg args: Any) = rule.onNodeWithText(rule.activity.getString(id, *args))
    private fun tag(id: String) = rule.onNodeWithTag(id)
    private fun changeSlider(id: String, value: Float) {
        tag(id).performSemanticsAction(SemanticsActions.SetProgress) { it(value) }
    }

    @Test
    fun singboxTimeoutClampsAtBothEndsAndDoesNotTriggerNetworkActions() {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState(probeTimeoutSeconds = 4))
        every { model.state } returns state
        every { model.onProbeTimeoutSecondsChange(any()) } answers {
            state.value = state.value.copy(probeTimeoutSeconds = firstArg())
        }
        rule.setContent { OzeroTheme { SingboxAdvancedSettingsScreen(onBack = {}, viewModel = model) } }
        for ((target, seconds) in listOf(-2f to 1, 13f to 10, 4.8f to 5)) {
            changeSlider("singbox_probe_timeout_slider", target)
            text(R.string.singbox_probe_timeout_value, seconds).assertExists()
            verify(exactly = 1) { model.onProbeTimeoutSecondsChange(seconds) }
        }
        verify(exactly = 0) { model.onPing() }
        verify(exactly = 0) { model.onRefresh() }
    }

    @Test
    fun singboxSortAndDnsRowsDispatchIndependentPreferencesEvenWithoutGroups() {
        val model = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState(sortOrder = SortOrder.BY_LATENCY, dnsPresetId = "unknown"))
        every { model.state } returns state
        rule.setContent { OzeroTheme { SingboxAdvancedSettingsScreen(onBack = {}, viewModel = model) } }
        text(R.string.singbox_sort_by_name).performClick()
        verify(exactly = 1) { model.onSortOrderChanged(SortOrder.BY_NAME) }
        rule.runOnIdle { state.value = state.value.copy(sortOrder = SortOrder.BY_NAME) }
        for (preset in DnsPresets.ALL) {
            rule.onNodeWithText(preset.name).performScrollTo().performClick()
            verify(exactly = 1) { model.onDnsPresetChanged(preset.id) }
            rule.runOnIdle { state.value = state.value.copy(dnsPresetId = preset.id) }
        }
        text(R.string.singbox_sort_by_latency).performScrollTo().performClick()
        verify(exactly = 1) { model.onSortOrderChanged(SortOrder.BY_LATENCY) }
        verify(exactly = 0) { model.onRestoreDefaults() }
    }

    @Test
    fun fptnDiscardedReconnectLimitsNeverReachTheNextDialogOrSave() {
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true)
        val initial = FptnSettingsUiState(maxReconnectAttempts = 6, reconnectPauseSeconds = 3)
        every { model.uiState } returns MutableStateFlow(initial)
        rule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        tag("fptn_experimental_button").performScrollTo().performClick()
        changeSlider("fptn_exp_max_attempts", 10f)
        changeSlider("fptn_exp_pause_seconds", 1f)
        text(R.string.fptn_max_attempts, 10).assertExists()
        text(R.string.fptn_pause_seconds, 1).assertExists()
        tag("fptn_exp_cancel").performClick()
        verify(exactly = 0) { model.onExperimentalSave(any(), any(), any(), any(), any()) }

        tag("fptn_experimental_button").performScrollTo().performClick()
        text(R.string.fptn_max_attempts, 6).assertExists()
        text(R.string.fptn_pause_seconds, 3).assertExists()
        changeSlider("fptn_exp_max_attempts", 1f)
        changeSlider("fptn_exp_pause_seconds", 10f)
        tag("fptn_exp_save").performClick()
        tag("fptn_exp_cancel").assertDoesNotExist()
        verify(exactly = 1) { model.onExperimentalSave(true, false, 1, 10, true) }
    }

    @Test
    fun masqueTermsAndDismissalsNeverRegisterOrClearAnErroredAccount() {
        val model = mockk<MasqueSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(MasqueSettingsUiState(loaded = true, error = true))
        every { model.state } returns state
        val handler = mockk<UriHandler>(relaxed = true)
        rule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                OzeroTheme { MasqueSettingsScreen(onBack = {}, viewModel = model) }
            }
        }
        text(R.string.masque_register).performClick()
        text(R.string.masque_terms).performClick()
        verify(exactly = 1) { handler.openUri("https://www.cloudflare.com/application/terms/") }
        text(R.string.masque_consent).assertExists()
        text(R.string.masque_cancel).performClick()
        text(R.string.masque_clear).performClick()
        text(R.string.masque_clear_warning).assertExists()
        text(R.string.masque_cancel).performClick()
        text(R.string.masque_clear_warning).assertDoesNotExist()
        verify(exactly = 0) { model.register() }
        verify(exactly = 0) { model.clear() }
        rule.runOnIdle { state.value = state.value.copy(error = false) }
        text(R.string.masque_clear).assertIsNotEnabled()
        text(R.string.masque_register).assertIsEnabled()
        text(R.string.masque_error).assertDoesNotExist()
    }

    @Test
    fun masqueBusyLocksTransportAndAutomaticModeUntilTheWriteFinishes() {
        val model = mockk<MasqueSettingsViewModel>(relaxed = true)
        val state =
            MutableStateFlow(MasqueSettingsUiState(loaded = true, autoEnabled = false, transport = MasqueTransport.H2))
        every { model.state } returns state
        rule.setContent { OzeroTheme { MasqueSettingsScreen(onBack = {}, viewModel = model) } }
        val auto = rule.onNode(isToggleable())
        auto.assertIsOff().performClick()
        verify(exactly = 1) { model.setAutoEnabled(true) }
        rule.runOnIdle { state.value = state.value.copy(busy = true) }
        auto.assertIsNotEnabled()
        rule.onNodeWithText("HTTP/2").assertIsSelected().assertIsNotEnabled()
        rule.onNodeWithText("HTTP/3").assertIsNotEnabled()
        text(R.string.masque_auto).assertIsNotEnabled()
        rule.runOnIdle { state.value = state.value.copy(busy = false, autoEnabled = true) }
        auto.assertIsOn().performClick()
        verify(exactly = 1) { model.setAutoEnabled(false) }
        rule.onNodeWithText("HTTP/3").performClick()
        verify(exactly = 1) { model.selectTransport(MasqueTransport.H3) }
        rule.runOnIdle { state.value = state.value.copy(transport = MasqueTransport.H3) }
        rule.onNodeWithText("HTTP/3").assertIsSelected()
        text(R.string.masque_auto).performClick()
        verify(exactly = 1) { model.selectTransport(MasqueTransport.AUTO) }
    }

    @Test
    fun urnetworkOfflinePreferencesInvertDirectAccessAndReflectAcknowledgedModes() {
        val model = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        val fixed = MutableStateFlow(false)
        val direct = MutableStateFlow(true)
        val window = MutableStateFlow(UrnetworkWindowType.AUTO)
        val network = MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { locations.uiState } returns
            MutableStateFlow<UrnetworkSettingsUiState>(UrnetworkSettingsUiState.NotConnected)
        every { model.insufficientBalance } returns MutableStateFlow(false)
        every { model.fixedIpSize } returns fixed
        every { model.allowDirect } returns direct
        every { model.windowType } returns window
        every { model.provideNetworkMode } returns network
        every { model.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        rule.setContent {
            OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, model, locations) }
        }
        val fixedSwitch = rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("urnetwork_toggle_fixed_ip")))
        val privacy = rule.onNode(
            isToggleable() and hasAnyAncestor(hasTestTag("urnetwork_toggle_enhanced_anonymization"))
        )
        fixedSwitch.assertIsOff().performClick()
        privacy.assertIsOff().performClick()
        verify(exactly = 1) { model.toggleFixedIpSize(true) }
        verify(exactly = 1) { model.toggleAllowDirect(false) }
        text(R.string.urnetwork_mode_quality).performClick()
        text(R.string.urnetwork_provide_network_mode_all).performClick()
        verify(exactly = 1) { model.selectWindowType(UrnetworkWindowType.QUALITY) }
        verify(exactly = 1) { model.selectProvideNetworkMode(UrnetworkProvideNetworkMode.ALL) }
        rule.runOnIdle {
            fixed.value = true
            direct.value = false
            window.value = UrnetworkWindowType.QUALITY
            network.value = UrnetworkProvideNetworkMode.ALL
        }
        fixedSwitch.assertIsOn().performClick()
        privacy.assertIsOn().performClick()
        verify(exactly = 1) { model.toggleFixedIpSize(false) }
        verify(exactly = 1) { model.toggleAllowDirect(true) }
        text(R.string.urnetwork_mode_quality).assertIsSelected()
        text(R.string.urnetwork_provide_network_mode_all).assertIsSelected()
        text(R.string.urnetwork_mode_speed).performClick()
        text(R.string.urnetwork_provide_network_mode_wifi).performClick()
        verify(exactly = 1) { model.selectWindowType(UrnetworkWindowType.SPEED) }
        verify(exactly = 1) { model.selectProvideNetworkMode(UrnetworkProvideNetworkMode.WIFI) }
    }

    @Test
    fun operaRetainsUnreachableRowsAfterFailureAndRestoresPoliciesAfterClearingTheManualAddress() {
        val model = mockk<OperaEngineSettingsViewModel>(relaxed = true)
        every { model.saveFailure } returns MutableStateFlow(null)
        val server = OperaProxyServer("DE", "", "", "192.0.2.15", 443, null)
        val settings = MutableStateFlow(
            SettingsModel.DEFAULT.copy(operaRegion = "EU", operaServerAddress = server.selection),
        )
        val servers = MutableStateFlow(
            OperaEngineSettingsViewModel.ServerListState(region = "EU", servers = listOf(server), failed = true),
        )
        every { model.settings } returns settings
        every { model.servers } returns servers
        rule.setContent { OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = model) } }
        rule.onNodeWithText("DE (1)").assertExists()
        text(R.string.opera_server_unreachable).assertExists()
        text(R.string.opera_selected_server, server.address).assertExists()
        text(R.string.opera_random).assertDoesNotExist()
        text(R.string.opera_test_servers).performScrollTo().performClick()
        verify(exactly = 1) { model.checkServers("EU") }
        rule.runOnIdle {
            servers.value =
                servers.value.copy(failed = false, servers = listOf(server.copy(latencyMs = 0L)))
        }
        text(R.string.opera_servers_load_error).assertDoesNotExist()
        text(R.string.opera_server_ping, 0L).assertExists()
        text(R.string.opera_auto_selection).performScrollTo().performClick()
        verify(exactly = 1) { model.selectServerAddress(null, "EU") }
        rule.runOnIdle { settings.value = settings.value.copy(operaServerAddress = null) }
        text(R.string.opera_selected_server, server.address).assertDoesNotExist()
        for ((label, selection) in listOf(
            R.string.opera_random to OperaServerSelection.RANDOM,
            R.string.opera_fastest to OperaServerSelection.FASTEST,
            R.string.opera_first to OperaServerSelection.FIRST,
        )) {
            text(label).performScrollTo().performClick()
            verify(exactly = 1) { model.selectServer(selection.argument) }
            rule.runOnIdle { settings.value = settings.value.copy(operaSelection = selection.argument) }
            text(label).assertIsSelected()
        }
        rule.onNodeWithText(server.address).performScrollTo().performClick()
        verify(exactly = 1) { model.selectServerAddress(server.selection, "EU") }
    }

    @Test
    fun operaAutomaticEngineParticipationIsIndependentOfServerPolicy() {
        val model = mockk<OperaEngineSettingsViewModel>(relaxed = true)
        every { model.saveFailure } returns MutableStateFlow(null)
        val settings = MutableStateFlow(
            SettingsModel.DEFAULT.copy(operaRegion = "EU", engineAutoPriority = listOf(EngineId.WARP)),
        )
        every { model.settings } returns settings
        every { model.servers } returns MutableStateFlow(OperaEngineSettingsViewModel.ServerListState(region = "EU"))
        rule.setContent { OzeroTheme { OperaEngineSettingsScreen(onBack = {}, viewModel = model) } }
        val toggle = rule.onNode(isToggleable())
        toggle.assertIsOff().performClick()
        verify(exactly = 1) { model.setAutoEnabled(true) }
        rule.runOnIdle {
            settings.value = settings.value.copy(engineAutoPriority = listOf(EngineId.WARP, EngineId.OPERA))
        }
        toggle.assertIsOn().performClick()
        verify(exactly = 1) { model.setAutoEnabled(false) }
        verify(exactly = 0) { model.selectServer(any()) }
        verify(exactly = 0) { model.selectServerAddress(any(), any()) }
        verify(exactly = 0) { model.checkServers(any()) }
    }

    @Test
    @Config(qualifiers = "w600dp-h1900dp-mdpi")
    fun urnetworkLocationRowsDistinguishCountryRegionCityAndBestMatchDuringSearch() {
        val country = UrnetworkLocationItem(FakeLocationToken("DE"), "Country", "", "DE", "🇩🇪", 37)
        val region = country.copy(location = FakeLocationToken("DE", "West"), name = "Region", providerCount = 0)
        val city = region.copy(location = FakeLocationToken("DE", "West", "City"), name = "City", isStable = false)
        val match = city.copy(
            location = FakeLocationToken("DE", "East", "Match"),
            name = "Match",
            isStable = true,
            isStrongPrivacy = true,
        )
        val ready = UrnetworkSettingsUiState.Ready(
            countries = listOf(country),
            regions = listOf(region),
            cities = listOf(city),
            bestMatches = listOf(match),
            selectedLocation = FakeLocationToken(null, bestAvailable = true),
            providePaused = false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(ready)
        val locations = showLocations(state)
        val best = text(R.string.urnetwork_location_best_available)
        best.assertIsSelected()
        rule.onNodeWithText("37").assertExists()
        rule.onNodeWithText("☁️").assertExists()
        rule.onNodeWithText("🕶️").assertExists()
        val rows = listOf(country, region, city, match)
        for (row in rows) {
            rule.onNodeWithText(row.name).performClick()
            verify(exactly = 1) { locations.selectLocation(row.location) }
            rule.runOnIdle { state.value = ready.copy(selectedLocation = row.location) }
            best.assertIsNotSelected()
            rule.onNodeWithText(row.name).assertIsSelected()
            rows.filterNot { it == row }.forEach { rule.onNodeWithText(it.name).assertIsNotSelected() }
        }
        val input = rule.onNode(hasSetTextAction())
        input.performTextReplacement("Mat")
        verify(exactly = 1) { locations.setSearchQuery("Mat") }
        best.assertDoesNotExist()
        rule.onNodeWithText(match.name).assertIsSelected()
        input.performTextReplacement("")
        best.assertIsNotSelected().performClick()
        verify(exactly = 1) { locations.selectLocation(null) }
        rule.runOnIdle { state.value = ready.copy(selectedLocation = null) }
        best.assertIsSelected()
        rule.onNodeWithText(match.name).assertIsNotSelected()
    }

    @Test
    @Config(qualifiers = "w600dp-h1900dp-mdpi")
    fun urnetworkSearchKeepsSelectionAcrossRtlAndEnterUsesTheRefreshedResult() {
        val west = UrnetworkLocationItem(FakeLocationToken("DE", "West", "Port"), "Port", "", "DE", "", 4)
        val east = west.copy(location = FakeLocationToken("DE", "East", "Port"))
        val other = west.copy(location = FakeLocationToken("PT", "West", "Port"), name = "Port PT", countryCode = "PT")
        val ready = UrnetworkSettingsUiState.Ready(
            countries = emptyList(), regions = emptyList(), cities = listOf(east),
            bestMatches = emptyList(), selectedLocation = west.location, providePaused = false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(ready)
        val locale = mutableStateOf("en")
        val locations = showLocations(state, onClear = {
            val current = state.value as UrnetworkSettingsUiState.Ready
            state.value = ready.copy(selectedLocation = current.selectedLocation)
        }) { locale.value }
        val search = rule.onNode(hasSetTextAction())
        rule.onNodeWithText("Exit region").assertExists()
        search.performTextInput("Por")
        val results = ready.copy(cities = emptyList(), bestMatches = listOf(west, other))
        rule.runOnIdle { state.value = results }
        rule.onNodeWithText("Port PT").assertIsNotSelected()
        val location = rule.onNodeWithText("Port")
        location.assertIsSelected()

        rule.runOnIdle { locale.value = "ar" }
        tag("urnetwork_back").assertContentDescriptionEquals("رجوع")
        rule.onNodeWithText("منطقة الخروج").assertExists()
        search.assertTextContains("Por")
        location.assertIsSelected()
        rule.onNodeWithText("أفضل خيار متاح").assertDoesNotExist()
        rule.runOnIdle { state.value = results.copy(bestMatches = listOf(other, east)) }
        location.assertIsNotSelected()
        rule.activateNextWithEnter(rule.onNodeWithText("Port PT"), location)
        verify(exactly = 1) { locations.selectLocation(east.location) }
        verify(exactly = 0) { locations.selectLocation(west.location) }
        rule.runOnIdle {
            state.value = results.copy(bestMatches = listOf(other, east), selectedLocation = east.location)
        }
        location.assertIsSelected()
        search.performTextClearance()
        rule.onNodeWithText("Port PT").assertDoesNotExist()
        location.assertIsSelected()
        rule.onNodeWithText("أفضل خيار متاح").assertIsNotSelected()
        rule.runOnIdle { locale.value = "en" }
        tag("urnetwork_back").assertContentDescriptionEquals("Back")
        rule.onNodeWithText("Best available").assertIsNotSelected()
        location.assertIsSelected()
        verify(exactly = 1) { locations.setSearchQuery("Por") }
        verify(exactly = 1) { locations.setSearchQuery("") }
    }

    private fun showLocations(
        state: MutableStateFlow<UrnetworkSettingsUiState>,
        onClear: () -> Unit = {},
        locale: (() -> String)? = null,
    ): UrnetworkLocationsViewModel {
        val model = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        val query = MutableStateFlow("")
        every { locations.uiState } returns state
        every { locations.searchQuery } returns query
        every { locations.setSearchQuery(any()) } answers {
            query.value = firstArg()
            if (query.value.isEmpty()) onClear()
        }
        every { model.insufficientBalance } returns MutableStateFlow(false)
        every { model.fixedIpSize } returns MutableStateFlow(false)
        every { model.allowDirect } returns MutableStateFlow(true)
        every { model.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { model.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { model.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { model.sharedTrafficBytes } returns MutableStateFlow(0L)
        rule.setContent {
            OzeroTheme {
                if (locale == null) {
                    UrnetworkEngineSettingsScreen({}, {}, model, locations)
                } else {
                    WithSettingsLocale(locale()) { UrnetworkEngineSettingsScreen({}, {}, model, locations) }
                }
            }
        }
        return locations
    }
}
