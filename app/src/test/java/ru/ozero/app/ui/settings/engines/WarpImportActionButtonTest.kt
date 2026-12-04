package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.app.ui.theme.OzeroTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WarpImportActionButtonTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun importButtonHasFilledPaletteAndRemainsClickable() {
        var clickCount = 0
        var observedContainerColor = Color.Unspecified
        composeRule.setContent {
            OzeroTheme {
                val containerColor = warpImportActionButtonColors().containerColor(enabled = true).value
                SideEffect { observedContainerColor = containerColor }
                WarpImportActionButton(
                    onClick = { clickCount++ },
                    enabled = true,
                    modifier = Modifier.testTag(IMPORT_BUTTON_TAG),
                )
            }
        }

        val button = composeRule.onNodeWithTag(IMPORT_BUTTON_TAG)
        button.assertIsEnabled()
        composeRule.runOnIdle { assertEquals(OzeroPalette.Bg2, observedContainerColor) }

        button.performClick()
        composeRule.runOnIdle { assertEquals(1, clickCount) }
    }

    private companion object {
        const val IMPORT_BUTTON_TAG = "warp_import_action_button_test"
    }
}
