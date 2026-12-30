package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.settings.ByeDpiUiSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineSharedSettingsBranchTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun gfVpnSwitchesBetweenMainAdvancedListAndSeparateAdvancedPage() {
        val mode = mutableIntStateOf(0)
        rule.setContent {
            OzeroTheme {
                val listState = rememberLazyListState()
                GfVpnSettingsContent(
                    advanced = mode.intValue != 0,
                    modifier = Modifier.testTag("gf-list"),
                    listState = if (mode.intValue == 0) null else listState,
                    header = { item { Text("Header") } },
                    main = { item { Text("Main settings") } },
                    advancedContent = { item { Text("Advanced settings") } },
                    advancedPage = if (mode.intValue == 2) ({ Text("Separate page") }) else null,
                )
            }
        }
        rule.onNodeWithText("Header").assertIsDisplayed()
        rule.onNodeWithText("Main settings").assertIsDisplayed()
        rule.onNodeWithText("Advanced settings").assertDoesNotExist()
        rule.runOnIdle { mode.intValue = 1 }
        rule.onNodeWithText("Header").assertIsDisplayed()
        rule.onNodeWithText("Advanced settings").assertIsDisplayed()
        rule.onNodeWithText("Main settings").assertDoesNotExist()
        rule.runOnIdle { mode.intValue = 2 }
        rule.onNodeWithText("Separate page").assertIsDisplayed()
        rule.onNodeWithTag("gf-list").assertDoesNotExist()
        rule.onNodeWithText("Header").assertDoesNotExist()
    }

    @Test
    fun byeDpiLoadingErrorAndDnsSelectionPreserveActions() {
        val loading = mutableStateOf(true)
        val dnsText = mutableStateOf("")
        val enabled = mutableStateOf(false)
        val events = mutableListOf<String>()
        val labels = ByeDpiScreenLabels(
            "Mode", "Simple", "Command", "Simple hint", "Command hint", "Arguments",
            "Save", "Reset", "Strategy", "Strategy summary",
        )
        rule.setContent {
            OzeroTheme {
                SharedByeDpiSettingsScreen(
                    labels = labels,
                    uiLabels = emptyMap(),
                    useUiMode = false,
                    uiSettings = ByeDpiUiSettings(),
                    args = "--test",
                    enabled = enabled.value,
                    saveEnabled = enabled.value,
                    resetEnabled = enabled.value,
                    onModeChange = {}, onUiChange = {}, onArgsChange = {},
                    onSave = { events += "save" }, onReset = { events += "reset" },
                    onBack = null, onStrategy = { events += "strategy" },
                    commandStatus = "Status",
                    dns = ByeDpiDnsState(
                        dnsText.value, "DNS", "DNS description", "Automatic", "DNS servers",
                        onPreset = { dnsText.value = it.joinToString(", ") }, onChange = { dnsText.value = it },
                    ),
                    error = "Save failed", loading = loading.value,
                )
            }
        }
        rule.onNodeWithText("Command hint").assertDoesNotExist()
        rule.runOnIdle { loading.value = false }
        rule.onNodeWithText("Command hint").assertIsDisplayed()
        rule.onNodeWithText("Save failed").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("byedpi_save_btn").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("byedpi_dns_preset_auto").performScrollTo().assertIsSelected().assertIsNotEnabled()
        rule.runOnIdle { enabled.value = true }
        rule.onNodeWithText("Google").performScrollTo().performClick()
        rule.onNodeWithText("Google").assertIsSelected()
        rule.onNodeWithTag("byedpi_dns_preset_auto").assertExists().performClick()
        rule.onNodeWithTag("byedpi_dns_preset_auto").assertIsSelected()
        rule.onNodeWithTag("byedpi_save_btn").performScrollTo().performClick()
        rule.onNodeWithTag("byedpi_reset_btn").performClick()
        rule.onNodeWithTag("byedpi_open_strategy_test_btn").performScrollTo().performClick()
        assertEquals(listOf("save", "reset", "strategy"), events)
    }
}
