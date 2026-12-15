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
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
    fun `expert destinations stay in one row and remain reachable with large text`() = runComposeUiTest {
        val width = mutableStateOf(320.dp)
        val scale = mutableStateOf(1f)
        val selected = mutableListOf<DesktopTab>()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale.value)) {
                OzeroDesktopTheme {
                    Box(Modifier.size(width.value, 640.dp)) {
                        DesktopDock(DesktopAppMode.EXPERT, DesktopTab.Home, selected::add)
                    }
                }
            }
        }
        val buttons = listOf("home", "servers", "split_tunnel", "settings").map {
            onNodeWithTag("bottom_dock_tab_$it")
        }
        for (size in listOf(320.dp, 340.dp, 460.dp)) {
            for (font in listOf(1f, 1.5f, 2f)) {
                width.value = size
                scale.value = font
                val bounds = buttons.map { it.getUnclippedBoundsInRoot() }
                if (font == 1f) assertTrue(bounds.all { it.left >= 16.dp && it.right <= size - 16.dp })
                bounds.zipWithNext().forEach { (a, b) ->
                    assertEquals(a.top, b.top)
                    assertTrue(a.right < b.left)
                }
                buttons.forEachIndexed { index, button ->
                    button.performScrollTo().assertIsDisplayed().performClick()
                    runOnIdle { assertEquals(DesktopTab.entries[index], selected.last()) }
                }
            }
        }
    }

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
        for (size in listOf(422.dp, 460.dp, 780.dp)) {
            width.value = size
            assertLabels("Главная", "Параметры", "Туннелирование", "Настройки")
            onNodeWithText("Туннелирование").performClick()
        }
        runOnIdle { assertEquals(List(4) { DesktopTab.SplitTunnel }, selected) }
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

    @Test
    fun `dock and headers use Android strings in the chosen UI language`() = runComposeUiTest {
        val mode = mutableStateOf(DesktopAppMode.SIMPLE)
        val titles = mutableMapOf<String, String>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(340.dp, 640.dp)) {
                    DesktopDock(mode.value, DesktopTab.Home) {}
                }
                titles["home"] = desktopScreenTitle(DesktopTab.Home, null)
                titles["settings"] = desktopScreenTitle(DesktopTab.Settings, null)
                titles["servers"] = desktopScreenTitle(DesktopTab.Servers, null)
                titles["logs"] = desktopScreenTitle(DesktopTab.Settings, SettingsDestination.Logs)
                titles["opera"] = desktopScreenTitle(DesktopTab.Settings, SettingsDestination.Opera)
            }
        }
        val en = { key: String -> ru.ozero.desktop.settings.DesktopStrings.get(key, "en") }
        listOf("tab_main", "tab_split_tunnel", "tab_settings").forEach { onNodeWithText(en(it)).assertIsDisplayed() }
        onNodeWithText(en("tab_servers")).assertDoesNotExist()
        mode.value = DesktopAppMode.EXPERT
        listOf("tab_main", "tab_servers", "tab_tunneling", "tab_settings").forEach {
            onNodeWithText(en(it)).assertExists()
        }
        onNodeWithText("Трафик").assertDoesNotExist()
        runOnIdle {
            assertEquals(en("tab_main"), titles["home"])
            assertEquals(en("settings_title"), titles["settings"])
            assertEquals("Серверы", titles["servers"])
            assertEquals(en("logs_title"), titles["logs"])
            assertEquals("Opera Proxy", titles["opera"])
        }
        SettingsDestination.entries.forEach { destination ->
            destination.titleKey?.let {
                assertEquals(destination.title, ru.ozero.desktop.settings.DesktopStrings.get(it, "ru"))
            }
        }
    }
}
