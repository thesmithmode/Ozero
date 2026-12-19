package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.awt.GraphicsEnvironment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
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
            masterDnsConfig = DesktopMasterDnsConfig("[client]", listOf("192.0.2.1:53"))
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
            click(onNodeWithTag(prefix + "masterdns"))
            assertEquals(RoutingGroupAction.engine("masterdns"), state.routingPolicyStore.loadConfig().finalAction)
            click(chain)
            chain.assertIsSelected()
            runOnIdle { state.proxyConnectionSnapshot = idle }
            settle()
            chain.assertIsSelected()
            click(standalone)
            standalone.assertIsSelected()
            assertEquals(RoutingGroupAction.engine("singbox"), state.routingPolicyStore.loadConfig().finalAction)
            if (GraphicsEnvironment.isHeadless()) {
                click("Экспортировать")
                onNodeWithText("Не удалось экспортировать правила маршрутизации.").assertExists()
                assertEquals(state.routingEditor.config, state.routingPolicyStore.loadConfig())
            }
        }
    }

    @Test
    fun `a failed log clear retains the entries and a confirmed retry clears the view and storage`() {
        content(SettingsDestination.Logs, configure = {
            desktopLogStore.append(DesktopLogStore.Level.INFO, "Desktop", "Local event")
            desktopLogEntries = desktopLogStore.readRecent()
        }) { state ->
            val original = state.desktopLogEntries
            assertTrue(original.isNotEmpty())
            if (GraphicsEnvironment.isHeadless()) {
                click("Копировать всё")
                onNodeWithText("Не удалось скопировать журнал.").assertExists()
            }
            click("Очистить")
            click("Отмена")
            assertEquals(original, state.desktopLogStore.readRecent())
            blockWrites(state.desktopLogStore.location()) {
                click("Очистить")
                click("Очистить журнал")
                awaitMessage("Не удалось очистить журнал на этом устройстве.")
                assertEquals(original, state.desktopLogEntries)
            }
            click("Очистить")
            click("Очистить журнал")
            awaitState { state.desktopLogEntries.isEmpty() }
            settle()
            onNodeWithText("Копировать всё").assertIsNotEnabled()
            assertTrue(state.desktopLogStore.readRecent().isEmpty())
            assertNull(state.desktopLogError)
        }
    }
}
