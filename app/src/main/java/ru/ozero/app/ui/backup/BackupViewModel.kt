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

    private val _preview = MutableStateFlow<BackupPreview?>(null)
    internal val preview = _preview.asStateFlow()

    private val _receipt = MutableStateFlow<BackupReceipt?>(null)
    internal val receipt = _receipt.asStateFlow()

    private val _durableBlocked = MutableStateFlow(false)
    internal val durableBlocked = _durableBlocked.asStateFlow()

    private class PendingBackup(val data: AppBackupData, val routingSupported: Boolean)

    private var pendingImport: PendingBackup? = null

    private enum class OperationKind { PARSE, DURABLE }
    private enum class DocumentKind { IMPORT, EXPORT }
    private data class DocumentRequest(val id: Long, val kind: DocumentKind)

    private var generation = 0L
    private var visibleId: Long? = null
    private var visibleKind: OperationKind? = null
    private var activeDurableId: Long? = null
    private var documentRequest: DocumentRequest? = null

    // A legitimate newer preview can precede an earlier write's completion. Retain both write
    // receipts without letting either consume the other's UI state or admitting unbounded writes.
    private val durableReceipts = ArrayDeque<BackupReceipt>(MAX_DURABLE_RECEIPTS)
    private var parseReceipt: BackupReceipt? = null

    private fun runOperation(
        name: String,
        kind: OperationKind,
        action: suspend (Long) -> BackupUiState,
    ) {
        val durable = kind == OperationKind.DURABLE
        if (durable && _durableBlocked.value) return
        val id = ++generation
        visibleId = id
        visibleKind = kind
        pendingImport = null
        _preview.value = null
        parseReceipt = null
        if (durable) activeDurableId = id
        _uiState.value = BackupUiState.InProgress
        publishReceipts()

        viewModelScope.launch {
            if (!durable && visibleId != id) return@launch
            val outcome = runCatching { action(id) }
            if (!durable && visibleId != id) return@launch
            if (durable) activeDurableId = null
            val error = outcome.exceptionOrNull()
            if (error is CancellationException) {
                if (visibleId == id) resetVisible() else publishReceipts()
                throw error
            }

            val state = outcome.getOrElse {
                PersistentLoggers.error(TAG, "$name failed: ${it.javaClass.simpleName}")
                BackupUiState.Error(it.message ?: "Unknown error")
            }
            if (durable) {
                durableReceipts.addLast(BackupReceipt(id, state))
            } else if (state is BackupUiState.Error) {
                parseReceipt = BackupReceipt(id, state)
            }
            if (visibleId == id) _uiState.value = state
            publishReceipts()
        }
    }

    fun export(context: Context, uri: Uri, categories: Set<BackupCategory>) {
        runOperation("export", OperationKind.DURABLE) {
            val data = backupManager.export(categories)
            withContext(documentDispatcher) {
                val bytes = AppBackupSerializer.serializeEncrypted(data)
                // Request truncation explicitly when replacing a longer document.
                context.contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                    stream.write(bytes)
                } ?: throw IOException("Cannot open output stream for $uri")
            }
            BackupUiState.ExportSuccess
        }
    }

    fun beginImport(context: Context, uri: Uri) {
        beginPreview {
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
        }
    }

    private fun beginPreview(read: suspend () -> PendingBackup) {
        runOperation("import parse", OperationKind.PARSE) { id ->
            val pending = read()
            val available = BackupCategory.availableIn(pending.data)
            if (visibleId == id) {
                pendingImport = pending
                _preview.value = BackupPreview(id, available)
            }
            BackupUiState.PendingImport(available)
        }
    }

    fun confirmImport(categories: Set<BackupCategory>) {
        val pending = pendingImport ?: return
        runOperation("import", OperationKind.DURABLE) {
            require(BackupCategory.SPLIT_TUNNEL !in categories || pending.routingSupported) {
                "Правила маршрутизации повреждены или несовместимы с этим устройством. " +
                    "Ничего не изменено. Можно повторить импорт без правил маршрутизации."
            }
            backupManager.import(pending.data, categories)
            BackupUiState.ImportSuccess
        }
    }

    internal fun confirmPreview(id: Long, categories: Set<BackupCategory>) {
        if (_preview.value?.id == id) confirmImport(categories)
    }

    internal fun cancelPreview(id: Long) {
        if (_preview.value?.id == id) cancelImport()
    }

    fun cancelImport() {
        // A delayed dialog dismiss must not invalidate a write or its visible receipt.
        if (visibleKind == OperationKind.DURABLE) return
        resetVisible()
    }

    fun dismissResult() {
        val id = visibleId ?: return
        if (_uiState.value.isTerminal) dismissReceipt(id)
    }

    internal fun dismissReceipt(id: Long) {
        val removed = durableReceipts.removeAll { it.id == id }
        val removedParse = parseReceipt?.id == id
        if (removedParse) parseReceipt = null
        if (!removed && !removedParse) return
        if (visibleId == id && _uiState.value.isTerminal) {
            resetVisible()
        } else {
            publishReceipts()
        }
    }

    internal fun requestImportDocument(): Long? = requestDocument(DocumentKind.IMPORT)
    internal fun requestExportDocument(): Long? = requestDocument(DocumentKind.EXPORT)

    internal fun abandonDocumentRequest(id: Long, error: String? = null) {
        if (documentRequest?.id != id) return
        documentRequest = null
        if (error != null && id == generation) {
            runOperation("document picker", OperationKind.PARSE) { BackupUiState.Error(error) }
        }
    }

    internal fun completeImportDocument(context: Context, uri: Uri?) {
        if (consumeDocument(DocumentKind.IMPORT) && uri != null) beginImport(context, uri)
    }

    internal fun completeExportDocument(context: Context, uri: Uri?, categories: Set<BackupCategory>) {
        // Export category authorization remains ephemeral in the originating composition.
        if (consumeDocument(DocumentKind.EXPORT) && uri != null && categories.isNotEmpty()) {
            export(context, uri, categories)
        }
    }

    private fun requestDocument(kind: DocumentKind): Long? {
        if (documentRequest != null || _uiState.value != BackupUiState.Idle || _durableBlocked.value) return null
        return (++generation).also { documentRequest = DocumentRequest(it, kind) }
    }

    private fun consumeDocument(kind: DocumentKind): Boolean {
        // ActivityResult delivers one result for each actual launch. Keep a single outstanding
        // request until that matching result (including cancellation); never reuse an invalidated slot.
        val request = documentRequest?.takeIf { it.kind == kind } ?: return false
        documentRequest = null
        return request.id == generation && _uiState.value == BackupUiState.Idle && !_durableBlocked.value
    }

    private fun resetVisible() {
        generation++
        pendingImport = null
        _preview.value = null
        parseReceipt = null
        visibleId = activeDurableId
        visibleKind = if (activeDurableId == null) null else OperationKind.DURABLE
        _uiState.value = if (activeDurableId == null) BackupUiState.Idle else BackupUiState.InProgress
        publishReceipts()
    }

    private fun publishReceipts() {
        _receipt.value = durableReceipts.firstOrNull() ?: parseReceipt
        _durableBlocked.value = activeDurableId != null || durableReceipts.size >= MAX_DURABLE_RECEIPTS
    }

    internal companion object {
        private const val MAX_DURABLE_RECEIPTS = 2
        const val TAG = "BackupViewModel"
        const val MAX_IMPORT_BYTES = AppBackupSerializer.MAX_BACKUP_BYTES
    }
}

internal data class BackupPreview(val id: Long, val categories: Set<BackupCategory>)
internal data class BackupReceipt(val id: Long, val state: BackupUiState)

sealed interface BackupUiState {
    data object Idle : BackupUiState
    data object InProgress : BackupUiState
    data object ExportSuccess : BackupUiState
    data object ImportSuccess : BackupUiState
    data class PendingImport(val availableCategories: Set<BackupCategory>) : BackupUiState
    data class Error(val message: String) : BackupUiState
}

private val BackupUiState.isTerminal: Boolean
    get() = this == BackupUiState.ExportSuccess || this == BackupUiState.ImportSuccess || this is BackupUiState.Error
