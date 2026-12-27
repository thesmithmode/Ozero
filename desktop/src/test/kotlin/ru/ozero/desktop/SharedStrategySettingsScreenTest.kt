package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.strategy.SharedStrategySettingsSheet
import ru.ozero.app.ui.strategy.StrategySettingsLabels
import ru.ozero.app.ui.strategy.StrategyTestSettings

@OptIn(ExperimentalTestApi::class)
class SharedStrategySettingsScreenTest {
    @Test
    fun `settings validate and save without partial updates`() = runComposeUiTest {
        var current by mutableStateOf(StrategyTestSettings(evolutionMode = false))
        var writes = 0
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(560.dp, 800.dp)) {
                    SharedStrategySettingsSheet(current, {
                        current = it
                        writes++
                    }, true, labels)
                }
            }
        }
        onNodeWithTag("settings_requests_per_domain").performTextReplacement("12")
        onNodeWithTag("settings_delay").performScrollTo().performTextReplacement("")
        onNodeWithTag("settings_save_btn").performScrollTo().performClick()
        runOnIdle { assertEquals(0, writes) }
        onNodeWithTag("settings_delay").performScrollTo().performTextReplacement("340")
        onNodeWithTag("settings_save_btn").performScrollTo().performClick()
        runOnIdle {
            assertEquals(1, writes)
            assertEquals(12, current.requestsPerDomain)
            assertEquals(340L, current.delayBetweenMs)
            current = current.copy(evolutionMode = true)
        }
        onNodeWithTag("settings_use_custom_toggle").assertDoesNotExist()
    }

    private val labels = StrategySettingsLabels(
        title = "Settings", empty = "Required", requestsPerDomain = "Requests",
        concurrentLimit = "Concurrent", timeout = "Timeout", delay = "Delay",
        useCustom = "Custom", customStrategies = "Commands", save = "Save",
    )
}
