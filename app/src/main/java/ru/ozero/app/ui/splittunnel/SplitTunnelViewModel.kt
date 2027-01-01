package ru.ozero.app.ui.splittunnel

import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import android.os.DeadObjectException
import android.os.RemoteException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.app.logging.AppLogger
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

@HiltViewModel
class SplitTunnelViewModel @Inject constructor(
    private val appListProvider: AppListProvider,
    private val dao: AppSplitRuleDao,
    private val settingsRepository: SettingsRepository,
    private val tunnelController: TunnelController,
) : ViewModel() {

    private val _uiState = MutableStateFlow<SplitTunnelUiState>(SplitTunnelUiState.Loading)
    val uiState: StateFlow<SplitTunnelUiState> = _uiState.asStateFlow()

    private val query = MutableStateFlow("")
    private val apps = MutableStateFlow<List<InstalledApp>?>(null)
    val routingApps: StateFlow<List<InstalledApp>?> = apps.asStateFlow()
    private val _routingPolicy = MutableStateFlow(AndroidRoutingPolicyState())
    val routingPolicy: StateFlow<AndroidRoutingPolicyState> = _routingPolicy.asStateFlow()
    private var pendingRoutingWrite: PendingRoutingWrite? = null
    private var observedRoutingJson: String? = null
    private val appLoadGeneration = AtomicInteger()
    private var appRetryJob: Job? = null
    private val modeWrites = Mutex()

    init {
        settingsRepository.settings.map { it.routingConfigJson }.distinctUntilChanged()
            .onEach { json ->
                observedRoutingJson = json
                val pending = pendingRoutingWrite
                if (pending == null || pending.json == json) {
                    pendingRoutingWrite = null
                    _routingPolicy.value = decodeRoutingPolicy(json).copy(
                        writeAttempt = _routingPolicy.value.writeAttempt,
                    )
                }
            }.launchIn(viewModelScope)
        loadApps(refresh = false)
        appListProvider.packageChanges
            .onEach { refreshApps() }
            .launchIn(viewModelScope)
        writeMode {
            val current = settingsRepository.settings.map { it.splitMode }.first()
            if (current == SplitTunnelMode.BYPASS_LAN) {
                settingsRepository.setSplitMode(SplitTunnelMode.ALL)
            }
        }
        combine(
            apps.filterNotNull(),
            dao.observeAll(),
            settingsRepository.settings.map { it.splitMode },
            query,
            tunnelController.state.map { it is TunnelState.Idle },
        ) { appsList, rules, persistedMode, q, editable ->
            val mode = displayedSplitMode(persistedMode)
            val isBlocklist = mode == SplitTunnelMode.BLOCKLIST
            val included = rules.filter { it.isExcluded == isBlocklist }.map { it.packageName }.toSet()
            val filtered = if (q.isBlank()) appsList else appsList.filter { it.matches(q) }
            val rows = filtered.map { app ->
                AppRow(
                    packageName = app.packageName,
                    label = app.label,
                    isSystem = app.isSystem,
                    included = app.packageName in included,
                    icon = app.icon,
                    iconRevision = app.iconRevision,
                )
            }.sortedWith(
                compareByDescending<AppRow> { it.included }
                    .thenBy { it.label.lowercase() },
            )
            SplitTunnelUiState.Content(
                mode = mode,
                query = q,
                apps = rows,
                selectedCount = included.size,
                editable = editable,
            )
        }.onEach { _uiState.value = it }.launchIn(viewModelScope)
    }

    fun onRoutingConfigChange(config: RoutingConfig) {
        val current = _routingPolicy.value
        if (!current.loaded || config == current.config) return
        val json = try {
            if (config == RoutingConfig()) null else RoutingConfigCodec.toJson(config)
        } catch (_: IllegalArgumentException) {
            _routingPolicy.value = _routingPolicy.value.copy(
                error = "Проверьте правила маршрутизации.",
                writeAttempt = _routingPolicy.value.writeAttempt + 1,
            )
            return
        }
        writeRoutingPolicy(json)
    }

    /** Explicit recovery for an unreadable saved policy. */
    fun resetRoutingPolicy() {
        val current = _routingPolicy.value
        // An unchanged null setting emits no new value. Waiting for that emission would freeze all later edits.
        if (!current.loaded || current.config == RoutingConfig()) return
        writeRoutingPolicy(null)
    }

    private fun writeRoutingPolicy(json: String?) {
        if (pendingRoutingWrite != null) return
        val attempt = _routingPolicy.value.writeAttempt + 1
        if (tunnelController.state.value !is TunnelState.Idle) {
            _routingPolicy.value = _routingPolicy.value.copy(
                error = "Остановите VPN для изменения правил.",
                writeAttempt = attempt,
            )
            return
        }
        val pending = PendingRoutingWrite(json)
        pendingRoutingWrite = pending
        _routingPolicy.value = _routingPolicy.value.copy(saving = true, error = null, writeAttempt = attempt)
        viewModelScope.launch {
            try {
                if (tunnelController.state.value !is TunnelState.Idle) {
                    failRoutingWrite(pending, "Остановите VPN для изменения правил.")
                    return@launch
                }
                settingsRepository.setRoutingConfigJson(json)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failRoutingWrite(pending, "Не удалось сохранить правила.")
            }
        }
    }

    private fun failRoutingWrite(pending: PendingRoutingWrite, error: String) {
        if (pendingRoutingWrite !== pending) return
        pendingRoutingWrite = null
        _routingPolicy.value = decodeRoutingPolicy(observedRoutingJson).copy(
            error = error,
            writeAttempt = _routingPolicy.value.writeAttempt,
        )
    }

    fun onModeChange(mode: SplitTunnelMode) {
        if (mode == SplitTunnelMode.BYPASS_LAN) return
        if (tunnelController.state.value !is TunnelState.Idle) return
        writeMode {
            if (tunnelController.state.value is TunnelState.Idle) settingsRepository.setSplitMode(mode)
        }
    }

    private fun writeMode(write: suspend () -> Unit) {
        viewModelScope.launch {
            modeWrites.withLock {
                try {
                    write()
                } catch (failure: IOException) {
                    AppLogger.w("SplitTunnel", "Could not save split mode: ${failure.javaClass.simpleName}")
                }
            }
        }
    }

    fun onToggleApp(
        packageName: String,
        checked: Boolean,
        displayedMode: SplitTunnelMode? = (_uiState.value as? SplitTunnelUiState.Content)?.mode,
    ) {
        if (displayedMode == null || tunnelController.state.value !is TunnelState.Idle) return
        viewModelScope.launch {
            try {
                if (tunnelController.state.value !is TunnelState.Idle) return@launch
                val excluded = displayedMode == SplitTunnelMode.BLOCKLIST
                if (checked) {
                    val mode = settingsRepository.settings.map { displayedSplitMode(it.splitMode) }.first()
                    if (mode != displayedMode || tunnelController.state.value !is TunnelState.Idle) return@launch
                    dao.upsert(AppSplitRule(packageName = packageName, isExcluded = excluded))
                } else {
                    dao.deleteForModeAndPackages(excluded, listOf(packageName))
                }
            } catch (failure: IOException) {
                AppLogger.w("SplitTunnel", "Could not read app rule mode: ${failure.javaClass.simpleName}")
            } catch (failure: SQLiteDiskIOException) {
                AppLogger.w("SplitTunnel", "Could not save app rule: ${failure.javaClass.simpleName}")
            } catch (failure: SQLiteFullException) {
                AppLogger.w("SplitTunnel", "Could not save app rule: ${failure.javaClass.simpleName}")
            }
        }
    }

    fun onQuery(value: String) {
        query.value = value
    }

    fun onResume() {
        refreshApps()
    }

    fun refreshApps() {
        loadApps(refresh = true)
    }

    fun onClearAll(displayedMode: SplitTunnelMode? = (_uiState.value as? SplitTunnelUiState.Content)?.mode) {
        if (displayedMode == null || tunnelController.state.value !is TunnelState.Idle) return
        viewModelScope.launch {
            try {
                val mode = settingsRepository.settings.map { displayedSplitMode(it.splitMode) }.first()
                if (mode != displayedMode || tunnelController.state.value !is TunnelState.Idle) return@launch
                dao.clearModeSnapshot(mode == SplitTunnelMode.BLOCKLIST) {
                    tunnelController.state.value is TunnelState.Idle
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AppLogger.w("SplitTunnel", "Could not clear app rules: ${failure.javaClass.simpleName}")
            }
        }
    }

    suspend fun loadIcon(packageName: String): androidx.compose.ui.graphics.ImageBitmap? =
        appListProvider.loadIcon(packageName)

    private fun loadApps(refresh: Boolean) {
        val generation = appLoadGeneration.incrementAndGet()
        appRetryJob?.cancel()
        appRetryJob = null
        viewModelScope.launch {
            var immediateRetry = true
            var retryDelayMillis = 5_000L
            var partialRetryAvailable = true
            while (true) {
                val loaded = try {
                    appListProvider.loadAppsSnapshot(refresh)
                } catch (failure: RuntimeException) {
                    if (!failure.isRecoverableAppListFailure()) throw failure
                    if (generation != appLoadGeneration.get()) return@launch
                    if (immediateRetry) {
                        immediateRetry = false
                        continue
                    }
                    AppLogger.w("SplitTunnel", "Could not read installed apps: ${failure.javaClass.simpleName}")
                    appRetryJob = currentCoroutineContext()[Job]
                    delay(retryDelayMillis)
                    retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(60_000L)
                    continue
                }
                if (generation != appLoadGeneration.get()) return@launch
                apps.value = loaded.apps
                if (!loaded.complete && partialRetryAvailable) {
                    partialRetryAvailable = false
                    appRetryJob = currentCoroutineContext()[Job]
                    delay(5_000L)
                    continue
                }
                return@launch
            }
        }
    }

    private fun InstalledApp.matches(q: String): Boolean {
        val needle = q.lowercase()
        return label.lowercase().contains(needle) || packageName.lowercase().contains(needle)
    }
}

internal fun RuntimeException.isRecoverableAppListFailure(): Boolean {
    if (this is CancellationException) return false
    val androidCause = appListFailureCause()
    return androidCause is RemoteException && androidCause !is DeadObjectException
}

internal fun RuntimeException.isOversizedAppListFailure(): Boolean =
    appListFailureCause() is android.os.TransactionTooLargeException

private fun RuntimeException.appListFailureCause(): Throwable? {
    val wrapper = cause
    return if (wrapper is RuntimeException && wrapper.javaClass == javaClass) {
        if (message == wrapper.message || message == wrapper.toString()) wrapper.cause else wrapper
    } else {
        wrapper
    }
}

private data class PendingRoutingWrite(val json: String?)

private fun displayedSplitMode(mode: SplitTunnelMode): SplitTunnelMode =
    if (mode == SplitTunnelMode.BYPASS_LAN) SplitTunnelMode.ALL else mode
