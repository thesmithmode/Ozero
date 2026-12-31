package ru.ozero.app.ui.splittunnel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emitAll
import ru.ozero.enginescore.settings.SettingsRepository
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.data.RoomSplitTunnelRulesProvider
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.commonvpn.TunnelController
import ru.ozero.corestorage.dao.AppSplitRuleDao
import ru.ozero.corestorage.entity.AppSplitRule
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AutoStartGateway
import ru.ozero.enginescore.settings.SettingsKeys
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SplitTunnelReconnectTest {
    private val dispatcher = StandardTestDispatcher()
    private val controller = TunnelController()
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(preferencesOf(SettingsKeys.SPLIT_MODE to SplitTunnelMode.ALLOWLIST.name))
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }
    private val settings = SettingsRepositoryImpl(
        store,
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) = Unit
        }
    )
    private val rows = MutableStateFlow(listOf(AppSplitRule("test.a", false), AppSplitRule("test.b", true)))
    private var failure: Throwable? = null
    private val dao = object : AppSplitRuleDao {
        override fun observeAll() = failure?.let { error -> flow<List<AppSplitRule>> { throw error } } ?: rows
        override suspend fun getForMode(isExcluded: Boolean): List<AppSplitRule> {
            failure?.let { throw it }
            return rows.value.filter { it.isExcluded == isExcluded }
        }
        override suspend fun upsert(rule: AppSplitRule) {
            delete(rule.packageName)
            rows.value += rule
        }
        override suspend fun delete(packageName: String) {
            rows.value = rows.value.filterNot { it.packageName == packageName }
        }
        override suspend fun deleteForModeAndPackages(isExcluded: Boolean, packageNames: List<String>) {
            rows.value = rows.value.filterNot { it.isExcluded == isExcluded && it.packageName in packageNames }
        }
        override suspend fun deleteAll() {
            rows.value = emptyList()
        }
    }
    private val apps = object : AppListProvider {
        override val packageChanges = emptyFlow<Unit>()
        override suspend fun loadApps() = listOf(InstalledApp("test.a", "Alpha", false))
        override suspend fun refreshApps() = loadApps()
        override suspend fun loadIcon(packageName: String) = null
    }
    private val rules = RoomSplitTunnelRulesProvider(dao)
    private lateinit var vm: SplitTunnelViewModel

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        vm = SplitTunnelViewModel(apps, dao, settings, controller)
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun connectingDuringModeReadPreventsAnAppWriteUntilTheNextExplicitToggle() = runTest(dispatcher) {
        val readStarted = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val repository = settings
        var pauseReads = false
        val delayed = object : SettingsRepository by repository {
            override val settings = flow {
                if (pauseReads) {
                    readStarted.complete(Unit)
                    resume.await()
                }
                emitAll(repository.settings)
            }
        }
        val model = SplitTunnelViewModel(apps, dao, delayed, controller)
        try {
            runCurrent()
            pauseReads = true
            model.onToggleApp("test.c", true)
            runCurrent()
            assertTrue(readStarted.isCompleted)
            controller.onProbing(EngineId.WARP)
            resume.complete(Unit)
            runCurrent()
            assertEquals(setOf("test.a"), rules.allowlistPackages())
            controller.reset()
            runCurrent()
            assertEquals(setOf("test.a"), rules.allowlistPackages())
            model.onToggleApp("test.c", true)
            runCurrent()
            assertEquals(setOf("test.a", "test.c"), rules.allowlistPackages())
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun packageOnlySearchIsCaseInsensitiveAndKeepsTheSelectionEvenWhenHidden() = runTest(dispatcher) {
        runCurrent()
        vm.onQuery("TEST.")
        runCurrent()
        val packageMatch = vm.uiState.value as SplitTunnelUiState.Content
        assertEquals(listOf("test.a"), packageMatch.apps.map { it.packageName })
        assertTrue(packageMatch.apps.single().included)
        vm.onQuery("TEST.B")
        runCurrent()
        val hidden = vm.uiState.value as SplitTunnelUiState.Content
        assertTrue(hidden.apps.isEmpty())
        assertEquals(1, hidden.selectedCount)
    }

    @Test
    fun queuedEditsDoNotChangeActiveTunnelRulesAndWorkAfterDisconnect() = runTest(dispatcher) {
        runCurrent()
        vm.onToggleApp("test.a", false)
        vm.onToggleApp("test.c", true)
        vm.onModeChange(SplitTunnelMode.BLOCKLIST)
        vm.onClearAll()
        controller.onProbing(EngineId.WARP)
        runCurrent()
        assertEquals(SplitTunnelMode.ALLOWLIST, settings.settings.first().splitMode)
        assertEquals(setOf("test.a"), rules.allowlistPackages())
        assertEquals(setOf("test.b"), rules.blocklistPackages())
        assertFalse((vm.uiState.value as SplitTunnelUiState.Content).editable)
        controller.onDisconnecting()
        controller.reset()
        vm.onModeChange(SplitTunnelMode.BLOCKLIST)
        runCurrent()
        vm.onClearAll()
        runCurrent()
        assertTrue(rules.blocklistPackages().isEmpty())
        assertEquals(setOf("test.a"), rules.allowlistPackages())
    }

    @Test
    fun failedSnapshotDoesNotClearRulesAndCancelledReadPropagates() = runTest(dispatcher) {
        runCurrent()
        failure = IllegalStateException("offline")
        vm.onClearAll()
        runCurrent()
        assertEquals(2, rows.value.size)
        failure = CancellationException("replaced")
        assertFailsWith<CancellationException> { rules.allowlistPackages() }
        assertFailsWith<CancellationException> { rules.blocklistPackages() }
        failure = null
        assertEquals(setOf("test.a"), rules.allowlistPackages())
    }

    @Test
    fun invalidIpv6IsRejectedOnEditAndOnRestoringLegacyDns() = runTest(dispatcher) {
        val valid = listOf("2001:db8::1", "::ffff:192.0.2.1", "192.0.2.2")
        val invalid = listOf(":", ":::", "2001::db8::1", "1:2:3", "192.0.2.9:53", "fffff::1")
        settings.setCustomDnsServers(valid + invalid)
        assertEquals(valid, settings.settings.first().customDnsServers)
        store.data.value = preferencesOf(SettingsKeys.CUSTOM_DNS_SERVERS to (invalid + valid).joinToString(","))
        assertEquals(valid, settings.settings.first().customDnsServers)
    }
}
