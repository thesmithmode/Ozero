package ru.ozero.app.ui.backup

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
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
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedBackupScreenStateTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun backupActionsRespectImportOnlyBusyAndDisabledStates() {
        val mode = mutableIntStateOf(0)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                BackupScreenContent(
                    warning = if (mode.intValue == 0) "Warning" else null,
                    exportLabel = "Export",
                    importLabel = "Import",
                    busy = mode.intValue == 2,
                    enabled = mode.intValue != 3,
                    importOnly = mode.intValue == 1,
                    onExport = { events += "export" },
                    onImport = { events += "import" },
                    scrollActions = mode.intValue == 1,
                    status = { Text("Status") },
                    extraActions = { Text("Extra") },
                )
            }
        }
        rule.onNodeWithText("Warning").assertIsDisplayed()
        rule.onNodeWithText("Status").assertIsDisplayed()
        rule.onNodeWithText("Export").performClick()
        rule.onNodeWithText("Import").performClick()
        rule.runOnIdle { mode.intValue = 1 }
        rule.onNodeWithText("Export").assertDoesNotExist()
        rule.onNodeWithText("Import").performClick()
        rule.onNodeWithText("Extra").assertIsDisplayed()
        rule.runOnIdle { mode.intValue = 2 }
        rule.onNodeWithText("Import").assertDoesNotExist()
        rule.onNodeWithText("Extra").assertDoesNotExist()
        rule.runOnIdle { mode.intValue = 3 }
        rule.onNodeWithText("Import").assertIsNotEnabled()
        rule.onNodeWithText("Export").assertIsNotEnabled()
        assertEquals(listOf("export", "import", "import"), events)
    }
}
