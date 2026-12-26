package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.MainScreenTestTags
import ru.ozero.app.ui.stats.StatsChartData
import ru.ozero.app.ui.stats.StatsTrafficChart
import ru.ozero.app.ui.stats.TrafficStatsList
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedTrafficControlsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun chartRetainsItsTimeAxisWhileWaitingForSamplesAndClearsStaleTotalsOnFailure() {
        var available by mutableStateOf(false)
        var unavailable by mutableStateOf<String?>(null)
        var compact by mutableStateOf(true)
        var history by mutableStateOf(emptyList<Pair<Float, Float>>())
        rule.setContent {
            OzeroTheme {
                TrafficCard(
                    rxSpeed = "2 KB/s",
                    txSpeed = "4 KB/s",
                    uptime = "00:30",
                    rxTotal = "10 KB",
                    txTotal = "20 KB",
                    history = history,
                    seconds = 60,
                    formatSpeed = { "axis ${it.toInt()}" },
                    compact = compact,
                    chartTag = "live-chart",
                    unavailableText = unavailable,
                    chartDataAvailable = available,
                    periods = { Text("Period", it) },
                )
            }
        }
        rule.onNodeWithTag("live-chart").assertIsDisplayed()
        rule.onAllNodesWithText("—").assertCountEquals(3)
        rule.onNodeWithText("-1m").assertIsDisplayed()
        rule.onNodeWithText("now").assertIsDisplayed()
        rule.onNodeWithText("↓ 10 KB").assertIsDisplayed()
        rule.runOnIdle {
            available = true
            history = listOf(512f to 1024f, 2048f to 4096f)
        }
        rule.onAllNodesWithText("—").assertCountEquals(0)
        rule.onNodeWithText("axis ${chartNiceMax(4096f).toInt()}").assertIsDisplayed()
        rule.onNodeWithText("0").assertIsDisplayed()
        rule.onNodeWithTag(MainScreenTestTags.TRAFFIC_CHART_PLOT).assertIsDisplayed()
        rule.runOnIdle { unavailable = "Counters unavailable" }
        rule.onNodeWithText("Counters unavailable").assertIsDisplayed()
        rule.onNodeWithText("↓ 10 KB").assertDoesNotExist()
        rule.onNodeWithText("0").assertDoesNotExist()
        rule.runOnIdle { compact = false }
        rule.onNodeWithText("↑ 20 KB").assertDoesNotExist()
        rule.onNodeWithText("Period").assertIsDisplayed()
        rule.runOnIdle {
            unavailable = null
            history = listOf(0f to 0f)
        }
        rule.onNodeWithText("axis 10240").assertIsDisplayed()
        rule.onNodeWithText("↑ 20 KB").assertIsDisplayed()
        rule.onNodeWithText("-15s").assertIsDisplayed()
    }

    @Test
    fun periodSelectionSurvivesScrollingOutOfTheStatisticsList() {
        var period by mutableStateOf("Day")
        rule.setContent {
            OzeroTheme {
                TrafficStatsList(modifier = Modifier.testTag("stats"), state = rememberLazyListState()) {
                    item {
                        TrafficPeriods(
                            options = listOf("Day", "Month"),
                            selected = period,
                            label = { it },
                            onSelect = { period = it },
                            scroll = { it },
                        )
                    }
                    items(100) { Text("Record $it") }
                }
            }
        }
        rule.onNodeWithText("Day").assertIsSelected()
        rule.onNodeWithText("Month").performClick().assertIsSelected()
        rule.onNodeWithTag("stats").performScrollToIndex(100)
        rule.onNodeWithText("Record 99").assertIsDisplayed()
        rule.onNodeWithTag("stats").performScrollToIndex(0)
        rule.onNodeWithText("Month").assertIsSelected()
    }

    @Test
    fun statisticsKeepThePlotAndScaleWhenHistoryIsReset() {
        var data by mutableStateOf(
            StatsChartData(
                bucketCount = 1,
                lines = mapOf("rx" to listOf(5L)),
                maximum = 5f,
                axisSteps = 1,
                axisLabels = listOf("5 KB", "0"),
                bucketLabels = emptyList(),
                colors = mapOf("rx" to Color.Blue),
                axisColor = Color.Gray,
            ),
        )
        rule.setContent { OzeroTheme { StatsTrafficChart(data) } }
        rule.onNodeWithTag("traffic_chart_plot").assertIsDisplayed()
        rule.onNodeWithTag("traffic_chart_x_axis").assertDoesNotExist()
        rule.onNodeWithText("5 KB").assertIsDisplayed()
        rule.runOnIdle {
            data = data.copy(
                bucketCount = 2,
                lines = mapOf("rx" to listOf(0L, 0L)),
                maximum = 0f,
                axisLabels = listOf("0"),
                bucketLabels = listOf("Yesterday", "Today"),
            )
        }
        rule.onNodeWithTag("traffic_chart_plot").assertIsDisplayed()
        rule.onNodeWithText("Yesterday").assertIsDisplayed()
        rule.onNodeWithText("5 KB").assertDoesNotExist()
        rule.onNodeWithText("0").assertIsDisplayed()
    }

    @Test
    fun disabledSwitchingDiscCannotInitiateAnotherConnection() {
        var state by mutableStateOf(PowerDiscState.Off)
        var starts = 0
        rule.setContent {
            OzeroTheme {
                OzeroBackground(
                    state = if (state == PowerDiscState.Off) {
                        OzeroBackgroundState.Off
                    } else {
                        OzeroBackgroundState.Connecting
                    },
                    colors = LakeColors(),
                    animate = false,
                ) {
                    SharedPowerDisc(
                        state = state,
                        onClick = {
                            starts++
                            state = PowerDiscState.Switching
                        },
                        contentDescription = state.name,
                        diameter = 180.dp,
                        enabled = state != PowerDiscState.Switching,
                        animateIdle = false,
                        animateHalo = false,
                        buttonModifier = Modifier.testTag("connect"),
                        logo = { Text("VPN", it) },
                    )
                }
            }
        }
        rule.onNodeWithContentDescription("Off").performClick()
        rule.onNodeWithContentDescription("Switching").assertIsNotEnabled()
        rule.onNodeWithTag("connect").assertIsNotEnabled()
        assertEquals(1, starts)
    }
}
