package ru.ozero.desktop

import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopColorMode

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsPageBehaviorTest {
    @Test
    fun `expert settings expose every engine and route destinations through callbacks`() = runComposeUiTest {
        val selectedModes = mutableStateListOf<DesktopAppMode>()
        val selectedColors = mutableStateListOf<DesktopColorMode>()
        val selectedEngines = mutableStateListOf<String?>()
        val destinations = mutableStateListOf<SettingsDestination>()
        var serversOpened = 0
        var splitTunnelOpened = 0
        var autoStartChanges = 0

        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = rememberScrollState(),
                    appearance = DesktopSettingsAppearance(
                        appMode = DesktopAppMode.EXPERT,
                        onAppModeSelected = selectedModes::add,
                        colorMode = DesktopColorMode.DARK,
                        colorModeSaveError = "Не удалось сохранить оформление",
                        onColorModeSelected = selectedColors::add,
                    ),
                    manualEngineId = null,
                    onManualEngineSelect = selectedEngines::add,
                    autoStartEnabled = false,
                    autoStartUnavailableReason = null,
                    autoStartError = null,
                    onAutoStartToggle = { autoStartChanges++ },
                    networkSettings = DesktopNetworkSettings(
                        ipv6 = DesktopIpv6Settings(enabled = false, available = true, onToggle = {}),
                        dnsPresetId = "cf",
                    ),
                    preferencesError = "Настройки прочитаны частично",
                    onOpenServers = { serversOpened++ },
                    onOpenSplitTunnel = { splitTunnelOpened++ },
                    onNavigate = destinations::add,
                )
            }
        }

        onNodeWithText("Режим интерфейса").assertIsDisplayed()
        val modeBounds = onNodeWithText("Экспертный").performScrollTo().fetchSemanticsNode().boundsInRoot
        onNodeWithText("Экспертный").performClick()
        onNodeWithText("ByeDPI").performScrollTo().performClick()
        onNodeWithText("Экспорт / Импорт").performScrollTo().performClick()
        onNodeWithText("Серверы / Double-hop").performScrollTo().performClick()
        onNodeWithText("Раздельное туннелирование").performScrollTo().performClick()
        onNodeWithText("История сессий").performScrollTo().performClick()
        val themeBounds = onNodeWithText("Светлая").performScrollTo().fetchSemanticsNode().boundsInRoot
        assertEquals(modeBounds.left, themeBounds.left)
        assertEquals(modeBounds.right, themeBounds.right)
        onNodeWithText("Светлая").performClick()
        onNodeWithText("Не удалось сохранить оформление").performScrollTo().assertIsDisplayed()

        runOnIdle {
            assertEquals(listOf(DesktopAppMode.EXPERT), selectedModes)
            assertEquals(listOf("BYEDPI"), selectedEngines)
            assertEquals(listOf(DesktopColorMode.LIGHT), selectedColors)
            assertEquals(listOf(SettingsDestination.Backup, SettingsDestination.TrafficStats), destinations)
            assertEquals(1, serversOpened)
            assertEquals(1, splitTunnelOpened)
            assertEquals(0, autoStartChanges)
        }
    }

    @Test
    fun `simple mode hides auto mode shortcut and unavailable autostart stays disabled`() = runComposeUiTest {
        val destinations = mutableStateListOf<SettingsDestination>()
        var autoStartChanges = 0

        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = rememberScrollState(),
                    appearance = DesktopSettingsAppearance(
                        appMode = DesktopAppMode.SIMPLE,
                        onAppModeSelected = {},
                        colorMode = DesktopColorMode.SYSTEM,
                        colorModeSaveError = null,
                        onColorModeSelected = {},
                    ),
                    manualEngineId = "GFVPN",
                    onManualEngineSelect = {},
                    autoStartEnabled = true,
                    autoStartUnavailableReason = "Автозапуск недоступен в этой среде",
                    autoStartError = "Не удалось сохранить автозапуск",
                    onAutoStartToggle = { autoStartChanges++ },
                    networkSettings = DesktopNetworkSettings(
                        ipv6 = DesktopIpv6Settings(enabled = true, available = false, onToggle = {}),
                        dnsPresetId = "google",
                    ),
                    preferencesError = null,
                    onOpenServers = {},
                    onOpenSplitTunnel = {},
                    onNavigate = destinations::add,
                )
            }
        }

        onNodeWithText("Auto-режим").assertDoesNotExist()
        onNodeWithText("Автозапуск при загрузке").performScrollTo().assertIsDisplayed()
        onNodeWithText("Не удалось сохранить автозапуск").performScrollTo().assertIsDisplayed()
        val toggles = onAllNodes(isToggleable())
        assertEquals(2, toggles.fetchSemanticsNodes().size)
        toggles[1].performScrollTo().assertIsNotEnabled()
        runOnIdle {
            assertEquals(emptyList<SettingsDestination>(), destinations)
            assertEquals(0, autoStartChanges)
        }
    }
}
