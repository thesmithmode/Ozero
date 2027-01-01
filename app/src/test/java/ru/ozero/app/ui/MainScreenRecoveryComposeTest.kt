package ru.ozero.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onParent
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import ru.ozero.app.R
import ru.ozero.app.ui.components.BOTTOM_DOCK_TAB_TEST_TAG_PREFIX
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.commonnet.IpInfo
import ru.ozero.commonvpn.BytesFormatter
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.SwitchingTransition
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w640dp-h1280dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainScreenRecoveryComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scale = mutableStateOf(1f)
    private val events = mutableListOf<String>()
    private lateinit var view: View
    private val initial = ExpertMainState(
        tunnelState = TunnelState.Connected(EngineId.URNETWORK, 1080),
        switching = null,
        stats = null,
        speedHistory = emptyList(),
        stagnant = false,
        healthStatus = HealthMonitor.Status.UNKNOWN,
        powerState = PowerDiscState.Connected,
        isConnected = true,
        manualEngine = EngineId.WARP,
        engineAutoPriority = listOf(EngineId.WARP, EngineId.URNETWORK),
        urnetworkPeerCount = 0,
        urnetworkPeerSearchSeconds = 19,
        ipInfo = IpInfoState.Idle,
        killswitchActive = false,
    )
    private val state = mutableStateOf(initial)

    private fun renderExpert(): StateRestorationTester {
        val actions = ExpertMainCallbacks(
            onConnectClick = { events += "power" },
            onManualEngineSelect = { events += "select:$it" },
            onRefreshIpInfo = { events += "refresh" },
            onOpenEngineParams = { events += "settings:$it" },
            onOpenSplitTunnel = { events += "split" },
            onOpenSettings = { events += "settings" },
        )
        return StateRestorationTester(compose).also { tester ->
            tester.setContent {
                view = LocalView.current
                CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                    OzeroTheme { ExpertMainContent(state.value, actions) }
                }
            }
            compose.waitForIdle()
        }
    }

    private fun tag(value: String) = compose.onNodeWithTag(value)
    private fun peer(value: String) = compose.onNodeWithTag(value, useUnmergedTree = true)
    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
    private fun dock(id: String) = tag(BOTTOM_DOCK_TAB_TEST_TAG_PREFIX + id)

    private fun update(next: ExpertMainState) {
        compose.runOnIdle { state.value = next }
        compose.waitForIdle()
    }

    @Test
    fun acceptedSessionUptimeRetargetsReplacementAndRecreatedHome() {
        val controller = TunnelController()
        fun acceptSnapshot(): TunnelStats {
            controller.reset()
            controller.onProbing(EngineId.WARP)
            controller.onConnecting(EngineId.WARP)
            val owner = checkNotNull(controller.onEngineStarted(EngineId.WARP, 1080))
            controller.updateStats(TunnelStats(1, 100, 1, 200, System.currentTimeMillis()), owner)
            return checkNotNull(controller.stats.value)
        }
        fun visibleSession(stats: TunnelStats) = initial.copy(
            tunnelState = controller.state.value, stats = stats, manualEngine = EngineId.WARP,
        )
        fun wakeAndCheck(stats: TunnelStats, seconds: Long): String {
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(seconds))
            val elapsed = SystemClock.elapsedRealtime() - checkNotNull(stats.sessionStartElapsedMs)
            assertTrue(elapsed >= 1_000L)
            val label = compose.activity.getString(R.string.stats_uptime, BytesFormatter.durationHms(elapsed))
            compose.mainClock.advanceTimeBy(1_100)
            compose.onNodeWithText(label).assertIsDisplayed()
            return label
        }
        val first = acceptSnapshot()
        state.value = visibleSession(first)
        val restoration = renderExpert()
        val oldUptime = wakeAndCheck(first, 23)

        val replacement = acceptSnapshot()
        assertTrue(checkNotNull(replacement.sessionStartElapsedMs) > checkNotNull(first.sessionStartElapsedMs))
        update(visibleSession(replacement))
        compose.onNodeWithText(oldUptime).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.stats_uptime, "00:00")).assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        assertTrue(wakeAndCheck(replacement, 7) != oldUptime)

        controller.reset()
        update(
            initial.copy(
                tunnelState = TunnelState.Idle, stats = null, powerState = PowerDiscState.Off, isConnected = false,
            ),
        )
        compose.onNodeWithText(compose.activity.getString(R.string.stats_uptime, "00:00")).assertIsDisplayed()
    }

    @Test
    fun replacingTheHostKeepsExpertChartChoiceAndRetargetsPowerRefreshAndDockActions() {
        val owner = mutableStateOf("before")
        compose.setContent {
            val current = owner.value
            val callbacks = ExpertMainCallbacks(
                onConnectClick = { events += "$current:power" },
                onManualEngineSelect = { events += "$current:chip:$it" },
                onRefreshIpInfo = { events += "$current:refresh" },
                onOpenEngineParams = { events += "$current:params:$it" },
                onOpenSplitTunnel = { events += "$current:split" },
                onOpenSettings = { events += "$current:settings" },
            )
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme { ExpertMainContent(initial, callbacks) }
            }
        }
        for (fontScale in listOf(1f, 1.15f)) {
            compose.runOnIdle {
                scale.value = fontScale
                owner.value = "before"
                events.clear()
            }
            text(R.string.chart_tf_5min).performClick()
            tag(MainScreenTestTags.IP_CARD).performClick()
            compose.runOnIdle { owner.value = "after" }
            text(R.string.chart_tf_5min).assertIsSelected()
            tag(MainScreenTestTags.IP_CARD).performClick()
            tag("power_disc").performClick()
            tag(MainScreenTestTags.ENGINE_CHIP_PREFIX + "AUTO").performClick()
            dock("home").performClick()
            dock("servers").performClick()
            dock("split_tunnel").performClick()
            dock("settings").performClick()
            compose.runOnIdle {
                assertEquals(
                    listOf(
                        "before:refresh", "after:refresh", "after:power", "after:chip:null",
                        "after:params:URNETWORK", "after:split", "after:settings",
                    ),
                    events,
                )
            }
        }
    }

    @Test
    fun layoutRetainsPendingEngineAndMovesActionsToNewHostAfterResizing() {
        val owner = mutableStateOf("original")
        val pending = initial.copy(
            tunnelState = TunnelState.Connected(EngineId.WARP, 1080),
            switching = SwitchingTransition(EngineId.WARP, EngineId.URNETWORK),
            powerState = PowerDiscState.Switching,
            isConnected = false,
            manualEngine = null,
            urnetworkPeerCount = 0,
            urnetworkPeerSearchSeconds = 25,
        )
        compose.setContent {
            val current = owner.value
            val callbacks = ExpertMainCallbacks(
                onManualEngineSelect = {},
                onRefreshIpInfo = {},
                onOpenEngineParams = {},
                onConnectClick = { events += "$current:power" },
                onOpenSplitTunnel = { events += "$current:split" },
                onOpenSettings = { events += "$current:settings" },
            )
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroTheme { ExpertMainContent(pending, callbacks) }
            }
        }
        dock("settings").performClick()
        compose.runOnIdle { owner.value = "next" }
        dock("split_tunnel").performClick()
        compose.runOnIdle { scale.value = 1.25f }
        text(R.string.main_status_switching).assertIsDisplayed()
        peer(MainScreenTestTags.URNETWORK_PEER_SEARCHING).assertIsDisplayed()
        dock("settings").performClick()
        compose.runOnIdle { owner.value = "latest" }
        dock("split_tunnel").performClick()
        dock("settings").performClick()
        dock("servers").assertExists()
        compose.runOnIdle {
            assertEquals(
                listOf("original:settings", "next:split", "next:settings", "latest:split", "latest:settings"),
                events,
            )
        }
    }

    @Test
    fun activeGraphRangeSurvivesPeerExitAndHealthUpdatesUntilScreenRecreation() {
        val restoration = renderExpert()
        text(R.string.chart_tf_30min).performClick()
        val loaded = IpInfoState.Loaded(IpInfo("192.0.2.7", "Example", "DE", "Town", 1))
        val connected = initial.copy(ipInfo = loaded, urnetworkPeerCount = 3)
        update(connected)
        compose.onNodeWithText("192.0.2.7").assertIsDisplayed()
        peer(MainScreenTestTags.URNETWORK_PEER_COUNT).assertTextEquals("3")
        text(R.string.chart_tf_30min).assertIsSelected()
        tag(MainScreenTestTags.IP_CARD).performClick()
        update(connected.copy(ipInfo = IpInfoState.Loading, urnetworkPeerCount = 4))
        compose.onNodeWithText("192.0.2.7").assertDoesNotExist()
        peer(MainScreenTestTags.URNETWORK_PEER_COUNT).assertTextEquals("4")
        text(R.string.chart_tf_30min).assertIsSelected()
        update(connected.copy(ipInfo = IpInfoState.Error("offline"), stagnant = true))
        text(R.string.ip_card_refresh).assertIsDisplayed()
        tag(MainScreenTestTags.STAGNATION_BADGE).assertIsDisplayed()
        tag(MainScreenTestTags.IP_CARD).performClick()
        update(connected.copy(healthStatus = HealthMonitor.Status.DEGRADED))
        tag(MainScreenTestTags.STAGNATION_BADGE).assertDoesNotExist()
        tag(MainScreenTestTags.HEALTH_DEGRADED_BADGE).assertExists()
        text(R.string.chart_tf_30min).assertIsSelected()
        restoration.emulateSavedInstanceStateRestore()
        text(R.string.chart_tf_1min).assertIsSelected()
        compose.onNodeWithText("192.0.2.7").assertIsDisplayed()
        assertEquals(listOf("refresh", "refresh"), events)
    }

    @Test
    fun proxyCardAndSelectedChipFollowPortAndEngineWhileGraphTotalsStayVisible() {
        val stats = TunnelStats(3, 512, 4, 4096, 0, 0.0, 0.0, 0)
        val proxy = initial.copy(trafficMode = TrafficMode.PROXY, stats = stats, urnetworkPeerCount = 2)
        state.value = proxy
        renderExpert()
        fun port(value: Int) =
            compose.onNodeWithText(compose.activity.getString(R.string.main_proxy_endpoint_port, value))
        port(1080).assertIsDisplayed()
        text(R.string.chart_tf_5min).performClick()
        update(proxy.copy(switching = SwitchingTransition(EngineId.URNETWORK, EngineId.WARP)))
        tag(MainScreenTestTags.PROXY_ENDPOINT_CARD).assertDoesNotExist()
        peer(MainScreenTestTags.URNETWORK_PEER_COUNT).assertDoesNotExist()
        tag(MainScreenTestTags.ENGINE_CHIP_PREFIX + "WARP").assertIsSelected()
        dock("servers").performClick()
        val switched = proxy.copy(tunnelState = TunnelState.Connected(EngineId.WARP, 8080))
        update(switched)
        port(1080).assertDoesNotExist()
        port(8080).assertIsDisplayed()
        text(R.string.chart_tf_5min).assertIsSelected()
        compose.onNodeWithText("↓ " + BytesFormatter.humanReadable(4096)).assertIsDisplayed()
        update(switched.copy(trafficMode = TrafficMode.TUN))
        tag(MainScreenTestTags.PROXY_ENDPOINT_CARD).assertDoesNotExist()
        text(R.string.chart_tf_5min).assertIsSelected()
        dock("split_tunnel").performClick()
        assertEquals(listOf("settings:WARP", "split"), events)
    }

    @Test
    fun peerSearchThresholdAndSwitchingTargetControlBothLayouts() {
        renderExpert()
        for (fontScale in listOf(1f, 1.4f)) {
            compose.runOnIdle { scale.value = fontScale }
            update(initial)
            peer(MainScreenTestTags.URNETWORK_PEER_SEARCHING).assertDoesNotExist()
            tag("power_disc")
                .assertContentDescriptionEquals(compose.activity.getString(R.string.a11y_disconnect_button))
                .assertHasClickAction().performClick()
            update(initial.copy(urnetworkPeerSearchSeconds = 20))
            peer(MainScreenTestTags.URNETWORK_PEER_SEARCHING).assertIsDisplayed()
                .assertTextEquals(compose.activity.getString(R.string.engine_status_peers_searching_value, 20))
            update(initial.copy(urnetworkPeerCount = 3, urnetworkPeerSearchSeconds = 60))
            peer(MainScreenTestTags.URNETWORK_PEER_COUNT).assertIsDisplayed()
                .assertTextEquals("3")
            peer(MainScreenTestTags.URNETWORK_PEER_SEARCHING).assertDoesNotExist()
            update(state.value.copy(switching = SwitchingTransition(EngineId.URNETWORK, EngineId.WARP)))
            peer(MainScreenTestTags.URNETWORK_PEER_COUNT).assertDoesNotExist()
            text(R.string.main_status_switching).assertIsDisplayed()
            dock("servers").assertExists()
            dock("split_tunnel").performClick()
            dock("settings").performClick()
        }
        assertEquals(List(2) { listOf("power", "split", "settings") }.flatten(), events)
    }

    @Test
    fun degradedConnectionWarningsClearOnFailureWhileKillswitchPersistsUntilRecovery() {
        scale.value = 1.3f
        val degraded = initial.copy(
            killswitchActive = true,
            stagnant = true,
            healthStatus = HealthMonitor.Status.DEGRADED,
        )
        state.value = degraded
        renderExpert()
        tag(MainScreenTestTags.KILLSWITCH_BADGE).assertIsDisplayed()
        tag(MainScreenTestTags.STAGNATION_BADGE).performScrollTo().assertIsDisplayed()
        text(R.string.main_health_degraded).performScrollTo().assertIsDisplayed()
        text(R.string.main_health_degraded_hint).performScrollTo().assertIsDisplayed()
        val failure = degraded.copy(
            tunnelState = TunnelState.Failed(EngineId.URNETWORK, "offline"),
            isConnected = false,
            powerState = PowerDiscState.Off,
        )
        update(failure)
        text(R.string.main_status_failed).performScrollTo().assertIsDisplayed()
        tag(MainScreenTestTags.IP_CARD).assertDoesNotExist()
        tag(MainScreenTestTags.STAGNATION_BADGE).assertDoesNotExist()
        tag(MainScreenTestTags.HEALTH_DEGRADED_BADGE).assertDoesNotExist()
        tag(MainScreenTestTags.KILLSWITCH_BADGE).assertIsDisplayed()
        tag("power_disc").assertContentDescriptionEquals(compose.activity.getString(R.string.a11y_connect_button))
        update(failure.copy(isReconnecting = true))
        text(R.string.main_status_reconnecting).assertIsDisplayed()
        update(initial.copy(urnetworkPeerCount = 2))
        tag(MainScreenTestTags.KILLSWITCH_BADGE).assertDoesNotExist()
        text(R.string.main_status_connected).assertIsDisplayed()
        tag(MainScreenTestTags.IP_CARD).performClick()
        assertEquals(listOf("refresh"), events)
    }

    @Test
    fun compactDockRoutesFollowProbingAndSwitchingAcrossRecreation() {
        scale.value = 1.25f
        val probing = initial.copy(
            tunnelState = TunnelState.Probing(EngineId.FPTN),
            powerState = PowerDiscState.Connecting,
            isConnected = false,
        )
        state.value = probing
        val tester = renderExpert()
        text(R.string.main_status_probing).assertIsDisplayed()
        tag(MainScreenTestTags.IP_CARD).assertIsDisplayed()
        dock("servers").performClick()
        update(probing.copy(tunnelState = TunnelState.Connecting(EngineId.SINGBOX)))
        text(R.string.main_status_connecting).assertIsDisplayed()
        tag(MainScreenTestTags.IP_CARD).assertIsDisplayed()
        update(probing.copy(switching = SwitchingTransition(EngineId.FPTN, EngineId.OPERA)))
        tester.emulateSavedInstanceStateRestore()
        text(R.string.main_status_switching).assertIsDisplayed()
        dock("servers").performClick()
        dock("split_tunnel").performClick()
        dock("settings").performClick()
        assertEquals(listOf("settings:FPTN", "settings:OPERA", "split", "settings"), events)
    }

    @Test
    fun engineSpecificProbingStatusesGiveWayToDisconnectAndIdle() {
        val probing = initial.copy(isConnected = false, powerState = PowerDiscState.Connecting)
        state.value = probing.copy(tunnelState = TunnelState.Probing())
        renderExpert()
        text(R.string.main_status_probing).assertIsDisplayed()
        powerAction(R.string.a11y_disconnect_button)
        for (engine in EngineId.entries) {
            update(probing.copy(tunnelState = TunnelState.Probing(engine)))
            val expected = when (engine) {
                EngineId.WARP -> R.string.main_status_probing_warp
                EngineId.FPTN, EngineId.URNETWORK -> R.string.main_status_probing
                else -> R.string.main_status_connecting
            }
            text(expected).assertIsDisplayed()
            tag(MainScreenTestTags.IP_CARD).assertIsDisplayed()
            powerAction(R.string.a11y_disconnect_button)
        }
        update(probing.copy(tunnelState = TunnelState.Connecting(EngineId.SINGBOX)))
        text(R.string.main_status_connecting).assertIsDisplayed()
        powerAction(R.string.a11y_disconnect_button)
        update(probing.copy(tunnelState = TunnelState.Disconnecting, powerState = PowerDiscState.Off))
        text(R.string.main_status_disconnecting).assertIsDisplayed()
        tag(MainScreenTestTags.IP_CARD).assertDoesNotExist()
        powerAction(R.string.a11y_disconnect_button).performClick()
        update(probing.copy(tunnelState = TunnelState.Idle, powerState = PowerDiscState.Off))
        text(R.string.main_status_disconnected).assertIsDisplayed()
        powerAction(R.string.a11y_connect_button).performClick()
        assertEquals(listOf("power", "power"), events)
    }

    private fun powerAction(label: Int) = tag("power_disc").assertIsDisplayed().assertIsEnabled()
        .assertHasClickAction().assertContentDescriptionEquals(compose.activity.getString(label))

    @Test
    @Config(qualifiers = "ru-w320dp-h640dp-mdpi")
    fun timeframesFitOneRowOnSmallPhones() = checkTimeframeRow()

    @Test
    @Config(qualifiers = "ru-w340dp-h640dp-mdpi")
    fun timeframesFitOneRowInCompactLayout() = checkTimeframeRow()

    @Test
    @Config(qualifiers = "ru-w460dp-h760dp-mdpi")
    fun timeframesFitOneRowBesideTotals() = checkTimeframeRow()

    private fun checkTimeframeRow() {
        state.value = initial.copy(tunnelState = TunnelState.Idle, isConnected = false, powerState = PowerDiscState.Off)
        renderExpert()
        val periods = listOf(
            R.string.chart_tf_1min,
            R.string.chart_tf_5min,
            R.string.chart_tf_30min,
            R.string.chart_tf_1h
        )
        val chart = tag(MainScreenTestTags.TRAFFIC_CHART).getUnclippedBoundsInRoot()
        val buttons = periods.map { text(it).assertIsDisplayed().getUnclippedBoundsInRoot() }
        assertTrue(buttons.first().left >= chart.left)
        assertTrue(buttons.last().right <= chart.right)
        buttons.zipWithNext().forEach { (left, right) ->
            assertEquals(left.top, right.top)
            assertEquals(left.bottom, right.bottom)
            assertTrue(left.right <= right.left)
        }
        text(periods.first()).assertIsSelected()
        periods.reversed().forEach { id ->
            text(id).performClick()
            text(id).assertIsSelected()
        }
    }

    @Test
    @Config(qualifiers = "ru-w320dp-h640dp-mdpi")
    fun largeFontKeepsLastAndFirstTimeframesReachableInOneRow() {
        scale.value = 3f
        renderExpert()
        val first = text(R.string.chart_tf_1min)
        val last = text(R.string.chart_tf_1h)
        first.onParent().performScrollTo()
        assertEquals(first.getUnclippedBoundsInRoot().top, last.getUnclippedBoundsInRoot().top)
        last.performScrollTo().assertIsDisplayed().performClick()
        last.assertIsSelected()
        first.performScrollTo().assertIsDisplayed().performClick()
        first.assertIsSelected()
    }

    @Test
    fun liveChartDrawsBothFlowsAndChangesTimeLabelsWithoutLosingSessionTotals() {
        val now = System.currentTimeMillis()
        val stats = TunnelStats(3, 512, 4, 4096, now, 8192.0, 2048.0, now - 60_000)
        val samples = List(60) { index -> SpeedSample(now - (59 - index) * 1_000L, 8192f, 2048f) }
        state.value = initial.copy(stats = stats, speedHistory = samples)
        renderExpert()
        val plot = tag(MainScreenTestTags.TRAFFIC_CHART_PLOT).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(bitmap))
                val colors = (plot.top.toInt() until plot.bottom.toInt()).map { y ->
                    bitmap.getPixel(plot.center.x.toInt(), y)
                }
                assertTrue(OzeroPalette.Aqua.toArgb() in colors)
                assertTrue(OzeroPalette.Amber.toArgb() in colors)
            } finally {
                bitmap.recycle()
            }
        }
        val periods = listOf(
            R.string.chart_tf_5min to "-5m",
            R.string.chart_tf_30min to "-30m",
            R.string.chart_tf_1h to "-1h",
            R.string.chart_tf_1min to "-1m",
        )
        for (fontScale in listOf(1f, 1.3f)) {
            compose.runOnIdle { scale.value = fontScale }
            for ((id, oldest) in periods) {
                text(id).performClick()
                text(id).assertIsSelected()
                val labels = compose.onAllNodes(
                    hasAnyAncestor(hasTestTag(MainScreenTestTags.TRAFFIC_CHART_X_AXIS)),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes().flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }
                assertEquals(if (fontScale > 1f) 3 else 5, labels.size)
                assertEquals(oldest, labels.first())
                assertEquals("now", labels.last())
                compose.onNodeWithText("↓ " + BytesFormatter.humanReadable(4096)).assertIsDisplayed()
                compose.onNodeWithText("↑ " + BytesFormatter.humanReadable(512)).assertIsDisplayed()
            }
        }
    }
}
