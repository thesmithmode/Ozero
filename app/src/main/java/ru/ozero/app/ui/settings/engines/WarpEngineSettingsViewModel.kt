package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.app.R
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginewarp.AwgParams
import ru.ozero.enginewarp.DoHProvider
import ru.ozero.enginewarp.ImportedWarpConfig
import ru.ozero.enginewarp.WarpAutoConfig
import ru.ozero.enginewarp.WarpConfig
import ru.ozero.enginewarp.WarpConfigDuplicateException
import ru.ozero.enginewarp.WarpConfigSlot
import ru.ozero.enginewarp.WarpConfigSlotStore
import ru.ozero.enginewarp.WarpEditDraft
import ru.ozero.enginewarp.WarpFileImporter
import ru.ozero.enginewarp.WarpIniBuilder
import ru.ozero.enginewarp.WarpSettingsUiState
import ru.ozero.enginewarp.WarpSlotMissingException
import ru.ozero.enginewarp.buildNextWarpSlotName
import ru.ozero.enginewarp.draftFromSlot
import ru.ozero.enginewarp.hasRequiredFields
import ru.ozero.enginewarp.toWarpConfig
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.inject.Inject

@HiltViewModel
class WarpEngineSettingsViewModel @Inject constructor(
    private val store: WarpConfigSlotStore,
    private val autoConfig: WarpAutoConfig,
    private val fileImporter: WarpFileImporter,
) : ViewModel() {

    private val _uiState = MutableStateFlow(WarpSettingsUiState())
    val uiState: StateFlow<WarpSettingsUiState> = _uiState.asStateFlow()
    private var registerJob: Job? = null
    private var editOrigin: WarpEditDraft? = null
    private val latestDelete = mutableMapOf<String, Any>()
    private val failedDeletes = mutableSetOf<String>()
    init {
        viewModelScope.launch {
            runCatching { store.migrateIfNeeded() }
                .onFailure { t ->
                    _uiState.value = _uiState.value.copy(errorMessage = t.message ?: "migration failed")
                }
            store.slots().collect { slots ->
                _uiState.value = _uiState.value.copy(
                    slots = slots,
                    activeSlotId = slots.firstOrNull { it.isActive }?.id,
                )
            }
        }
    }

    val selectedDoHProvider: StateFlow<DoHProvider> = uiState.map {
        it.editDraft?.doHProvider ?: WarpConfig.DEFAULT_DOH_PROVIDER
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = WarpConfig.DEFAULT_DOH_PROVIDER,
    )

    fun onSetDoHProvider(provider: DoHProvider) {
        _uiState.value = _uiState.value.copy(
            editDraft = _uiState.value.editDraft?.copy(doHProvider = provider),
        )
    }

    val cooldownRemainingMs: StateFlow<Long> = flow {
        while (true) {
            emit(autoConfig.remainingCooldownMs())
            delay(COOLDOWN_POLL_INTERVAL_MS)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(0),
        initialValue = 0L,
    )

    fun onGenerate() {
        if (_uiState.value.isRegistering) return
        _uiState.value = _uiState.value.copy(
            isRegistering = true,
            errorMessage = null,
            errorMessageRes = null,
            progressMirror = null,
        )
        registerJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = autoConfig.register(onProgress = { progress ->
                    ensureActive()
                    val parts = progress.split("/")
                    val current = parts.getOrNull(0)?.toIntOrNull() ?: 0
                    val total = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    _uiState.value = _uiState.value.copy(
                        progressMirror = progress,
                        progressCurrent = current,
                        progressTotal = total,
                    )
                })
                ensureActive()
                result.fold(
                    onSuccess = { registered ->
                        val saveError = try {
                            val generatedName = buildNextWarpSlotName(store.slots().first())
                            store.addSlot(generatedName, registered.config, registered.rawIni)
                            null
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: WarpConfigDuplicateException) {
                            R.string.warp_duplicate_hint
                        } catch (e: Exception) {
                            PersistentLoggers.warn(TAG, "generated addSlot failed: ${e.javaClass.simpleName}")
                            R.string.warp_save_error_hint
                        }
                        ensureActive()
                        _uiState.value = _uiState.value.copy(
                            isRegistering = false,
                            errorMessage = null,
                            errorMessageRes = saveError,
                            progressMirror = null,
                        )
                    },
                    onFailure = { t ->
                        PersistentLoggers.warn(TAG, "register all mirrors failed: ${t.message}")
                        _uiState.value = _uiState.value.copy(
                            isRegistering = false,
                            errorMessage = null,
                            errorMessageRes = R.string.warp_register_error_hint,
                            progressMirror = null,
                        )
                    },
                )
            } finally {
                if (registerJob === coroutineContext[Job]) {
                    registerJob = null
                    _uiState.update { it.copy(isRegistering = false, progressMirror = null) }
                }
            }
        }
        registerJob?.start()
    }

    fun onCancelGenerate() {
        registerJob?.cancel()
        registerJob = null
        _uiState.update { it.copy(isRegistering = false, progressMirror = null) }
    }

    fun onImportFile(open: () -> InputStream?, displayName: String? = null) {
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    `open`()?.use { fileImporter.`import`(it) }
                        ?: Result.failure(java.io.FileNotFoundException("Файл недоступен"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onImportOpenFailed(failure)
                return@launch
            }
            result.fold(
                onSuccess = { imported -> saveImportedSlot(imported, displayName) },
                onFailure = { t ->
                    _uiState.value = _uiState.value.copy(
                        errorMessage = t.message ?: "import failed",
                        errorMessageRes = null,
                    )
                },
            )
        }
    }

    private suspend fun saveImportedSlot(imported: ImportedWarpConfig, displayName: String?) {
        val id = try {
            val name = importedSlotName(displayName, store.slots().first())
            store.addSlot(name, imported.config, imported.rawIni)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: WarpConfigDuplicateException) {
            _uiState.update { it.copy(errorMessage = null, errorMessageRes = R.string.warp_duplicate_hint) }
            return
        } catch (failure: Exception) {
            _uiState.update { it.copy(errorMessage = failure.message ?: "import failed", errorMessageRes = null) }
            return
        }
        if (!activateSlot(id)) return
        if (!isImportedSlotActive(id)) {
            publishStorageResult(saved = false)
            return
        }
        _uiState.update {
            it.copy(errorMessage = null, errorMessageRes = null, importSuccessCount = it.importSuccessCount + 1)
        }
    }

    private suspend fun isImportedSlotActive(id: String): Boolean =
        try {
            store.slots().firstOrNull()?.any { it.id == id && it.isActive } == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PersistentLoggers.warn(TAG, "verify imported slot failed: ${failure.javaClass.simpleName}")
            false
        }

    private fun importedSlotName(displayName: String?, existing: List<WarpConfigSlot>): String =
        displayName?.trim()?.takeIf { it.isNotBlank() } ?: buildNextWarpSlotName(existing)

    fun onClashYamlRejected() {
        _uiState.update {
            it.copy(errorMessage = "Формат Clash не поддерживается", errorMessageRes = null)
        }
    }

    fun onImportPickerLaunch(available: Boolean) {
        _uiState.update {
            when {
                !available -> it.copy(errorMessage = null, errorMessageRes = R.string.warp_import_error)
                it.errorMessageRes == R.string.warp_import_error -> it.copy(errorMessageRes = null)
                else -> it
            }
        }
    }

    fun onImportOpenFailed(t: Throwable) {
        _uiState.update { it.copy(errorMessage = t.message ?: "import failed", errorMessageRes = null) }
    }

    fun onSetActive(id: String) {
        viewModelScope.launch { activateSlot(id) }
    }

    private suspend fun activateSlot(id: String): Boolean {
        val saved = trySlotWrite("activate") { store.setActive(id) }
        publishStorageResult(saved)
        return saved
    }

    private fun publishStorageResult(saved: Boolean, deleteId: String? = null) {
        // A different banner may have replaced a delete error since its publication.
        if (deleteId == null || _uiState.value.errorMessageRes != R.string.error_generic) {
            failedDeletes.clear()
        }
        if (deleteId != null) {
            if (!saved) {
                failedDeletes.add(deleteId)
            } else if (!failedDeletes.remove(deleteId) || failedDeletes.isNotEmpty()) {
                return
            }
        }
        _uiState.update {
            when {
                !saved -> it.copy(errorMessage = null, errorMessageRes = R.string.error_generic)
                it.errorMessageRes == R.string.error_generic -> it.copy(errorMessage = null, errorMessageRes = null)
                else -> it
            }
        }
    }

    fun onDeleteSlot(id: String) {
        val attempt = Any()
        latestDelete[id] = attempt
        viewModelScope.launch {
            try {
                val deleted = trySlotWrite("delete") { store.delete(id) }
                if (latestDelete[id] === attempt) publishStorageResult(deleted, id)
            } finally {
                if (latestDelete[id] === attempt) latestDelete.remove(id)
            }
        }
    }

    fun onStartEdit(id: String) {
        val slot = _uiState.value.slots.firstOrNull { it.id == id } ?: return
        val draft = draftFromSlot(slot)
        editOrigin = draft
        _uiState.value = _uiState.value.copy(editDraft = draft)
    }

    fun onEditDraftChange(draft: WarpEditDraft) {
        _uiState.value = _uiState.value.copy(editDraft = draft)
    }

    fun onSaveEdit() {
        val draft = _uiState.value.editDraft ?: return
        if (!hasRequiredFields(draft)) {
            _uiState.value = _uiState.value.copy(
                errorMessage = null,
                errorMessageRes = R.string.warp_validation_required_fields,
            )
            return
        }
        val slotId = draft.slotId
        val name = draft.name.trim().ifBlank { "WARP" }
        val origin = editOrigin
        if (origin != null && draft.name != origin.name && draft.copy(name = origin.name) == origin) {
            saveEdit(draft) {
                store.rename(slotId, name)
                if (store.slots().first().firstOrNull { it.id == slotId }?.name != name) {
                    throw WarpSlotMissingException()
                }
            }
            return
        }
        val existingSlot = _uiState.value.slots.firstOrNull { it.id == slotId }
        val existingConfig = existingSlot?.config
        val basAwg = existingConfig?.awgParams ?: AwgParams()
        val config = try {
            draft.toWarpConfig(basAwg).copy(
                accountLicense = existingConfig?.accountLicense ?: "",
                allowedIps = existingConfig?.allowedIps ?: WarpConfig.DEFAULT_ALLOWED_IPS,
            )
        } catch (invalid: IllegalArgumentException) {
            _uiState.update { it.copy(errorMessage = invalid.message, errorMessageRes = null) }
            return
        }
        val rawIni = existingSlot?.rawIniOverride?.let { WarpIniBuilder.build(config, it) }
        val endpointList = if (existingSlot != null && existingSlot.config.peerEndpoint.trim() == config.peerEndpoint) {
            existingSlot.endpointList
        } else {
            listOf(config.peerEndpoint)
        }
        saveEdit(draft) { store.updateSlot(slotId, name, config, rawIni, endpointList) }
    }

    private fun saveEdit(draft: WarpEditDraft, write: suspend () -> Unit) {
        viewModelScope.launch {
            val result = runCatching { write() }
            if (_uiState.value.editDraft !== draft) return@launch
            result
                .onSuccess {
                    editOrigin = null
                    _uiState.value = _uiState.value.copy(
                        editDraft = null,
                        errorMessage = null,
                        errorMessageRes = null,
                    )
                }
                .onFailure { t ->
                    if (t is WarpSlotMissingException) {
                        publishStorageResult(saved = false)
                    } else {
                        _uiState.update { it.copy(errorMessage = t.message ?: "save failed", errorMessageRes = null) }
                    }
                }
        }
    }

    fun onEditCancel() {
        editOrigin = null
        _uiState.value = _uiState.value.copy(editDraft = null)
    }

    private companion object {
        const val COOLDOWN_POLL_INTERVAL_MS = 1_000L
    }
}

private const val TAG = "WarpSettingsVM"

private suspend fun trySlotWrite(operation: String, write: suspend () -> Unit): Boolean {
    val failure = try {
        write()
        return true
    } catch (io: IOException) {
        io
    } catch (security: GeneralSecurityException) {
        security
    } catch (provider: ProviderException) {
        provider
    }
    PersistentLoggers.warn(TAG, "$operation slot failed: ${failure.javaClass.simpleName}")
    return false
}
