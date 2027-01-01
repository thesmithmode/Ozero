package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h400dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaScreenScrollStateTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun explicitScrollStateAndOptionsSurviveStateChanges() {
        val loading = mutableStateOf(false)
        val scroll = ScrollState(0)
        val labels = OperaLabels(
            "Summary", "Auto mode", "Region", "Selection", "Automatic", "Servers",
            "Loading", "Failure", "Retry", "Empty", listOf("EU" to "Europe"),
            listOf("FIRST" to "First"), null,
        )
        rule.setContent {
            OzeroTheme {
                OperaSettingsScreen(
                    backLabel = "Back",
                    onBack = {},
                    labels = labels,
                    autoEnabled = false,
                    region = "EU",
                    selection = "FIRST",
                    serverAddress = null,
                    loading = loading.value,
                    failed = false,
                    servers = emptyList(),
                    onAuto = {},
                    onRegion = {},
                    onSelection = {},
                    onAddress = {},
                    onRetry = {},
                    modifier = Modifier.testTag("opera-content"),
                    saveError = "Save error",
                    scrollState = scroll,
                )
            }
        }
        rule.onNodeWithTag("opera-content").assertExists()
        rule.onNodeWithText("Empty").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { assertTrue(scroll.value > 0) }
        rule.runOnIdle { loading.value = true }
        rule.onNodeWithText("Loading").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Save error").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Empty").assertDoesNotExist()
    }
}
