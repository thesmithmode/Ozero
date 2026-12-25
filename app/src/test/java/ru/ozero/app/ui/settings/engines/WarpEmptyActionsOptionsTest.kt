package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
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
class WarpEmptyActionsOptionsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun defaultsAndExplicitAvailabilityKeepActionsAndExtraContentIndependent() {
        val mode = mutableIntStateOf(0)
        val events = mutableListOf<String>()
        rule.setContent {
            OzeroTheme {
                Column {
                    if (mode.intValue == 0) {
                        WarpEmptyActions("Generate", "Import", { events += "generate" }, { events += "import" })
                    } else {
                        WarpEmptyActions(
                            generate = "Generate",
                            importFile = "Import",
                            onGenerate = { events += "generate" },
                            onImport = { events += "import" },
                            canGenerate = mode.intValue == 2,
                            canImport = mode.intValue == 1,
                            generateTag = "custom-generate",
                            importTag = "custom-import",
                            extraAction = { Text("Extra action") },
                        )
                    }
                }
            }
        }
        rule.onNodeWithTag("warp_generate_button").assertIsEnabled().performClick()
        rule.onNodeWithTag("warp_import_button_empty").assertIsEnabled().performClick()
        rule.onNodeWithText("Extra action").assertDoesNotExist()
        rule.runOnIdle { mode.intValue = 1 }
        rule.onNodeWithTag("custom-generate").assertIsNotEnabled()
        rule.onNodeWithTag("custom-import").assertIsEnabled().performClick()
        rule.onNodeWithText("Extra action").assertIsDisplayed()
        rule.runOnIdle { mode.intValue = 2 }
        rule.onNodeWithTag("custom-generate").assertIsEnabled().performClick()
        rule.onNodeWithTag("custom-import").assertIsNotEnabled()
        assertEquals(listOf("generate", "import", "import", "generate"), events)
    }
}
