package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class BackupProductionScreenshotTest {
    @Test
    fun defaultUiModeAt360Dp() = runComposeUiTest {
        var backs = 0
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Box(Modifier.size(360.dp, 640.dp).testTag("backup-production-viewport")) {
                    DesktopBackupScreen(
                        message = null, busy = false, onExport = {}, onImport = {}, onBack = { backs++ },
                    )
                }
            }
        }
        val viewport = onNodeWithTag("backup-production-viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        assertEquals(640.dp, size.bottom - size.top)
        onNodeWithText("Экспорт / Импорт").assertIsDisplayed()
        onNodeWithText("Экспортировать настройки").assertIsDisplayed()
        onNodeWithText("Импортировать настройки").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "backup-360x640.png")
        onNodeWithContentDescription("Назад").performClick()
        runOnIdle { assertEquals(1, backs) }
    }
}
