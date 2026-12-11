package ru.ozero.desktop

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

internal class DesktopAppNavigationState {
    val selectedTabState: MutableState<DesktopTab> = mutableStateOf(DesktopTab.Home)
    val settingsDestinationState: MutableState<SettingsDestination?> = mutableStateOf(null)

    private var settingsSource = DesktopTab.Settings

    fun back() {
        if (selectedTabState.value == DesktopTab.Settings && settingsDestinationState.value != null) {
            settingsDestinationState.value = null
            selectedTabState.value = settingsSource
        } else {
            selectedTabState.value = DesktopTab.Home
        }
    }

    fun openTab(tab: DesktopTab) {
        selectedTabState.value = tab
        settingsDestinationState.value = null
    }

    fun openSettingsDestination(destination: SettingsDestination) {
        settingsSource = DesktopTab.Settings
        settingsDestinationState.value = destination
    }

    fun openHomeDestination(destination: SettingsDestination) {
        settingsSource = DesktopTab.Home
        settingsDestinationState.value = destination
        selectedTabState.value = DesktopTab.Settings
    }

    fun openHomeEngineSettings(engineId: String) {
        desktopHomeEngineSettingsDestination(engineId)?.let(::openHomeDestination)
    }

    fun selectDockTab(tab: DesktopTab, manualEngineId: String?) {
        val target = desktopNavigationTarget(tab, manualEngineId)
        settingsSource = selectedTabState.value
        selectedTabState.value = target.first
        settingsDestinationState.value = target.second
    }
}
