package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_KILLSWITCH_TAG

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsPageBehaviorTest {
    @Test
    fun `expert settings expose every engine and route destinations through callbacks`() = runComposeUiTest {
        val selectedEngines = mutableStateListOf<String?>()
        val destinations = mutableStateListOf<SettingsDestination>()
        var splitTunnelOpened = 0
        var autoStartChanges = 0

        val settingsScrollState = LazyListState()
        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = settingsScrollState,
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
                    onBack = {},
                    onOpenSplitTunnel = { splitTunnelOpened++ },
                    onNavigate = destinations::add,
                )
            }
        }

        onNodeWithText("Режим интерфейса").assertDoesNotExist()
        onNodeWithText("Настройки прочитаны частично").assertIsDisplayed()
        exerciseExpertSettingsNavigation(settingsScrollState)

        runOnIdle {
            assertEquals(listOf("BYEDPI"), selectedEngines)
            assertEquals(
                listOf(
                    SettingsDestination.Backup,
                    SettingsDestination.Servers,
                    SettingsDestination.TrafficStats,
                    SettingsDestination.Language,
                ),
                destinations,
            )
            assertEquals(1, splitTunnelOpened)
            assertEquals(0, autoStartChanges)
        }
    }

    private fun ComposeUiTest.exerciseExpertSettingsNavigation(settingsScrollState: LazyListState) {
        val modeBounds = scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Авто"),
        ).fetchSemanticsNode().boundsInRoot
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("ByeDPI"),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Экспорт / Импорт"),
        ).performClick()
        onNodeWithText("Цепочка sing-box").assertDoesNotExist()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Серверы / Double-hop"),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Раздельное туннелирование"),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("История сессий"),
        ).performClick()
        // Android has no theme section (OzeroTheme is always dark); the language row takes the same full width.
        onNodeWithText("Тема оформления").assertDoesNotExist()
        onNodeWithText("Светлая").assertDoesNotExist()
        val languageBounds = scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Язык"),
        ).fetchSemanticsNode().boundsInRoot
        assertEquals(modeBounds.left, languageBounds.left)
        onNodeWithText("Язык").performClick()
    }

    @Test
    fun `auto mode remains available and unavailable autostart stays disabled`() = runComposeUiTest {
        val destinations = mutableStateListOf<SettingsDestination>()
        var autoStartChanges = 0

        val settingsScrollState = LazyListState()
        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = settingsScrollState,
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
                    onBack = {},
                    onOpenSplitTunnel = {},
                    onNavigate = destinations::add,
                )
            }
        }

        scrollToTarget(

            settingsScrollState,

            DesktopSettingsNavTestTags.SCROLL_CONTAINER,

            onNodeWithText("Auto-режим"),

        ).assertIsDisplayed()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Автозапуск при загрузке"),
        ).assertIsDisplayed()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Не удалось сохранить автозапуск"),
        ).assertIsDisplayed()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Killswitch"),
        ).assertIsDisplayed()
        onNodeWithTag(DESKTOP_KILLSWITCH_TAG).assertIsNotEnabled()
        onNodeWithText("Только в TUN: блокировать весь трафик при падении тоннеля до восстановления").assertExists()
        onNodeWithText("Защита действует", substring = true).assertDoesNotExist()
        onNodeWithText("Без активного подключения", substring = true).assertDoesNotExist()
        val disabledToggles = onAllNodes(isToggleable() and !isEnabled())
        // Autostart and Killswitch are both disabled in this configuration.
        assertEquals(2, disabledToggles.fetchSemanticsNodes().size)
        disabledToggles[0].assertIsNotEnabled()
        disabledToggles[1].assertIsNotEnabled()
        runOnIdle {
            assertEquals(emptyList<SettingsDestination>(), destinations)
            assertEquals(0, autoStartChanges)
        }
    }
}
