package ru.ozero.app.ui.settings.engines.singbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.settings.SettingsRepository
import javax.inject.Inject

internal fun canChangeByeDpiChain(enabled: Boolean, available: Boolean, idle: Boolean): Boolean =
    idle && (!enabled || available)

internal data class ByeDpiChainState(
    val enabled: Boolean = false,
    val available: Boolean = false,
    val idle: Boolean = false,
)

internal fun initialByeDpiChainState() = ByeDpiChainState(available = true)

@HiltViewModel
class ByeDpiChainViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val tunnel: TunnelController,
    engines: Set<@JvmSuppressWildcards EnginePlugin>,
) : ViewModel() {
    private val available = engines.any {
        it.id == EngineId.BYEDPI && it.capabilities.providesLocalSocksWithoutUpstream
    } &&
        engines.any { it.id == EngineId.SINGBOX && it.capabilities.supportsUpstreamSocks }

    internal val state = combine(settings.settings, tunnel.state) { settings, tunnelState ->
        ByeDpiChainState(settings.singboxUseByeDpiUpstream, available, tunnelState is TunnelState.Idle)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initialByeDpiChainState())

    fun setEnabled(enabled: Boolean) {
        if (!canChangeByeDpiChain(enabled, available, tunnel.state.value is TunnelState.Idle)) return
        viewModelScope.launch {
            if (canChangeByeDpiChain(enabled, available, tunnel.state.value is TunnelState.Idle)) {
                settings.setSingboxUseByeDpiUpstream(enabled)
            }
        }
    }
}
