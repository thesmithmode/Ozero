package ru.ozero.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import ru.ozero.app.ui.settings.SettingsDropdown
import ru.ozero.app.ui.settings.SettingsOptionCard
import ru.ozero.app.ui.settings.SettingsToggle
import ru.ozero.app.ui.theme.OzeroTheme

internal class SharedSettingsChoicesChecks(
    private val ui: SemanticsNodeInteractionsProvider,
    private val render: (@Composable () -> Unit) -> Unit,
) {
    fun choices(runOnIdle: (() -> Unit) -> Unit) {
        val selected = mutableStateOf(false)
        val checked = mutableStateOf(false)
        val choice = mutableStateOf("first")
        val enabled = mutableStateOf(true)
        render {
            OzeroTheme {
                Column {
                    SettingsOptionCard(
                        "Card",
                        selected.value,
                        enabled.value,
                        { selected.value = true },
                        Modifier.testTag("card"),
                    )
                    SettingsToggle("Toggle", checked.value, enabled.value) { checked.value = it }
                    SettingsDropdown(
                        "Choice",
                        choice.value,
                        listOf("first" to "First", "second" to "Second"),
                        enabled.value,
                    ) {
                        choice.value = it
                    }
                }
            }
        }
        ui.onNodeWithTag("card").performClick().assertIsSelected()
        ui.onNode(isToggleable()).assertIsOff().performClick().assertIsOn()
        ui.onNodeWithText("First").performClick()
        ui.onNodeWithText("Second").performClick()
        ui.onNodeWithText("Second").assertExists()
        runOnIdle { enabled.value = false }
        ui.onNodeWithTag("card").assertIsNotEnabled()
        ui.onNode(isToggleable()).assertIsNotEnabled()
        ui.onNodeWithText("Second").assertIsNotEnabled()
    }
}
