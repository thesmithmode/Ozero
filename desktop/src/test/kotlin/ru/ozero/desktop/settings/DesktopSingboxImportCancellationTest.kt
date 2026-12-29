package ru.ozero.desktop.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopSingboxImportCancellationTest {
    @Test
    fun `cancelled file picker does not open profile dialog`() = runComposeUiTest {
        var calls = 0
        var cancelled = true
        var error by mutableStateOf<String?>(null)
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                SingboxProfileSettingsScreen(
                    importInputs = SingboxImportInputs(null, null, null, error, null),
                    connectionSnapshot = SingboxDesktopConnection.Snapshot(
                        DesktopVpnController.State.STOPPED, false, false, null,
                    ),
                    onImport = {
                        calls++
                        if (!cancelled) error = "Unable to read profile"
                        !cancelled
                    },
                    onSaveSelection = {},
                )
            }
        }
        onNodeWithTag("singbox_add_button").performClick()
        onNodeWithText("Import from file").performClick()
        assertEquals(1, calls)
        onNodeWithText("The previously selected sing-box profile is unavailable", substring = true).assertDoesNotExist()
        onNodeWithText("Local profile", substring = true).assertDoesNotExist()
        runOnIdle { cancelled = false }
        onNodeWithTag("singbox_add_button").performClick()
        onNodeWithText("Import from file").performClick()
        onNodeWithText("Unable to read profile").assertIsDisplayed()
        assertEquals(2, calls)
    }
}
