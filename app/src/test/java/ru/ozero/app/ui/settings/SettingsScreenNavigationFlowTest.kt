package ru.ozero.app.ui.settings

import android.app.Application
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsScreenNavigationFlowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val repository = Preferences()
    private val routes = mutableListOf<String>()
    private val expert = SettingsModel.DEFAULT.copy(appMode = AppMode.EXPERT)

    private fun render(initial: SettingsModel?): StateRestorationTester {
        repository.state.value = initial
        val model = rule.runOnUiThread { SettingsViewModel(repository) }
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            OzeroTheme {
                SettingsScreen(
                    onBack = { routes += "back" },
                    onOpenAllowedApps = { routes += "apps" },
                    onOpenServers = { routes += "servers" },
                    onOpenAbout = { routes += "about" },
                    onOpenLogs = { routes += "logs" },
                    onOpenByeDpiEngineSettings = { routes += "byedpi" },
                    onOpenUrnetworkSettings = { routes += "urnetwork" },
                    onOpenWarpSettings = { routes += "warp" },
                    onOpenSingboxSettings = { routes += "singbox" },
                    onOpenMasqueSettings = { routes += "masque" },
                    onOpenStatsHistory = { routes += "stats" },
                    onOpenBackup = { routes += "backup" },
                    onOpenAutoModeSettings = { routes += "auto" },
                    onOpenLanguage = { routes += "language" },
                    onOpenFptnSettings = { routes += "fptn" },
                    onOpenOperaSettings = { routes += "opera" },
                    onOpenGfVpnSettings = { routes += "gf" },
                    viewModel = model,
                )
            }
        }
        rule.waitForIdle()
        return restoration
    }

    private fun row(tag: String) = rule.onNodeWithTag(tag).also {
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasTestTag(tag))
        it.performScrollTo().assertIsDisplayed()
    }

    @Test
    fun legacySimplePreferenceKeepsAutoModeAvailableWithoutRewritingSettings() {
        render(null)
        rule.onNodeWithTag(SettingsTestTags.LOADING).assertIsDisplayed()
        rule.runOnIdle { repository.state.value = expert.copy(appMode = AppMode.SIMPLE) }
        rule.onNodeWithTag(SettingsTestTags.LOADING).assertDoesNotExist()
        rule.onNodeWithTag(SettingsTestTags.APP_MODE_SECTION).assertDoesNotExist()
        row(SettingsTestTags.SERVERS_ROW)
        row(SettingsTestTags.AUTO_MODE_OPEN_ROW).performClick()
        assertEquals(listOf("auto"), routes)
        assertEquals(AppMode.SIMPLE, repository.current.appMode)
    }

    @Test
    fun engineTrafficAndSecurityChangesRoundTripThroughTheRepository() {
        render(
            expert.copy(
                manualEngine = null,
                trafficMode = TrafficMode.TUN,
                ipv6Enabled = false,
                autoStart = false,
                killswitchEnabled = false,
                alwaysOnBannerDismissed = false
            )
        )
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).performClick()
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).assertIsSelected()
        row(SettingsTestTags.TRAFFIC_MODE_TUN).assertIsNotSelected()
        row(SettingsTestTags.TRAFFIC_MODE_TUN).performClick()
        row(SettingsTestTags.TRAFFIC_MODE_TUN).assertIsSelected()
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).assertIsNotSelected()
        listOf(EngineId.BYEDPI, EngineId.URNETWORK, EngineId.FPTN).forEach { engine ->
            row(SettingsTestTags.MANUAL_ENGINE_PREFIX + engine.name).performClick()
            row(SettingsTestTags.MANUAL_ENGINE_PREFIX + engine.name).assertIsSelected()
            row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsNotSelected()
            listOf(EngineId.BYEDPI, EngineId.URNETWORK, EngineId.FPTN)
                .filterNot { it == engine }
                .forEach { row(SettingsTestTags.MANUAL_ENGINE_PREFIX + it.name).assertIsNotSelected() }
            assertEquals(engine, repository.current.manualEngine)
        }
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).performClick()
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsSelected()
        row(SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.FPTN.name).assertIsNotSelected()
        listOf(SettingsTestTags.IPV6_SWITCH, SettingsTestTags.AUTO_START_SWITCH, SettingsTestTags.KILLSWITCH_SWITCH)
            .forEach { tag ->
                row(tag)
                rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag(tag))).performScrollTo().performClick()
            }
        val context = ApplicationProvider.getApplicationContext<Application>()
        rule.onNodeWithText(context.getString(R.string.settings_always_on_banner_title))
            .performScrollTo().assertIsDisplayed()
        assertEquals(
            expert.copy(
                manualEngine = null,
                trafficMode = TrafficMode.TUN,
                ipv6Enabled = true,
                autoStart = true,
                killswitchEnabled = true,
                alwaysOnBannerDismissed = false
            ),
            repository.current
        )
    }

    @Test
    fun remainingManualEnginesRoundTripThroughTheProductionRoute() {
        render(expert.copy(manualEngine = null, warpTransport = EngineId.WARP))
        listOf(EngineId.WARP, EngineId.SINGBOX, EngineId.OPERA, EngineId.GFVPN).forEach { engine ->
            row(SettingsTestTags.MANUAL_ENGINE_PREFIX + engine.name).performClick()
            row(SettingsTestTags.MANUAL_ENGINE_PREFIX + engine.name).assertIsSelected()
            assertEquals(engine, repository.current.manualEngine)
        }
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).performClick()
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsSelected()
        assertEquals(null, repository.current.manualEngine)
    }

    @Test
    fun navigationDispatchesExactlyOneDestinationForEachShortcut() {
        render(expert)
        rule.onNodeWithTag("settings_masque_row").assertDoesNotExist()
        rule.onNodeWithTag("settings_tgwss_row").assertDoesNotExist()
        val targets = linkedMapOf(
            SettingsTestTags.SERVERS_ROW to "servers",
            SettingsTestTags.AUTO_MODE_OPEN_ROW to "auto",
            "settings_byedpi_engine_row" to "byedpi",
            "settings_urnetwork_row" to "urnetwork",
            "settings_warp_row" to "warp",
            "settings_singbox_row" to "singbox",
            "settings_fptn_row" to "fptn",
            "settings_opera_row" to "opera",
            "settings_gfvpn_row" to "gf",
            SettingsTestTags.ALLOWED_APPS_ROW to "apps",
            "settings_stats_history_row" to "stats",
            "settings_backup_row" to "backup",
            SettingsTestTags.LANGUAGE_ROW to "language",
            SettingsTestTags.LOGS_ROW to "logs",
            "settings_about_row" to "about",
        )
        targets.keys.forEach { row(it).performClick() }
        rule.onNodeWithTag(SettingsTestTags.BACK).performClick()
        rule.runOnIdle { assertEquals(targets.values.toList() + "back", routes) }
    }

    @Test
    fun manualMasqueUsesTheSingleVisibleWarpChoiceWithoutChangingTransport() {
        render(expert.copy(manualEngine = EngineId.MASQUE, warpTransport = EngineId.MASQUE))

        row(SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.WARP.name).assertIsSelected()
        rule.onNodeWithTag(SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.MASQUE.name).assertDoesNotExist()
        row(SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.WARP.name).performClick()

        assertEquals(EngineId.MASQUE, repository.current.manualEngine)
        assertEquals(EngineId.MASQUE, repository.current.warpTransport)
    }

    @Test
    fun selectingWarpUsesTheLatestTransportAfterSettingsChange() {
        render(expert.copy(manualEngine = null, warpTransport = EngineId.MASQUE))
        val warpTag = SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.WARP.name

        row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsSelected()
        row(warpTag).assertIsNotSelected().performClick()
        row(warpTag).assertIsSelected()
        assertEquals(EngineId.MASQUE, repository.current.manualEngine)

        row(SettingsTestTags.MANUAL_ENGINE_AUTO).performClick()
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsSelected()
        rule.runOnIdle { repository.state.value = repository.current.copy(warpTransport = EngineId.WARP) }
        row(warpTag).assertIsNotSelected().performClick()
        row(warpTag).assertIsSelected()
        assertEquals(expert.copy(manualEngine = EngineId.WARP, warpTransport = EngineId.WARP), repository.current)
    }

    @Test
    fun languageSummaryFollowsEverySupportedLocaleAndFallsBackToSystem() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        render(expert)
        val languages = listOf(
            SettingsModel.LOCALE_RU to R.string.settings_language_ru,
            SettingsModel.LOCALE_EN to R.string.settings_language_en,
            SettingsModel.LOCALE_ZH_CN to R.string.settings_language_zh_cn,
            SettingsModel.LOCALE_ES to R.string.settings_language_es,
            SettingsModel.LOCALE_AR to R.string.settings_language_ar,
            SettingsModel.LOCALE_FR to R.string.settings_language_fr,
            SettingsModel.LOCALE_HI to R.string.settings_language_hi,
            SettingsModel.LOCALE_PT to R.string.settings_language_pt,
            SettingsModel.LOCALE_ID to R.string.settings_language_id,
            SettingsModel.LOCALE_DE to R.string.settings_language_de,
            SettingsModel.LOCALE_JA to R.string.settings_language_ja,
            null to R.string.settings_language_system,
        )
        row(SettingsTestTags.LANGUAGE_ROW)
        languages.forEach { (tag, id) ->
            rule.runOnIdle { repository.state.value = expert.copy(uiLocaleTag = tag) }
            rule.onNodeWithTag(SettingsTestTags.LANGUAGE_ROW).assertTextContains(context.getString(id))
        }
    }

    @Test
    fun alwaysOnConfigurationLaunchAndDismissalKeepTheKillswitchEnabledAcrossRestoration() {
        val settings = expert.copy(killswitchEnabled = true, alwaysOnBannerDismissed = false)
        val restoration = render(settings)
        val title = rule.activity.getString(R.string.settings_always_on_banner_title)
        row(SettingsTestTags.KILLSWITCH_SWITCH)
        val configure = rule.activity.getString(R.string.settings_always_on_banner_configure)
        rule.onNodeWithText(configure)
            .performScrollTo().assertHasClickAction().performClick()
        val intent = checkNotNull(shadowOf(rule.activity.application).nextStartedActivity)
        assertEquals("android.net.vpn.SETTINGS", intent.action)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(settings, repository.current)
        val dismiss = hasClickAction() and hasAnySibling(hasText(title)) and !hasText(configure)
        rule.onNode(dismiss).assertIsDisplayed().performClick()
        rule.onNodeWithText(title).assertDoesNotExist()
        assertEquals(settings.copy(alwaysOnBannerDismissed = true), repository.current)
        restoration.emulateSavedInstanceStateRestore()
        row(SettingsTestTags.KILLSWITCH_SWITCH)
        val toggle = rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag(SettingsTestTags.KILLSWITCH_SWITCH)))
        toggle.assertIsOn().performClick()
        toggle.assertIsOff().performClick()
        toggle.assertIsOn()
        rule.onNodeWithText(title).assertDoesNotExist()
        assertEquals(settings.copy(alwaysOnBannerDismissed = true), repository.current)
    }

    @Test
    fun restoredSettingsRetainScrollPositionAndBackActionsRemainAccessible() {
        val restoration = render(expert)
        row(SettingsTestTags.LOGS_ROW).performClick()
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag(SettingsTestTags.LOGS_ROW).assertIsDisplayed().assertHasClickAction().performClick()
        rule.onNodeWithTag(SettingsTestTags.BACK)
            .assertContentDescriptionEquals(rule.activity.getString(R.string.settings_back))
            .assertHasClickAction().performClick()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(listOf("logs", "logs", "back", "back"), routes)
        assertEquals(expert, repository.current)
    }

    @Test
    fun minimalHostRestoresSelectedTrafficModeAndDispatchesRequiredDestinations() {
        repository.state.value = expert.copy(trafficMode = TrafficMode.TUN)
        val model = rule.runOnUiThread { SettingsViewModel(repository) }
        val tester = StateRestorationTester(rule)
        tester.setContent {
            OzeroTheme {
                SettingsScreen(
                    onBack = { routes += "back" },
                    onOpenAllowedApps = { routes += "apps" },
                    onOpenServers = { routes += "servers" },
                    viewModel = model,
                )
            }
        }
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).assertHasClickAction().performClick()
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).assertIsSelected()
        tester.emulateSavedInstanceStateRestore()
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).assertIsSelected()
        row(SettingsTestTags.SERVERS_ROW).performClick()
        row(SettingsTestTags.ALLOWED_APPS_ROW).performClick()
        rule.onNodeWithTag(SettingsTestTags.BACK).performClick()
        assertEquals(listOf("servers", "apps", "back"), routes)
        assertEquals(expert.copy(trafficMode = TrafficMode.PROXY), repository.current)
    }

    private class Preferences : SettingsRepository {
        val state = MutableStateFlow<SettingsModel?>(null)
        val current get() = checkNotNull(state.value)
        override val settings: Flow<SettingsModel> = state.filterNotNull()
        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) {
            state.value = current.copy(ipv6Enabled = enabled)
        }
        override suspend fun setAutoStart(enabled: Boolean) {
            state.value = current.copy(autoStart = enabled)
        }
        override suspend fun setTrafficMode(mode: TrafficMode) {
            state.value = current.copy(trafficMode = mode)
        }
        override suspend fun setManualEngine(engine: EngineId?) {
            state.value = current.copy(manualEngine = engine)
        }
        override suspend fun setAppMode(mode: AppMode) {
            state.value = current.copy(appMode = mode)
        }
        override suspend fun setKillswitchEnabled(enabled: Boolean) {
            state.value = current.copy(killswitchEnabled = enabled)
        }
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) {
            state.value = current.copy(alwaysOnBannerDismissed = dismissed)
        }
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setByedpiWinningArgs(args: String?) = Unit
        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
        override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: ru.ozero.enginescore.settings.HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
    }
}
