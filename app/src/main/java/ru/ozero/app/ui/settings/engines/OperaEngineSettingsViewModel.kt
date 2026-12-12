package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaProxyServerCatalog
import ru.ozero.engineopera.OperaRegion
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import javax.inject.Inject

@HiltViewModel
class OperaEngineSettingsViewModel @Inject constructor(
    private val repository: SettingsRepository,
    private val serverCatalog: OperaProxyServerCatalog,
) : ViewModel() {
    data class ServerListState(
        val region: String? = null,
        val loading: Boolean = false,
        val servers: List<OperaProxyServer> = emptyList(),
        val failed: Boolean = false,
    )

    val settings = repository.settings.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsModel.DEFAULT)
    private val _servers = MutableStateFlow(ServerListState())
    val servers = _servers.asStateFlow()
    private var serverListJob: Job? = null
    private val regionWrites = Mutex()

    fun setAutoEnabled(enabled: Boolean) {
        viewModelScope.launch { repository.setOperaAutoEnabled(enabled) }
    }

    fun selectRegion(region: String) {
        viewModelScope.launch {
            // Check the committed region after any earlier tap has finished writing.
            regionWrites.withLock {
                val current = repository.settings.first().operaRegion
                val listed = _servers.value.region ?: current
                if (region == current && region == listed) return@withLock
                repository.setOperaRegion(region)
                if (_servers.value.region != region) {
                    serverListJob?.cancel()
                    _servers.value = ServerListState()
                }
            }
        }
    }

    fun selectServer(selection: String) {
        viewModelScope.launch { repository.setOperaSelection(selection) }
    }

    fun selectServerAddress(address: String?) {
        viewModelScope.launch { repository.setOperaServerAddress(address) }
    }

    fun checkServers(region: String) {
        val selectedRegion = OperaRegion.entries.firstOrNull { it.name == region } ?: return
        serverListJob?.cancel()
        serverListJob = viewModelScope.launch {
            _servers.value = ServerListState(region = region, loading = true)
            try {
                _servers.value = ServerListState(region = region, servers = serverCatalog.list(selectedRegion))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _servers.value = ServerListState(region = region, failed = true)
            }
        }
    }
}
