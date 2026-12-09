package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopAppMode

@OptIn(ExperimentalTestApi::class)
class DesktopDockTest {
    @Test
    fun `simple mode shows the three simple tabs and reports selected tab`() = runComposeUiTest {
        val selected = mutableListOf<DesktopTab>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 120.dp)) {
                    DesktopDock(DesktopAppMode.SIMPLE, DesktopTab.Home, selected::add)
                }
            }
        }

        onNodeWithText("Главная").assertIsDisplayed().assertIsSelected()
        onNodeWithText("Раздельное").assertIsDisplayed()
        onNodeWithText("Настройки").assertIsDisplayed().performClick()
        assertTrue(onAllNodesWithText("Параметры").fetchSemanticsNodes().isEmpty())
        runOnIdle { assertEquals(listOf(DesktopTab.Settings), selected) }
    }

    @Test
    fun `expert mode shows the full tab set`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 120.dp)) {
                    DesktopDock(DesktopAppMode.EXPERT, DesktopTab.Servers) {}
                }
            }
        }

        onNodeWithText("Главная").assertIsDisplayed()
        onNodeWithText("Параметры").assertIsDisplayed().assertIsSelected()
        onNodeWithText("Туннелирование").assertIsDisplayed()
        onNodeWithText("Настройки").assertIsDisplayed()
    }
}
