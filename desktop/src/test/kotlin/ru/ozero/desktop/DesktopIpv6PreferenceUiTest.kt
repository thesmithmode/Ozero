package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalTestApi::class)
class DesktopIpv6PreferenceUiTest {
    @Test
    fun `IPv6 preference remains editable when selected engine does not route IPv6`() = runComposeUiTest {
        val toggledValues = mutableListOf<Boolean>()
        var savedPreference by mutableStateOf(true)
        val unavailableSummary =
            "Выбранный движок не маршрутизирует IPv6 через VPN. " +
                "Переключатель сохраняет настройку только для движков с поддержкой IPv6."

        val settingsScrollState = LazyListState()
        setContent {
            SettingsPage(
                scrollState = settingsScrollState,
                appearance = DesktopSettingsAppearance(),
                manualEngineId = "OPERA",
                onManualEngineSelect = {},
                autoStartEnabled = false,
                autoStartUnavailableReason = null,
                autoStartError = null,
                onAutoStartToggle = {},
                networkSettings = DesktopNetworkSettings(
                    ipv6 = DesktopIpv6Settings(
                        enabled = savedPreference,
                        available = false,
                        onToggle = { enabled ->
                            toggledValues.add(enabled)
                            savedPreference = enabled
                        },
                    ),
                    dnsPresetId = "google",
                ),
                preferencesError = null,
                onOpenSplitTunnel = {},
                onNavigate = {},
            )
        }

        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText(unavailableSummary),
        )
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithTag("desktop-ipv6-toggle"),
        ).assertIsEnabled().assertIsOn().performClick()
        onNodeWithTag("desktop-ipv6-toggle").assertIsOff().performClick()
        onNodeWithTag("desktop-ipv6-toggle").assertIsOn()

        runOnIdle {
            assertEquals(listOf(false, true), toggledValues)
            assertEquals(true, savedPreference)
        }
    }

    @Test
    fun `IPv6 control stays fixed while VPN is active and unlocks after disconnect`() = runComposeUiTest {
        var active by mutableStateOf(true)
        var enabled by mutableStateOf(true)
        val settingsScrollState = LazyListState()
        setContent {
            SettingsPage(
                scrollState = settingsScrollState,
                appearance = DesktopSettingsAppearance(),
                manualEngineId = null,
                onManualEngineSelect = {},
                autoStartEnabled = false,
                autoStartUnavailableReason = null,
                autoStartError = null,
                onAutoStartToggle = {},
                networkSettings = DesktopNetworkSettings(
                    ipv6 = DesktopIpv6Settings(
                        enabled = enabled,
                        available = true,
                        onToggle = { enabled = it },
                        editable = !active,
                    ),
                    dnsPresetId = "google",
                ),
                preferencesError = null,
                onOpenSplitTunnel = {},
                onNavigate = {},
            )
        }
        val toggle = scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithTag("desktop-ipv6-toggle"),
        )
        toggle.assertIsOn().assertIsNotEnabled()
        onNodeWithText("Изменение доступно после остановки VPN и завершения операций.").assertExists()
        runOnIdle { active = false }
        toggle.assertIsEnabled().performClick().assertIsOff()
    }
}
