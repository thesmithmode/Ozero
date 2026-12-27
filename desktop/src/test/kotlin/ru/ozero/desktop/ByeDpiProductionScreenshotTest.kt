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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class ByeDpiProductionScreenshotTest {
    @Test
    fun defaultUiModeAt360Dp() = runComposeUiTest {
        var backs = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("byedpi-production-viewport")) {
                    ByeDpiDesktopSettingsScreen(
                        availability = ByeDpiScreenAvailability(true, ""), state = DesktopVpnController.State.STOPPED,
                        failure = null, operationPending = false, settings = DesktopByeDpiSettings(useUiMode = true),
                        settingsError = null, settingsEditable = true, onSaveSettings = {},
                        onConnect = {}, onDisconnect = {}, onBack = { backs++ }, onOpenStrategy = {},
                    )
                }
            }
        }
        val viewport = onNodeWithTag("byedpi-production-viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        onNodeWithText("ByeDPI").assertIsDisplayed()
        onNodeWithTag("byedpi_mode_ui_segment").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "byedpi-production-360.png")
        onNodeWithTag("byedpi_back").performClick()
        runOnIdle { assertEquals(1, backs) }
    }
}
