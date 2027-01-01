package ru.ozero.app.ui.settings

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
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
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsAvailabilityRecoveryComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun removingAllOptionsClosesOpenMenuAndRestoresStoredSelection() {
        val options = mutableStateOf(listOf("a" to "Alpha", "b" to "Beta"))
        val selected = mutableStateOf("a")
        val requests = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                SettingsDropdown("Mode", selected.value, options.value, true) {
                    requests += it
                    selected.value = it
                }
            }
        }
        rule.onNodeWithText("Alpha").performClick()
        rule.onNodeWithText("Beta").assertExists()
        rule.runOnIdle { options.value = emptyList() }
        rule.onNodeWithText("Beta").assertDoesNotExist()
        rule.onNodeWithText("Выбор недоступен").assertIsNotEnabled()
        rule.runOnIdle {
            assertEquals("a", selected.value)
            assertEquals(emptyList<String>(), requests)
            options.value = listOf("a" to "Alpha", "b" to "Beta")
        }
        rule.onNodeWithText("Alpha").assertIsEnabled()
        rule.onNodeWithText("Beta").assertDoesNotExist()
        rule.onNodeWithText("Alpha").performClick()
        rule.onNodeWithText("Beta").performClick()
        rule.runOnIdle {
            assertEquals("b", selected.value)
            assertEquals(listOf("b"), requests)
        }
    }

    @Test
    fun networkErrorAndTemporaryLockKeepConfirmedSwitchStateUntilRetry() {
        val checked = mutableStateOf(true)
        val enabled = mutableStateOf(false)
        val error = mutableStateOf<String?>("Save failed")
        val requests = mutableListOf<Boolean>()
        var navigation = 0
        rule.setContent {
            OzeroTheme {
                Column {
                    SettingsNetworkContent(
                        SettingsNetworkContentModel(
                            heading = "Network",
                            ipv6 = SettingsSwitchOption(
                                "IPv6", "Network protocol", checked.value,
                                { requests += it }, enabled = enabled.value, switchTag = "ipv6",
                            ),
                            error = error.value,
                            allowedApps = SettingsOverviewLink("Apps", "Allowed", { navigation++ }),
                        ),
                    )
                }
            }
        }
        rule.onNodeWithTag("ipv6").assertIsOn().assertIsNotEnabled()
        rule.onNodeWithText("Save failed").assertExists()
        rule.onNodeWithText("Apps").performClick()
        rule.runOnIdle {
            assertEquals(emptyList<Boolean>(), requests)
            assertEquals(1, navigation)
            enabled.value = true
        }
        rule.onNodeWithTag("ipv6").assertIsOn().assertIsEnabled().performClick()
        rule.onNodeWithTag("ipv6").assertIsOn()
        rule.runOnIdle {
            assertEquals(listOf(false), requests)
            checked.value = false
            error.value = null
        }
        rule.onNodeWithTag("ipv6").assertIsOff()
        rule.onNodeWithText("Save failed").assertDoesNotExist()
    }
}
