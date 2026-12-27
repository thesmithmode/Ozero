package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsPageDestinationMatrixTest {
    @Test
    fun `settings navigation rows dispatch every destination`() = runComposeUiTest {
        val destinations = mutableStateListOf<SettingsDestination>()
        val settingsScrollState = LazyListState()
        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = settingsScrollState,
                    appearance = DesktopSettingsAppearance(),
                    manualEngineId = null,
                    onManualEngineSelect = {},
                    autoStartEnabled = false,
                    autoStartUnavailableReason = null,
                    autoStartError = null,
                    onAutoStartToggle = {},
                    networkSettings = networkSettings(available = true),
                    preferencesError = null,
                    onOpenSplitTunnel = {},
                    onNavigate = destinations::add,
                )
            }
        }

        onNodeWithText("Серверы / Double-hop").assertDoesNotExist()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Цепочка sing-box"),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Auto-режим"),
        ).performClick()
        val engineRows = listOf(
            "settings_byedpi_engine_row",
            "settings_urnetwork_row",
            "settings_warp_row",
            "settings_fptn_row",
            "settings_singbox_row",
            "settings_opera_row",
            "settings_gfvpn_row",
        ).map { onNodeWithTag(it) }
        scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, engineRows.first())
        onNodeWithTag("settings_masque_row").assertDoesNotExist()
        onNodeWithTag("settings_tgwss_row").assertDoesNotExist()
        onNodeWithText("Telegram WSS").assertDoesNotExist()
        val positions = engineRows.map { it.fetchSemanticsNode().positionInRoot.y }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
        engineRows.forEach {
            scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, it).performClick()
        }
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("DNS для TUN"),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("История сессий"),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Экспорт / Импорт"),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithTag(DesktopSettingsNavTestTags.LANGUAGE),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Логи"),
        ).performClick()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onAllNodesWithText("О приложении")[1],
        ).performClick()

        runOnIdle {
            assertEquals(
                listOf(
                    SettingsDestination.Singbox,
                    SettingsDestination.AutoMode,
                    SettingsDestination.ByeDpi,
                    SettingsDestination.Urnetwork,
                    SettingsDestination.Warp,
                    SettingsDestination.Fptn,
                    SettingsDestination.Singbox,
                    SettingsDestination.Opera,
                    SettingsDestination.GfVpn,
                    SettingsDestination.Dns,
                    SettingsDestination.TrafficStats,
                    SettingsDestination.Backup,
                    SettingsDestination.Language,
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
        val gfVpnSupported = androidx.compose.runtime.mutableStateOf(true)
        val settingsScrollState = LazyListState()
        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = settingsScrollState,
                    appearance = DesktopSettingsAppearance(),
                    manualEngineId = "WARP",
                    onManualEngineSelect = selectedEngines::add,
                    autoStartEnabled = false,
                    autoStartUnavailableReason = "Autostart not available",
                    autoStartError = null,
                    onAutoStartToggle = {},
                    networkSettings = networkSettings(available = false).copy(gfVpnSupported = gfVpnSupported.value),
                    preferencesError = "Preferences warning",
                    onOpenSplitTunnel = {},
                    onNavigate = {},
                )
            }
        }

        onNodeWithTag("desktop-settings-traffic-tun").assertIsSelected()
        onNodeWithTag("desktop-settings-traffic-proxy").assertIsNotEnabled()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithTag("desktop-settings-engine-warp"),
        ).assertIsDisplayed()
        onNodeWithTag("desktop-settings-engine-warp").assertIsSelected()
        onNodeWithTag("desktop-settings-engine-auto").assertIsNotSelected()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithTag("desktop-settings-engine-gfvpn"),
        ).assertIsEnabled().performClick()
        assertEquals(listOf<String?>("GFVPN"), selectedEngines.toList())
        gfVpnSupported.value = false
        waitForIdle()
        onNodeWithTag("desktop-settings-engine-gfvpn").assertIsNotEnabled()
        onNodeWithTag("desktop-settings-engine-warp").assertIsSelected()
        onNodeWithTag("desktop-settings-engine-tgwss").assertDoesNotExist()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Auto-режим"),
        ).assertIsDisplayed()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Выбранный движок не маршрутизирует IPv6 через VPN", substring = true),
        )
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Preferences warning"),
        ).assertIsDisplayed()
    }

    private fun networkSettings(available: Boolean) = DesktopNetworkSettings(
        ipv6 = DesktopIpv6Settings(enabled = false, available = available, onToggle = {}),
        dnsPresetId = "cf",
    )
}
