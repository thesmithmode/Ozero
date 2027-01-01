package ru.ozero.app.ui.strategy

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Publish editor and pin mutations in the same order as their durable saved rows. */
internal class SavedStrategyEditorWrites(
    private val store: SavedStrategyStore,
    private val rows: MutableStateFlow<List<SavedStrategy>>,
) {
    private val mutex = Mutex()

    suspend fun load(dispatcher: CoroutineDispatcher): Boolean = mutate(dispatcher) { store.load() }

    suspend fun markVerified(commands: Set<String>, nowMs: Long, dispatcher: CoroutineDispatcher): Boolean =
        mutate(dispatcher) { store.markVerified(commands, nowMs) }

    suspend fun markBestOnNetwork(
        commands: Set<String>,
        networkId: String,
        dispatcher: CoroutineDispatcher,
    ): Boolean = mutate(dispatcher) { store.markBestOnNetwork(commands, networkId) }

    suspend fun write(
        id: String?, name: String, command: String, dispatcher: CoroutineDispatcher,
        onDuplicate: (Boolean) -> Unit = {},
    ): Boolean {
        var accepted = false
        val targetId = id ?: UUID.randomUUID().toString()
        val storedCommand = if (id == null) command else command.trim()
        val storedName = name.takeIf { it.isNotBlank() }
        var duplicateConfirmed = false
        val success = mutate(dispatcher, { committed ->
            accepted &&
                committed.any {
                    it.id == targetId && it.command == storedCommand && it.name == storedName
                }
        }) {
            var duplicate = false
            val committed = store.update { current ->
                val existing = current.find { it.id == targetId }
                duplicate = id == null && current.any { it.command == storedCommand }
                if (duplicate || (id != null && existing == null)) {
                    current
                } else {
                    accepted = true
                    if (existing == null) {
                        current + SavedStrategy(id = targetId, command = storedCommand, name = storedName)
                    } else {
                        current.map {
                            if (it.id == targetId) it.copy(name = storedName, command = storedCommand) else it
                        }
                    }
                }
            }
            duplicateConfirmed = duplicate
            committed
        }
        onDuplicate(duplicateConfirmed)
        return success
    }

    suspend fun confirmExisting(id: String, dispatcher: CoroutineDispatcher): Boolean =
        mutate(dispatcher, { committed -> committed.any { it.id == id } }) { store.loadForBackup() }

    suspend fun rename(id: String, name: String, dispatcher: CoroutineDispatcher): Boolean =
        mutate(dispatcher, { committed ->
            committed.any { it.id == id && it.name == name.takeIf { value -> value.isNotBlank() } }
        }) { store.rename(id, name) }

    suspend fun editCommand(id: String, command: String, dispatcher: CoroutineDispatcher): Boolean {
        val storedCommand = command.trim()
        return mutate(dispatcher, { committed ->
            committed.any { it.id == id && it.command == storedCommand }
        }) {
            store.update { current ->
                current.map { if (it.id == id) it.copy(command = storedCommand) else it }
            }
        }
    }

    suspend fun setPinned(id: String, pin: Boolean, dispatcher: CoroutineDispatcher): Boolean =
        mutate(dispatcher) { if (pin) store.pin(id) else store.unpin(id) }

    suspend fun delete(id: String, dispatcher: CoroutineDispatcher): Boolean =
        mutate(dispatcher) { store.delete(id) }

    suspend fun toggle(command: String, dispatcher: CoroutineDispatcher): Boolean = mutate(dispatcher) {
        val existing = store.load().find { it.command == command }
        if (existing == null) store.add(command) else store.delete(existing.id)
    }

    private suspend fun mutate(
        dispatcher: CoroutineDispatcher,
        accepted: (List<SavedStrategy>) -> Boolean = { true },
        operation: () -> List<SavedStrategy>,
    ): Boolean =
        mutex.withLock {
            withContext(dispatcher) {
                val outcome = try {
                    Result.success(operation())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                rows.value = outcome.getOrElse {
                    try {
                        store.load()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        rows.value
                    }
                }
                outcome.isSuccess && accepted(rows.value)
            }
        }
}
