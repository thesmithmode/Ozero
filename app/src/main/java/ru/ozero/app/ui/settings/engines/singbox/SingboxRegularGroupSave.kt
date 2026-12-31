package ru.ozero.app.ui.settings.engines.singbox

import android.database.sqlite.SQLiteException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class SingboxRegularGroupSave(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<SingboxSettingsUiState>,
    private val persist: suspend (String, String) -> Unit,
) {
    private var generation = 0L

    fun invalidate() {
        // Closing or editing the form does not revoke an already confirmed local write.
        generation++
    }

    fun start(name: String, url: String) {
        if (state.value.savingAddGroup) return
        val owner = ++generation
        state.update { it.copy(savingAddGroup = true, addGroupError = null) }
        scope.launch {
            try {
                val saved = tryPersist(name, url)
                if (!saved && owner == generation) {
                    state.update { it.copy(addGroupError = "storage") }
                } else if (owner == generation) {
                    state.update {
                        it.copy(
                            showAddGroupDialog = false, addGroupName = "", addGroupUrl = "", addGroupError = null,
                        )
                    }
                }
            } finally {
                state.update { it.copy(savingAddGroup = false) }
            }
        }
    }

    private suspend fun tryPersist(name: String, url: String): Boolean = try {
        persist(name, url)
        true
    } catch (_: SQLiteException) {
        false
    } catch (_: IOException) {
        false
    }
}
