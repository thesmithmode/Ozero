package ru.ozero.desktop

import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopColorMode

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsPageDestinationMatrixTest {
    @Test
    fun `settings navigation rows dispatch every destination`() = runComposeUiTest {
        val destinations = mutableStateListOf<SettingsDestination>()
        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = rememberScrollState(),
                    appearance = appearance(DesktopAppMode.EXPERT),
                    manualEngineId = null,
                    onManualEngineSelect = {},
                    autoStartEnabled = false,
                    autoStartUnavailableReason = null,
                    autoStartError = null,
                    onAutoStartToggle = {},
                    networkSettings = networkSettings(available = true),
                    preferencesError = null,
                    onOpenServers = {},
                    onOpenSplitTunnel = {},
                    onNavigate = destinations::add,
                )
            }
        }

        onNodeWithText("Auto-режим").performScrollTo().performClick()
        onNodeWithText("ByeDPI args").performScrollTo().performClick()
        onNodeWithTag(DesktopSettingsNavTestTags.URNETWORK).performScrollTo().performClick()
        onNodeWithTag(DesktopSettingsNavTestTags.WARP).performScrollTo().performClick()
        onNodeWithTag(DesktopSettingsNavTestTags.MASQUE).performScrollTo().performClick()
        onAllNodesWithText("MasterDNS")[1].performScrollTo().performClick()
        onAllNodesWithText("FPTN")[1].performScrollTo().performClick()
        onNodeWithTag(DesktopSettingsNavTestTags.SINGBOX).performScrollTo().performClick()
        onAllNodesWithText("Telegram WSS")[1].performScrollTo().performClick()
        onAllNodesWithText("Opera Proxy")[1].performScrollTo().performClick()
        onAllNodesWithText("gfVPN")[1].performScrollTo().performClick()
        onNodeWithText("DNS для TUN").performScrollTo().performClick()
        onNodeWithText("Статистика трафика").performScrollTo().performClick()
        onNodeWithText("Экспорт / Импорт").performScrollTo().performClick()
        onNodeWithText("Логи").performScrollTo().performClick()
        onAllNodesWithText("О приложении")[1].performScrollTo().performClick()

        runOnIdle {
            assertEquals(
                listOf(
                    SettingsDestination.AutoMode,
                    SettingsDestination.ByeDpi,
                    SettingsDestination.Urnetwork,
                    SettingsDestination.Warp,
                    SettingsDestination.Masque,
                    SettingsDestination.MasterDns,
                    SettingsDestination.Fptn,
                    SettingsDestination.Singbox,
                    SettingsDestination.TelegramWss,
                    SettingsDestination.Opera,
                    SettingsDestination.GfVpn,
                    SettingsDestination.Dns,
                    SettingsDestination.TrafficStats,
                    SettingsDestination.Backup,
                    SettingsDestination.Logs,
                    SettingsDestination.About,
                ),
                destinations,
            )
        }
    }

    @Test
    fun `selectable engines expose current and unavailable states`() = runComposeUiTest {
        val selectedEngines = mutableStateListOf<String?>()
        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = rememberScrollState(),
                    appearance = appearance(DesktopAppMode.SIMPLE),
                    manualEngineId = "WARP",
                    onManualEngineSelect = selectedEngines::add,
                    autoStartEnabled = false,
                    autoStartUnavailableReason = "Autostart not available",
                    autoStartError = null,
                    onAutoStartToggle = {},
                    networkSettings = networkSettings(available = false),
                    preferencesError = "Preferences warning",
                    onOpenServers = {},
                    onOpenSplitTunnel = {},
                    onNavigate = {},
                )
            }
        }

        onNodeWithTag("desktop-settings-engine-warp").assertIsDisplayed()
        onNodeWithTag("desktop-settings-engine-warp").assertIsSelected()
        onNodeWithTag("desktop-settings-engine-auto").assertIsNotSelected()
        onNodeWithTag("desktop-settings-engine-gfvpn").assertIsNotEnabled()
        onNodeWithTag("desktop-settings-engine-tgwss").assertIsNotEnabled()
        onNodeWithText("Auto-режим").assertDoesNotExist()
        onNodeWithText("Выбранный движок не маршрутизирует IPv6 через VPN", substring = true).assertExists()
        onNodeWithText("Preferences warning").performScrollTo().assertIsDisplayed()
    }

    private fun appearance(mode: DesktopAppMode) = DesktopSettingsAppearance(
        appMode = mode,
        onAppModeSelected = {},
        colorMode = DesktopColorMode.SYSTEM,
        colorModeSaveError = null,
        onColorModeSelected = {},
    )

    private fun networkSettings(available: Boolean) = DesktopNetworkSettings(
        ipv6 = DesktopIpv6Settings(enabled = false, available = available, onToggle = {}),
        dnsPresetId = "cf",
    )
}
