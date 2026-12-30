package ru.ozero.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.File

abstract class SettingsRepositoryFixture {

    @TempDir
    lateinit var tmpDir: File

    private lateinit var scope: CoroutineScope
    protected lateinit var dataStore: DataStore<Preferences>
    protected lateinit var autoStartGateway: FakeAutoStartGateway
    protected lateinit var repository: SettingsRepository

    @BeforeEach
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tmpDir, "settings.preferences_pb") },
        )
        autoStartGateway = FakeAutoStartGateway()
        repository = SettingsRepositoryImpl(dataStore, autoStartGateway)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    protected class FakeAutoStartGateway : AutoStartGateway {
        val invocations = mutableListOf<Boolean>()

        override fun setAutoStart(enabled: Boolean) {
            invocations += enabled
        }
    }
}
