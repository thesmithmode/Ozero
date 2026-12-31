package ru.ozero.enginefptn

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class DataStoreFptnCommitOwnershipTest {
    @Test
    fun `runtime cache stays committed while a write can still fail`() = runTest {
        val preferences = ControlledPreferences()
        val store = DataStoreFptnConfigStore(preferences)
        val initial = store.config().first()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        preferences.beforeCommit = {
            started.complete(Unit)
            release.await()
            throw IOException("disk write failed")
        }
        val attempt = async { runCatching { store.update { it.copy(maxReconnectAttempts = 8) } } }

        started.await()
        try {
            assertEquals(initial, store.currentConfig())
        } finally {
            release.complete(Unit)
        }
        assertIs<IOException>(attempt.await().exceptionOrNull())
        assertEquals(initial, store.currentConfig())
    }

    @Test
    fun `failed write retains the last committed value and retry updates it`() = runTest {
        val preferences = ControlledPreferences()
        val store = DataStoreFptnConfigStore(preferences)
        store.config().first()
        store.update { it.copy(maxReconnectAttempts = 6) }

        preferences.beforeCommit = { throw IOException("disk write failed") }
        assertFailsWith<IOException> { store.update { it.copy(maxReconnectAttempts = 9) } }
        assertEquals(6, store.currentConfig().maxReconnectAttempts)
        assertEquals(6, preferences.snapshot[intPreferencesKey("fptn_max_attempts")])

        preferences.beforeCommit = {}
        store.update { it.copy(maxReconnectAttempts = 9) }
        assertEquals(9, store.currentConfig().maxReconnectAttempts)
    }

    @Test
    fun `committed write is recovered when its subsequent cache read fails`() = runTest {
        val preferences = ControlledPreferences()
        val store = DataStoreFptnConfigStore(preferences)
        store.config().first()
        preferences.beforeRead = { throw IOException("post-commit read failed") }

        try {
            assertFailsWith<IOException> { store.update { it.copy(maxReconnectAttempts = 8) } }
            assertEquals(8, preferences.snapshot[intPreferencesKey("fptn_max_attempts")])
        } finally {
            preferences.beforeRead = {}
        }
        assertEquals(8, store.currentConfig().maxReconnectAttempts)
    }

    @Test
    fun `delayed completion cannot roll the runtime cache back behind a newer write`() = runTest {
        val preferences = ControlledPreferences()
        val store = DataStoreFptnConfigStore(preferences)
        store.config().first()
        val committed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        preferences.afterCommit = { value ->
            if (value[intPreferencesKey("fptn_max_attempts")] == 7 &&
                value[intPreferencesKey("fptn_pause_seconds")] == 2
            ) {
                committed.complete(Unit)
                release.await()
            }
        }

        val first = async { store.update { it.copy(maxReconnectAttempts = 7) } }
        committed.await()
        val second = async { store.update { it.copy(reconnectPauseSeconds = 9) } }
        runCurrent()
        try {
            assertFalse(second.isCompleted)
        } finally {
            release.complete(Unit)
        }
        first.await()
        second.await()
        assertEquals(7, store.currentConfig().maxReconnectAttempts)
        assertEquals(9, store.currentConfig().reconnectPauseSeconds)
    }

    @Test
    fun `a delayed older flow signal cannot replace the current committed cache`() = runTest {
        val preferences = ControlledPreferences()
        val store = DataStoreFptnConfigStore(preferences)
        store.config().first()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val once = AtomicBoolean(true)
        preferences.beforeRead = {
            if (once.compareAndSet(true, false)) {
                entered.complete(Unit)
                release.await()
            }
        }

        val reader = async { store.config().first() }
        entered.await()
        try {
            store.update { it.copy(maxReconnectAttempts = 8) }
        } finally {
            release.complete(Unit)
        }
        assertEquals(8, reader.await().maxReconnectAttempts)
        assertEquals(8, store.currentConfig().maxReconnectAttempts)
    }

    @Test
    fun `a cold read that started before a commit cannot roll back its newer cache`() = runTest {
        val preferences = ControlledPreferences()
        val store = DataStoreFptnConfigStore(preferences)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val once = AtomicBoolean(true)
        preferences.beforeRead = {
            if (once.compareAndSet(true, false)) {
                entered.complete(Unit)
                release.await()
            }
        }

        val reader = async(Dispatchers.IO) { store.currentConfig() }
        entered.await()
        try {
            store.update { it.copy(maxReconnectAttempts = 8) }
        } finally {
            release.complete(Unit)
        }
        assertEquals(8, reader.await().maxReconnectAttempts)
        assertEquals(8, store.currentConfig().maxReconnectAttempts)
    }

    @Test
    fun `cancel after committing but before acknowledgement forces a committed reread`() = runTest {
        val preferences = ControlledPreferences()
        val store = DataStoreFptnConfigStore(preferences)
        store.config().first()
        val committed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        preferences.afterCommit = { value ->
            if (value[intPreferencesKey("fptn_max_attempts")] == 8) {
                committed.complete(Unit)
                release.await()
            }
        }
        val writing = launch { store.update { it.copy(maxReconnectAttempts = 8) } }
        committed.await()
        try {
            writing.cancelAndJoin()
        } finally {
            release.complete(Unit)
            preferences.afterCommit = {}
        }
        assertEquals(8, preferences.snapshot[intPreferencesKey("fptn_max_attempts")])
        assertEquals(8, store.currentConfig().maxReconnectAttempts)
    }

    @Test
    fun `an exiting collector cannot cache a value ahead of a late committed cancelled write`() = runTest {
        val preferences = ActorPreferences(backgroundScope)
        val store = DataStoreFptnConfigStore(preferences)
        val initialized = CompletableDeferred<Unit>()
        val observer = launch {
            store.config().collect { initialized.complete(Unit) }
        }
        initialized.await()
        val writing = launch { store.update { it.copy(maxReconnectAttempts = 8) } }
        preferences.writeEntered.await()
        try {
            writing.cancelAndJoin()
            // An already active collector gets an old committed signal before the actor can finish.
            preferences.emitCurrent()
            runCurrent()
            observer.cancelAndJoin()
        } finally {
            preferences.releaseWrite.complete(Unit)
        }
        preferences.writeCommitted.await()
        assertEquals(8, preferences.snapshot[intPreferencesKey("fptn_max_attempts")])
        val current = async(Dispatchers.IO) { store.currentConfig() }
        assertEquals(8, current.await().maxReconnectAttempts)
    }

    private class ActorPreferences(private val scope: CoroutineScope) : DataStore<Preferences> {
        private val values = MutableStateFlow(emptyPreferences())
        private val signals = MutableSharedFlow<Preferences>(replay = 1).apply { tryEmit(values.value) }
        override val data get() = signals
        val snapshot: Preferences get() = values.value
        private val commits = Mutex()
        val writeEntered = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val writeCommitted = CompletableDeferred<Unit>()

        suspend fun emitCurrent() = signals.emit(values.value)

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val receipt = CompletableDeferred<Preferences>()
            scope.launch {
                try {
                    val committed = commits.withLock {
                        val candidate = transform(values.value)
                        val delayed = candidate[intPreferencesKey("fptn_max_attempts")] == 8 &&
                            values.value[intPreferencesKey("fptn_max_attempts")] != 8
                        if (delayed) {
                            writeEntered.complete(Unit)
                            releaseWrite.await()
                        }
                        values.value = candidate
                        signals.emit(candidate)
                        if (delayed) writeCommitted.complete(Unit)
                        candidate
                    }
                    receipt.complete(committed)
                } catch (failure: Exception) {
                    receipt.completeExceptionally(failure)
                }
            }
            return receipt.await()
        }
    }

    private class ControlledPreferences : DataStore<Preferences> {
        private val values = MutableStateFlow(emptyPreferences())
        val snapshot: Preferences get() = values.value
        override val data = flow {
            val captured = values.value
            beforeRead()
            emit(captured)
            emitAll(values)
        }
        private val commits = Mutex()
        var beforeRead: suspend () -> Unit = {}
        var beforeCommit: suspend () -> Unit = {}
        var afterCommit: suspend (Preferences) -> Unit = {}

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val committed = commits.withLock {
                val candidate = transform(values.value)
                beforeCommit()
                values.value = candidate
                candidate
            }
            afterCommit(committed)
            return committed
        }
    }
}
