package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.settings.SingboxImportInputs
import ru.ozero.desktop.settings.SingboxProfileSettingsScreen
import ru.ozero.desktop.settings.SingboxSubscriptionActions
import ru.ozero.desktop.settings.SingboxSubscriptionState
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
internal class SubscriptionEditorParityTest : MainSubscriptionRefreshFixture() {
    @Test
    fun `invalid and busy subscription submissions do not write or request`() {
        val original = desktop.subscriptionStore.load()
        for (url in listOf("invalid", "file:///no-network")) {
            assertFalse(desktop.addSubscription("Offline", url))
            assertFalse(desktop.editSubscription(source.id, "Changed", url))
        }
        desktop.refreshingSubscriptionId = source.id
        assertFalse(desktop.addSubscription("Offline", "https://example.org/sub"))
        assertFalse(desktop.editSubscription(source.id, "Changed", "https://example.org/sub"))
        assertEquals(original, desktop.subscriptionGroups)
        assertEquals(original, desktop.subscriptionStore.load())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `form validates without altering saved sources and accepts an unnamed subscription`() = runComposeUiTest {
        val original = cachedSource("Existing")
        var catalogImports = 0
        desktop.userPreferences = desktop.userPreferences.copy(languageTag = "en")
        desktop.subscriptionGroups = listOf(original)
        desktop.subscriptionStore.save(listOf(original))
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                SingboxProfileSettingsScreen(
                    importInputs = SingboxImportInputs(null, null, null, null, null),
                    connectionSnapshot = SingboxDesktopConnection.Snapshot(
                        DesktopVpnController.State.STOPPED, false, false, null,
                    ),
                    subscriptionState = SingboxSubscriptionState(
                        subscriptions = desktop.subscriptionGroups,
                        subscriptionError = desktop.subscriptionError,
                        addSubscriptionError = desktop.addSubscriptionError,
                    ),
                    subscriptionActions = SingboxSubscriptionActions(
                        onAddSubscription = desktop.addSubscription,
                        onImportCyberportalCatalog = { _, _ -> catalogImports++ },
                        onClearAddSubscriptionError = { desktop.addSubscriptionError = null },
                    ),
                    onImport = { false }, onSaveSelection = {},
                )
            }
        }
        onNodeWithTag("singbox_add_button").performClick()
        onNodeWithText("Add subscription").performClick()
        onNodeWithTag("singbox_add_group_confirm").performClick()
        onNodeWithText("Enter subscription URL").assertIsDisplayed()
        runOnIdle {
            assertEquals(listOf(original), desktop.subscriptionGroups)
            assertEquals(listOf(original), desktop.subscriptionStore.load())
        }
        onNodeWithTag("singbox_add_group_url").performTextInput("invalid")
        onNodeWithText("Enter subscription URL").assertDoesNotExist()
        onNodeWithTag("singbox_add_group_confirm").performClick()
        onNodeWithText("subscription URL is invalid").assertIsDisplayed()
        runOnIdle {
            assertEquals(listOf(original), desktop.subscriptionGroups)
            assertEquals(listOf(original), desktop.subscriptionStore.load())
        }
        onNodeWithTag("singbox_add_group_url").performTextClearance()
        onNodeWithTag("singbox_add_group_url").performTextInput("https://example.org/sub")
        onNodeWithTag("singbox_add_group_confirm").performClick()
        onNodeWithText("New subscription").assertDoesNotExist()
        runOnIdle {
            assertEquals("Ozero-2", desktop.subscriptionGroups.last().name)
            assertEquals("Ozero-2", desktop.subscriptionStore.load().last().name)
            assertEquals(2, desktop.subscriptionStore.load().size)
            assertEquals("https://example.org/sub", desktop.subscriptionStore.load().last().url)
            assertEquals(0, catalogImports)
        }
    }
}
