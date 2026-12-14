package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_SELECTABLE_ENGINE_IDS
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopEngineOption

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsSelectionCoverageMatrixTest {
    @Test
    fun `app mode options update selection and expert-only auto mode visibility`() = runComposeUiTest {
        val selectedModes = mutableStateListOf<DesktopAppMode>()
        var selectedMode by mutableStateOf(DesktopAppMode.SIMPLE)

        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = rememberScrollState(),
                    appearance = appearance(appMode = selectedMode) {
                        selectedModes += it
                        selectedMode = it
                    },
                    manualEngineId = null,
                    onManualEngineSelect = {},
                    autoStartEnabled = false,
                    autoStartUnavailableReason = null,
                    autoStartError = null,
                    onAutoStartToggle = {},
                    networkSettings = networkSettings(),
                    preferencesError = null,
                    onOpenServers = {},
                    onOpenSplitTunnel = {},
                    onNavigate = {},
                )
            }
        }

        onNodeWithText("Auto-режим").assertDoesNotExist()
        onNodeWithText(DesktopAppMode.EXPERT.title).performScrollTo().performClick()
        onNodeWithText("Auto-режим").performScrollTo().assertIsDisplayed()
        onNodeWithText(DesktopAppMode.SIMPLE.title).performScrollTo().performClick()
        onNodeWithText("Auto-режим").assertDoesNotExist()
        assertEquals(listOf(DesktopAppMode.EXPERT, DesktopAppMode.SIMPLE), selectedModes)
    }

    @Test
    fun `all selectable engine options can be chosen and unavailable engines stay disabled`() = runComposeUiTest {
        val selections = mutableStateListOf<String?>()
        var selectedEngine by mutableStateOf<String?>(null)
        val settingsScrollState = ScrollState(0)

        setContent {
            OzeroDesktopTheme {
                SettingsPage(
                    scrollState = settingsScrollState,
                    appearance = appearance(),
                    manualEngineId = selectedEngine,
                    onManualEngineSelect = { engine ->
                        selections += engine
                        selectedEngine = engine
                    },
                    autoStartEnabled = false,
                    autoStartUnavailableReason = null,
                    autoStartError = null,
                    onAutoStartToggle = {},
                    networkSettings = networkSettings(),
                    preferencesError = null,
                    onOpenServers = {},
                    onOpenSplitTunnel = {},
                    onNavigate = {},
                )
            }
        }

        val autoChoice = onNodeWithTag("desktop-settings-engine-auto")
        scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, autoChoice)
        autoChoice.assertIsDisplayed().assert(hasText("Авто"))
        autoChoice.performClick()
        // MASQUE has no row of its own: it is the second transport of the single WARP row.
        val rows = DESKTOP_SELECTABLE_ENGINE_IDS - DesktopEngineOption.MASQUE.name
        onNodeWithTag("desktop-settings-engine-masque").assertDoesNotExist()
        rows.forEach { engineId ->
            val engine = DesktopEngineOption.valueOf(engineId)
            val engineChoice = onNodeWithTag("desktop-settings-engine-${engineId.lowercase()}")
            scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, engineChoice)
            engineChoice.assertIsDisplayed().assert(hasText(engine.displayName))
            engineChoice.performClick()
        }
        DesktopEngineOption.entries.filter { it.name !in DESKTOP_SELECTABLE_ENGINE_IDS }.forEach { engine ->
            val unavailableChoice = onNodeWithTag("desktop-settings-engine-${engine.name.lowercase()}")
            scrollToTarget(settingsScrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, unavailableChoice)
            unavailableChoice.assertIsDisplayed().assert(hasText(engine.displayName))
            unavailableChoice.assertIsNotEnabled()
        }

        assertEquals(listOf(null) + rows, selections)
        assertEquals(rows.last(), selectedEngine)
    }

    private fun appearance(
        appMode: DesktopAppMode = DesktopAppMode.EXPERT,
        onModeSelected: (DesktopAppMode) -> Unit = {},
    ) = DesktopSettingsAppearance(
        appMode = appMode,
        onAppModeSelected = onModeSelected,
    )

    private fun networkSettings() = DesktopNetworkSettings(
        ipv6 = DesktopIpv6Settings(enabled = false, available = true, onToggle = {}),
        dnsPresetId = "cf",
    )
}
