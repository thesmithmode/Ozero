package ru.ozero.app.ui.backup

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import ru.ozero.app.util.readBytesBounded
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.PersistentLoggers
import java.io.IOException
import javax.inject.Inject

@HiltViewModel
class BackupViewModel @Inject constructor(
    private val backupManager: AppBackupManager,
) : ViewModel() {

    private val _uiState = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
    val uiState: StateFlow<BackupUiState> = _uiState.asStateFlow()

    private var pendingImport: AppBackupData? = null

    private var operationId = 0L

    private fun <T> runOperation(
        name: String,
        action: suspend () -> T,
        onSuccess: (T) -> BackupUiState,
    ) {
        val id = ++operationId
        pendingImport = null
        _uiState.value = BackupUiState.InProgress
        viewModelScope.launch {
            if (id != operationId) return@launch
            val result = runCatching { action() }
            if (id != operationId) return@launch
            _uiState.value = result.fold(onSuccess) { error ->
                if (error is CancellationException) {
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
            val bytes = AppBackupSerializer.serializeEncrypted(data)
            context.contentResolver.openOutputStream(uri)?.use { stream ->
                stream.write(bytes)
            } ?: throw IOException("Cannot open output stream for $uri")
        }) { BackupUiState.ExportSuccess }
    }

    fun beginImport(context: Context, uri: Uri) {
        runOperation("import parse", {
            val bytes = context.contentResolver.openInputStream(uri)?.use {
                it.readBytesBounded(MAX_IMPORT_BYTES)
            } ?: throw IOException("Cannot open input stream for $uri")
            AppBackupSerializer.deserializeAuto(bytes)
        }) { data ->
            pendingImport = data
            BackupUiState.PendingImport(BackupCategory.availableIn(data))
        }
    }

    fun confirmImport(categories: Set<BackupCategory>) {
        val data = pendingImport ?: return
        runOperation("import", { backupManager.import(data, categories) }) { BackupUiState.ImportSuccess }
    }

    fun cancelImport() {
        operationId++
        pendingImport = null
        _uiState.value = BackupUiState.Idle
    }

    fun dismissResult() {
        cancelImport()
    }

    internal companion object {
        const val TAG = "BackupViewModel"
        const val MAX_IMPORT_BYTES = 10 * 1024 * 1024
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
