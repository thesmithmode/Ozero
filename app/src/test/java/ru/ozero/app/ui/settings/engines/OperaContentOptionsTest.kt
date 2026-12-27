package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaContentOptionsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun screenRoutesBackAndAutoSwitchChanges() {
        val automatic = mutableStateOf(false)
        val events = mutableListOf<String>()
        val labels = OperaLabels(
            "Summary", "Auto mode", "Region", "Selection", "Automatic", "Servers",
            "Loading", "Failure", "Retry", "Empty", listOf("EU" to "Europe"),
            listOf("FIRST" to "First"), null,
        )
        rule.setContent {
            OzeroTheme {
                OperaSettingsScreen(
                    backLabel = "Back",
                    onBack = { events += "back" },
                    labels = labels,
                    autoEnabled = automatic.value,
                    region = "EU",
                    selection = "FIRST",
                    serverAddress = null,
                    loading = false,
                    failed = false,
                    servers = emptyList(),
                    onAuto = {
                        automatic.value = it
                        events += "auto:$it"
                    },
                    onRegion = {},
                    onSelection = {},
                    onAddress = {},
                    onRetry = {},
                )
            }
        }
        rule.onNodeWithText("Opera Proxy").assertIsDisplayed()
        rule.onNode(isToggleable()).assertIsOff().performClick()
        rule.onNode(isToggleable()).assertIsOn().performClick()
        rule.onNode(isToggleable()).assertIsOff()
        rule.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf("auto:true", "auto:false", "back"), events)
    }

    @Test
    fun defaultAndExplicitOptionsKeepLoadingFailureAndSelectionDistinct() {
        val mode = mutableIntStateOf(0)
        var retries = 0
        val labels = OperaLabels(
            summary = "Summary",
            auto = "Auto mode",
            region = "Region",
            selection = "Selection",
            automatic = "Automatic",
            servers = "Servers",
            checking = "Loading",
            failed = "Failure",
            retry = "Retry",
            empty = "Empty",
            regions = listOf("EU" to "Europe"),
            strategies = listOf("FIRST" to "First"),
            selectedServer = null,
        )
        rule.setContent {
            OzeroTheme {
                if (mode.intValue == 0) {
                    OperaSettingsContent(
                        labels, false, "EU", "FIRST", null, false, false, emptyList(),
                        {}, {}, {}, {}, { retries++ },
                    )
                } else {
                    OperaSettingsContent(
                        labels = labels,
                        autoEnabled = false,
                        region = "EU",
                        selection = "FIRST",
                        serverAddress = if (mode.intValue == 3) "selected" else null,
                        loading = mode.intValue == 1,
                        failed = mode.intValue == 2,
                        servers = emptyList(),
                        onAuto = {},
                        onRegion = {},
                        onSelection = {},
                        onAddress = {},
                        onRetry = { retries++ },
                        modifier = Modifier.testTag("opera-options"),
                        saveError = if (mode.intValue == 2) "Save failure" else null,
                        scrollState = rememberScrollState(),
                    )
                }
            }
        }
        rule.onNodeWithText("Empty").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { mode.intValue = 1 }
        rule.onNodeWithTag("opera-options").assertIsDisplayed()
        rule.onNodeWithText("Loading").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.runOnIdle { mode.intValue = 2 }
        rule.onNodeWithText("Save failure").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Retry").performScrollTo().performClick()
        rule.runOnIdle { mode.intValue = 3 }
        rule.onNodeWithText("Empty").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("First").assertDoesNotExist()
        assertEquals(1, retries)
    }

    @Test
    fun manualServerSelectionCanReturnToAutomaticAndChooseAStrategy() {
        val selected = androidx.compose.runtime.mutableStateOf<String?>(null)
        val events = mutableListOf<String>()
        val labels = OperaLabels(
            summary = "Summary",
            auto = "Auto mode",
            region = "Region",
            selection = "Selection",
            automatic = "Automatic",
            servers = "Servers",
            checking = "Loading",
            failed = "Failure",
            retry = "Retry",
            empty = "Empty",
            regions = listOf("EU" to "Europe", "US" to "America"),
            strategies = listOf("FIRST" to "First", "FAST" to "Fast"),
            selectedServer = "Selected server",
        )
        rule.setContent {
            OzeroTheme {
                OperaSettingsContent(
                    labels = labels,
                    autoEnabled = false,
                    region = "EU",
                    selection = "FIRST",
                    serverAddress = selected.value,
                    loading = false,
                    failed = false,
                    servers = listOf(
                        OperaServerItem("US", "", "192.0.2.1", "server", "42 ms"),
                    ),
                    onAuto = {},
                    onRegion = { events += "region:$it" },
                    onSelection = { events += "strategy:$it" },
                    onAddress = {
                        selected.value = it
                        events += "server:$it"
                    },
                    onRetry = {},
                )
            }
        }
        rule.onNodeWithText("America").performClick()
        rule.onNodeWithText("Fast").performClick()
        rule.onNodeWithText("42 ms").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithText("US (1)").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Selected server").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Fast").assertDoesNotExist()
        rule.onNodeWithText("Automatic").performScrollTo().performClick()
        rule.onNodeWithText("Fast").performScrollTo().assertIsDisplayed()
        assertEquals(listOf("region:US", "strategy:FAST", "server:server", "server:null"), events)
    }
}
