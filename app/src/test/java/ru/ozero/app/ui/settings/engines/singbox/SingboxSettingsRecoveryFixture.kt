package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.app.di.AndroidCyberportalCatalog
import ru.ozero.singboxroom.dao.ChainEditorStep
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.PresetSeedHistory
import ru.ozero.singboxsubscription.RawUpdater

@OptIn(ExperimentalCoroutinesApi::class)
abstract class SingboxSettingsRecoveryFixture {
    protected val dispatcher = StandardTestDispatcher()
    protected val group = SubscriptionGroup(id = 3, name = "test", subscriptionUrl = "https://example.test")
    protected val groups = mockk<SubscriptionGroupDao>(relaxUnitFun = true)
    protected val history = mockk<PresetSeedHistory>()
    protected val profiles = mockk<ProxyProfileDao>()
    protected val chain = mockk<ProxyChainDao>(relaxUnitFun = true)
    protected val chainSteps = MutableStateFlow<List<ChainEditorStep>>(emptyList())
    protected val updater = mockk<RawUpdater>()
    protected val probe = mockk<SingboxProbeService>()
    protected val catalog = mockk<AndroidCyberportalCatalog>()
    protected val dnsKey = stringSetPreferencesKey("singbox_dns_servers")
    protected class TestStore : DataStore<Preferences> {
        var failCountryWrite = false
        override val data = MutableStateFlow<Preferences>(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            if (failCountryWrite) {
                throw java.io.IOException("fixture")
            } else {
                transform(data.value).also { data.value = it }
            }
    }
    protected val store = TestStore()
    protected var failCountryWrite: Boolean
        get() = store.failCountryWrite
        set(value) {
            store.failCountryWrite = value
        }
    protected lateinit var vm: SingboxEngineSettingsViewModel

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        every { groups.getAllFlow() } returns flowOf(listOf(group))
        every { profiles.getAllLimitedFlow(any()) } returns flowOf(emptyList())
        every { chain.getEditorStepsFlow() } returns chainSteps
        coEvery { groups.getById(group.id) } returns group
        coEvery { profiles.getByGroupIdLimited(group.id, any()) } returns emptyList()
        every { history.keyFor(group.subscriptionUrl) } returns null
        val seeder = GroupSeeder(groups, history)
        vm = SingboxEngineSettingsViewModel(mockk(), store, groups, profiles, chain, updater, seeder, probe, catalog)
        vm.viewModelScope.launch { vm.state.collect() }
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }
}
