package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.saveComparisonScreenshot
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class SingboxImportComparisonScreenshotTest {
    @Test
    fun emptyScreenAndImportDialogs() = runDesktopComposeUiTest(width = 360, height = 720) {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Surface(
                    modifier = Modifier.size(360.dp, 720.dp).testTag("singbox_import_screen"),
                    color = OzeroDesktopPalette.Bg0,
                ) {
                    SingboxProfileSettingsScreen(
                        modifier = Modifier.fillMaxSize(),
                        importInputs = SingboxImportInputs(null, null, null, null, null),
                        connectionSnapshot = SingboxDesktopConnection.Snapshot(
                            DesktopVpnController.State.STOPPED, false, false, null,
                        ),
                        subscriptionState = SingboxSubscriptionState(),
                        selection = SingboxSubscriptionSelection(automaticSelected = true),
                        onImport = { false }, onSaveSelection = {},
                    )
                }
            }
        }
        assertSingboxViewport()
        val viewport = onNodeWithTag("singbox_import_screen").assertIsDisplayed()
        onNodeWithTag("singbox_auto_mode_item").assertDoesNotExist()
        saveComparisonScreenshot(viewport, "singbox-empty-360.png")
        onNodeWithTag("singbox_add_button").performClick()
        onNodeWithText("Import from file").assertIsDisplayed()
        saveSingboxStateScreenshot(onNode(isPopup()), "import-menu")
        onNodeWithText("Add subscription").performClick()
        onNodeWithText("New subscription").assertIsDisplayed()
        onNodeWithTag("singbox_add_group_confirm").assertIsEnabled()
        saveSingboxStateScreenshot(onNode(isDialog()), "subscription-empty-dialog")
        onNodeWithTag("singbox_add_group_name").performTextInput("Fixture")
        onNodeWithTag("singbox_add_group_url").performTextInput("https://example.org/sub")
        onNodeWithTag("singbox_add_group_confirm").assertIsEnabled()
        saveSingboxStateScreenshot(onNode(isDialog()), "subscription-dialog")
        onNodeWithText("Cancel").performClick()
        onNodeWithText("New subscription").assertDoesNotExist()
        onNodeWithTag("singbox_add_button").performClick()
        onNodeWithText("Add links manually").performClick()
        onNodeWithText("Add links manually").assertIsDisplayed()
        saveSingboxStateScreenshot(onNode(isDialog()), "manual-links-dialog")
        onNodeWithText("Cancel").performClick()
        onNodeWithText("Add links manually").assertDoesNotExist()
    }

    @Test
    fun failedSubscriptionAt360Dp() = runDesktopComposeUiTest(width = 360, height = 720) {
        val group = DesktopSubscriptionGroup(
            id = "fixture", name = "Fixture subscription", url = "https://example.org/sub",
            lastRefreshErrorCode = "network",
        )
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Surface(
                    modifier = Modifier.size(360.dp, 720.dp).testTag("singbox_import_screen"),
                    color = OzeroDesktopPalette.Bg0,
                ) {
                    SingboxProfileSettingsScreen(
                        modifier = Modifier.fillMaxSize(),
                        importInputs = SingboxImportInputs(null, null, null, null, null),
                        connectionSnapshot = SingboxDesktopConnection.Snapshot(
                            DesktopVpnController.State.STOPPED, false, false, null,
                        ),
                        subscriptionState = SingboxSubscriptionState(subscriptions = listOf(group)),
                        selection = SingboxSubscriptionSelection(automaticSelected = true),
                        onImport = { false }, onSaveSelection = {},
                    )
                }
            }
        }
        assertSingboxViewport()
        val viewport = onNodeWithTag("singbox_import_screen").assertIsDisplayed()
        onNodeWithTag("singbox_auto_mode_item").assertIsSelected()
        toggleSingboxGroup(group.id)
        onNodeWithText("Fixture subscription").assertIsDisplayed()
        onNodeWithText("Refresh error: network error").assertIsDisplayed()
        saveComparisonScreenshot(viewport, "singbox-failed-group-360.png")
    }
}
