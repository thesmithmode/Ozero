package ru.ozero.app.ui

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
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
import ru.ozero.app.ui.components.BOTTOM_DOCK_TAB_TEST_TAG_PREFIX
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w420dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainScreenStateFlowMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun mainScreenTransitionsAcrossModesConnectionStatesAndPeerUpdates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = MainScreenStateFixture()

        var connectClicks = 0
        var settingsOpens = 0
        var splitTunnelOpens = 0
        val openedEngineParams = mutableListOf<EngineId?>()
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            OzeroTheme {
                MainScreen(
                    viewModel = fixture.viewModel,
                    onConnectClick = { connectClicks++ },
                    onOpenSettings = { settingsOpens++ },
                    onOpenSplitTunnel = { splitTunnelOpens++ },
                    onOpenEngineParams = { openedEngineParams += it },
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.main_status_disconnected)).assertIsDisplayed()
        composeRule.onNodeWithTag("power_disc").assertHasClickAction().performClick()
        composeRule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "split_tunnel").performClick()
        composeRule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "settings").performClick()
        assertEquals(1, connectClicks)
        assertEquals(1, splitTunnelOpens)
        assertEquals(1, settingsOpens)

        composeRule.waitForIdle()
        composeRule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW).assertIsDisplayed()
        composeRule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIP_PREFIX + "TGWSS").assertDoesNotExist()
        composeRule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIP_PREFIX + EngineId.OPERA.name).performClick()
        verify(exactly = 1) { fixture.viewModel.onManualEngineSelect(EngineId.OPERA) }
        composeRule.runOnIdle { fixture.manualEngine.value = EngineId.OPERA }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "servers").performClick()
        composeRule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "split_tunnel").performClick()
        composeRule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "settings").performClick()
        assertEquals(listOf<EngineId?>(EngineId.OPERA), openedEngineParams)
        assertEquals(2, splitTunnelOpens)
        assertEquals(2, settingsOpens)

        composeRule.runOnIdle {
            fixture.tunnel.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 1080)
            fixture.peerSearch.value = 25
            fixture.power.value = PowerDiscState.Connected
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(context.getString(R.string.main_status_urnetwork_searching)).assertIsDisplayed()
        composeRule.onNodeWithTag(MainScreenTestTags.IP_CARD).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.engine_status_peers_searching_value, 25))
            .assertIsDisplayed()

        assertSwitchingAndReconnecting(context, fixture)

        composeRule.runOnIdle {
            fixture.tunnel.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 1080)
            fixture.reconnecting.value = false
            fixture.peerCount.value = 4
            fixture.power.value = PowerDiscState.Connected
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(context.getString(R.string.main_status_connected)).assertIsDisplayed()
        composeRule.onNodeWithTag(MainScreenTestTags.URNETWORK_PEER_COUNT, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("4")
        composeRule
            .onAllNodesWithText(context.getString(R.string.engine_status_peers_searching_value, 25))
            .assertCountEquals(0)

        assertRestoredDock(restoration, context, openedEngineParams)
        assertEquals(1, connectClicks)
    }

    @Test
    fun peerDiscoveryUpdatesStatusWithoutChangingTunnelState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = MainScreenStateFixture()
        fixture.tunnel.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 1080)
        fixture.power.value = PowerDiscState.Connected
        composeRule.setContent {
            OzeroTheme {
                MainScreen(
                    viewModel = fixture.viewModel,
                    onConnectClick = {},
                    onOpenSettings = {},
                    onOpenSplitTunnel = {},
                    onOpenEngineParams = {},
                )
            }
        }
        val searching = context.getString(R.string.main_status_urnetwork_searching)
        val connected = context.getString(R.string.main_status_connected)
        composeRule.onNodeWithText(searching).assertIsDisplayed()
        composeRule.onNodeWithText(connected).assertDoesNotExist()

        composeRule.runOnIdle { fixture.peerCount.value = 3 }
        composeRule.onNodeWithText(connected).assertIsDisplayed()
        composeRule.onNodeWithText(searching).assertDoesNotExist()
        composeRule.onNodeWithTag(MainScreenTestTags.URNETWORK_PEER_COUNT, useUnmergedTree = true)
            .assertTextEquals("3")

        composeRule.runOnIdle { fixture.peerCount.value = 0 }
        composeRule.onNodeWithText(searching).assertIsDisplayed()
        composeRule.onNodeWithText(connected).assertDoesNotExist()
    }

    private fun assertSwitchingAndReconnecting(context: Context, fixture: MainScreenStateFixture) {
        composeRule.runOnIdle {
            fixture.switching.value = SwitchingTransition(EngineId.URNETWORK, EngineId.OPERA)
            fixture.power.value = PowerDiscState.Switching
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(context.getString(R.string.main_status_switching)).assertIsDisplayed()

        composeRule.runOnIdle {
            fixture.switching.value = null
            fixture.tunnel.value = TunnelState.Connecting(EngineId.OPERA)
            fixture.reconnecting.value = true
            fixture.power.value = PowerDiscState.Connecting
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(context.getString(R.string.main_status_reconnecting)).assertIsDisplayed()
    }

    private fun assertRestoredDock(
        restoration: StateRestorationTester,
        context: Context,
        openedEngineParams: List<EngineId?>,
    ) {
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("power_disc")
            .assertContentDescriptionEquals(context.getString(R.string.a11y_disconnect_button))
        composeRule.onNodeWithTag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + "servers").performClick()
        assertEquals(listOf<EngineId?>(EngineId.OPERA, EngineId.URNETWORK), openedEngineParams)
        composeRule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW).assertExists()
        composeRule.onNodeWithTag(MainScreenTestTags.URNETWORK_PEER_COUNT, useUnmergedTree = true)
            .assertTextEquals("4")
    }
}

private class MainScreenStateFixture {
    val tunnel = MutableStateFlow<TunnelState>(TunnelState.Idle)
    val switching = MutableStateFlow<SwitchingTransition?>(null)
    val reconnecting = MutableStateFlow(false)
    val manualEngine = MutableStateFlow<EngineId?>(null)
    val peerCount = MutableStateFlow(0)
    val peerSearch = MutableStateFlow(0)
    val power = MutableStateFlow(PowerDiscState.Off)
    val viewModel = mockk<MainViewModel>(relaxed = true).also { viewModel ->
        every { viewModel.state } returns tunnel
        every { viewModel.switching } returns switching
        every { viewModel.isReconnecting } returns reconnecting
        every { viewModel.manualEngine } returns manualEngine
        every { viewModel.urnetworkPeerCount } returns peerCount
        every { viewModel.urnetworkPeerSearchSeconds } returns peerSearch
        every { viewModel.stats } returns MutableStateFlow<TunnelStats?>(null)
        every { viewModel.stagnant } returns MutableStateFlow(false)
        every { viewModel.healthStatus } returns MutableStateFlow(HealthMonitor.Status.UNKNOWN)
        every { viewModel.trafficMode } returns MutableStateFlow(TrafficMode.TUN)
        every { viewModel.engineAutoPriority } returns MutableStateFlow(listOf(EngineId.OPERA))
        every { viewModel.speedHistory } returns MutableStateFlow(emptyList<SpeedSample>())
        every { viewModel.ipInfo } returns MutableStateFlow(IpInfoState.Idle)
        every { viewModel.killswitchActive } returns MutableStateFlow(false)
        every { viewModel.powerDiscState } returns power
    }
}
