package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import java.awt.GraphicsEnvironment
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingScreenTags
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.shared.routingui.RoutingGroupAction

@OptIn(ExperimentalTestApi::class)
internal class MainRoutingTargetsContentTest : MainAppContentFixture() {
    @Test
    fun `a live chain excludes standalone sing-box without hiding independently configured targets`() {
        content(configure = {
            navigationState.openTab(DesktopTab.SplitTunnel)
            profile = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
            userPreferences = userPreferences.copy(operaServerAddress = "node.example,192.0.2.1:443")
        }) { state ->
            val prefix = DesktopRoutingScreenTags.FINAL_ACTION + "engine_"
            val standalone = onNodeWithTag(prefix + "singbox")
            val chain = onNodeWithTag(prefix + "byedpi-singbox")
            val idle = state.proxyConnectionSnapshot
            standalone.assertExists()
            runOnIdle {
                state.proxyConnectionSnapshot = idle.copy(
                    state = State.VERIFIED,
                    engineId = "byedpi-singbox",
                    liveEngineIds = listOf("byedpi-singbox", "opera"),
                )
            }
            settle()
            standalone.assertDoesNotExist()
            chain.assertExists()
            onNodeWithTag(prefix + "opera").assertExists()
            click(chain)
            chain.assertIsSelected()
            runOnIdle { state.proxyConnectionSnapshot = idle }
            settle()
            chain.assertIsSelected()
            click(standalone)
            standalone.assertIsSelected()
            assertEquals(RoutingGroupAction.engine("singbox"), state.routingPolicyStore.loadConfig().finalAction)
            if (GraphicsEnvironment.isHeadless()) {
                click("Экспорт")
                onNodeWithText("Не удалось экспортировать правила маршрутизации.").assertExists()
                assertEquals(state.routingEditor.config, state.routingPolicyStore.loadConfig())
            }
        }
    }

    @Test
    fun `a failed log clear retains the entries and a retry clears the view and storage`() {
        content(SettingsDestination.Logs, configure = {
            desktopLogStore.append(DesktopLogStore.Level.INFO, "Desktop", "Local event")
            desktopLogEntries = desktopLogStore.readRecent()
        }) { state ->
            val original = state.desktopLogEntries
            assertTrue(original.isNotEmpty())
            if (GraphicsEnvironment.isHeadless()) {
                onNodeWithTag("logs_copy_menu").performClick()
                onNodeWithTag("logs_copy_level_TRACE").performClick()
                onNodeWithText("Не удалось скопировать журнал.").assertExists()
            }
            blockWrites(state.desktopLogStore.location()) {
                onNodeWithTag("logs_clear_footer").performClick()
                awaitMessage("Не удалось очистить журнал на этом устройстве.")
                assertEquals(original, state.desktopLogEntries)
            }
            onNodeWithTag("logs_clear_footer").performClick()
            awaitState { state.desktopLogEntries.isEmpty() }
            settle()
            onNodeWithText("Записей нет").assertExists()
            assertTrue(state.desktopLogStore.readRecent().isEmpty())
            assertNull(state.desktopLogError)
        }
    }

    @Test
    fun `leaving logs preserves saved entries`() {
        content(SettingsDestination.Logs, configure = {
            desktopLogStore.append(DesktopLogStore.Level.INFO, "Desktop", "Local event")
            desktopLogEntries = desktopLogStore.readRecent()
        }) { state ->
            val original = state.desktopLogStore.readRecent()
            assertTrue(original.isNotEmpty())
            onNodeWithTag("logs_back").performClick()
            assertEquals(original, state.desktopLogStore.readRecent())
        }
    }

    @Test
    fun `top log clear acts once and preserves later entries`() = checkLogClear("logs_clear_top")

    @Test
    fun `footer log clear acts once and preserves later entries`() = checkLogClear("logs_clear_footer")

    private fun checkLogClear(clearTag: String) = runComposeUiTest {
        var entries by mutableStateOf(listOf("original"))
        var clears = 0
        var backs = 0
        var copied: String? = null
        var exported: String? = null
        val routeEvents = MutableStateFlow(emptyList<ru.ozero.enginescore.RouteLogEvent>())
        setContent {
            DesktopLogsScreen(
                entries = entries,
                error = null,
                actionMessage = null,
                logLocation = "test",
                onRefresh = {},
                onClear = {
                    clears++
                    entries = emptyList()
                },
                onCopy = { copied = it },
                onExport = { exported = it },
                onBack = { backs++ },
                routeEventFlow = routeEvents,
            )
        }
        onNodeWithTag("logs_back").performClick()
        assertEquals(1, backs)
        assertEquals(listOf("original"), entries)
        assertEquals(0, clears)
        onNodeWithTag("logs_share_menu").performClick()
        onNodeWithTag("logs_share_level_TRACE").performClick()
        assertEquals("original\n", exported)
        onNodeWithTag(clearTag).performClick()
        assertEquals(1, clears)
        assertTrue(entries.isEmpty())
        onNodeWithTag("logs_copy_menu").performClick()
        onNodeWithTag("logs_copy_level_TRACE").performClick()
        assertEquals("", copied)
        onNodeWithTag("logs_share_menu").performClick()
        onNodeWithTag("logs_share_level_TRACE").performClick()
        assertEquals("", exported)
        onNodeWithTag(clearTag).performClick()
        assertEquals(2, clears)
        assertTrue(entries.isEmpty())
        runOnIdle { entries = listOf("fresh") }
        assertEquals(listOf("fresh"), entries)
        assertEquals(2, clears)
    }
}
