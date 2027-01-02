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
import java.io.IOException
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

    enum class SaveFailure { SETTINGS, AUTO_PRIORITY }

    val settings = repository.settings.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsModel.DEFAULT)
    private val _servers = MutableStateFlow(ServerListState())
    val servers = _servers.asStateFlow()
    private val _saveFailure = MutableStateFlow<SaveFailure?>(null)
    val saveFailure = _saveFailure.asStateFlow()
    private var latestWrite = 0L
    private var serverListJob: Job? = null
    private val settingsWrites = Mutex()

    fun setAutoEnabled(enabled: Boolean) {
        saveSetting(SaveFailure.AUTO_PRIORITY) { repository.setOperaAutoEnabled(enabled) }
    }

    fun selectRegion(region: String) {
        saveSetting {
            // Check the committed region after any earlier tap has finished writing.
            val current = repository.settings.first().operaRegion
            val listed = _servers.value.region ?: current
            if (region == current && region == listed) return@saveSetting
            repository.setOperaRegion(region)
            if (_servers.value.region != region) {
                serverListJob?.cancel()
                _servers.value = ServerListState()
            }
        }
    }

    fun selectServer(selection: String) {
        saveSetting { repository.setOperaSelection(selection) }
    }

    fun selectServerAddress(address: String?, displayedRegion: String) {
        saveSetting { repository.setOperaServerAddressForRegion(displayedRegion, address) }
    }

    private fun saveSetting(failure: SaveFailure = SaveFailure.SETTINGS, write: suspend () -> Unit) {
        val attempt = ++latestWrite
        _saveFailure.value = null
        viewModelScope.launch {
            settingsWrites.withLock {
                try {
                    write()
                } catch (_: IOException) {
                    if (attempt == latestWrite) _saveFailure.value = failure
                }
            }
        }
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
