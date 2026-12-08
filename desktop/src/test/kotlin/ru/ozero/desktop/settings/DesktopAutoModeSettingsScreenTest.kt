package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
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
                Box(Modifier.size(900.dp, 600.dp)) {
                    DesktopAutoModeSettingsScreen(
                        priority = listOf(DesktopEngineOption.SINGBOX.name, DesktopEngineOption.BYEDPI.name),
                        manualEngineId = null,
                        onMove = { _, _ -> },
                        proxyChainEnabled = false,
                        onProxyChainEnabledChange = { chainEnabled = it },
                    )
                }
            }
        }

        onNodeWithText("Запуск при входе в систему").assertDoesNotExist()
        onNodeWithText("Цепочка ByeDPI → Sing-box").assertExists()
        onNodeWithText("По умолчанию ByeDPI работает отдельно.", substring = true).assertExists()
        onNode(isToggleable()).performClick()
        assertEquals(true, chainEnabled)
    }
}
