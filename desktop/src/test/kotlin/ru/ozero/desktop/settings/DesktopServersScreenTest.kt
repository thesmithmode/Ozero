package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport

@OptIn(ExperimentalTestApi::class)
class DesktopServersScreenTest {
    @Test
    fun `server actions follow preview and stack for compact widths or enlarged fonts`() = runComposeUiTest {
        var width by mutableStateOf(600.dp)
        var fontScale by mutableStateOf(1f)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                OzeroDesktopTheme {
                    DesktopServersScreen(
                        modifier = Modifier.size(width, 800.dp),
                        selectedServerId = null,
                        savedServerId = null,
                        preferencesError = null,
                        onServerSelect = {},
                        onSaveSelection = {},
                        onClearSelection = {},
                    )
                }
            }
        }

        fun bounds(text: String) = onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        val save = bounds("Сохранить выбор")
        val clear = bounds("Очистить выбор")
        assertTrue(bounds("Выберите сервер").bottom < bounds("Предпросмотр").top)
        assertTrue(bounds("Предпросмотр").bottom < save.top)
        assertEquals(save.top, clear.top, 0.1f)
        assertTrue(save.right < clear.left)
        assertTrue(clear.bottom < bounds("Каталог серверов gfVPN").top)

        width = 340.dp
        waitForIdle()
        assertTrue(bounds("Сохранить выбор").bottom < bounds("Очистить выбор").top)

        width = 600.dp
        fontScale = 1.3f
        waitForIdle()
        assertTrue(bounds("Сохранить выбор").bottom < bounds("Очистить выбор").top)
    }

    @Test
    fun `stale server selection is shown as unavailable and can be cleared`() = runComposeUiTest {
        val events = mutableListOf<String>()
        setContent {
            Box(Modifier.size(700.dp, 1200.dp)) {
                OzeroDesktopTheme {
                    DesktopServersScreen(
                        selectedServerId = "removed-server",
                        savedServerId = null,
                        preferencesError = null,
                        onServerSelect = { events += "select:$it" },
                        onSaveSelection = { events += "save" },
                        onClearSelection = { events += "clear" },
                    )
                }
            }
        }

        onNodeWithText("Выберите сервер").assertIsDisplayed()
        onNodeWithText("Сервер не выбран").assertIsDisplayed()
        onNodeWithText("Каталог доступен только для просмотра; desktop-подключение gfVPN недоступно.")
            .assertIsDisplayed()
        onNodeWithText("Сохранить выбор").assertIsNotEnabled()
        onNodeWithText("Очистить выбор")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)

        runOnIdle { assertEquals(listOf("clear"), events) }
    }

    @Test
    fun `server picker selects a catalog server and exposes save and clear actions`() = runComposeUiTest {
        val option = desktopGfVpnServerOptions().first()
        val events = mutableListOf<String>()
        var selected by mutableStateOf<String?>(null)
        var saved by mutableStateOf<String?>(null)
        var error by mutableStateOf<String?>(null)
        setContent {
            Box(Modifier.size(700.dp, 1200.dp)) {
                OzeroDesktopTheme {
                    DesktopServersScreen(
                        selectedServerId = selected,
                        savedServerId = saved,
                        preferencesError = error,
                        onServerSelect = {
                            events += "select:$it"
                            selected = it
                        },
                        onSaveSelection = { events += "save" },
                        onClearSelection = { events += "clear" },
                    )
                }
            }
        }

        onNodeWithText(GfVpnDesktopRuntimeSupport.USER_NOTICE, substring = true).assertIsDisplayed()
        onNodeWithText(
            "Встроенный статичный список ID скопирован из Android-каталога. " +
                "Он не обновляется и не проверяет доступность серверов.",
        ).assertIsDisplayed()
        onNodeWithText("Выберите сервер").assertIsDisplayed().performClick()
        onNodeWithText(option.label).performClick()
        waitForIdle()
        assertEquals(listOf("select:${option.id}"), events)
        onAllNodesWithText(option.label).assertCountEquals(2)
        onNodeWithText("Очистить выбор").assertIsEnabled().performClick()
        assertEquals("clear", events.last())
        if (GfVpnDesktopRuntimeSupport.AVAILABLE) {
            onNodeWithText("Сохранить выбор").assertIsEnabled().performClick()
            assertEquals("save", events.last())
        } else {
            onNodeWithText("Сохранить выбор").assertIsNotEnabled()
        }

        saved = option.id
        error = "Не удалось сохранить выбор"
        waitForIdle()
        onNodeWithText("Не удалось сохранить выбор").assertIsDisplayed()

        selected = null
        saved = null
        waitForIdle()
        onNodeWithText("Очистить выбор").assertIsNotEnabled()
        onNodeWithText("Выберите сервер").assertIsDisplayed()
    }
}
