package ru.ozero.app.ui.splittunnel

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.commonvpn.TunnelController
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.BackupCategory
import ru.ozero.corestorage.OzeroDatabase
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SplitTunnelMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LegacyModeRestoreTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun openingAnOldInstallationWhileRestoreCommitsDoesNotReplaceTheNewSplitMode() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(rule.activity.cacheDir, "old-split-restore.preferences_pb")
        val actual = PreferenceDataStoreFactory.create(scope = scope) { file }
        val store = HeldModeRestore(actual)
        val repository = SettingsRepositoryImpl(store, mockk())
        val db = Room.inMemoryDatabaseBuilder(rule.activity, OzeroDatabase::class.java).build()
        val dao = db.appSplitRuleDao()
        val manager = AppBackupManager(store, mockk(), mockk(), dao)
        val split = setOf(BackupCategory.SPLIT_TUNNEL)
        val row = AppSplitRule("example.editor", true)
        val backup = runBlocking {
            repository.setSplitMode(SplitTunnelMode.BLOCKLIST)
            dao.upsert(row)
            manager.export(split).also {
                repository.setSplitMode(SplitTunnelMode.BYPASS_LAN)
                dao.deleteAll()
            }
        }
        var vm: SplitTunnelViewModel? = null
        try {
            val restore = scope.async { manager.import(backup, split) }
            waitFor { store.entered.isCompleted }
            val before = store.enteredWrites.get()
            vm = SplitTunnelViewModel(SplitTunnelTestApps(emptyList()), dao, repository, TunnelController())
            waitFor { store.enteredWrites.get() > before }
            store.release.complete(Unit)
            waitFor { restore.isCompleted && store.enteredWrites.get() == store.finishedWrites.get() }
            runBlocking { restore.await() }
            assertEquals(listOf(row), runBlocking { dao.getForMode(true) })
            assertEquals(SplitTunnelMode.BLOCKLIST, runBlocking { repository.settings.first().splitMode })
        } finally {
            store.release.complete(Unit)
            vm?.viewModelScope?.cancel()
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun openingALegacyProfileStillPersistsAllAndKeepsItsRules() {
        val file = File(rule.activity.cacheDir, "legacy-mode.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val actual = PreferenceDataStoreFactory.create(scope = scope) { file }
        val repository = SettingsRepositoryImpl(actual, mockk())
        val dao = SplitTunnelTestRuleDao()
        val row = AppSplitRule("example.editor", true)
        runBlocking {
            dao.upsert(row)
            repository.setSplitMode(SplitTunnelMode.BYPASS_LAN)
        }
        val vm = SplitTunnelViewModel(SplitTunnelTestApps(emptyList()), dao, repository, TunnelController())
        try {
            waitFor { runBlocking { actual.data.first()[SettingsKeys.SPLIT_MODE] == SplitTunnelMode.ALL.name } }
            assertEquals(listOf(row), dao.flow.value)
        } finally {
            vm.viewModelScope.cancel()
            scope.cancel()
        }
    }

    private class HeldModeRestore(private val actual: DataStore<Preferences>) : DataStore<Preferences> by actual {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val enteredWrites = AtomicInteger()
        val finishedWrites = AtomicInteger()

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            enteredWrites.incrementAndGet()
            return try {
                actual.updateData { old ->
                    val next = transform(old)
                    if (old[SettingsKeys.SPLIT_MODE] == SplitTunnelMode.BYPASS_LAN.name &&
                        next[SettingsKeys.SPLIT_MODE] == SplitTunnelMode.BLOCKLIST.name
                    ) {
                        entered.complete(Unit)
                        release.await()
                    }
                    next
                }
            } finally {
                finishedWrites.incrementAndGet()
            }
        }
    }

    private fun waitFor(condition: () -> Boolean) = rule.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }
}
