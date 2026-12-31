package ru.ozero.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.ozero.app.ui.components.moveTransportPriority
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import java.io.IOException
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repository: SettingsRepository,
) : ViewModel() {

    val uiState: StateFlow<SettingsUiState> =
        repository.settings
            .map<_, SettingsUiState> { SettingsUiState.Content(it) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                initialValue = SettingsUiState.Loading,
            )

    private fun save(write: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                write()
            } catch (_: IOException) {
                PersistentLoggers.warn("SettingsViewModel", "settings write failed")
            }
        }
    }

    fun onSplitModeChange(mode: SplitTunnelMode) {
        save { repository.setSplitMode(mode) }
    }

    fun onIpv6Toggle(enabled: Boolean) {
        save { repository.setIpv6Enabled(enabled) }
    }

    fun onAutoStartToggle(enabled: Boolean) {
        save { repository.setAutoStart(enabled) }
    }

    fun onTrafficModeSelect(mode: TrafficMode) {
        save { repository.setTrafficMode(mode) }
    }

    fun onKillswitchToggle(enabled: Boolean) {
        save { repository.setKillswitchEnabled(enabled) }
    }

    fun onAlwaysOnBannerDismissed() {
        save { repository.setAlwaysOnBannerDismissed(true) }
    }

    fun onWarpTransportSelect(engine: EngineId) {
        save { repository.setWarpTransport(engine) }
    }

    fun onManualEngineSelect(engine: EngineId?) {
        save { repository.setManualEngine(engine) }
    }

    fun onUiLocaleSelect(tag: String?) {
        save {
            repository.setUiLocaleTag(tag)
            LocaleApplier.apply(tag)
        }
    }

    fun onMoveAutoPriority(current: List<EngineId>, engine: EngineId, delta: Int) {
        val next = moveTransportPriority(current, engine, delta)
        if (next == current) return
        save { repository.setEngineAutoPriority(next) }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
