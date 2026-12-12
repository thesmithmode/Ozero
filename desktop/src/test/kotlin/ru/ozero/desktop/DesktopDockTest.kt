package ru.ozero.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertPositionInRootIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopAppMode

@OptIn(ExperimentalTestApi::class)
class DesktopDockTest {
    @Test
    fun `expert labels fit at compact normal and wide widths and keep tab actions`() = runComposeUiTest {
        val width = mutableStateOf(340.dp)
        val scale = mutableStateOf(1f)
        val selected = mutableListOf<DesktopTab>()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.value)) {
                OzeroDesktopTheme {
                    Box(Modifier.size(width.value, 640.dp)) {
                        DesktopDock(DesktopAppMode.EXPERT, DesktopTab.Servers, selected::add)
                    }
                }
            }
        }

        fun assertLabels(vararg titles: String) {
            titles.forEach { title ->
                val layouts = mutableListOf<TextLayoutResult>()
                onNodeWithText(title, useUnmergedTree = true).assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertEquals(1, layout.lineCount, title)
                assertTrue(!layout.hasVisualOverflow && !layout.isLineEllipsized(0), title)
            }
        }

        assertLabels("Главная", "Серверы", "Трафик", "Настройки")
        onNodeWithText("Серверы").assertIsSelected()
        onNodeWithContentDescription("Разделение трафика").assertIsDisplayed()
        onNodeWithText("Трафик").performClick()
        scale.value = 1.3f
        assertLabels("Главная", "Серверы", "Трафик", "Настройки")
        scale.value = 1f
        for (size in listOf(460.dp, 780.dp)) {
            width.value = size
            assertLabels("Главная", "Параметры", "Туннелирование", "Настройки")
            onNodeWithText("Туннелирование").performClick()
        }
        runOnIdle { assertEquals(List(3) { DesktopTab.SplitTunnel }, selected) }
    }

    @Test
    fun `dock icons render the same pixels as Android Material vectors`() = runComposeUiTest {
        val references = mapOf(
            DesktopTab.Home to Icons.Filled.Home,
            DesktopTab.Servers to Icons.Filled.LocationOn,
            DesktopTab.Settings to Icons.Filled.Settings,
        )
        setContent {
            Row(Modifier.background(Color.Black)) {
                references.forEach { (tab, vector) ->
                    val size = Modifier.size(24.dp)
                    OzeroDesktopNavigationIcon(tab.icon, Color.White, size.testTag(tab.name))
                    Icon(vector, null, size.testTag("reference-${tab.name}"), tint = Color.White)
                }
            }
        }

        fun pixels(tag: String): IntArray {
            val image = onNodeWithTag(tag).captureToImage()
            return IntArray(image.width * image.height).also { image.readPixels(it) }
        }
        references.keys.forEach { tab ->
            val reference = pixels("reference-${tab.name}")
            assertTrue(reference.toSet().size > 1)
            assertArrayEquals(reference, pixels(tab.name), tab.name)
        }
    }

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

        onNodeWithTag("bottom_dock").assertIsDisplayed().assertPositionInRootIsEqualTo(16.dp, 4.dp)
        onNodeWithTag("bottom_dock_tab_home").assertIsSelected()
        onNodeWithTag("bottom_dock_tab_split_tunnel").assertIsDisplayed()
        onNodeWithTag("bottom_dock_tab_settings").assertIsDisplayed()
        onNodeWithTag("bottom_dock_tab_servers").assertDoesNotExist()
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
                Box(Modifier.size(460.dp, 800.dp)) {
                    DesktopDock(DesktopAppMode.EXPERT, DesktopTab.Servers) {}
                }
            }
        }

        onNodeWithText("Главная").assertIsDisplayed()
        onNodeWithTag("bottom_dock").assertPositionInRootIsEqualTo(16.dp, 0.dp)
        onNodeWithTag("bottom_dock_tab_servers").assertIsSelected()
        onNodeWithText("Параметры").assertIsDisplayed().assertIsSelected()
        onNodeWithText("Туннелирование").assertIsDisplayed()
        onNodeWithText("Настройки").assertIsDisplayed()
    }
}
