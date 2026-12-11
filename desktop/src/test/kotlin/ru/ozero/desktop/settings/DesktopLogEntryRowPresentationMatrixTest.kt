package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopLogEntryRowPresentationMatrixTest {
    @Test
    fun `log row labels every severity and limits long component metadata`() = runComposeUiTest {
        var level by mutableStateOf(DesktopLogStore.Level.INFO)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.width(460.dp)) {
                    DesktopLogEntryRow(
                        timestamp = "invalid-timestamp",
                        component = "component-name-longer-than-limit",
                        level = level,
                        message = "diagnostic body",
                    )
                }
            }
        }

        val cases = listOf(
            DesktopLogStore.Level.INFO to "Информация",
            DesktopLogStore.Level.WARN to "Предупреждение",
            DesktopLogStore.Level.ERROR to "Ошибка",
        )
        cases.forEach { (nextLevel, label) ->
            runOnIdle { level = nextLevel }
            waitForIdle()
            onNodeWithText(label).assertIsDisplayed()
        }

        onNodeWithText("component-na").assertIsDisplayed()
        onNodeWithText("component-name-longer-than-limit").assertDoesNotExist()
        onNodeWithText("invalid-timestamp").assertIsDisplayed()
        onNodeWithText("diagnostic body").assertIsDisplayed()
    }
}
