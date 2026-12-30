package ru.ozero.app.ui.settings.engines.singbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.ozero.app.di.AndroidCyberportalCatalog
import ru.ozero.app.di.CyberportalStorageException

internal class SingboxCyberportalImport(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<SingboxSettingsUiState>,
    private val catalog: AndroidCyberportalCatalog?,
) {
    private var job: Job? = null
    private var generation = 0L

    fun invalidate() {
        generation++
        job?.cancel()
        job = null
    }

    fun start() {
        if (job?.isActive == true) return
        val current = generation
        job = scope.launch {
            try {
                checkNotNull(catalog).importCatalog()
                if (current == generation) {
                    state.update {
                        it.copy(showAddGroupDialog = false, addGroupName = "", addGroupUrl = "", addGroupError = null)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: CyberportalStorageException) {
                if (current == generation) state.update { it.copy(addGroupError = "storage") }
            } catch (_: Exception) {
                if (current == generation) state.update { it.copy(addGroupError = "network") }
            }
        }
    }
}
