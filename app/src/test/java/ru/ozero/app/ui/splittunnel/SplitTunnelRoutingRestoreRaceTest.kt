package ru.ozero.app.ui.splittunnel

import androidx.datastore.core.ReadScope
import androidx.datastore.core.Storage
import androidx.datastore.core.StorageConnection
import androidx.datastore.core.WriteScope
import androidx.datastore.core.createSingleProcessCoordinator
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.corebackup.AppBackupData
import ru.ozero.corebackup.AppBackupManager
import ru.ozero.corebackup.BackupCategory
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class SplitTunnelRoutingRestoreRaceTest : SplitTunnelViewModelFixture() {
    @Test
    fun `a failed routing save cannot leave a successfully restored external policy hidden`() = runTest {
        val previous = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        val imported = RoutingConfig(
            dnsProvider = DnsProvider.GOOGLE,
            groups = listOf(
                RoutingGroup(
                    "restored", "Restored", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
        )
        val attempted = RoutingConfig(dnsProvider = DnsProvider.CLOUDFLARE)
        val restoredJson = RoutingConfigCodec.toJson(imported)
        val attemptedJson = RoutingConfigCodec.toJson(attempted)
        val disk = GatedRoutingStorage(restoredJson, attemptedJson)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val store = PreferenceDataStoreFactory.create(storage = disk, scope = scope)
        val repository = SettingsRepositoryImpl(
            store,
            object : AutoStartGateway {
                override fun setAutoStart(enabled: Boolean) = Unit
            }
        )
        repository.setRoutingConfigJson(RoutingConfigCodec.toJson(previous))
        val split = setOf(BackupCategory.SPLIT_TUNNEL)
        val backup = AppBackupManager(store, mockk(), mockk(), dao)
        val archive = backup.export(split).let {
            it.copy(settings = it.settings.copy(routingConfigJson = restoredJson))
        }
        val vm = SplitTunnelViewModel(apps, dao, repository, tunnelController)
        try {
            advanceUntilIdle()
            assertEquals(previous, vm.routingPolicy.value.config)
            val initialAttempt = vm.routingPolicy.value.writeAttempt
            val restoring = async { backup.import(archive, split) }
            advanceUntilIdle()
            assertTrue(disk.restoreWriteEntered.isCompleted)

            vm.onRoutingConfigChange(attempted)
            advanceUntilIdle()
            assertTrue(vm.routingPolicy.value.saving)
            disk.releaseRestore.complete(Unit)
            advanceUntilIdle()
            restoring.await()
            assertTrue(disk.localWriteEntered.isCompleted)
            assertEquals(restoredJson, disk.committed[SettingsKeys.ROUTING_CONFIG_JSON])
            assertEquals(previous, vm.routingPolicy.value.config)

            disk.releaseLocal.complete(Unit)
            advanceUntilIdle()
            assertEquals(restoredJson, store.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])
            val failed = vm.routingPolicy.value
            assertTrue(failed.loaded)
            assertEquals(initialAttempt + 1, failed.writeAttempt)
            assertFalse(failed.saving)
            assertEquals("Не удалось сохранить правила.", failed.error)
            assertEquals(imported, failed.config)

            val nextRestore = imported.copy(dnsProvider = DnsProvider.QUAD9)
            restoreAfterFailure(backup, archive, vm, nextRestore)

            val retry = nextRestore.copy(privateDirect = false)
            vm.onRoutingConfigChange(retry)
            advanceUntilIdle()
            assertEquals(RoutingConfigCodec.toJson(retry), store.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])
            assertEquals(retry, vm.routingPolicy.value.config)
            assertEquals(initialAttempt + 2, vm.routingPolicy.value.writeAttempt)
            assertFalse(vm.routingPolicy.value.saving)
            assertEquals(null, vm.routingPolicy.value.error)
        } finally {
            disk.releaseRestore.complete(Unit)
            disk.releaseLocal.complete(Unit)
            vm.viewModelScope.cancel()
            scope.cancel()
            runCurrent()
        }
    }

    @Test
    fun `a successful pending save still yields to a later durable restore`() = runTest {
        val previous = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        val attempted = RoutingConfig(dnsProvider = DnsProvider.CLOUDFLARE)
        val imported = RoutingConfig(dnsProvider = DnsProvider.GOOGLE)
        val attemptedJson = RoutingConfigCodec.toJson(attempted)
        val restoredJson = RoutingConfigCodec.toJson(imported)
        val disk = GatedRoutingStorage(restoredJson, attemptedJson, failLocalWrite = false)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val store = PreferenceDataStoreFactory.create(storage = disk, scope = scope)
        val repository = SettingsRepositoryImpl(
            store,
            object : AutoStartGateway {
                override fun setAutoStart(enabled: Boolean) = Unit
            }
        )
        repository.setRoutingConfigJson(RoutingConfigCodec.toJson(previous))
        val split = setOf(BackupCategory.SPLIT_TUNNEL)
        val backup = AppBackupManager(store, mockk(), mockk(), dao)
        val archive = backup.export(split).let {
            it.copy(settings = it.settings.copy(routingConfigJson = restoredJson))
        }
        val vm = SplitTunnelViewModel(apps, dao, repository, tunnelController)
        try {
            advanceUntilIdle()
            val initialAttempt = vm.routingPolicy.value.writeAttempt
            vm.onRoutingConfigChange(attempted)
            advanceUntilIdle()
            assertTrue(disk.localWriteEntered.isCompleted)
            assertTrue(vm.routingPolicy.value.saving)
            val restoring = async { backup.import(archive, split) }
            advanceUntilIdle()
            disk.releaseLocal.complete(Unit)
            advanceUntilIdle()
            assertTrue(disk.restoreWriteEntered.isCompleted)
            assertEquals(attempted, vm.routingPolicy.value.config)
            assertEquals(initialAttempt + 1, vm.routingPolicy.value.writeAttempt)
            assertFalse(vm.routingPolicy.value.saving)
            assertEquals(null, vm.routingPolicy.value.error)

            disk.releaseRestore.complete(Unit)
            advanceUntilIdle()
            restoring.await()
            assertEquals(restoredJson, store.data.first()[SettingsKeys.ROUTING_CONFIG_JSON])
            assertEquals(imported, vm.routingPolicy.value.config)
            assertEquals(initialAttempt + 1, vm.routingPolicy.value.writeAttempt)
            assertFalse(vm.routingPolicy.value.saving)
            assertEquals(null, vm.routingPolicy.value.error)
        } finally {
            disk.releaseRestore.complete(Unit)
            disk.releaseLocal.complete(Unit)
            vm.viewModelScope.cancel()
            scope.cancel()
            runCurrent()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun latestRestoreRemainsEditableWhenUiObserverMissesTheIntermediateSave(restoreOriginal: Boolean) = runTest {
        val previous = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        val attempted = RoutingConfig(dnsProvider = DnsProvider.CLOUDFLARE)
        val imported = if (restoreOriginal) previous else RoutingConfig(dnsProvider = DnsProvider.GOOGLE)
        val attemptedJson = RoutingConfigCodec.toJson(attempted)
        val restoredJson = RoutingConfigCodec.toJson(imported)
        val disk = GatedRoutingStorage(restoredJson, attemptedJson, failLocalWrite = false)
        disk.releaseRestore.complete(Unit)
        val storageClock = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(storageClock))
        val store = PreferenceDataStoreFactory.create(storage = disk, scope = scope)
        val repository = SettingsRepositoryImpl(
            store,
            object : AutoStartGateway {
                override fun setAutoStart(enabled: Boolean) = Unit
            },
        )
        val split = setOf(BackupCategory.SPLIT_TUNNEL)
        val backup = AppBackupManager(store, mockk(), mockk(), dao)
        val create = scope.async {
            repository.setRoutingConfigJson(RoutingConfigCodec.toJson(previous))
            backup.export(split).let { it.copy(settings = it.settings.copy(routingConfigJson = restoredJson)) }
        }
        storageClock.advanceUntilIdle()
        val archive = create.getCompleted()
        val vm = SplitTunnelViewModel(apps, dao, repository, tunnelController)
        try {
            repeat(5) {
                runCurrent()
                storageClock.advanceUntilIdle()
            }
            assertEquals(previous, vm.routingPolicy.value.config)
            vm.onRoutingConfigChange(attempted)
            repeat(5) {
                runCurrent()
                storageClock.advanceUntilIdle()
            }
            assertTrue(disk.localWriteEntered.isCompleted)
            assertTrue(vm.routingPolicy.value.saving)
            val restoring = scope.async { backup.import(archive, split) }
            disk.releaseLocal.complete(Unit)
            storageClock.advanceUntilIdle()
            assertTrue(disk.restoreWriteEntered.isCompleted)
            restoring.getCompleted()
            assertEquals(restoredJson, disk.committed[SettingsKeys.ROUTING_CONFIG_JSON])
            repeat(5) {
                runCurrent()
                storageClock.advanceUntilIdle()
            }
            assertEquals(imported, vm.routingPolicy.value.config)
            assertFalse(vm.routingPolicy.value.saving)
        } finally {
            disk.releaseLocal.complete(Unit)
            disk.releaseRestore.complete(Unit)
            vm.viewModelScope.cancel()
            scope.cancel()
            runCurrent()
            storageClock.advanceUntilIdle()
        }
    }

    private suspend fun TestScope.restoreAfterFailure(
        backup: AppBackupManager, archive: AppBackupData, vm: SplitTunnelViewModel, next: RoutingConfig,
    ) {
        val failed = vm.routingPolicy.value
        val settings = archive.settings.copy(routingConfigJson = RoutingConfigCodec.toJson(next))
        val nextArchive = archive.copy(settings = settings)
        backup.import(nextArchive, setOf(BackupCategory.SPLIT_TUNNEL))
        advanceUntilIdle()
        val observed = vm.routingPolicy.value
        assertEquals(next, observed.config)
        assertNull(observed.error)
        assertEquals(AndroidRoutingWriteResult(failed.writeAttempt, failed.error), observed.lastWrite)
    }

    /** Real Preferences DataStore owns the actor and coordinator; only its storage writes are gated. */
    private class GatedRoutingStorage(
        private val restoredJson: String,
        private val attemptedJson: String,
        private val failLocalWrite: Boolean = true,
    ) : Storage<Preferences> {
        val restoreWriteEntered = CompletableDeferred<Unit>()
        val releaseRestore = CompletableDeferred<Unit>()
        val localWriteEntered = CompletableDeferred<Unit>()
        val releaseLocal = CompletableDeferred<Unit>()
        var committed: Preferences = emptyPreferences()
            private set

        override fun createConnection(): StorageConnection<Preferences> = object : StorageConnection<Preferences> {
            override val coordinator = createSingleProcessCoordinator("routing-fixture-${UUID.randomUUID()}")

            override suspend fun <R> readScope(block: suspend ReadScope<Preferences>.(locked: Boolean) -> R): R =
                object : ReadScope<Preferences> {
                    override suspend fun readData(): Preferences = committed
                    override fun close() = Unit
                }.block(true)

            override suspend fun writeScope(block: suspend WriteScope<Preferences>.() -> Unit) {
                var staged = committed
                object : WriteScope<Preferences> {
                    override suspend fun readData(): Preferences = staged
                    override suspend fun writeData(value: Preferences) {
                        when (value[SettingsKeys.ROUTING_CONFIG_JSON]) {
                            restoredJson -> {
                                restoreWriteEntered.complete(Unit)
                                releaseRestore.await()
                            }
                            attemptedJson -> {
                                localWriteEntered.complete(Unit)
                                releaseLocal.await()
                                if (failLocalWrite) throw IOException("fixture settings write unavailable")
                            }
                        }
                        staged = value
                    }
                    override fun close() = Unit
                }.block()
                committed = staged
            }

            override fun close() = Unit
        }
    }
}
