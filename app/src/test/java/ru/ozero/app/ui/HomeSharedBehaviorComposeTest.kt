package ru.ozero.app.ui

import android.app.Application
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.components.ExitNodeStatus
import ru.ozero.app.ui.components.HomeConnectionStatus
import ru.ozero.app.ui.components.HomeConnectionStatusModel
import ru.ozero.app.ui.components.HomeIpCard
import ru.ozero.app.ui.components.HomeIpModel
import ru.ozero.app.ui.components.HomePeerValue
import ru.ozero.app.ui.components.HomeProxyCard
import ru.ozero.app.ui.components.HomeProxyModel
import ru.ozero.app.ui.components.HomeSessionElapsedClock
import ru.ozero.app.ui.components.HomeTrafficCard
import ru.ozero.app.ui.components.HomeTrafficModel
import ru.ozero.app.ui.components.HomeTrafficState
import ru.ozero.app.ui.components.TrafficTimeframe
import ru.ozero.app.ui.components.rememberHomeTrafficState
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeSharedBehaviorComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun trafficClockUsesLatestSampleAndStopsWithSession() {
        val start = mutableStateOf(0L)
        val clock = mutableStateOf<HomeSessionElapsedClock?>(null)
        var sample = 1_100L
        lateinit var traffic: HomeTrafficState
        rule.mainClock.autoAdvance = false
        rule.setContent { traffic = rememberHomeTrafficState(start.value, clock.value) }
        rule.mainClock.advanceTimeBy(32)
        rule.runOnIdle {
            assertEquals(0L, traffic.sessionDurationMs(0L, null))
            clock.value = HomeSessionElapsedClock(100L) { sample }
        }
        advanceTrafficClock()
        rule.runOnIdle {
            sample = 9_100L
            assertEquals(1_000L, traffic.sessionDurationMs(0L, clock.value))
            clock.value = HomeSessionElapsedClock(100L) { 2_100L }
        }
        advanceTrafficClock()
        rule.runOnIdle {
            assertEquals(2_000L, traffic.sessionDurationMs(0L, clock.value))
            start.value = 5_000L
            clock.value = HomeSessionElapsedClock(200L) { 3_200L }
        }
        advanceTrafficClock()
        rule.runOnIdle {
            assertEquals(3_000L, traffic.sessionDurationMs(start.value, clock.value))
            traffic.nowMs = -1L
            start.value = 1L
            clock.value = null
        }
        advanceTrafficClock()
        rule.runOnIdle {
            assertTrue(traffic.nowMs > 1L)
            start.value = 0L
        }
        advanceTrafficClock(32)
        rule.runOnIdle { traffic.nowMs = -1L }
        rule.mainClock.advanceTimeBy(2_100)
        rule.runOnIdle {
            assertEquals(-1L, traffic.nowMs)
            assertEquals(0L, traffic.sessionDurationMs(0L, null))
            start.value = 1L
        }
        advanceTrafficClock()
        rule.runOnIdle { assertTrue(traffic.nowMs > 1L) }
    }

    private fun advanceTrafficClock(millis: Long = 1_100L) {
        rule.runOnUiThread { Snapshot.sendApplyNotifications() }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(millis)
    }

    private fun trafficModel(speed: Double) = HomeTrafficModel(
        samples = emptyList(), sessionStartMs = 0L,
        rxBps = speed, txBps = 34.0, rxBytes = 56L, txBytes = 78L,
        totalsAvailable = true, speedAvailable = true,
        labels = TrafficTimeframe.entries.associateWith { it.name },
        formatSpeed = { "speed-$it" }, formatTotal = { "total-$it" },
        formatUptime = { "uptime-$it" },
        cardTag = "custom-card", chartTag = "custom-chart", periodsTag = "custom-periods",
    )

    @Test
    fun allTrafficPeriodsRemainSelectableAfterValuesChange() {
        val speed = mutableStateOf(12.0)
        rule.setContent {
            OzeroTheme {
                HomeTrafficCard(model = trafficModel(speed.value), compact = true)
            }
        }
        rule.onNodeWithTag("custom-card").assertIsDisplayed()
        rule.onNodeWithTag("custom-chart").assertIsDisplayed()
        rule.onNodeWithTag("custom-periods").assertIsDisplayed()
        rule.onNodeWithText("M1").assertIsSelected()
        TrafficTimeframe.entries.forEach { period ->
            rule.onNodeWithText(period.name).performClick().assertIsSelected()
        }
        rule.runOnIdle { speed.value = 42.0 }
        rule.onNodeWithText("↓ speed-42.0  ↑ speed-34.0").assertIsDisplayed()
        rule.onNodeWithText("H1").assertIsSelected()
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun wheelRevealsClippedTimeframesInBothDirectionsWithoutChangingSelection() {
        val model = trafficModel(12.0).copy(
            labels = TrafficTimeframe.entries.associateWith { "Time period ${it.name}" },
            wheelScroll = true,
        )
        rule.setContent {
            OzeroTheme { HomeTrafficCard(model, compact = true, modifier = Modifier.width(240.dp)) }
        }
        val periods = rule.onNodeWithTag("custom-periods")
        val first = rule.onNodeWithText("Time period M1")
        val last = rule.onNodeWithText("Time period H1")
        first.assertIsDisplayed().assertIsSelected()
        last.assertIsNotDisplayed()
        periods.performMouseInput {
            enter(center)
            scroll(20f)
        }
        first.assertIsNotDisplayed()
        first.assertIsSelected()
        last.assertIsDisplayed().performClick().assertIsSelected()
        periods.performMouseInput {
            moveTo(center)
            scroll(-20f)
        }
        first.assertIsDisplayed()
        last.assertIsSelected()
    }

    @Test
    fun exitNodeRefreshAndPeersDisappearWhenTheConnectionBecomesReadOnly() {
        var refreshes = 0
        val model = mutableStateOf(
            HomeIpModel(
                title = "Exit node", status = ExitNodeStatus.Error("Unavailable"),
                loadingText = "Loading", refreshText = "Refresh", unknownText = "Unknown",
                peer = HomePeerValue("Peers", "3 active", "peers"),
                onRefresh = { refreshes++ }, tagged = true,
            ),
        )
        rule.setContent { OzeroTheme { HomeIpCard(model.value) } }
        rule.onNodeWithTag("peers", useUnmergedTree = true).assertTextEquals("3 active")
        rule.onNodeWithTag(MainScreenTestTags.IP_CARD).performClick()
        rule.runOnIdle {
            assertEquals(1, refreshes)
            model.value = model.value.copy(
                status = ExitNodeStatus.TextValue("192.0.2.1"), peer = null, onRefresh = null, tagged = false,
            )
        }
        rule.onNodeWithText("192.0.2.1").assertIsDisplayed().assertHasNoClickAction()
        rule.onNodeWithText("Refresh").assertDoesNotExist()
        rule.onNodeWithText("Peers").assertDoesNotExist()
        rule.onNodeWithTag("peers", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag(MainScreenTestTags.IP_CARD).assertDoesNotExist()
    }

    @Test
    fun proxyCopyUsesTheEndpointDisplayedAfterReconnect() {
        val copied = mutableListOf<String>()
        val model = mutableStateOf(
            HomeProxyModel("Local proxy", "SOCKS5", "127.0.0.1", "1080", "Copy", "Local only", "127.0.0.1:1080"),
        )
        rule.setContent { OzeroTheme { HomeProxyCard(model.value) { copied += it } } }
        rule.onNodeWithText("1080").assertIsDisplayed()
        rule.onNodeWithText("Copy").performClick()
        rule.runOnIdle { model.value = model.value.copy(port = "1081", copyValue = "127.0.0.1:1081") }
        rule.onNodeWithText("1080").assertDoesNotExist()
        rule.onNodeWithText("1081").assertIsDisplayed()
        rule.onNodeWithText("Copy").performClick()
        rule.runOnIdle { assertEquals(listOf("127.0.0.1:1080", "127.0.0.1:1081"), copied) }
    }

    @Test
    fun connectionStatusReplacesSubtitleAndUsesUpdatedTag() {
        val status = mutableStateOf(HomeConnectionStatusModel("Disconnected", null))
        rule.setContent { OzeroTheme { HomeConnectionStatus(status.value, compact = true) } }
        rule.onNodeWithText("Disconnected").assertIsDisplayed()
        rule.runOnIdle {
            status.value = HomeConnectionStatusModel(
                title = "Connected", subtitle = "WARP", animationKey = "connected",
                hideOutgoingSemantics = true, subtitleTestTag = "engine-subtitle",
            )
        }
        rule.onNodeWithText("Connected").assertIsDisplayed()
        rule.onNodeWithTag("engine-subtitle").assertIsDisplayed()
        rule.onNodeWithText("WARP").assertIsDisplayed()
        rule.onNodeWithText("Disconnected").assertDoesNotExist()
        rule.runOnIdle { status.value = HomeConnectionStatusModel("Disconnecting", null) }
        rule.onNodeWithText("Disconnecting").assertIsDisplayed()
        rule.onNodeWithTag("engine-subtitle").assertDoesNotExist()
        rule.onNodeWithText("WARP").assertDoesNotExist()
    }

    @Test
    fun outgoingStatusSemanticsRespectVisibilityFlagDuringTransition() {
        val status = mutableStateOf(HomeConnectionStatusModel("Disconnected", null))
        rule.mainClock.autoAdvance = false
        rule.setContent { OzeroTheme { HomeConnectionStatus(status.value, compact = false) } }
        rule.runOnIdle {
            status.value = HomeConnectionStatusModel("Connected", null)
            Snapshot.sendApplyNotifications()
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(64)
        rule.onNodeWithText("Disconnected").assertExists()
        rule.onNodeWithText("Connected").assertExists()

        rule.mainClock.advanceTimeBy(200)
        rule.onNodeWithText("Disconnected").assertDoesNotExist()
        rule.runOnIdle {
            status.value = HomeConnectionStatusModel("Disconnecting", null, hideOutgoingSemantics = true)
            Snapshot.sendApplyNotifications()
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(64)
        rule.onNodeWithText("Connected", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Connected").assertDoesNotExist()
        rule.onNodeWithText("Disconnecting").assertExists()
    }
}
