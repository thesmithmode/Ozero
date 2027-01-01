package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h400dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarpProfileImportResetComposeTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun resetCountAllowsAnotherSuccessAndEmptyContentUsesSuppliedScrollState() {
        val count = mutableIntStateOf(4)
        val scroll = ScrollState(0)
        rule.setContent {
            OzeroTheme {
                WarpProfileScreen(
                    WarpProfileState(
                        labels = WarpProfileScreenLabels(
                            "WARP", "Back", "Info", "Empty profile ".repeat(100), "Generate", "Import",
                            "Registering", "Cancel", null, "Edit",
                        ),
                        profiles = emptyList(),
                        callbacks = WarpProfileCallbacks({}, {}, {}),
                        error = null,
                        registering = false,
                        progressText = null,
                        progressCurrent = 0,
                        progressTotal = 0,
                        onBack = {},
                        info = WarpInfoLabels("Details", "Intro", "Close"),
                        onLinkClick = {},
                        onGenerate = {},
                        onCancelGenerate = {},
                        onImport = {},
                        emptyScrollState = scroll,
                        scrollModifier = Modifier.testTag("empty_scroll"),
                        importSuccessCount = count.intValue,
                    ),
                )
            }
        }
        rule.onNodeWithTag("empty_scroll").assertExists()
        rule.onNodeWithTag("warp_import_button_empty").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { assertTrue(scroll.value > 0) }
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("warp_import_success").assertDoesNotExist()
        rule.runOnIdle { count.intValue = 0 }
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithTag("warp_import_success").assertDoesNotExist()
        rule.runOnIdle { count.intValue = 1 }
        rule.mainClock.advanceTimeBy(650)
        rule.onNodeWithTag("warp_import_success").assertExists()
        rule.mainClock.advanceTimeBy(1_600)
        rule.onNodeWithTag("warp_import_success").assertDoesNotExist()
    }
}
