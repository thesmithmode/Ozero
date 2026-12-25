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

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsPageBehaviorTest {
    @Test
    fun `expert settings expose every engine and route destinations through callbacks`() = runComposeUiTest {
        val selectedEngines = mutableStateListOf<String?>()
        val destinations = mutableStateListOf<SettingsDestination>()
        var splitTunnelOpened = 0
        var autoStartChanges = 0

        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = rememberScrollState(),
                    appearance = DesktopSettingsAppearance(),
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
                    onOpenSplitTunnel = { splitTunnelOpened++ },
                    onNavigate = destinations::add,
                )
            }
        }

        onNodeWithText("Режим интерфейса").assertDoesNotExist()
        onNodeWithText("Настройки прочитаны частично").assertIsDisplayed()
        val modeBounds = onNodeWithText("Авто").performScrollTo().fetchSemanticsNode().boundsInRoot
        onNodeWithText("ByeDPI").performScrollTo().performClick()
        onNodeWithText("Экспорт / Импорт").performScrollTo().performClick()
        onNodeWithText("Серверы / Double-hop").assertDoesNotExist()
        onNodeWithText("Цепочка sing-box").performScrollTo().performClick()
        onNodeWithText("Раздельное туннелирование").performScrollTo().performClick()
        onNodeWithText("История сессий").performScrollTo().performClick()
        // Android has no theme section (OzeroTheme is always dark); the language row takes the same full width.
        onNodeWithText("Тема оформления").assertDoesNotExist()
        onNodeWithText("Светлая").assertDoesNotExist()
        val languageBounds = onNodeWithText("Язык").performScrollTo().fetchSemanticsNode().boundsInRoot
        assertEquals(modeBounds.left, languageBounds.left)
        onNodeWithText("Язык").performClick()

        runOnIdle {
            assertEquals(listOf("BYEDPI"), selectedEngines)
            assertEquals(
                listOf(
                    SettingsDestination.Backup,
                    SettingsDestination.Singbox,
                    SettingsDestination.TrafficStats,
                    SettingsDestination.Language,
                ),
                destinations,
            )
            assertEquals(1, splitTunnelOpened)
            assertEquals(0, autoStartChanges)
        }
    }

    @Test
    fun `auto mode remains available and unavailable autostart stays disabled`() = runComposeUiTest {
        val destinations = mutableStateListOf<SettingsDestination>()
        var autoStartChanges = 0

        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = rememberScrollState(),
                    appearance = DesktopSettingsAppearance(),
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
                    onOpenSplitTunnel = {},
                    onNavigate = destinations::add,
                )
            }
        }

        onNodeWithText("Auto-режим").performScrollTo().assertIsDisplayed()
        onNodeWithText("Автозапуск при загрузке").performScrollTo().assertIsDisplayed()
        onNodeWithText("Не удалось сохранить автозапуск").performScrollTo().assertIsDisplayed()
        val toggles = onAllNodes(isToggleable())
        // IPv6, autostart and the Android Killswitch switch (fixed on desktop, see DesktopKillSwitchRow).
        assertEquals(3, toggles.fetchSemanticsNodes().size)
        toggles[1].performScrollTo().assertIsNotEnabled()
        toggles[2].performScrollTo().assertIsNotEnabled()
        runOnIdle {
            assertEquals(emptyList<SettingsDestination>(), destinations)
            assertEquals(0, autoStartChanges)
        }
    }
}
