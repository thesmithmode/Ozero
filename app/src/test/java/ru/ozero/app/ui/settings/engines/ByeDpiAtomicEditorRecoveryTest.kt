package ru.ozero.app.ui.settings.engines

import androidx.datastore.core.ReadScope
import androidx.datastore.core.Storage
import androidx.datastore.core.StorageConnection
import androidx.datastore.core.WriteScope
import androidx.datastore.core.createSingleProcessCoordinator
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsKeys
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ByeDpiAtomicEditorRecoveryTest {
    @Test
    fun failedEditorSavePreservesAllCommittedSettingsAndSameDraftCanRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val disk = EditorStorage()
        val data = PreferenceDataStoreFactory.create(storage = disk, scope = scope)
        val repository = SettingsRepositoryImpl(data, mockk<AutoStartGateway>(relaxed = true))
        val initialUi = ByeDpiUiSettings.DEFAULT
        val nextUi = initialUi.copy(maxConnections = initialUi.maxConnections + 1)
        data.edit { prefs ->
            prefs[SettingsKeys.BYDPI_WINNING_ARGS] = "old-editor-value"
            prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] = false
            prefs[SettingsKeys.BYDPI_USE_UI_MODE] = true
            prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = initialUi.toJson()
            prefs[SettingsKeys.CUSTOM_DNS_SERVERS] = "192.0.2.1"
            prefs[SettingsKeys.AUTO_START] = false
        }
        val initial = data.data.first()
        val model = ByeDpiEngineSettingsViewModel(repository)
        try {
            advanceUntilIdle()
            model.onArgsChange("new-editor-value")
            model.onDnsChange("192.0.2.2")
            model.onToggleUiMode(false)
            model.onUiSettingsChange(nextUi)
            val draft = assertIs<ByeDpiSettingsUiState.Content>(model.uiState.value)
            assertTrue(draft.dirty)
            val writes = disk.writes
            disk.failModeWrite = true
            model.onSave()
            advanceUntilIdle()
            assertEquals(initial, data.data.first())
            assertEquals(writes, disk.writes)
            assertEquals(1, disk.refusals)
            assertEquals(draft, model.uiState.value)

            disk.failModeWrite = false
            model.onSave()
            advanceUntilIdle()
            val saved = data.data.first()
            assertEquals("new-editor-value", saved[SettingsKeys.BYDPI_WINNING_ARGS])
            assertEquals(false, saved[SettingsKeys.BYDPI_DEFAULT_ACCEPTED])
            assertEquals(false, saved[SettingsKeys.BYDPI_USE_UI_MODE])
            assertEquals(nextUi.toJson(), saved[SettingsKeys.BYDPI_UI_SETTINGS_JSON])
            assertEquals("192.0.2.2", saved[SettingsKeys.CUSTOM_DNS_SERVERS])
            assertEquals(false, saved[SettingsKeys.AUTO_START])
            assertEquals(writes + 1, disk.writes)
            assertFalse(assertIs<ByeDpiSettingsUiState.Content>(model.uiState.value).dirty)
            assertEquals(1, disk.refusals)
        } finally {
            model.viewModelScope.cancel()
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedResetPreservesPriorSettingsAndRetryResetsOnlyIntendedFields() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val disk = EditorStorage()
        val data = PreferenceDataStoreFactory.create(storage = disk, scope = scope)
        val repository = SettingsRepositoryImpl(data, mockk<AutoStartGateway>(relaxed = true))
        val oldUi = ByeDpiUiSettings.DEFAULT.copy(maxConnections = ByeDpiUiSettings.DEFAULT.maxConnections + 1)
        data.edit { prefs ->
            prefs[SettingsKeys.BYDPI_WINNING_ARGS] = "old-editor-value"
            prefs[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] = false
            prefs[SettingsKeys.BYDPI_USE_UI_MODE] = false
            prefs[SettingsKeys.BYDPI_UI_SETTINGS_JSON] = oldUi.toJson()
            prefs[SettingsKeys.CUSTOM_DNS_SERVERS] = "192.0.2.1"
        }
        val initial = data.data.first()
        val model = ByeDpiEngineSettingsViewModel(repository)
        try {
            advanceUntilIdle()
            val original = model.uiState.value
            val writes = disk.writes
            disk.failDefaultWrite = true
            model.onResetToDefault()
            advanceUntilIdle()
            assertEquals(initial, data.data.first())
            assertEquals(writes, disk.writes)
            assertEquals(1, disk.refusals)
            assertEquals(original, model.uiState.value)

            disk.failDefaultWrite = false
            model.onResetToDefault()
            advanceUntilIdle()
            val saved = data.data.first()
            assertNull(saved[SettingsKeys.BYDPI_WINNING_ARGS])
            assertEquals(true, saved[SettingsKeys.BYDPI_DEFAULT_ACCEPTED])
            assertEquals(ByeDpiUiSettings.DEFAULT.toJson(), saved[SettingsKeys.BYDPI_UI_SETTINGS_JSON])
            assertEquals(false, saved[SettingsKeys.BYDPI_USE_UI_MODE])
            assertEquals("192.0.2.1", saved[SettingsKeys.CUSTOM_DNS_SERVERS])
            assertEquals(writes + 1, disk.writes)
            val reset = assertIs<ByeDpiSettingsUiState.Content>(model.uiState.value)
            assertEquals(reset.defaultArgs, reset.args)
            assertFalse(reset.dirty)
            assertEquals(1, disk.refusals)
        } finally {
            model.viewModelScope.cancel()
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    private class EditorStorage : Storage<Preferences> {
        private var committed: Preferences = emptyPreferences()
        var failModeWrite = false
        var failDefaultWrite = false
        var writes = 0
            private set
        var refusals = 0
            private set

        override fun createConnection(): StorageConnection<Preferences> = object : StorageConnection<Preferences> {
            override val coordinator = createSingleProcessCoordinator("editor-fixture-${UUID.randomUUID()}")

            override suspend fun <R> readScope(block: suspend ReadScope<Preferences>.(Boolean) -> R): R =
                object : ReadScope<Preferences> {
                    override suspend fun readData(): Preferences = committed
                    override fun close() = Unit
                }.block(true)

            override suspend fun writeScope(block: suspend WriteScope<Preferences>.() -> Unit) {
                var staged = committed
                object : WriteScope<Preferences> {
                    override suspend fun readData(): Preferences = staged

                    override suspend fun writeData(value: Preferences) {
                        val modeDenied = failModeWrite && value[SettingsKeys.BYDPI_USE_UI_MODE] == false
                        val resetDenied = failDefaultWrite && value[SettingsKeys.BYDPI_DEFAULT_ACCEPTED] == true
                        if (modeDenied || resetDenied) {
                            refusals++
                            throw IOException("fixture editor storage unavailable")
                        }
                        staged = value
                        writes++
                    }

                    override fun close() = Unit
                }.block()
                committed = staged
            }

            override fun close() = Unit
        }
    }
}
