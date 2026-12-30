package ru.ozero.app.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.mockk.mockk
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.components.BOTTOM_DOCK_TAB_TEST_TAG_PREFIX
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1280dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExpertDockNavigationTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val initial = ExpertMainState(
        tunnelState = TunnelState.Idle,
        switching = null,
        stats = null,
        speedHistory = emptyList(),
        stagnant = false,
        healthStatus = HealthMonitor.Status.UNKNOWN,
        powerState = PowerDiscState.Off,
        isConnected = false,
        manualEngine = null,
        engineAutoPriority = listOf(EngineId.WARP, EngineId.BYEDPI, EngineId.OPERA),
        urnetworkPeerCount = 0,
        urnetworkPeerSearchSeconds = 0,
        ipInfo = IpInfoState.Idle,
        killswitchActive = false,
    )
    private val state = mutableStateOf(initial)

    private fun render(): StateRestorationTester {
        val viewModel = mockk<MainViewModel>(relaxed = true)
        val factory: RootNavigationDestinationRendererFactory = { _ ->
            { destination ->
                if (destination.screen == TopScreen.Main) {
                    ExpertMainContent(
                        state.value,
                        ExpertMainCallbacks(
                            onConnectClick = destination.onConnectClick,
                            onManualEngineSelect = { state.value = state.value.copy(manualEngine = it) },
                            onRefreshIpInfo = {},
                            onOpenEngineParams = destination.onOpenEngineParams,
                            onOpenSplitTunnel = { destination.open(TopScreen.SplitTunnel) },
                            onOpenSettings = { destination.open(TopScreen.Settings) },
                        ),
                    )
                } else {
                    Text(destination.screen.name)
                }
            }
        }
        val tester = StateRestorationTester(rule)
        tester.setContent {
            CompositionLocalProvider(LocalRootNavigationDestinationRendererFactory provides factory) {
                OzeroTheme { RootNavigation(viewModel) {} }
            }
        }
        return tester
    }

    private fun chip(name: String) = rule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIP_PREFIX + name)

    private fun openDockTab(tab: String, target: TopScreen) {
        rule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + tab).performClick()
        rule.onNodeWithText(target.name).assertExists()
        rule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW).assertDoesNotExist()
    }

    private fun back() {
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW).assertExists()
    }

    @Test
    fun chipSelectionAndParametersFollowRuntimeChangesWhileAway() {
        val tester = render()
        chip("WARP").performClick()
        chip("WARP").assertIsSelected()
        openDockTab("servers", TopScreen.WarpEngineSettings)
        rule.runOnIdle { state.value = state.value.copy(tunnelState = TunnelState.Failed(EngineId.OPERA, "offline")) }
        tester.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(TopScreen.WarpEngineSettings.name).assertExists()
        back()
        chip("OPERA").assertIsSelected()
        openDockTab("servers", TopScreen.OperaSettings)
        rule.runOnIdle { state.value = state.value.copy(tunnelState = TunnelState.Disconnecting) }
        back()
        chip("WARP").assertIsSelected()
        chip("AUTO").performClick()
        chip("AUTO").assertIsSelected()
        openDockTab("servers", TopScreen.AutoModeSettings)
        back()
        chip("AUTO").assertIsSelected()
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun switchingToAutoKeepsRuntimeParametersUntilProbingLosesItsEngine() {
        state.value = initial.copy(
            manualEngine = EngineId.WARP,
            tunnelState = TunnelState.Connecting(EngineId.BYEDPI),
            switching = SwitchingTransition(EngineId.BYEDPI, null),
            powerState = PowerDiscState.Switching,
        )
        render()
        openDockTab("servers", TopScreen.ByeDpiEngineSettings)
        rule.runOnIdle { state.value = state.value.copy(tunnelState = TunnelState.Probing()) }
        back()
        openDockTab("servers", TopScreen.WarpEngineSettings)
        back()
        openDockTab("split_tunnel", TopScreen.SplitTunnel)
        back()
        openDockTab("settings", TopScreen.Settings)
        back()
    }
}
