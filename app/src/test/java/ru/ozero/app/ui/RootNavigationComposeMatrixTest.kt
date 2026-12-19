package ru.ozero.app.ui

import kotlin.test.assertFailsWith
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RootNavigationComposeMatrixTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun unavailableShortcutReportsBothScreensAndLeavesValidNavigationIntact() {
        val events = mutableListOf<TopScreen>()
        val destination = RootNavigationDestination(
            screen = TopScreen.Main,
            onBack = {},
            onConnectClick = {},
            onOpenEngineParams = {},
            destinations = mapOf(TopScreen.Settings to { events += TopScreen.Settings }),
        )
        val failure = assertFailsWith<IllegalStateException> { destination.open(TopScreen.Backup) }
        assertEquals("No navigation action from Main to Backup", failure.message)
        destination.open(TopScreen.Settings)
        assertEquals(listOf(TopScreen.Settings), events)
    }

    @Test
    fun homeSettingsDestinationsEngineRoutesAndSystemBackMatrix() {
        val viewModel = mockk<MainViewModel>(relaxed = true)
        var connectCount = 0
        composeRule.setContent {
            OzeroTheme {
                RootNavigationTestHost(viewModel, { connectCount++ })
            }
        }

        composeRule.onNodeWithTag(routeTag(TopScreen.Main)).assertIsDisplayed()
        composeRule.onNodeWithTag("main_back").performClick()
        assertRoute(TopScreen.Main)
        composeRule.onNodeWithTag("main_connect").performClick()
        assertEquals(1, connectCount)
        composeRule.onNodeWithTag(destinationActionTag(TopScreen.Settings)).performClick()
        assertRoute(TopScreen.Settings)

        val settingsDestinations = listOf(
            TopScreen.SplitTunnel,
            TopScreen.Servers,
            TopScreen.About,
            TopScreen.Logs,
            TopScreen.ByeDpiEngineSettings,
            TopScreen.UrnetworkEngineSettings,
            TopScreen.WarpEngineSettings,
            TopScreen.MasqueSettings,
            TopScreen.MasterDnsSettings,
            TopScreen.FptnSettings,
            TopScreen.SingboxSettings,
            TopScreen.TelegramWssSettings,
            TopScreen.OperaSettings,
            TopScreen.GfVpnSettings,
            TopScreen.StatsHistory,
            TopScreen.Backup,
            TopScreen.AutoModeSettings,
            TopScreen.Language,
        )
        settingsDestinations.forEach { target ->
            composeRule.onNodeWithTag(destinationActionTag(target)).performScrollTo().performClick()
            assertRoute(target)
            val nestedTargets = nestedTargets(target)
            nestedTargets.forEach { nestedTarget ->
                composeRule.onNodeWithTag(destinationActionTag(nestedTarget)).performScrollTo().performClick()
                assertRoute(nestedTarget)
                pressSystemBack()
                assertRoute(target)
            }
            pressSystemBack()
            assertRoute(TopScreen.Settings)
        }

        pressSystemBack()
        assertRoute(TopScreen.Main)
        composeRule.onNodeWithTag(destinationActionTag(TopScreen.SplitTunnel)).performClick()
        assertRoute(TopScreen.SplitTunnel)
        pressSystemBack()
        assertRoute(TopScreen.Main)

        val engineTargets = listOf(
            null to TopScreen.AutoModeSettings,
            EngineId.WARP to TopScreen.WarpEngineSettings,
            EngineId.MASQUE to TopScreen.MasqueSettings,
            EngineId.URNETWORK to TopScreen.UrnetworkEngineSettings,
            EngineId.BYEDPI to TopScreen.ByeDpiEngineSettings,
            EngineId.MASTERDNS to TopScreen.MasterDnsSettings,
            EngineId.FPTN to TopScreen.FptnSettings,
            EngineId.SINGBOX to TopScreen.SingboxSettings,
            EngineId.TGWSS to TopScreen.TelegramWssSettings,
            EngineId.OPERA to TopScreen.OperaSettings,
            EngineId.GFVPN to TopScreen.GfVpnSettings,
        )
        engineTargets.forEach { (engineId, expectedTarget) ->
            composeRule.onNodeWithTag(engineRouteTag(engineId)).performScrollTo().performClick()
            assertRoute(expectedTarget)
            pressSystemBack()
            assertRoute(TopScreen.Main)
        }
    }

    @Test
    fun saveableDestinationStateReturnsWhenPoppingAndReenteringSettings() {
        val viewModel = mockk<MainViewModel>(relaxed = true)
        composeRule.setContent {
            OzeroTheme {
                RootNavigationTestHost(viewModel, {})
            }
        }

        composeRule.onNodeWithTag(destinationActionTag(TopScreen.Settings)).performClick()
        composeRule.onNodeWithTag("settings_toggle_saved_state").performScrollTo().assertIsDisplayed().performClick()
        assertSavedStateShown()

        composeRule.onNodeWithTag(destinationActionTag(TopScreen.Logs))
            .performScrollTo().assertIsDisplayed().performClick()
        assertRoute(TopScreen.Logs)
        pressSystemBack()
        assertRoute(TopScreen.Settings)
        assertSavedStateShown()

        composeRule.onNodeWithTag(destinationActionTag(TopScreen.About))
            .performScrollTo().assertIsDisplayed().performClick()
        assertRoute(TopScreen.About)
        pressSystemBack()
        assertSavedStateShown()
    }

    @Test
    fun navigationHistoryRestoresCurrentDestinationAndEveryBackEntry() {
        val restorationTester = StateRestorationTester(composeRule)
        val viewModel = mockk<MainViewModel>(relaxed = true)
        restorationTester.setContent {
            OzeroTheme {
                RootNavigationTestHost(viewModel, {})
            }
        }

        composeRule.onNodeWithTag(destinationActionTag(TopScreen.Settings)).performClick()
        composeRule.onNodeWithTag(destinationActionTag(TopScreen.Logs)).performClick()
        assertRoute(TopScreen.Logs)

        restorationTester.emulateSavedInstanceStateRestore()

        assertRoute(TopScreen.Logs)
        pressSystemBack()
        assertRoute(TopScreen.Settings)
        pressSystemBack()
        assertRoute(TopScreen.Main)
    }

    private fun assertRoute(screen: TopScreen) {
        composeRule.onNodeWithTag(routeTag(screen)).assertIsDisplayed()
    }

    private fun assertSavedStateShown() {
        composeRule.onNodeWithTag("settings_saved_state_on").performScrollTo().assertIsDisplayed()
    }

    private fun pressSystemBack() {
        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
    }

    private fun nestedTargets(screen: TopScreen): List<TopScreen> = when (screen) {
        TopScreen.ByeDpiEngineSettings -> listOf(TopScreen.StrategyTest)
        TopScreen.UrnetworkEngineSettings -> listOf(TopScreen.UrnetworkSharedTraffic)
        TopScreen.GfVpnSettings -> listOf(TopScreen.SplitTunnel)
        TopScreen.SingboxSettings -> listOf(TopScreen.SingboxAdvancedSettings)
        TopScreen.TelegramWssSettings -> listOf(TopScreen.SplitTunnel, TopScreen.WarpEngineSettings)
        else -> emptyList()
    }
}

@Composable
private fun RootNavigationTestHost(
    viewModel: MainViewModel,
    onConnectClick: () -> Unit,
) {
    val rendererFactory: RootNavigationDestinationRendererFactory = { _ ->
        { destination -> RootNavigationTestScreen(destination) }
    }
    CompositionLocalProvider(LocalRootNavigationDestinationRendererFactory provides rendererFactory) {
        RootNavigation(viewModel, onConnectClick)
    }
}

@Composable
private fun RootNavigationTestScreen(
    destination: RootNavigationDestination,
) {
    var settingsStateSaved by rememberSaveable { mutableStateOf(false) }
    Column {
        val screen = destination.screen
        Text(screen.name, modifier = Modifier.testTag(routeTag(screen)))
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            when (screen) {
                TopScreen.Main -> {
                    Button(onClick = destination.onBack, modifier = Modifier.testTag("main_back")) {
                        Text("Back")
                    }
                    Button(
                        onClick = destination.onConnectClick,
                        modifier = Modifier.testTag("main_connect"),
                    ) {
                        Text("Connect")
                    }
                    Button(
                        onClick = { destination.open(TopScreen.Settings) },
                        modifier = Modifier.testTag(destinationActionTag(TopScreen.Settings)),
                    ) {
                        Text("Settings")
                    }
                    Button(
                        onClick = { destination.open(TopScreen.SplitTunnel) },
                        modifier = Modifier.testTag(destinationActionTag(TopScreen.SplitTunnel)),
                    ) {
                        Text("Split tunnel")
                    }
                    Button(
                        onClick = { destination.onOpenEngineParams(null) },
                        modifier = Modifier.testTag(engineRouteTag(null)),
                    ) {
                        Text("Auto mode")
                    }
                    EngineId.entries.forEach { engineId ->
                        Button(
                            onClick = { destination.onOpenEngineParams(engineId) },
                            modifier = Modifier.testTag(engineRouteTag(engineId)),
                        ) {
                            Text(engineId.name)
                        }
                    }
                }
                TopScreen.Settings -> {
                    destination.destinations.keys.forEach { target ->
                        Button(
                            onClick = { destination.open(target) },
                            modifier = Modifier.testTag(destinationActionTag(target)),
                        ) {
                            Text(target.name)
                        }
                    }
                    Button(
                        onClick = { settingsStateSaved = true },
                        modifier = Modifier.testTag("settings_toggle_saved_state"),
                    ) {
                        Text("Remember settings state")
                    }
                    if (settingsStateSaved) {
                        Text("Saved", modifier = Modifier.testTag("settings_saved_state_on"))
                    }
                }
                else -> {
                    destination.destinations.keys.forEach { target ->
                        Button(
                            onClick = { destination.open(target) },
                            modifier = Modifier.testTag(destinationActionTag(target)),
                        ) {
                            Text(target.name)
                        }
                    }
                    Button(onClick = destination.onBack, modifier = Modifier.testTag("destination_back")) {
                        Text("Back")
                    }
                }
            }
        }
    }
}

private fun routeTag(screen: TopScreen): String = "root_route_${screen.name}"

private fun engineRouteTag(engineId: EngineId?): String = "root_engine_route_${engineId?.name ?: "auto"}"

private fun destinationActionTag(screen: TopScreen): String = "root_open_${screen.name}"
