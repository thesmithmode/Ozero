package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.components.OzeroBackground
import ru.ozero.app.ui.components.OzeroBackgroundState
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.components.homeComparisonEngineOrder
import ru.ozero.app.ui.components.visibleTransportOrder
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonnet.IpInfo
import ru.ozero.commonvpn.BytesFormatter
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelState
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1280dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainTimelineRecoveryComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val connected = ExpertMainState(
        tunnelState = TunnelState.Connected(EngineId.FPTN, 1080),
        switching = null,
        stats = null,
        speedHistory = emptyList(),
        stagnant = false,
        healthStatus = HealthMonitor.Status.UNKNOWN,
        powerState = PowerDiscState.Connected,
        isConnected = true,
        manualEngine = null,
        engineAutoPriority = listOf(EngineId.FPTN, EngineId.WARP),
        urnetworkPeerCount = 0,
        urnetworkPeerSearchSeconds = 0,
        ipInfo = IpInfoState.Idle,
        killswitchActive = false,
    )
    private val screen = mutableStateOf(connected)
    private var refreshes = 0

    private fun render(state: ExpertMainState) {
        screen.value = state
        val actions = ExpertMainCallbacks(
            onConnectClick = { error("Unexpected connect") },
            onManualEngineSelect = { error("Unexpected engine change") },
            onRefreshIpInfo = { refreshes++ },
            onOpenEngineParams = { error("Unexpected settings") },
            onOpenSplitTunnel = { error("Unexpected split tunnel") },
            onOpenSettings = { error("Unexpected settings") },
        )
        rule.setContent { OzeroTheme { ExpertMainContent(screen.value, actions) } }
    }

    private fun axis(tag: String) = rule.onAllNodes(hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
        .fetchSemanticsNodes().flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }

    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    private fun assertScale(kilobytes: Int) {
        val max = kilobytes * 1024.0
        assertEquals(
            listOf(BytesFormatter.humanReadablePerSec(max), BytesFormatter.humanReadablePerSec(max / 2), "0"),
            axis(MainScreenTestTags.TRAFFIC_CHART_Y_AXIS),
        )
    }

    @Test
    @Config(qualifiers = "ru-rRU-w640dp-h1280dp-mdpi")
    fun idleHomeAt360DpForDesktopComparison() = captureIdleHome(640)

    @Test
    @Config(qualifiers = "ru-rRU-w640dp-h1280dp-mdpi")
    fun idleHomeAt360By720DpForDesktopComparison() = captureIdleHome(720)

    private fun captureIdleHome(height: Int) {
        assertComparisonEngineOrder()
        lateinit var view: View
        val idle = connected.copy(
            tunnelState = TunnelState.Idle,
            powerState = PowerDiscState.Off,
            isConnected = false,
            engineAutoPriority = homeComparisonEngineOrder,
        )
        val callbacks = ExpertMainCallbacks({}, {}, {}, {}, {}, {})
        rule.setContent {
            view = LocalView.current
            Box(Modifier.size(360.dp, height.dp).testTag("home_comparison_viewport")) {
                OzeroTheme {
                    OzeroBackground(state = OzeroBackgroundState.Off, animate = false) {
                        ExpertMainContent(idle, callbacks)
                    }
                }
            }
        }
        val viewport = rule.onNodeWithTag("home_comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(height.dp, size.bottom - size.top)
        rule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIP_PREFIX + "AUTO").assertIsDisplayed().assertIsSelected()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle {
            saveComparisonScreenshot(view, bounds, "home-idle-360x$height.png")
        }
        text(R.string.main_status_disconnected).assertIsDisplayed()
        assertComparisonChips("AUTO")
    }

    @Test
    @Config(qualifiers = "ru-rRU-w640dp-h1280dp-mdpi")
    fun connectedHomeForDesktopComparison() = captureStateForDesktopComparison(connectedState = true)

    @Test
    @Config(qualifiers = "ru-rRU-w640dp-h1280dp-mdpi")
    fun failedHomeForDesktopComparison() = captureStateForDesktopComparison(connectedState = false)

    private fun captureStateForDesktopComparison(connectedState: Boolean) {
        assertComparisonEngineOrder()
        lateinit var view: View
        var clicks = 0
        val state = if (connectedState) {
            connected.copy(
                tunnelState = TunnelState.Connected(EngineId.WARP, 1080),
                manualEngine = EngineId.WARP,
                stats = TunnelStats(0L, 0L, 0L, 0L, 0L),
                ipInfo = IpInfoState.Loaded(IpInfo("192.0.2.7", "Example", "DE", "Town", 1)),
                engineAutoPriority = homeComparisonEngineOrder,
            )
        } else {
            connected.copy(
                tunnelState = TunnelState.Failed(EngineId.SINGBOX, "offline"),
                manualEngine = EngineId.SINGBOX,
                stats = TunnelStats(0L, 0L, 0L, 0L, 0L),
                isConnected = false,
                powerState = PowerDiscState.Off,
                engineAutoPriority = homeComparisonEngineOrder,
            )
        }
        val callbacks = ExpertMainCallbacks({ clicks++ }, {}, { clicks++ }, {}, {}, {})
        rule.setContent {
            view = LocalView.current
            Box(Modifier.size(360.dp, 720.dp).testTag("home_comparison_viewport")) {
                OzeroTheme {
                    OzeroBackground(
                        state = if (connectedState) OzeroBackgroundState.Connected else OzeroBackgroundState.Off,
                        animate = false,
                    ) { ExpertMainContent(state, callbacks) }
                }
            }
        }
        val viewport = rule.onNodeWithTag("home_comparison_viewport").assertIsDisplayed()
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        val name = if (connectedState) "connected" else "failed"
        val selected = if (connectedState) "WARP" else "SINGBOX"
        rule.onNodeWithTag(MainScreenTestTags.TRAFFIC_STATS).assertExists()
        if (!connectedState) {
            val row = rule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW)
            val index = 1 + visibleTransportOrder(homeComparisonEngineOrder).indexOf(EngineId.SINGBOX)
            row.performScrollToIndex(index)
            val chip = rule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIP_PREFIX + selected)
                .assertIsSelected().assertIsDisplayed()
            val target = row.fetchSemanticsNode().boundsInRoot.right - 16f * rule.density.density
            val delta = chip.fetchSemanticsNode().boundsInRoot.right - target
            row.performSemanticsAction(SemanticsActions.ScrollBy) { it(delta, 0f) }
            assertEquals(target, chip.fetchSemanticsNode().boundsInRoot.right, 1f)
        }
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "home-$name-360x720.png") }
        assertComparisonChips(selected)
        if (connectedState) {
            text(R.string.main_status_connected).assertIsDisplayed()
            rule.onNodeWithText("192.0.2.7").assertIsDisplayed().performClick()
        } else {
            text(R.string.main_status_failed).assertIsDisplayed()
            rule.onNodeWithTag(MainScreenTestTags.IP_CARD).assertDoesNotExist()
            rule.onNodeWithTag("power_disc").performClick()
        }
        rule.runOnIdle { assertEquals(1, clicks) }
    }

    private fun assertComparisonEngineOrder() {
        val productionEngines = (SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY + EngineId.OPERA).distinct()
        assertEquals(productionEngines, homeComparisonEngineOrder)
    }

    private fun assertComparisonChips(selected: String) {
        val row = rule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIPS_ROW)
        val chips = listOf("AUTO") + visibleTransportOrder(homeComparisonEngineOrder).map { it.name }
        chips.forEachIndexed { index, id ->
            row.performScrollToIndex(index)
            val chip = rule.onNodeWithTag(MainScreenTestTags.ENGINE_CHIP_PREFIX + id).assertIsDisplayed()
            if (id == selected) chip.assertIsSelected()
        }
    }

    @Test
    fun eachWindowUsesOnlyRelevantBurstsEvenIfOlderSamplesArriveLast() {
        val end = 7_200_000L
        val samples = listOf(
            SpeedSample(end, 1024f, 0f),
            SpeedSample(end - 120_000L, 0f, 5120f),
            SpeedSample(end - 600_000L, 25_600f, 0f),
            SpeedSample(end - 2_400_000L, 0f, 102_400f),
            SpeedSample(end - 3_600_000L, 1_048_576f, 0f),
        )
        render(connected.copy(speedHistory = samples))
        val periods = listOf(
            Triple(R.string.chart_tf_1min, 1, "-1m"),
            Triple(R.string.chart_tf_5min, 5, "-5m"),
            Triple(R.string.chart_tf_30min, 25, "-30m"),
            Triple(R.string.chart_tf_1h, 100, "-1h"),
        )
        periods.forEach { (period, max, label) ->
            text(period).performClick()
            text(period).assertIsSelected()
            assertScale(max)
            assertEquals(label, axis(MainScreenTestTags.TRAFFIC_CHART_X_AXIS).first())
        }
        screen.value = connected.copy(speedHistory = samples + SpeedSample(end + 3_600_000L, 2048f, 0f))
        text(R.string.chart_tf_1h).assertIsSelected()
        assertScale(2)
    }

    @Test
    fun samplesInSameTenSecondIntervalAveragePerDirectionAndEmptyHistoryResetsScale() {
        val samples = listOf(
            SpeedSample(120_001L, 0f, 1024f),
            SpeedSample(129_999L, 0f, 9216f),
            SpeedSample(130_000L, 2048f, 0f),
        )
        render(connected.copy(speedHistory = samples))
        text(R.string.chart_tf_5min).performClick()
        assertScale(5)
        screen.value = connected.copy(speedHistory = samples + SpeedSample(139_999L, 18_432f, 0f))
        assertScale(10)
        screen.value = connected.copy(speedHistory = listOf(SpeedSample(140_000L, 20_480f, 0f)))
        assertScale(20)
        screen.value = connected
        assertScale(10)
        text(R.string.chart_tf_5min).assertIsSelected()
    }

    @Test
    fun switchingWithUnknownOriginThenFailedReconnectDropsOldEndpointAndResetsCounters() {
        val details = IpInfoState.Loaded(IpInfo("192.0.2.1", "Example", "US", null, 2L))
        val stats = TunnelStats(3L, 2048L, 4L, 8192L, 10_000L)
        render(connected.copy(stats = stats, ipInfo = details))
        val original = rule.onNodeWithText("192.0.2.1")
        original.assertIsDisplayed()
        val previous = rule.onNodeWithText("↓ " + BytesFormatter.humanReadable(8192L))
        previous.assertIsDisplayed()
        text(R.string.chart_tf_30min).performClick()
        screen.value = connected.copy(
            tunnelState = TunnelState.Connecting(EngineId.WARP),
            isConnected = false,
            switching = SwitchingTransition(null, EngineId.WARP),
            powerState = PowerDiscState.Switching,
            ipInfo = IpInfoState.Loading,
        )
        text(R.string.main_status_switching).assertIsDisplayed()
        original.assertDoesNotExist()
        previous.assertDoesNotExist()
        screen.value = screen.value.copy(
            switching = null,
            tunnelState = TunnelState.Failed(EngineId.WARP, "timeout"),
            powerState = PowerDiscState.Connecting,
            isReconnecting = true,
        )
        text(R.string.main_status_reconnecting).assertIsDisplayed()
        rule.onNodeWithTag(MainScreenTestTags.IP_CARD).assertDoesNotExist()
        screen.value = screen.value.copy(isReconnecting = false, powerState = PowerDiscState.Off)
        text(R.string.main_status_failed).assertIsDisplayed()
        screen.value = connected.copy(ipInfo = IpInfoState.Error("timeout"))
        text(R.string.ip_card_refresh).performClick()
        rule.runOnIdle { assertEquals(1, refreshes) }
        screen.value = connected.copy(ipInfo = IpInfoState.Loaded(IpInfo("", null, null, null, 3L)))
        text(R.string.ip_card_country_unknown).assertIsDisplayed()
        text(R.string.ip_card_refresh).assertDoesNotExist()
        text(R.string.chart_tf_30min).assertIsSelected()
        rule.onNodeWithText("↓ " + BytesFormatter.humanReadable(0L)).assertIsDisplayed()
    }
}
