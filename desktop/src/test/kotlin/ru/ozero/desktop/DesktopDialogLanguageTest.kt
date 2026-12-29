package ru.ozero.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.app.ui.components.LayeredContent
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager
import ru.ozero.desktop.vpn.core.desktopRouteConflictInstructions
import ru.ozero.desktop.vpn.core.desktopRouteConflictTitle

@OptIn(ExperimentalTestApi::class)
class DesktopDialogLanguageTest {
    @Test
    fun `overlay receives input above base content`() = runComposeUiTest {
        var baseClicks = 0
        var overlayClicks = 0
        setContent {
            LayeredContent(
                modifier = Modifier.size(100.dp).testTag("layers"),
                base = {
                    Button(onClick = { baseClicks++ }, modifier = Modifier.fillMaxSize()) {
                        Text("Base")
                    }
                },
                overlay = {
                    Button(onClick = { overlayClicks++ }, modifier = Modifier.fillMaxSize()) {
                        Text("Overlay")
                    }
                },
            )
        }
        onNodeWithTag("layers").performTouchInput { click(center) }
        assertEquals(0, baseClicks)
        assertEquals(1, overlayClicks)
    }

    @Test
    fun `shutdown warning follows language changes`() = runComposeUiTest {
        var language by mutableStateOf("ru")
        setContent {
            CompositionLocalProvider(LocalDesktopLanguageTag provides language) {
                DesktopShutdownDialog(DesktopShutdownUiState.FAILED, {}, {})
            }
        }
        onNodeWithText("Повторить остановку").assertExists()
        runOnIdle { language = "en" }
        onNodeWithText("Retry stopping").assertExists()
        onNodeWithText("Close application").assertExists()
        runOnIdle { language = "ru" }
        onNodeWithText("Повторить остановку").assertExists()
    }

    @Test
    fun `handover text follows language and retains route identity`() {
        val prompt = DesktopRouteConflictPrompt(
            "WARP", "tun0", "Office", DesktopVpnHandoverManager.MANUAL, adapterDescription = "driver",
        )
        val russian = desktopRouteConflictTitle(prompt, "ru")
        val english = desktopRouteConflictTitle(prompt, "en")
        assertTrue(russian.contains("владелец: Office"))
        assertTrue(english.contains("owner: Office"))
        assertTrue(english.contains("tun0"))
        assertTrue(english.contains("driver: driver"))
        assertTrue(desktopRouteConflictInstructions(prompt, false, "en").contains("unconfirmed interface"))
        assertEquals(russian, desktopRouteConflictTitle(prompt, "ru"))
    }

    @Test
    fun `visible handover text follows language changes`(@TempDir home: Path) = runComposeUiTest {
        var language by mutableStateOf("ru")
        val prompt = DesktopRouteConflictPrompt("WARP", "tun0", null, DesktopVpnHandoverManager.MANUAL)
        val fixture = DesktopAppTestFixture(home)
        val state = fixture.contentState().apply {
            handoverPrompt = prompt
            handoverRetryError = "Подключение отменено."
        }
        try {
            setContent {
                CompositionLocalProvider(LocalDesktopLanguageTag provides language) {
                    state.HandoverPromptDialog()
                }
            }
            onNodeWithText("Отключите конфликтующий VPN", substring = true).assertExists()
            onNodeWithText("Подключение отменено.").assertExists()
            runOnIdle { language = "en" }
            onNodeWithText("Disconnect the conflicting VPN", substring = true).assertExists()
            onNodeWithText("Connection cancelled.").assertExists()
        } finally {
            fixture.close()
        }
    }
}
