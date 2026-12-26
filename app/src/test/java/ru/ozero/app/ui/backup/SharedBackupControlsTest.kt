package ru.ozero.app.ui.backup

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedBackupControlsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun rowSelectionUpdatesConfirmationAndDoesNotDoubleToggle() {
        var checked by mutableStateOf(false)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                BackupCategoryPicker(
                    title = "Restore",
                    options = listOf(
                        BackupCategoryOption("general", "General", checked, true, rowTag = "general-row"),
                        BackupCategoryOption("dns", "DNS", false, false, rowTag = "dns-row"),
                    ),
                    confirmLabel = "Apply",
                    cancelLabel = "Cancel",
                    confirmEnabled = checked,
                    onToggle = { id, value ->
                        events += "$id=$value"
                        checked = value
                    },
                    onConfirm = { events += "apply" },
                    onDismiss = { events += "cancel" },
                    after = { Text(if (checked) "One section selected" else "Choose sections") },
                )
            }
        }
        rule.onNodeWithTag("dns-row").assertIsNotEnabled()
        rule.onNodeWithText("Apply").assertIsNotEnabled()
        rule.onNodeWithText("Choose sections").assertIsDisplayed()
        rule.onNodeWithTag("general-row").assertIsOff().performClick().assertIsOn()
        rule.onNodeWithText("One section selected").assertIsDisplayed()
        rule.onNodeWithText("Apply").performClick()
        rule.onNodeWithTag("general-row").performClick().assertIsOff()
        rule.onNodeWithText("Apply").assertIsNotEnabled()
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("general=true", "apply", "general=false", "cancel"), events)
    }

    @Test
    fun scrollableRestoreKeepsStatusVisibleAndReplacesActionsWhileBusy() {
        var busy by mutableStateOf(false)
        var imports = 0
        rule.setContent {
            OzeroTheme {
                BackupScreenContent(
                    warning = "Existing settings will change",
                    exportLabel = "Export",
                    importLabel = "Import",
                    busy = busy,
                    enabled = true,
                    importOnly = true,
                    onExport = { error("An import-only host must hide export") },
                    onImport = {
                        imports++
                        busy = true
                    },
                    scrollActions = true,
                    progressModifier = Modifier.testTag("restoring"),
                    status = { Text(if (busy) "In progress" else "Ready") },
                    extraActions = { Text("Choose file") },
                )
            }
        }
        rule.onNodeWithText("Ready").assertIsDisplayed()
        rule.onNodeWithText("Export").assertDoesNotExist()
        rule.onNodeWithText("Choose file").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Import").performScrollTo().performClick()
        rule.onNodeWithText("In progress").assertIsDisplayed()
        rule.onNodeWithTag("restoring").assertIsDisplayed()
        rule.onNodeWithText("Choose file").assertDoesNotExist()
        rule.onNodeWithText("Import").assertDoesNotExist()
        rule.runOnIdle { busy = false }
        rule.onNodeWithTag("restoring").assertDoesNotExist()
        rule.onNodeWithText("Import").assertIsDisplayed()
        assertEquals(1, imports)
    }

    @Test
    fun embeddedActionsHonorTheHostLockAndExposeBothOperationsAfterUnlock() {
        var enabled by mutableStateOf(false)
        val actions = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                BackupActionsContent(
                    warning = null,
                    exportLabel = "Save copy",
                    importLabel = "Load copy",
                    busy = false,
                    enabled = enabled,
                    importOnly = false,
                    onExport = { actions += "save" },
                    onImport = { actions += "load" },
                )
            }
        }
        rule.onNodeWithText("Save copy").assertIsNotEnabled()
        rule.onNodeWithText("Load copy").assertIsNotEnabled()
        rule.runOnIdle { enabled = true }
        rule.onNodeWithText("Save copy").performClick()
        rule.onNodeWithText("Load copy").performClick()
        assertEquals(listOf("save", "load"), actions)
    }
}
