package ru.ozero.app.ui.components

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.MainScreenTestTags
import ru.ozero.app.ui.theme.OzeroTheme
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedControlsOptionsComposeTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun customDiscSurfacePreservesStateAndEnabledSemantics() {
        val state = mutableStateOf(PowerDiscState.Off)
        val neutral = mutableStateOf(true)
        val enabled = mutableStateOf(false)
        val animate = mutableStateOf(false)
        val clicks = mutableListOf<PowerDiscState>()
        val colors = PowerDiscColors(amber = Color.Yellow, violet = Color.Magenta)
        rule.setContent {
            OzeroTheme {
                SharedPowerDisc(
                    state = state.value,
                    onClick = { clicks += state.value },
                    contentDescription = state.value.name,
                    diameter = 120.dp,
                    modifier = Modifier.testTag("custom_disc"),
                    inset = 12.dp,
                    enabled = enabled.value,
                    animateIdle = animate.value,
                    neutral = neutral.value,
                    colors = colors,
                    buttonModifier = Modifier.testTag("custom_button"),
                ) { logo ->
                    Box(logo.testTag("custom_logo"))
                }
            }
        }

        rule.onNodeWithTag("custom_disc").assertIsDisplayed()
        rule.onNodeWithTag("custom_button")
            .assertContentDescriptionEquals("Off")
            .assertIsNotEnabled()
        PowerDiscState.values().forEach { next ->
            rule.runOnIdle {
                state.value = next
                neutral.value = false
                enabled.value = true
                animate.value = next == PowerDiscState.Off
            }
            rule.onNodeWithTag("custom_button")
                .assertContentDescriptionEquals(next.name)
                .assertIsEnabled()
                .performClick()
        }
        rule.runOnIdle { assertEquals(PowerDiscState.values().toList(), clicks) }
    }

    @Test
    fun discAnimationOptionsRetainClickableStates() {
        val mode = mutableStateOf(0)
        val clicked = mutableListOf<Int>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            OzeroTheme {
                when (mode.value) {
                    0 -> SharedPowerDisc(
                        state = PowerDiscState.Connecting,
                        onClick = { clicked += 0 },
                        contentDescription = "Connecting",
                        diameter = 204.dp,
                        animateIdle = false,
                        animateHalo = false,
                    ) { Box(it) }
                    1 -> SharedPowerDisc(
                        state = PowerDiscState.Switching,
                        onClick = { clicked += 1 },
                        contentDescription = "Switching",
                        diameter = 204.dp,
                        modifier = Modifier,
                        inset = 22.dp,
                        enabled = true,
                        animateIdle = false,
                        neutral = false,
                        colors = PowerDiscColors(),
                        buttonModifier = Modifier.testTag(POWER_DISC_TEST_TAG),
                        animateHalo = true,
                    ) { Box(it) }
                    else -> SharedPowerDisc(
                        state = PowerDiscState.Connected,
                        onClick = { clicked += 2 },
                        contentDescription = "Neutral",
                        diameter = 204.dp,
                        animateIdle = false,
                        neutral = true,
                        animateHalo = false,
                    ) { Box(it) }
                }
            }
        }
        listOf("Connecting", "Switching", "Neutral").forEachIndexed { index, label ->
            rule.runOnIdle { mode.value = index }
            rule.mainClock.advanceTimeBy(100)
            rule.onNodeWithTag(POWER_DISC_TEST_TAG).assertContentDescriptionEquals(label).performClick()
        }
        assertEquals(listOf(0, 1, 2), clicked)
    }

    @Test
    fun backgroundRetainsContentWhenAnimationAndPaletteChange() {
        val state = mutableStateOf(OzeroBackgroundState.Off)
        val animate = mutableStateOf(false)
        val colors = LakeColors(LakeOffA = Color.Blue, LakeConnectedA = Color.Green)
        rule.setContent {
            OzeroBackground(
                state = state.value,
                modifier = Modifier.testTag("custom_background"),
                animate = animate.value,
                colors = colors,
            ) {
                Text(state.value.name)
            }
        }

        OzeroBackgroundState.values().forEach { next ->
            rule.runOnIdle {
                state.value = next
                animate.value = next == OzeroBackgroundState.Connecting
            }
            rule.onNodeWithTag("custom_background").assertIsDisplayed()
            rule.onNodeWithText(next.name).assertIsDisplayed()
        }
    }

    @Test
    fun chartAndPeriodControlsAdaptToHistoryAndFontScale() {
        val history = mutableStateOf(emptyList<Pair<Float, Float>>())
        val compact = mutableStateOf(false)
        val largeText = mutableStateOf(false)
        val period = mutableStateOf(60)
        rule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, if (largeText.value) 1.4f else 1f),
            ) {
                OzeroTheme {
                    TrafficCard(
                        rxSpeed = "1 KB/s",
                        txSpeed = "2 KB/s",
                        uptime = "00:01",
                        rxTotal = "3 KB",
                        txTotal = "4 KB",
                        history = history.value,
                        seconds = period.value,
                        formatSpeed = { "${it.toInt()} B/s" },
                        compact = compact.value,
                        modifier = Modifier.testTag("custom_traffic"),
                        chartTag = "custom_chart",
                    ) { modifier ->
                        TrafficPeriods(
                            options = listOf(60, 300),
                            selected = period.value,
                            label = { "$it s" },
                            onSelect = { period.value = it },
                            modifier = modifier,
                            scroll = { it },
                        )
                    }
                }
            }
        }

        rule.onNodeWithTag("custom_traffic").assertIsDisplayed()
        rule.onNodeWithTag("custom_chart").assertIsDisplayed()
        rule.onNodeWithTag(MainScreenTestTags.TRAFFIC_CHART_PLOT).assertIsDisplayed()
        rule.onNodeWithText("60 s").assertIsSelected()
        rule.runOnIdle {
            history.value = listOf(0f to 0f)
            compact.value = true
        }
        rule.onNodeWithText("300 s").performClick().assertIsSelected()
        rule.runOnIdle {
            history.value = listOf(1f to 4f, 3f to 2f, 5f to 1f)
            compact.value = false
            largeText.value = true
        }
        rule.onNodeWithTag(MainScreenTestTags.TRAFFIC_CHART_Y_AXIS).assertIsDisplayed()
        rule.onNodeWithTag(MainScreenTestTags.TRAFFIC_CHART_X_AXIS).assertIsDisplayed()
        rule.onNodeWithText("300 s").assertIsSelected()
        rule.onNodeWithText("60 s").performClick().assertIsSelected()
    }

    @Test
    fun unavailableTrafficKeepsPeriodsWithoutShowingCounters() {
        val unavailable = mutableStateOf<String?>("Counters unavailable")
        val compact = mutableStateOf(true)
        rule.setContent {
            OzeroTheme {
                TrafficCard(
                    rxSpeed = "1 KB/s",
                    txSpeed = "2 KB/s",
                    uptime = "00:01",
                    rxTotal = "3 KB",
                    txTotal = "4 KB",
                    history = listOf(1f to 2f, 3f to 4f),
                    seconds = 60,
                    formatSpeed = { "${it.toInt()} B/s" },
                    compact = compact.value,
                    unavailableText = unavailable.value,
                ) { modifier ->
                    Text("Period", modifier)
                }
            }
        }
        rule.onNodeWithText("Counters unavailable").assertIsDisplayed()
        rule.onNodeWithText("Period").assertIsDisplayed()
        rule.onNodeWithText("↓ 1 KB/s  ↑ 2 KB/s").assertDoesNotExist()
        rule.onNodeWithText("↓ 3 KB").assertDoesNotExist()
        rule.runOnIdle {
            compact.value = false
        }
        rule.onNodeWithText("Counters unavailable").assertIsDisplayed()
        rule.onNodeWithText("Period").assertIsDisplayed()
        rule.runOnIdle { unavailable.value = null }
        rule.onNodeWithText("↓ 1 KB/s  ↑ 2 KB/s").assertIsDisplayed()
        rule.onNodeWithText("↓ 3 KB").assertIsDisplayed()
    }
}
