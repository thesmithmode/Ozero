package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.ozero.app.urnetwork.UrnetworkBalanceRepository
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkWindowType
import ru.ozero.engineurnetwork.allowDirect
import ru.ozero.engineurnetwork.fixedIpSize
import ru.ozero.engineurnetwork.provideNetworkMode
import ru.ozero.engineurnetwork.setAllowDirect
import ru.ozero.engineurnetwork.setFixedIpSize
import ru.ozero.engineurnetwork.setProvideNetworkMode
import ru.ozero.engineurnetwork.setWindowType
import ru.ozero.engineurnetwork.windowType
import java.io.IOException
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class UrnetworkEngineSettingsViewModel @Inject constructor(
    private val bridge: UrnetworkSdkBridge,
    private val configStore: UrnetworkConfigStore,
    private val tunnelController: TunnelController,
    private val balanceRepository: UrnetworkBalanceRepository,
) : ViewModel() {

    private enum class Setting { PROVIDE_NETWORK, WINDOW_TYPE, FIXED_IP, DIRECT }

    private val failedSettings = mutableSetOf<Setting>()
    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()

    private fun usesUrnetwork(state: TunnelState): Boolean = when (state) {
        is TunnelState.Connecting -> state.engineId == EngineId.URNETWORK
        is TunnelState.Connected -> state.engineId == EngineId.URNETWORK
        else -> false
    }

    val isUrnetworkActive: StateFlow<Boolean> = tunnelController.state
        .map(::usesUrnetwork)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val windowType: StateFlow<UrnetworkWindowType> = configStore.windowType()
        .stateIn(viewModelScope, SharingStarted.Eagerly, UrnetworkWindowType.AUTO)

    val fixedIpSize: StateFlow<Boolean> = configStore.fixedIpSize()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val allowDirect: StateFlow<Boolean> = configStore.allowDirect()
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val provideNetworkMode: StateFlow<UrnetworkProvideNetworkMode> = configStore.provideNetworkMode()
        .stateIn(viewModelScope, SharingStarted.Eagerly, UrnetworkProvideNetworkMode.WIFI)

    val insufficientBalance: StateFlow<Boolean> = bridge.contractStatus()
        .map { it.insufficientBalance && !it.premium }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(POLLER_KEEP_ALIVE_MS), false)

    val sharedTrafficBytes: StateFlow<Long> = isUrnetworkActive.flatMapLatest { active ->
        if (active) {
            flow {
                var last = 0L
                while (true) {
                    last = runCatching { bridge.unpaidByteCount() }.getOrDefault(last)
                    emit(last)
                    delay(SHARED_TRAFFIC_POLL_MS)
                }
            }.distinctUntilChanged()
        } else {
            flowOf(0L)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(POLLER_KEEP_ALIVE_MS), 0L)

    private val balancePollTicker = flow {
        while (currentCoroutineContext().isActive) {
            emit(Unit)
            delay(BALANCE_POLL_INTERVAL_MS)
        }
    }.onEach { runCatching { balanceRepository.refresh() } }

    val balanceState: StateFlow<UrnetworkBalanceState> = combine(
        balanceRepository.state,
        balancePollTicker,
    ) { state, _ -> state }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(POLLER_KEEP_ALIVE_MS),
            initialValue = balanceRepository.state.value,
        )

    fun selectProvideNetworkMode(value: UrnetworkProvideNetworkMode) {
        saveSetting(Setting.PROVIDE_NETWORK, { configStore.setProvideNetworkMode(value) }) {
            if (usesUrnetwork(tunnelController.state.value)) {
                runCatching { bridge.setProvideNetworkMode(value) }
            }
        }
    }

    fun selectWindowType(value: UrnetworkWindowType) {
        saveSetting(Setting.WINDOW_TYPE, { configStore.setWindowType(value) }, ::applyCurrentProfile)
    }

    fun toggleFixedIpSize(value: Boolean) {
        saveSetting(Setting.FIXED_IP, { configStore.setFixedIpSize(value) }, ::applyCurrentProfile)
    }

    fun toggleAllowDirect(value: Boolean) {
        saveSetting(Setting.DIRECT, { configStore.setAllowDirect(value) }, ::applyCurrentProfile)
    }

    private fun saveSetting(setting: Setting, write: suspend () -> Unit, onSaved: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                write()
            } catch (_: IOException) {
                failedSettings.add(setting)
                _saveFailed.value = true
                return@launch
            }
            failedSettings.remove(setting)
            _saveFailed.value = failedSettings.isNotEmpty()
            onSaved()
        }
    }

    private suspend fun applyCurrentProfile() {
        if (!usesUrnetwork(tunnelController.state.value)) return
        val current = configStore.config().first()
        if (usesUrnetwork(tunnelController.state.value)) {
            runCatching { bridge.applyPerformanceProfile(current.windowType, current.fixedIpSize, current.allowDirect) }
        }
    }

    companion object {
        private const val POLLER_KEEP_ALIVE_MS = 5_000L
        private const val SHARED_TRAFFIC_POLL_MS = 10_000L
        private const val BALANCE_POLL_INTERVAL_MS = 30_000L
    }
}
