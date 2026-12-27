package ru.ozero.desktop

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

internal class DesktopAppNavigationState {
    val selectedTabState: MutableState<DesktopTab> = mutableStateOf(DesktopTab.Home)
    val settingsDestinationState: MutableState<SettingsDestination?> = mutableStateOf(null)

    var revision: Long = 0
        private set

    private var settingsSource = DesktopTab.Settings
    private var returnToSettings = false

    fun back() {
        revision++
        if (selectedTabState.value == DesktopTab.Settings && settingsDestinationState.value != null) {
            settingsDestinationState.value = null
            selectedTabState.value = settingsSource
        } else if (returnToSettings) {
            returnToSettings = false
            selectedTabState.value = DesktopTab.Settings
        } else {
            selectedTabState.value = DesktopTab.Home
        }
    }

    fun openTab(tab: DesktopTab) {
        revision++
        returnToSettings = false
        selectedTabState.value = tab
        settingsDestinationState.value = null
    }

    fun openSettingsTab(tab: DesktopTab) {
        openTab(tab)
        returnToSettings = true
    }

    fun openSettingsDestination(destination: SettingsDestination) {
        revision++
        settingsSource = DesktopTab.Settings
        settingsDestinationState.value = destination
    }

    fun openDestinationFromCurrentTab(destination: SettingsDestination) {
        revision++
        settingsSource = selectedTabState.value
        settingsDestinationState.value = destination
        selectedTabState.value = DesktopTab.Settings
    }

    fun openHomeDestination(destination: SettingsDestination) {
        revision++
        returnToSettings = false
        settingsSource = DesktopTab.Home
        settingsDestinationState.value = destination
        selectedTabState.value = DesktopTab.Settings
    }

    fun openHomeEngineSettings(engineId: String) {
        desktopHomeEngineSettingsDestination(engineId)?.let(::openHomeDestination)
    }

    fun selectDockTab(tab: DesktopTab, manualEngineId: String?) {
        revision++
        val target = desktopNavigationTarget(tab, manualEngineId)
        returnToSettings = false
        settingsSource = selectedTabState.value
        selectedTabState.value = target.first
        settingsDestinationState.value = target.second
    }
}
