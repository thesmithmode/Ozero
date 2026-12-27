package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.desktop.settings.DesktopAutoModeSettingsScreen

@OptIn(ExperimentalTestApi::class)
class AutoModeProductionScreenshotTest {
    @Test
    fun manualModeWithSeparateTransportsAt360Dp() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("auto-mode-viewport")) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf("WARP", "FPTN", "MASQUE", "SINGBOX"),
                        manualEngineId = "FPTN",
                        onMove = { _, _ -> },
                    )
                }
            }
        }
        val viewport = onNodeWithTag("auto-mode-viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        onNodeWithText("Auto-режим").assertIsDisplayed()
        onNodeWithTag(SettingsTestTags.AUTO_MODE_INACTIVE_WARNING).assertIsDisplayed()
        onNodeWithText("1. WARP").assertIsDisplayed()
        onNodeWithText("3. WARP (MASQUE)").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "auto-mode-production-360.png")
    }
}
