package ru.ozero.corebackup

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginefptn.FptnConfigStore
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.enginewarp.WarpConfigSlotStore
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class AppBackupLocalCommitTest {

    private val categories = setOf(BackupCategory.GENERAL_SETTINGS, BackupCategory.STRATEGY)
    private val importedStrategy = BackupStrategy(settings = BackupStrategySettings(evolutionTargetFitness = 0.88f))
    private val originalStrategy = BackupStrategy(settings = BackupStrategySettings(evolutionTargetFitness = 0.75f))
    private val unrelated = intPreferencesKey("unselected_fixture")

    @Test
    fun `strategy failure leaves general preferences untouched and retry restores both`() = runTest {
        val gateway = RecordingGateway()
        val fixture = fixture(gateway = gateway)
        fixture.strategy.failWrite = true

        assertFailsWith<IOException> { fixture.manager.import(backup(), categories) }

        assertEquals(fixture.before, fixture.preferences.data.first())
        assertEquals(originalStrategy, fixture.strategy.saved)
        assertEquals(0, fixture.preferences.attempts)
        fixture.strategy.failWrite = false
        fixture.manager.import(backup(), categories)
        assertImported(fixture)
        assertEquals(0, gateway.calls)
    }

    @Test
    fun `preferences write failure restores the exact previous strategy and permits retry`() = runTest {
        val fixture = fixture()
        fixture.preferences.failWrite = true

        assertFailsWith<IOException> { fixture.manager.import(backup(), categories) }

        assertEquals(fixture.before, fixture.preferences.data.first())
        assertEquals(originalStrategy, fixture.strategy.saved)
        assertEquals(1, fixture.preferences.attempts)
        fixture.preferences.failWrite = false
        fixture.manager.import(backup(), categories)
        assertImported(fixture)
    }

    @Test
    fun `unselected and absent strategies never enter the commit protocol`() = runTest {
        val fixture = fixture()
        fixture.strategy.failWrite = true
        fixture.manager.import(backup(), setOf(BackupCategory.GENERAL_SETTINGS))
        fixture.manager.import(backup().copy(strategy = null), categories)

        assertEquals("fr", fixture.preferences.data.first()[SettingsKeys.UI_LOCALE_TAG])
        assertEquals(originalStrategy, fixture.strategy.saved)
        assertEquals(0, fixture.strategy.attempts)
    }

    @Test
    fun `an export waits for an admitted local restore and sees consistent settings and strategy`() = runTest {
        val fixture = fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.strategy.beforeCommit = {
            entered.complete(Unit)
            release.await()
        }
        val restoring = async(start = CoroutineStart.UNDISPATCHED) { fixture.manager.import(backup(), categories) }
        entered.await()
        val exporting = async(start = CoroutineStart.UNDISPATCHED) { fixture.manager.export(categories) }
        try {
            assertFalse(exporting.isCompleted)
        } finally {
            release.complete(Unit)
        }

        restoring.await()
        val exported = exporting.await()
        assertEquals("fr", exported.settings.uiLocaleTag)
        assertEquals(importedStrategy, exported.strategy)
        assertImported(fixture)
    }

    @Test
    fun `cancellation during admitted local commit does not split strategy and preferences`() = runTest {
        val fixture = fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.strategy.beforeCommit = {
            entered.complete(Unit)
            release.await()
        }
        val restoring = launch(start = CoroutineStart.UNDISPATCHED) { fixture.manager.import(backup(), categories) }
        entered.await()
        restoring.cancel()
        release.complete(Unit)
        restoring.join()

        assertImported(fixture)
    }

    @Test
    fun `cancelled waiting import never writes a second local generation`() = runTest {
        val fixture = fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.strategy.beforeCommit = {
            entered.complete(Unit)
            release.await()
        }
        val restoring = launch(start = CoroutineStart.UNDISPATCHED) { fixture.manager.import(backup(), categories) }
        entered.await()
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            fixture.manager.import(backup().copy(strategy = originalStrategy), categories)
        }
        try {
            waiting.cancelAndJoin()
        } finally {
            release.complete(Unit)
        }
        restoring.join()

        assertEquals(1, fixture.strategy.attempts)
        assertImported(fixture)
    }

    @Test
    fun `gateway failure does not move strategy before the original independent restore step`() = runTest {
        val gateway = RecordingGateway(fail = true)
        val fixture = fixture(gateway = gateway)
        val data = backup().let { it.copy(settings = it.settings.copy(autoStart = true)) }

        assertFailsWith<IOException> { fixture.manager.import(data, categories) }

        assertEquals(1, gateway.calls)
        assertEquals(originalStrategy, fixture.strategy.saved)
        assertEquals(0, fixture.strategy.attempts)
        // Existing independent-gateway partial failure semantics are not changed.
        gateway.fail = false
        fixture.manager.import(data, categories)
        assertEquals(2, gateway.calls)
        assertEquals(importedStrategy, fixture.strategy.saved)
        assertEquals(true, fixture.preferences.data.first()[SettingsKeys.AUTO_START])
    }

    @Test
    fun `earlier selected URnetwork store failure never starts strategy restore`() = runTest {
        val fixture = fixture()

        val failure = assertFailsWith<IllegalStateException> {
            fixture.manager.import(backup(), categories + BackupCategory.URNETWORK)
        }

        assertEquals("Unexpected unrelated store invocation: update", failure.message)
        assertEquals(originalStrategy, fixture.strategy.saved)
        assertEquals(0, fixture.strategy.attempts)
    }

    @Test
    fun `earlier local FPTN store failure never starts strategy restore`() = runTest {
        val fixture = fixture(fptn = unusedStore<FptnConfigStore>())
        val data = backup().let { it.copy(settings = it.settings.copy(fptnToken = "synthetic-fixture")) }

        val failure = assertFailsWith<IllegalStateException> { fixture.manager.import(data, categories) }

        assertEquals("Unexpected unrelated store invocation: update", failure.message)
        assertEquals(originalStrategy, fixture.strategy.saved)
        assertEquals(0, fixture.strategy.attempts)
    }

    @Test
    fun `earlier nonempty profile store failure never starts strategy restore`() = runTest {
        val fixture = fixture()
        val slot = BackupWarpSlot(
            id = "fixture",
            name = "Local metadata",
            isActive = false,
            privateKey = "",
            publicKey = "",
            peerPublicKey = "",
            peerEndpoint = "",
            interfaceAddressV4 = "",
            interfaceAddressV6 = "",
            accountLicense = "",
            mtu = 1280,
            dnsServers = emptyList(),
            keepaliveSeconds = 0,
            awgJc = 0,
            awgJmin = 0,
            awgJmax = 0,
            awgS1 = 0,
            awgS2 = 0,
            awgH1 = 1,
            awgH2 = 2,
            awgH3 = 3,
            awgH4 = 4,
        )
        val failure = assertFailsWith<IllegalStateException> {
            fixture.manager.import(backup().copy(warpSlots = listOf(slot)), categories + BackupCategory.WARP)
        }

        assertEquals("Unexpected unrelated store invocation: replaceAll", failure.message)
        assertEquals(originalStrategy, fixture.strategy.saved)
        assertEquals(0, fixture.strategy.attempts)
    }

    @Test
    fun `empty profile category does not prevent the local commit rollback`() = runTest {
        val fixture = fixture()
        fixture.strategy.failWrite = true

        assertFailsWith<IOException> {
            fixture.manager.import(backup(), categories + BackupCategory.WARP)
        }

        assertEquals(fixture.before, fixture.preferences.data.first())
        assertEquals(originalStrategy, fixture.strategy.saved)
    }

    @Test
    fun `a changed preferences generation cannot add an OS action to the local commit`() = runTest {
        val gateway = RecordingGateway()
        val fixture = fixture(gateway = gateway)
        fixture.preferences.beforeUpdate = { previous ->
            previous.toMutablePreferences().apply { this[SettingsKeys.MANUAL_ENGINE] = "MASTERDNS" }
        }

        assertFailsWith<IllegalStateException> { fixture.manager.import(backup(), categories) }

        val saved = fixture.preferences.data.first()
        assertEquals("ru", saved[SettingsKeys.UI_LOCALE_TAG])
        assertEquals("MASTERDNS", saved[SettingsKeys.MANUAL_ENGINE])
        assertEquals(19, saved[unrelated])
        assertEquals(0, gateway.calls)
        assertEquals(originalStrategy, fixture.strategy.saved)
    }

    private suspend fun fixture(
        gateway: AutoStartGateway? = null,
        fptn: FptnConfigStore? = null,
    ): Fixture {
        val preferences = PreferencesStore()
        preferences.edit {
            it[SettingsKeys.UI_LOCALE_TAG] = "ru"
            it[unrelated] = 19
        }
        preferences.attempts = 0
        val strategy = StrategyStore(originalStrategy)
        return Fixture(
            preferences,
            strategy,
            preferences.data.first(),
            AppBackupManager(
                preferences,
                unusedStore<WarpConfigSlotStore>(),
                unusedStore<UrnetworkConfigStore>(),
                unusedStore<AppSplitRuleDao>(),
                fptnStore = fptn,
                strategyProvider = strategy,
                autoStartGateway = gateway,
            ),
        )
    }

    private suspend fun assertImported(fixture: Fixture) {
        val saved = fixture.preferences.data.first()
        assertEquals("fr", saved[SettingsKeys.UI_LOCALE_TAG])
        assertEquals(19, saved[unrelated])
        assertEquals(fixture.before.asMap().keys, saved.asMap().keys)
        assertEquals(importedStrategy, fixture.strategy.saved)
    }

    private fun backup() = AppBackupData(
        exportedAt = "2026-05-05T00:00:00Z",
        settings = BackupSettings(
            splitMode = null,
            ipv6Enabled = null,
            autoStart = null,
            manualEngine = null,
            bydpiWinningArgs = null,
            urnetworkEnabled = null,
            urnetworkJwt = null,
            customDnsServers = null,
            hostsMode = null,
            hostsList = null,
            uiLocaleTag = "fr",
            appMode = null,
        ),
        urnetwork = BackupUrnetwork(),
        warpSlots = emptyList(),
        splitRules = emptyList(),
        strategy = importedStrategy,
    )

    private data class Fixture(
        val preferences: PreferencesStore,
        val strategy: StrategyStore,
        val before: Preferences,
        val manager: AppBackupManager,
    )

    private class PreferencesStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> get() = state
        var failWrite = false
        var attempts = 0
        var beforeUpdate: ((Preferences) -> Preferences)? = null

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            attempts++
            beforeUpdate?.let {
                state.value = it(state.value)
                beforeUpdate = null
            }
            val updated = transform(state.value)
            if (failWrite) throw IOException("Synthetic preference write failure")
            state.value = updated
            return updated
        }
    }

    private class RecordingGateway(var fail: Boolean = false) : AutoStartGateway {
        var calls = 0

        override fun setAutoStart(enabled: Boolean) {
            calls++
            if (fail) throw IOException("Synthetic gateway failure")
        }
    }

    private class StrategyStore(var saved: BackupStrategy) : StrategyBackupProvider {
        var failWrite = false
        var attempts = 0
        var beforeCommit: suspend () -> Unit = {}

        override suspend fun export(): BackupStrategy = saved

        override suspend fun importWithCommit(strategy: BackupStrategy, commit: suspend () -> Unit) {
            attempts++
            val previous = saved
            var committed = false
            try {
                saved = strategy
                if (failWrite) throw IOException("Synthetic local strategy write failure")
                beforeCommit()
                commit()
                committed = true
            } finally {
                if (!committed) saved = previous
            }
        }
    }

    private inline fun <reified T> unusedStore(): T = Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, _ -> error("Unexpected unrelated store invocation: ${method.name}") } as T
}
