package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.SingboxEditorDialog
import ru.ozero.desktop.settings.SingboxSettingsAccess
import ru.ozero.desktop.settings.SingboxSubscriptionActions
import ru.ozero.desktop.settings.SingboxSubscriptionState
import ru.ozero.desktop.settings.SubscriptionEditor

@OptIn(ExperimentalTestApi::class)
internal class SubscriptionEditorErrorIsolationTest : MainDesktopActionFixture() {
    @Test
    fun `background failures do not appear in the add dialog or get cleared by editing and cancel`() = runComposeUiTest {
        desktop.userPreferences = desktop.userPreferences.copy(languageTag = "en")
        desktop.subscriptionError = "Existing save failure"
        desktop.backgroundRefreshError.value = "Existing refresh failure"
        val editor = SubscriptionEditor().apply { showDialog = true }
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                SingboxEditorDialog(
                    editor = editor,
                    subscriptionState = SingboxSubscriptionState(
                        subscriptionError = desktop.subscriptionError,
                        addSubscriptionError = desktop.addSubscriptionError,
                        backgroundRefreshError = desktop.backgroundRefreshError.value,
                    ),
                    subscriptionActions = desktop.singboxSubscriptionActions(),
                    access = SingboxSettingsAccess(true, null, true),
                )
            }
        }
        onNodeWithText("Existing save failure").assertDoesNotExist()
        onNodeWithText("Existing refresh failure").assertDoesNotExist()
        onNodeWithTag("singbox_add_group_url").performTextInput("invalid")
        onNodeWithTag("singbox_add_group_confirm").performClick()
        onNodeWithText("subscription URL is invalid").assertIsDisplayed()
        runOnIdle {
            assertEquals("Existing save failure", desktop.subscriptionError)
            assertEquals("Existing refresh failure", desktop.backgroundRefreshError.value)
        }
        onNodeWithText("Cancel").performClick()
        runOnIdle {
            assertEquals("Existing save failure", desktop.subscriptionError)
            assertEquals("Existing refresh failure", desktop.backgroundRefreshError.value)
        }
    }
}
