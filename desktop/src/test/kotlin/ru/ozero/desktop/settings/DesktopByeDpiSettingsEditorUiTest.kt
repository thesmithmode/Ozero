package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopByeDpiSettingsEditorUiTest {
    @Test
    fun `settings editor lays out inside the vertically scrolling settings screen`() = runComposeUiTest {
        setContent {
            Box(Modifier.fillMaxSize()) {
                OzeroDesktopTheme {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        DesktopByeDpiSettingsEditor(
                            settings = DesktopByeDpiSettings(),
                            error = null,
                            enabled = true,
                            onSave = {},
                        )
                    }
                }
            }
        }

        waitForIdle()
        onNodeWithText("Параметры ByeDPI").assertIsDisplayed()
    }
}
