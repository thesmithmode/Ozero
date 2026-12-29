package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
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
class WarpProfileScreenStateTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun emptyAndPopulatedStatesExposeTheRightActionsAndProgress() {
        val mode = mutableIntStateOf(0)
        val events = mutableListOf<String>()
        val labels = WarpProfileScreenLabels(
            "WARP", "Back", "Info", "Empty", "Generate", "Import", "Registering", "Cancel", "Wait", "Edit config",
        )
        rule.setContent {
            OzeroTheme {
                val state = WarpProfileState(
                    labels = labels,
                    profiles = if (mode.intValue >= 3) {
                        listOf(WarpProfilePresentation("id", "Profile", "endpoint", true))
                    } else {
                        emptyList()
                    },
                    callbacks = WarpProfileCallbacks({}, { events += "edit:$it" }, {}),
                    error = if (mode.intValue == 0) "Error" else null,
                    registering = mode.intValue == 1 || mode.intValue == 4,
                    progressText = if (mode.intValue == 4) "Progress" else null,
                    progressCurrent = 1,
                    progressTotal = if (mode.intValue == 4) 2 else 0,
                    onBack = { events += "back" },
                    info = WarpInfoLabels("Details", "Intro", "Close"),
                    onLinkClick = { events += "info" },
                    onGenerate = { events += "generate" },
                    onCancelGenerate = { events += "cancel" },
                    onImport = { events += "import" },
                    canManage = mode.intValue != 2,
                    canGenerate = mode.intValue != 2,
                )
                WarpProfileScreen(state, transportFixture(WarpMasqueChoice.WARP))
            }
        }
        rule.onNodeWithText("Error").assertIsDisplayed()
        rule.onNodeWithTag("warp_transport_apply").assertIsDisplayed()
        rule.onNodeWithTag("warp_generate_cyberportal_button").assertDoesNotExist()
        rule.onNodeWithTag("warp_cyberportal_consent_dialog").assertDoesNotExist()
        rule.onNodeWithText("cyberportal.workers.dev", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Система не позволяет открывать ссылки из Ozero.").assertDoesNotExist()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithContentDescription("Info").performClick()
        rule.onNodeWithText("Details").assertIsDisplayed()
        rule.onNodeWithTag("warp_info_link_${WARP_INFO_LINKS.first()}").performClick()
        rule.onNodeWithText("Close").performClick()
        rule.onNodeWithTag("warp_generate_button").performClick()
        rule.onNodeWithTag("warp_import_button_empty").performClick()
        rule.runOnIdle { mode.intValue = 1 }
        rule.onNodeWithText("Registering").assertIsDisplayed()
        rule.onNodeWithTag("warp_cancel_button").performClick()
        rule.runOnIdle { mode.intValue = 2 }
        rule.onNodeWithTag("warp_generate_button").assertIsNotEnabled()
        rule.onNodeWithTag("warp_import_button_empty").assertIsNotEnabled()
        rule.runOnIdle { mode.intValue = 3 }
        rule.onNodeWithText("Profile").assertIsDisplayed()
        rule.onNodeWithContentDescription("Edit config").assertIsDisplayed().performClick()
        rule.onNodeWithText("Wait").assertIsDisplayed()
        rule.onNodeWithTag("warp_import_button").performClick()
        rule.runOnIdle { mode.intValue = 4 }
        rule.onNodeWithText("Progress").assertIsDisplayed()
        rule.onNodeWithTag("warp_cancel_button").performClick()
        assertEquals(listOf("back", "info", "generate", "import", "cancel", "edit:id", "import", "cancel"), events)
    }
}
