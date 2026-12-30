package ru.ozero.app.ui

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.components.HomeConnectionStatus
import ru.ozero.app.ui.components.HomeConnectionStatusModel
import ru.ozero.app.ui.components.HomeTrafficCard
import ru.ozero.app.ui.components.HomeTrafficModel
import ru.ozero.app.ui.components.TrafficTimeframe
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeSharedBehaviorComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun allTrafficPeriodsRemainSelectableAfterValuesChange() {
        val speed = mutableStateOf(12.0)
        rule.setContent {
            OzeroTheme {
                HomeTrafficCard(
                    model = HomeTrafficModel(
                        samples = emptyList(), sessionStartMs = 0L,
                        rxBps = speed.value, txBps = 34.0, rxBytes = 56L, txBytes = 78L,
                        totalsAvailable = true, speedAvailable = true,
                        labels = TrafficTimeframe.entries.associateWith { it.name },
                        formatSpeed = { "speed-$it" }, formatTotal = { "total-$it" },
                        formatUptime = { "uptime-$it" },
                        cardTag = "custom-card", chartTag = "custom-chart", periodsTag = "custom-periods",
                    ),
                    compact = true,
                )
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
