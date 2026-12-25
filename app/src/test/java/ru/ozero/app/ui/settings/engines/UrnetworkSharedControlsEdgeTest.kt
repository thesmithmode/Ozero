package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodes
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkSharedControlsEdgeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun locationAvailabilityAndPrivacyIndicatorsFollowActualSelection() {
        val selected = mutableStateOf(false)
        val enabled = mutableStateOf(false)
        var choices = 0
        rule.setContent {
            OzeroTheme {
                Column {
                    UrnetworkLocationRow(
                        name = "Berlin", flag = "🇩🇪", providerCount = 7,
                        selected = selected.value, enabled = enabled.value,
                        isStable = false, isStrongPrivacy = true,
                        onClick = {
                            selected.value = true
                            choices++
                        },
                        modifier = Modifier.testTag("location"),
                    )
                    UrnetworkLocationRow(
                        name = "Best available", flag = "", providerCount = 0,
                        selected = !selected.value, onClick = { selected.value = false },
                        modifier = Modifier.testTag("automatic"),
                    )
                }
            }
        }
        rule.onNodeWithTag("location").assertIsNotEnabled()
        rule.onNodeWithTag("automatic").assertIsSelected()
        rule.onNodeWithText("🇩🇪").assertExists()
        rule.onNodeWithText("7").assertExists()
        rule.onNodeWithText("☁️").assertExists()
        rule.onNodeWithText("🕶️").assertExists()
        rule.runOnIdle { enabled.value = true }
        rule.onNodeWithTag("location").performClick().assertIsSelected()
        rule.runOnIdle { assertEquals(1, choices) }
        rule.onNodeWithTag("automatic").performClick().assertIsSelected()
    }

    @Test
    fun modeAndPrivacyControlsRespectDisabledAndSelectableStates() {
        val mode = mutableStateOf("auto")
        val fixed = mutableStateOf(false)
        val direct = mutableStateOf(false)
        val enabled = mutableStateOf(false)
        rule.setContent {
            OzeroTheme {
                UrnetworkModeSection(
                    selected = mode.value,
                    fixedIp = fixed.value,
                    allowDirect = direct.value,
                    labels = UrnetworkModeLabels(
                        "Mode", listOf("auto" to "Auto", "quality" to "Quality", "speed" to "Speed"),
                        "Choose mode", "Fixed IP", "Anonymous",
                    ),
                    onSelect = { mode.value = it },
                    onToggleFixedIp = { fixed.value = it },
                    onToggleAllowDirect = { direct.value = it },
                    enabled = enabled.value,
                )
            }
        }
        rule.onNodeWithText("Quality").assertIsNotEnabled()
        rule.onAllNodes(isToggleable()).onFirst().assertIsNotEnabled()
        rule.runOnIdle { enabled.value = true }
        rule.onNodeWithText("Quality").performClick().assertIsSelected()
        rule.onAllNodes(isToggleable()).onFirst().assertIsOff().performClick().assertIsOn()
        rule.runOnIdle {
            assertEquals("quality", mode.value)
            assertEquals(true, fixed.value)
        }
    }

    @Test
    fun balanceLegendAndRowsRemainPresentAtZeroAndWithPendingTraffic() {
        val used = mutableStateOf(0L)
        val pending = mutableStateOf(0L)
        val available = mutableStateOf(0L)
        rule.setContent {
            OzeroTheme {
                UrnetworkBalanceFrame("Balance") {
                    UrnetworkTrafficProgressBar(
                        used.value, pending.value, available.value, used.value + pending.value + available.value,
                        "Used", "Pending", "Available",
                    )
                    UrnetworkBalanceRow("Available", "${available.value} B", highlight = true)
                    UrnetworkBalanceRow("Used", "${used.value} B")
                }
            }
        }
        rule.onAllNodesWithText("0 B").assertCountEquals(2)
        rule.onAllNodesWithText("Available").assertCountEquals(2)
        rule.runOnIdle {
            used.value = 10
            pending.value = 5
            available.value = 15
        }
        rule.onNodeWithText("15 B").assertExists()
        rule.onNodeWithText("10 B").assertExists()
        rule.onNodeWithText("Pending").assertExists()
    }
}
