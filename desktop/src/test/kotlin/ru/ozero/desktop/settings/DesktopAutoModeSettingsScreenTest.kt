package ru.ozero.desktop.settings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme

@OptIn(ExperimentalTestApi::class)
class DesktopAutoModeSettingsScreenTest {
    @Test
    fun `auto mode keeps chain opt-in without duplicate auto-start control`() = runComposeUiTest {
        var chainEnabled: Boolean? = null
        setContent {
            OzeroDesktopTheme {
                DesktopAutoModeSettingsScreen(
                    priority = listOf("SING_BOX", "BYEDPI"),
                    manualEngineId = null,
                    onMove = { _, _ -> },
                    proxyChainEnabled = false,
                    onProxyChainEnabledChange = { chainEnabled = it },
                )
            }
        }

        onNodeWithText("Запуск при входе в систему").assertDoesNotExist()
        onNodeWithText("Цепочка ByeDPI → Sing-box").assertIsDisplayed()
        onNodeWithText("По умолчанию ByeDPI работает отдельно.", substring = true).assertIsDisplayed()
        onNode(isToggleable()).performClick()
        assertEquals(true, chainEnabled)
    }
}
