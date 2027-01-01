package ru.ozero.app

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.test.core.app.ApplicationProvider
import dagger.hilt.internal.GeneratedComponentManager
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVpnService
import ru.ozero.app.di.BackupModule
import ru.ozero.app.settings.BootReceiverAutoStartGateway
import ru.ozero.app.settings.LegacyEnginePreferencesMigration
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.AppBackupSerializer
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.settings.SettingsKeys
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = BootReceiverTestApplication::class)
class BootReceiverTrafficModeTest {

    @After
    fun resetBootReceiverState() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        BootReceiver.prefs(app).edit().clear().commit()
        ShadowVpnService.setPrepareResult(null)
        shadowOf(app).clearStartedServices()
    }

    @Test
    fun `real receiver handles boot action autostart permission and traffic mode matrix`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApplication = shadowOf(app)
        shadowApplication.clearStartedServices()
        try {
            scenarios().forEach { scenario ->
                shadowApplication.clearStartedServices()
                BootReceiver.prefs(app).edit().clear().commit()
                BootReceiver.setAutoStart(app, scenario.autoStart)
                ShadowVpnService.setPrepareResult(scenario.prepareResult)

                val dataStore = FakePreferencesDataStore(scenario.rawTrafficMode, scenario.autoStart)
                val receiver = BootReceiver().apply {
                    settingsDataStore = dataStore
                    coroutineDispatcher = StandardTestDispatcher(testScheduler)
                }
                sendBroadcastTo(receiver, app, Intent(scenario.action))

                if (scenario.action == Intent.ACTION_BOOT_COMPLETED) {
                    assertTrue(shadowOf(receiver).wentAsync(), "${scenario.name}: boot must use goAsync")
                    // Run the receiver's IO coroutine through its finally block, which finishes goAsync.
                    advanceUntilIdle()
                } else {
                    assertFalse(shadowOf(receiver).wentAsync(), "${scenario.name}: unrelated broadcast is synchronous")
                }

                assertEquals(scenario.expectedDataReads, dataStore.readCount.value, "${scenario.name}: DataStore reads")
                val startedServices = shadowApplication.getAllStartedServices()
                if (scenario.expectedStarted) {
                    assertEquals(1, startedServices.size, "${scenario.name}: exactly one foreground service request")
                    val started = startedServices.single()
                    assertEquals(OzeroVpnService::class.java.name, started.component?.className, scenario.name)
                    assertEquals(OzeroVpnService.ACTION_START, started.action, scenario.name)
                } else {
                    assertTrue(startedServices.isEmpty(), "${scenario.name}: should not start VPN service")
                }
            }
        } finally {
            BootReceiver.prefs(app).edit().clear().commit()
            ShadowVpnService.setPrepareResult(null)
            shadowApplication.clearStartedServices()
        }
    }

    @Test
    fun `restoring selected auto start controls the real boot receiver on a clean install`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dataStore = FakePreferencesDataStore(null)
        val manager = BackupModule.provideAppBackupManager(
            context = app,
            ozeroSettings = dataStore,
            warpSlotStore = mockk(),
            urnetworkStore = mockk(),
            splitRuleDao = mockk(),
            fptnStore = mockk(),
            strategyProvider = mockk(),
            urnetworkDeviceIdentity = mockk(),
            masqueStore = mockk(),
            autoStartGateway = BootReceiverAutoStartGateway(app),
            singboxProvider = mockk(),
        )
        BootReceiver.prefs(app).edit().clear().commit()
        ShadowVpnService.setPrepareResult(null)
        val receiver = BootReceiver().apply {
            settingsDataStore = dataStore
            coroutineDispatcher = StandardTestDispatcher(testScheduler)
        }
        suspend fun restore(settings: String, category: BackupCategory = BackupCategory.GENERAL_SETTINGS) {
            val backup = AppBackupSerializer.deserialize("""{"version":4,"settings":{$settings}}""")
            manager.import(backup, setOf(category))
        }
        val shadowApplication = shadowOf(app)
        restore("\"autoStart\":true")
        restore("\"autoStart\":false", BackupCategory.DNS_HOSTS)
        restore("\"ipv6Enabled\":false")
        shadowApplication.clearStartedServices()
        sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()
        assertEquals(OzeroVpnService.ACTION_START, shadowApplication.getAllStartedServices().single().action)

        val blocked = listOf(
            "\"autoStart\":false",
            "\"autoStart\":true,\"manualEngine\":\"MASTERDNS\"",
            "\"autoStart\":true,\"manualEngine\":\"TGWSS\"",
            "\"autoStart\":true,\"engineAutoPriority\":\"tgwss,TGWSS\"",
        )
        for (settings in blocked) {
            restore("\"autoStart\":true")
            restore(settings)
            assertFalse(BootReceiver.prefs(app).getBoolean("auto_start_on_boot", true))
            shadowApplication.clearStartedServices()
            sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))
            advanceUntilIdle()
            assertTrue(shadowApplication.getAllStartedServices().isEmpty())
        }
    }

    @Test
    fun `migrated backup requires a manual start on a fresh install even after a false override`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val gateway = BootReceiverAutoStartGateway(app)
        val source = FakePreferencesDataStore("TUN", true)
        source.edit { it[SettingsKeys.MANUAL_ENGINE] = "TGWSS" }
        source.updateData { LegacyEnginePreferencesMigration.migrate(it) }
        val general = setOf(BackupCategory.GENERAL_SETTINGS)
        val exporter = AppBackupManager(source, mockk(), mockk(), mockk())
        val encoded = AppBackupSerializer.serialize(exporter.export(general))
        assertFalse(encoded.contains("TGWSS"))
        val backup = AppBackupSerializer.deserialize(encoded)
        assertEquals(true, backup.settings.engineConfirmationRequired)
        assertEquals(false, backup.settings.autoStart)

        val fresh = FakePreferencesDataStore(null)
        val importer = AppBackupManager(fresh, mockk(), mockk(), mockk(), autoStartGateway = gateway)
        val repository = SettingsRepositoryImpl(fresh, gateway)
        importer.import(backup, general)
        assertTrue(repository.settings.first().engineConfirmationRequired)
        val forged = backup.settings.copy(engineConfirmationRequired = false, autoStart = true)
        importer.import(backup.copy(settings = forged), general)
        assertTrue(repository.settings.first().engineConfirmationRequired)
        assertFalse(repository.settings.first().autoStart)
        assertFalse(BootReceiver.prefs(app).getBoolean("auto_start_on_boot", true))

        repository.confirmEngineSelection()
        assertFalse(repository.settings.first().engineConfirmationRequired)
        assertFalse(repository.settings.first().autoStart)
        assertFalse(AppBackupSerializer.serialize(importer.export(general)).contains("engineConfirmationRequired"))
    }

    @Test
    fun `legacy removed engine prevents boot even if the boot flag is set`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApplication = shadowOf(app)
        shadowApplication.clearStartedServices()
        val dataStore = FakePreferencesDataStore("TUN")
        dataStore.edit {
            it[SettingsKeys.MANUAL_ENGINE] = "MASTERDNS"
            it[SettingsKeys.AUTO_START] = true
        }
        val receiver = BootReceiver().apply {
            settingsDataStore = dataStore
            coroutineDispatcher = StandardTestDispatcher(testScheduler)
        }
        BootReceiver.setAutoStart(app, true)
        ShadowVpnService.setPrepareResult(null)
        sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()

        assertTrue(shadowApplication.getAllStartedServices().isEmpty())

        val repository = SettingsRepositoryImpl(dataStore, BootReceiverAutoStartGateway(app))
        repository.confirmEngineSelection()
        sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()
        assertTrue(shadowApplication.getAllStartedServices().isEmpty())
        assertFalse(repository.settings.first().autoStart)
    }

    @Test
    fun `restored and rolled back settings take precedence over stale boot preferences`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = FakePreferencesDataStore("PROXY")
        val manager = BackupModule.provideAppBackupManager(
            context = app,
            ozeroSettings = store,
            warpSlotStore = mockk(),
            urnetworkStore = mockk(),
            splitRuleDao = mockk(),
            fptnStore = mockk(),
            strategyProvider = mockk(),
            urnetworkDeviceIdentity = mockk(),
            masqueStore = mockk(),
            autoStartGateway = BootReceiverAutoStartGateway(app),
            singboxProvider = mockk(),
        )
        val receiver = BootReceiver().apply {
            settingsDataStore = store
            coroutineDispatcher = StandardTestDispatcher(testScheduler)
        }
        ShadowVpnService.setPrepareResult(null)
        val services = shadowOf(app)
        for (enabled in listOf(true, false)) {
            val backup = AppBackupSerializer.deserialize(
                """{"version":4,"settings":{"autoStart":$enabled,"ipv6Enabled":true}}""",
            )
            manager.import(backup, setOf(BackupCategory.GENERAL_SETTINGS))
            // Simulate an interrupted mirror write or a rollback of the durable setting.
            BootReceiver.setAutoStart(app, !enabled)
            services.clearStartedServices()
            sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))
            advanceUntilIdle()
            assertEquals(if (enabled) 1 else 0, services.getAllStartedServices().size)
            assertEquals(true, store.data.first()[SettingsKeys.IPV6_ENABLED])
        }
        val beforeRestore = store.data.first()
        val enabledBackup = AppBackupSerializer.deserialize("""{"version":4,"settings":{"autoStart":true}}""")
        manager.import(enabledBackup, setOf(BackupCategory.GENERAL_SETTINGS))
        store.updateData { beforeRestore }
        assertTrue(BootReceiver.prefs(app).getBoolean("auto_start_on_boot", false))
        services.clearStartedServices()
        sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()
        assertTrue(services.getAllStartedServices().isEmpty())
        assertEquals(true, store.data.first()[SettingsKeys.IPV6_ENABLED])
        BootReceiver.prefs(app).edit().clear().commit()
        services.clearStartedServices()
    }

    @Test
    fun `receiver finishes asynchronous boot when settings read fails`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApplication = shadowOf(app)
        shadowApplication.clearStartedServices()
        val error = IllegalStateException("settings unavailable")
        var reportedError: Throwable? = null
        val receiver = BootReceiver().apply {
            settingsDataStore = FailingPreferencesDataStore(error)
            coroutineDispatcher = StandardTestDispatcher(testScheduler)
            coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable -> reportedError = throwable }
        }
        BootReceiver.setAutoStart(app, true)
        ShadowVpnService.setPrepareResult(null)

        sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertTrue(shadowOf(receiver).wentAsync())
        advanceUntilIdle()
        assertEquals(error, reportedError)
        assertTrue(shadowApplication.getAllStartedServices().isEmpty())
    }

    @Test
    fun `a temporary settings IO failure skips autostart and later readable boot can start`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApplication = shadowOf(app)
        var unavailable = true
        var reportedError: Throwable? = null
        val store = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow {
                if (unavailable) throw IOException("fixture settings read failure")
                emit(preferencesOf(SettingsKeys.AUTO_START to true, SettingsKeys.TRAFFIC_MODE to "PROXY"))
            }

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                error("BootReceiver must not write settings")
        }
        val receiver = BootReceiver().apply {
            settingsDataStore = store
            coroutineDispatcher = StandardTestDispatcher(testScheduler)
            coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable -> reportedError = throwable }
        }
        BootReceiver.setAutoStart(app, true)
        ShadowVpnService.setPrepareResult(Intent("permission dialog"))

        sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()
        assertTrue(shadowOf(receiver).wentAsync())
        assertEquals(null, reportedError)
        assertTrue(shadowApplication.getAllStartedServices().isEmpty())

        unavailable = false
        sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()
        assertEquals(null, reportedError)
        assertEquals(OzeroVpnService.ACTION_START, shadowApplication.getAllStartedServices().single().action)
    }

    @Test
    fun `receiver finishes asynchronous boot when settings read is cancelled`() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApplication = shadowOf(app)
        shadowApplication.clearStartedServices()
        var reportedError: Throwable? = null
        val receiver = BootReceiver().apply {
            settingsDataStore =
                FailingPreferencesDataStore(CancellationException("settings read cancelled"))
            coroutineDispatcher = StandardTestDispatcher(testScheduler)
            coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable -> reportedError = throwable }
        }
        BootReceiver.setAutoStart(app, true)
        ShadowVpnService.setPrepareResult(null)

        sendBroadcastTo(receiver, app, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertTrue(shadowOf(receiver).wentAsync())
        advanceUntilIdle()
        assertTrue(shadowOf(receiver).wentAsync())
        assertEquals(null, reportedError)
        assertTrue(shadowApplication.getAllStartedServices().isEmpty())
    }

    private data class Scenario(
        val name: String,
        val action: String,
        val autoStart: Boolean,
        val rawTrafficMode: String?,
        val prepareResult: Intent?,
        val expectedStarted: Boolean,
        val expectedDataReads: Int,
    )

    private fun sendBroadcastTo(receiver: BootReceiver, app: Application, intent: Intent) {
        (app as BootReceiverTestApplication).store = receiver.settingsDataStore
        val filter = IntentFilter(intent.action).apply { addDataScheme("ozero-test") }
        intent.data = Uri.parse("ozero-test://boot-receiver")
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            app.sendBroadcast(intent)
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            app.unregisterReceiver(receiver)
        }
    }

    private class FakePreferencesDataStore(
        rawTrafficMode: String?,
        autoStart: Boolean? = null,
    ) : DataStore<Preferences> {
        private val value = MutableStateFlow(
            preferencesOf().toMutablePreferences().apply {
                rawTrafficMode?.let { this[SettingsKeys.TRAFFIC_MODE] = it }
                autoStart?.let { this[SettingsKeys.AUTO_START] = it }
            }.toPreferences(),
        )
        val readCount = MutableStateFlow(0)
        override val data: Flow<Preferences> = flow {
            readCount.value += 1
            emit(value.value)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(value.value)
            value.value = updated
            return updated
        }
    }

    private class FailingPreferencesDataStore(private val error: Throwable) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw error }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw error
    }

    private companion object {
        fun scenarios(): List<Scenario> =
            bootDispatchScenarios() +
                vpnPermissionScenarios() +
                legacyTrafficModeScenarios()

        private fun bootDispatchScenarios(): List<Scenario> = listOf(
            Scenario(
                name = "unrelated action skips all work",
                action = "ru.ozero.app.TEST_OTHER_ACTION",
                autoStart = true,
                rawTrafficMode = "TUN",
                prepareResult = Intent("permission dialog"),
                expectedStarted = false,
                expectedDataReads = 0,
            ),
            Scenario(
                name = "boot with autostart disabled",
                action = Intent.ACTION_BOOT_COMPLETED,
                autoStart = false,
                rawTrafficMode = "PROXY",
                prepareResult = null,
                expectedStarted = false,
                expectedDataReads = 1,
            ),
        )

        private fun vpnPermissionScenarios(): List<Scenario> = listOf(
            Scenario(
                name = "TUN without permission is skipped",
                action = Intent.ACTION_BOOT_COMPLETED,
                autoStart = true,
                rawTrafficMode = "TUN",
                prepareResult = Intent("permission dialog"),
                expectedStarted = false,
                expectedDataReads = 1,
            ),
            Scenario(
                name = "TUN with permission starts service",
                action = Intent.ACTION_BOOT_COMPLETED,
                autoStart = true,
                rawTrafficMode = "TUN",
                prepareResult = null,
                expectedStarted = true,
                expectedDataReads = 1,
            ),
            Scenario(
                name = "PROXY bypasses VPN prepare permission",
                action = Intent.ACTION_BOOT_COMPLETED,
                autoStart = true,
                rawTrafficMode = "PROXY",
                prepareResult = Intent("permission dialog"),
                expectedStarted = true,
                expectedDataReads = 1,
            ),
        )

        private fun legacyTrafficModeScenarios(): List<Scenario> = listOf(
            Scenario(
                name = "malformed mode falls back to default TUN",
                action = Intent.ACTION_BOOT_COMPLETED,
                autoStart = true,
                rawTrafficMode = "NOT_A_TRAFFIC_MODE",
                prepareResult = Intent("permission dialog"),
                expectedStarted = false,
                expectedDataReads = 1,
            ),
            Scenario(
                name = "malformed mode starts when default TUN has permission",
                action = Intent.ACTION_BOOT_COMPLETED,
                autoStart = true,
                rawTrafficMode = "proxy",
                prepareResult = null,
                expectedStarted = true,
                expectedDataReads = 1,
            ),
            Scenario(
                name = "absent mode falls back to default TUN",
                action = Intent.ACTION_BOOT_COMPLETED,
                autoStart = true,
                rawTrafficMode = null,
                prepareResult = Intent("permission dialog"),
                expectedStarted = false,
                expectedDataReads = 1,
            ),
            Scenario(
                name = "absent mode starts when default TUN has permission",
                action = Intent.ACTION_BOOT_COMPLETED,
                autoStart = true,
                rawTrafficMode = null,
                prepareResult = null,
                expectedStarted = true,
                expectedDataReads = 1,
            ),
        )
    }
}

class BootReceiverTestApplication : Application(), GeneratedComponentManager<BootReceiver_GeneratedInjector> {
    lateinit var store: DataStore<Preferences>

    override fun generatedComponent(): BootReceiver_GeneratedInjector = object : BootReceiver_GeneratedInjector {
        override fun injectBootReceiver(receiver: BootReceiver) {
            receiver.settingsDataStore = store
        }
    }
}
