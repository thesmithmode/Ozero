package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.ozero.enginemasque.MasqueProfileStore
import ru.ozero.enginemasque.MasqueRuntime
import ru.ozero.enginemasque.MasqueTransport
import ru.ozero.enginescore.PersistentLoggers
import javax.inject.Inject

data class MasqueSettingsUiState(
    val registered: Boolean = false,
    val transport: MasqueTransport = MasqueTransport.AUTO,
    val autoEnabled: Boolean = true,
    val busy: Boolean = false,
    val error: Boolean = false,
    val loaded: Boolean = false,
)

@HiltViewModel
class MasqueSettingsViewModel @Inject constructor(
    private val store: MasqueProfileStore,
    private val runtime: MasqueRuntime,
) : ViewModel() {
    private val busy = MutableStateFlow(false)
    private val error = MutableStateFlow(false)
    private val successfulWrites = MutableStateFlow(0L)

    private val saved = flow {
        var readRevision = successfulWrites.value
        emitAll(
            store.settings()
                .onStart { readRevision = successfulWrites.value }
                .map {
                    MasqueSettingsUiState(
                        registered = it.profile != null,
                        transport = it.transport,
                        autoEnabled = it.autoEnabled,
                        error = it.corrupt,
                        loaded = true,
                    )
                }
                .retryWhen { cause, _ ->
                    if (cause is CancellationException) throw cause
                    val failedAt = readRevision
                    PersistentLoggers.warn("MasqueSettings", "read settings failed: ${cause.javaClass.simpleName}")
                    emit(MasqueSettingsUiState(error = true, loaded = true))
                    successfulWrites.first { it != failedAt }
                    true
                },
        )
    }

    val state = combine(saved, busy, error) { current, running, failed ->
        current.copy(busy = running, error = current.error || failed)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MasqueSettingsUiState())

    fun register() = perform("register profile") { store.save(runtime.register(acceptedTerms = true)) }

    fun clear() = perform("clear profile") { store.clear() }

    fun selectTransport(transport: MasqueTransport) = perform("save transport") { store.setTransport(transport) }

    fun setAutoEnabled(enabled: Boolean) = perform("save auto mode") { store.setAutoEnabled(enabled) }

    private fun perform(operation: String, action: suspend () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        error.value = false
        viewModelScope.launch {
            try {
                action()
                successfulWrites.value += 1
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PersistentLoggers.warn("MasqueSettings", "$operation failed: ${e.javaClass.simpleName}")
                error.value = true
            } finally {
                busy.value = false
            }
        }
    }
}
