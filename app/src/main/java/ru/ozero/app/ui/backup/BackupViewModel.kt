package ru.ozero.app.ui.backup

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.app.ui.splittunnel.RoutingImportResult
import ru.ozero.app.ui.splittunnel.parseAndroidRoutingImport
import ru.ozero.app.util.readBytesBounded
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.PersistentLoggers
import java.io.IOException
import javax.inject.Inject

@HiltViewModel
class BackupViewModel internal constructor(
    private val backupManager: AppBackupManager,
    private val documentDispatcher: CoroutineDispatcher,
) : ViewModel() {

    @Inject
    constructor(backupManager: AppBackupManager) : this(backupManager, Dispatchers.IO)

    private val _uiState = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
    val uiState: StateFlow<BackupUiState> = _uiState.asStateFlow()

    private class PendingBackup(val data: AppBackupData, val routingSupported: Boolean)

    private var pendingImport: PendingBackup? = null

    private enum class OperationKind { PARSE, DURABLE }

    private var operationId = 0L
    private var operationKind: OperationKind? = null

    private fun <T> runOperation(
        name: String,
        action: suspend () -> T,
        kind: OperationKind = OperationKind.DURABLE,
        onSuccess: (T) -> BackupUiState,
    ) {
        // A delayed dialog or document callback must not replace an admitted write.
        if (operationKind == OperationKind.DURABLE && _uiState.value == BackupUiState.InProgress) return
        val id = ++operationId
        operationKind = kind
        pendingImport = null
        _uiState.value = BackupUiState.InProgress
        viewModelScope.launch {
            if (id != operationId) return@launch
            val result = runCatching { action() }
            if (id != operationId) return@launch
            _uiState.value = result.fold(onSuccess) { error ->
                if (error is CancellationException) {
                    operationKind = null
                    _uiState.value = BackupUiState.Idle
                    throw error
                }
                PersistentLoggers.error(TAG, "$name failed: ${error.javaClass.simpleName}")
                BackupUiState.Error(error.message ?: "Unknown error")
            }
        }
    }

    fun export(context: Context, uri: Uri, categories: Set<BackupCategory>) {
        runOperation("export", {
            val data = backupManager.export(categories)
            withContext(documentDispatcher) {
                val bytes = AppBackupSerializer.serializeEncrypted(data)
                // Request truncation explicitly when replacing a longer document.
                context.contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                    stream.write(bytes)
                } ?: throw IOException("Cannot open output stream for $uri")
            }
        }) { BackupUiState.ExportSuccess }
    }

    fun beginImport(context: Context, uri: Uri) {
        runOperation("import parse", {
            withContext(documentDispatcher) {
                val bytes = context.contentResolver.openInputStream(uri)?.use {
                    it.readBytesBounded(MAX_IMPORT_BYTES)
                } ?: throw IOException("Cannot open input stream for $uri")
                val data = AppBackupSerializer.deserializeAuto(bytes)
                val routing = data.settings.routingConfigJson
                val supported = routing.isNullOrEmpty() ||
                    parseAndroidRoutingImport(routing, Build.VERSION.SDK_INT) is RoutingImportResult.Accepted
                PendingBackup(data, supported)
            }
        }, kind = OperationKind.PARSE) { pending ->
            pendingImport = pending
            BackupUiState.PendingImport(BackupCategory.availableIn(pending.data))
        }
    }

    fun confirmImport(categories: Set<BackupCategory>) {
        val pending = pendingImport ?: return
        runOperation("import", {
            require(BackupCategory.SPLIT_TUNNEL !in categories || pending.routingSupported) {
                "Правила маршрутизации повреждены или несовместимы с этим устройством. " +
                    "Ничего не изменено. Можно повторить импорт без правил маршрутизации."
            }
            backupManager.import(pending.data, categories)
        }) { BackupUiState.ImportSuccess }
    }

    fun cancelImport() {
        // The category dialog can still issue a dismiss callback before recomposition.
        // Cancel only a parse or pending import, never a durable write or its receipt.
        if (operationKind == OperationKind.DURABLE) return
        resetOperation()
    }

    fun dismissResult() {
        when (_uiState.value) {
            BackupUiState.ExportSuccess, BackupUiState.ImportSuccess, is BackupUiState.Error -> resetOperation()
            else -> Unit
        }
    }

    private fun resetOperation() {
        operationId++
        operationKind = null
        pendingImport = null
        _uiState.value = BackupUiState.Idle
    }

    internal companion object {
        const val TAG = "BackupViewModel"
        const val MAX_IMPORT_BYTES = AppBackupSerializer.MAX_BACKUP_BYTES
    }
}

sealed interface BackupUiState {
    data object Idle : BackupUiState
    data object InProgress : BackupUiState
    data object ExportSuccess : BackupUiState
    data object ImportSuccess : BackupUiState
    data class PendingImport(val availableCategories: Set<BackupCategory>) : BackupUiState
    data class Error(val message: String) : BackupUiState
}
