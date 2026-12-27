package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.SettingsSwitchContent
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopKillSwitchInfoTest {
    @Test
    fun `Linux keeps the switch on and unavailable`() = checkRow("Linux", checked = true)

    @Test
    fun `Windows keeps the switch on and unavailable`() = checkRow("Windows 11", checked = true)

    @Test
    fun `other systems keep the switch off and unavailable`() = checkRow("Mac OS X", checked = false)

    private fun checkRow(osName: String, checked: Boolean) = runComposeUiTest {
        val language = mutableStateOf("ru")
        setContent {
            OzeroDesktopTheme(languageTag = language.value) {
                Box(Modifier.size(width = 520.dp, height = 220.dp)) {
                    SettingsSwitchContent(desktopKillSwitchOption(osName))
                }
            }
        }

        val labels = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        labels.assertCountEquals(2)
        onNodeWithText("Killswitch").assertExists()
        onNodeWithText("Только в TUN: блокировать весь трафик при падении тоннеля до восстановления").assertExists()
        val switch = onNodeWithTag(DESKTOP_KILLSWITCH_TAG).assertIsNotEnabled()
        if (checked) switch.assertIsOn() else switch.assertIsOff()
        onNodeWithText("Защита действует", substring = true).assertDoesNotExist()
        onNodeWithText("Без активного подключения", substring = true).assertDoesNotExist()

        runOnIdle { language.value = "en" }
        labels.assertCountEquals(2)
        onNodeWithText("Kill switch").assertExists()
        onNodeWithText("TUN only: block all traffic when tunnel drops, until reconnect").assertExists()
        onNodeWithText("Protection applies", substring = true).assertDoesNotExist()
        onNodeWithText("Without an active connection", substring = true).assertDoesNotExist()
        switch.assertIsNotEnabled()
        if (checked) switch.assertIsOn() else switch.assertIsOff()
    }
}
