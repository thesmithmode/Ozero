package ru.ozero.desktop

import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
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
class DesktopIpv6PreferenceUiTest {
    @Test
    fun `IPv6 preference remains editable when selected engine does not route IPv6`() = runComposeUiTest {
        val toggledValues = mutableListOf<Boolean>()
        var savedPreference by mutableStateOf(true)
        val unavailableSummary =
            "Выбранный движок не маршрутизирует IPv6 через VPN. " +
                "Переключатель сохраняет настройку только для движков с поддержкой IPv6."

        setContent {
            SettingsPage(
                scrollState = rememberScrollState(),
                appearance = DesktopSettingsAppearance(
                    appMode = DesktopAppMode.EXPERT,
                    onAppModeSelected = {},
                    colorMode = DesktopColorMode.SYSTEM,
                    colorModeSaveError = null,
                    onColorModeSelected = {},
                ),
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
                onOpenServers = {},
                onOpenSplitTunnel = {},
                onNavigate = {},
            )
        }

        onNodeWithText(unavailableSummary).assertExists()
        onNodeWithTag("desktop-ipv6-toggle").performScrollTo().assertIsEnabled().assertIsOn().performClick()
        onNodeWithTag("desktop-ipv6-toggle").assertIsOff().performClick()
        onNodeWithTag("desktop-ipv6-toggle").assertIsOn()

        runOnIdle {
            assertEquals(listOf(false, true), toggledValues)
            assertEquals(true, savedPreference)
        }
    }
}
