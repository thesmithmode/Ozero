package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState
import ru.ozero.desktop.saveComparisonScreenshot

@OptIn(ExperimentalTestApi::class)
class OperaProductionScreenshotTest {
    @Test
    fun emptyEuropeanServerListAt360Dp() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("opera-production-viewport")) {
                    DesktopOperaSettingsScreen(
                        region = "EU", selection = "FASTEST", serverAddress = null,
                        serverList = OperaDesktopServerListState(region = "EU"),
                        autoEnabled = false, saveError = null,
                        onAutoEnabledChange = {}, onCheckServers = {}, onSave = { _, _, _ -> true },
                    )
                }
            }
        }
        val viewport = onNodeWithTag("opera-production-viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        onNodeWithText("Opera Proxy").assertIsDisplayed()
        onNodeWithText("Самый быстрый").assertIsSelected()
        saveComparisonScreenshot(viewport, "opera-production-360.png")
    }
}
