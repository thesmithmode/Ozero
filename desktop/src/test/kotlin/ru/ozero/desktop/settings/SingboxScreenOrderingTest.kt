package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class SingboxScreenOrderingTest {
    @Test
    fun `subscription and import are accessible with valid selection`() = runComposeUiTest {
        var selected by mutableStateOf("primary")
        var imports = 0
        val group = DesktopSubscriptionGroup(
            id = "fixture", name = "Fixture subscription", url = "https://example.org/sub",
            profiles = listOf(DesktopSubscriptionProfile("primary", "Primary", "{}")),
        )
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(360.dp, 720.dp)) {
                    SingboxProfileSettingsScreen(
                        importInputs = SingboxImportInputs(
                            profile = null,
                            profileId = null,
                            savedProfileId = null,
                            importError = null,
                            preferencesError = null,
                        ),
                        connectionSnapshot = SingboxDesktopConnection.Snapshot(
                            DesktopVpnController.State.STOPPED, false, false, null,
                        ),
                        subscriptionState = SingboxSubscriptionState(subscriptions = listOf(group)),
                        selection = SingboxSubscriptionSelection(selectedSubscriptionProfileId = selected),
                        onImport = {
                            imports++
                            true
                        },
                        onSaveSelection = {},
                    )
                }
            }
        }
        onNodeWithTag(DESKTOP_SINGBOX_SETTINGS_SCROLL_TEST_TAG).performScrollToKey("subscription:fixture")
        onNodeWithText("Fixture subscription").assertIsDisplayed()
        onNodeWithTag("singbox_add_button").performClick()
        onNodeWithText("Import from file").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, imports)
        onNodeWithText("The previously selected sing-box profile is unavailable", substring = true).assertDoesNotExist()
        runOnIdle { selected = "removed" }
        singboxText("The previously selected sing-box profile is unavailable", substring = true).assertIsDisplayed()
    }
}
