package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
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
class OperaScrollRecompositionTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun externalScrollPositionSurvivesSaveErrorAndServerUsesLatestHandler() {
        val error = mutableStateOf<String?>(null)
        val handlerVersion = mutableIntStateOf(0)
        val scroll = ScrollState(0)
        val events = mutableListOf<String>()
        val labels = OperaLabels(
            "Summary", "Auto mode", "Region", "Selection", "Automatic", "Servers",
            "Loading", "Failure", "Retry", "Empty", listOf("EU" to "Europe"),
            listOf("FIRST" to "First"), "Selected server",
        )
        rule.setContent {
            val version = handlerVersion.intValue
            OzeroTheme {
                OperaSettingsScreen(
                    backLabel = "Back", onBack = {}, labels = labels, autoEnabled = false,
                    region = "EU", selection = "FIRST", serverAddress = null,
                    loading = false, failed = false,
                    servers = listOf(OperaServerItem("EU", "server.example", "192.0.2.1", "server-id")),
                    onAuto = {}, onRegion = {}, onSelection = {},
                    onAddress = { events += "$version:$it" }, onRetry = {},
                    modifier = Modifier.height(240.dp), saveError = error.value, scrollState = scroll,
                )
            }
        }
        rule.onNodeWithText("server.example").performScrollTo()
        var position = 0
        rule.runOnIdle {
            position = scroll.value
            assertTrue(position > 0)
            error.value = "Save error"
            handlerVersion.intValue = 1
        }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(position, scroll.value) }
        rule.onNodeWithText("Save error").assertExists()
        rule.onNodeWithText("server.example").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf("1:server-id"), events) }
    }
}
