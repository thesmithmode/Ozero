package ru.ozero.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_SELECTABLE_ENGINE_IDS
import ru.ozero.desktop.settings.DesktopEngineOption

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsSelectionCoverageMatrixTest {
    @Test
    fun `settings expose auto mode without interface mode selection`() = runComposeUiTest {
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
                    networkSettings = networkSettings(),
                    preferencesError = null,
                    onBack = {},
                    onOpenSplitTunnel = {},
                    onNavigate = { destinations += it },
                )
            }
        }

        onNodeWithText("Режим интерфейса").assertDoesNotExist()
        onNodeWithText("Простой").assertDoesNotExist()
        onNodeWithText("Экспертный").assertDoesNotExist()
        scrollToTarget(
            settingsScrollState,
            DesktopSettingsNavTestTags.SCROLL_CONTAINER,
            onNodeWithText("Auto-режим"),
        ).assertIsDisplayed().performClick()
        assertEquals(listOf(SettingsDestination.AutoMode), destinations)
    }

    @Test
    fun `package with gfVPN support exposes all selectable engines`() = assertEngineMatrix(true)

    @Test
    fun `package without gfVPN keeps its settings choice visible but disabled`() = assertEngineMatrix(false)

    @Test
    fun `visible WARP setting preserves a saved MASQUE engine id`() = runComposeUiTest {
        val selections = mutableListOf<String?>()
        val settingsScrollState = LazyListState()
        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = settingsScrollState,
                    appearance = DesktopSettingsAppearance(),
                    manualEngineId = DesktopEngineOption.MASQUE.name,
                    onManualEngineSelect = selections::add,
                    autoStartEnabled = false,
                    autoStartUnavailableReason = null,
                    autoStartError = null,
                    onAutoStartToggle = {},
                    networkSettings = networkSettings(),
                    preferencesError = null,
                    onBack = {},
                    onOpenSplitTunnel = {},
                    onNavigate = {},
                )
            }
        }
        val warp = onNodeWithTag("desktop-settings-engine-warp")
        scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, warp)
        warp.assertIsSelected().performClick()
        assertEquals(listOf(DesktopEngineOption.MASQUE.name), selections)
        onNodeWithTag("desktop-settings-engine-masque").assertDoesNotExist()
    }

    private fun assertEngineMatrix(gfVpnSupported: Boolean) = runComposeUiTest {
        val selections = mutableStateListOf<String?>()
        var selectedEngine by mutableStateOf<String?>(null)
        val settingsScrollState = LazyListState()

        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = settingsScrollState,
                    appearance = DesktopSettingsAppearance(),
                    manualEngineId = selectedEngine,
                    onManualEngineSelect = { engine ->
                        selections += engine
                        selectedEngine = engine
                    },
                    autoStartEnabled = false,
                    autoStartUnavailableReason = null,
                    autoStartError = null,
                    onAutoStartToggle = {},
                    networkSettings = networkSettings().copy(gfVpnSupported = gfVpnSupported),
                    preferencesError = null,
                    onBack = {},
                    onOpenSplitTunnel = {},
                    onNavigate = {},
                )
            }
        }

        val autoChoice = onNodeWithTag("desktop-settings-engine-auto")
        scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, autoChoice)
        autoChoice.assertIsDisplayed().assert(hasText("Авто"))
        autoChoice.performClick()
        val rows = DESKTOP_SELECTABLE_ENGINE_IDS.filter {
            it != DesktopEngineOption.MASQUE.name && (gfVpnSupported || it != DesktopEngineOption.GFVPN.name)
        }
        onNodeWithTag("desktop-settings-engine-masque").assertDoesNotExist()
        rows.forEach { engineId ->
            val engine = DesktopEngineOption.valueOf(engineId)
            val engineChoice = onNodeWithTag("desktop-settings-engine-${engineId.lowercase()}")
            scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, engineChoice)
            engineChoice.assertIsDisplayed().assert(hasText(engine.displayName))
            engineChoice.assertIsEnabled().performClick()
        }
        onNodeWithTag("desktop-settings-engine-tgwss").assertDoesNotExist()
        ru.ozero.desktop.settings.desktopVisibleEngines.filter { it.name !in rows }.forEach { engine ->
            val unavailableChoice = onNodeWithTag("desktop-settings-engine-${engine.name.lowercase()}")
            scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, unavailableChoice)
            unavailableChoice.assertIsDisplayed().assert(hasText(engine.displayName))
            unavailableChoice.assertIsNotEnabled()
        }

        val note = onNodeWithText("gfVPN v2 на ПК пока доступен только в Linux x64 / Windows x64")
        if (gfVpnSupported) {
            note.assertDoesNotExist()
        } else {
            scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, note).assertIsDisplayed()
        }
        assertEquals(listOf(null) + rows, selections)
        assertEquals(rows.last(), selectedEngine)
    }

    private fun networkSettings() = DesktopNetworkSettings(
        ipv6 = DesktopIpv6Settings(enabled = false, available = true, onToggle = {}),
        dnsPresetId = "cf",
    )
}
