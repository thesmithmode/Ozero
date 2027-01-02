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
    private class DocumentSlot {
        private class Request(val id: Long, val kind: DocumentKind, val owner: String?) {
            var attached = true
        }

        private var current: Request? = null

        fun setAttached(owner: String, attached: Boolean) {
            current?.takeIf { it.owner == owner }?.attached = attached
        }

        fun reserve(kind: DocumentKind, owner: String?, nextId: () -> Long): Long? {
            // A restored registration still owns its result; a discarded route cannot block a fresh registration.
            val previous = current
            if (previous != null && (previous.attached || previous.owner == owner)) return null
            return nextId().also { current = Request(it, kind, owner) }
        }

        fun abandon(id: Long): Boolean {
            if (current?.id != id) return false
            current = null
            return true
        }

        fun consume(kind: DocumentKind, owner: String?): Long? {
            val request = current?.takeIf { it.kind == kind && it.owner == owner } ?: return null
            current = null
            return request.id
        }
    }

    private var generation = 0L
    private var visibleId: Long? = null
    private var visibleKind: OperationKind? = null
    private var activeDurableId: Long? = null
    private val documents = DocumentSlot()
    private val acceptsDocument get() = _uiState.value == BackupUiState.Idle && !_durableBlocked.value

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
            } else if (state is BackupUiState.Failure) {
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

    internal fun setDocumentHostAttached(owner: String, attached: Boolean) {
        documents.setAttached(owner, attached)
    }

    internal fun requestImportDocument(owner: String? = null): Long? = requestDocument(DocumentKind.IMPORT, owner)
    internal fun requestExportDocument(owner: String? = null): Long? = requestDocument(DocumentKind.EXPORT, owner)

    internal fun abandonDocumentRequest(id: Long, unavailable: Boolean = false) {
        if (documents.abandon(id) && unavailable && id == generation) {
            runOperation("document picker", OperationKind.PARSE) { BackupUiState.PickerUnavailable }
        }
    }

    internal fun completeImportDocument(context: Context, uri: Uri?, owner: String? = null) {
        if (documents.consume(DocumentKind.IMPORT, owner) == generation && acceptsDocument && uri != null) {
            beginImport(context, uri)
        }
    }

    internal fun completeExportDocument(
        context: Context,
        uri: Uri?,
        categories: Set<BackupCategory>,
        owner: String? = null,
    ) {
        // Export category authorization remains ephemeral in the originating composition.
        val current = documents.consume(DocumentKind.EXPORT, owner) == generation && acceptsDocument
        if (current && uri != null && categories.isNotEmpty()) {
            export(context, uri, categories)
        }
    }

    private fun requestDocument(kind: DocumentKind, owner: String?): Long? {
        if (!acceptsDocument) return null
        return documents.reserve(kind, owner) { ++generation }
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
    sealed interface Failure : BackupUiState
    data object PickerUnavailable : Failure
    data class Error(val message: String) : Failure
}

private val BackupUiState.isTerminal: Boolean
    get() = this == BackupUiState.ExportSuccess || this == BackupUiState.ImportSuccess || this is BackupUiState.Failure
