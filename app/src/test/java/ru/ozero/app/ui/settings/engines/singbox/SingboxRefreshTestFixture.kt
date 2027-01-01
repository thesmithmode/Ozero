package ru.ozero.app.ui.settings.engines.singbox

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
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
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode

@OptIn(ExperimentalCoroutinesApi::class)
abstract class SingboxRefreshTestFixture {
    protected val dispatcher = StandardTestDispatcher()
    protected val first = SubscriptionGroup(id = 1, name = "first", subscriptionUrl = "https://first.test")
    protected val second = SubscriptionGroup(id = 2, name = "second", subscriptionUrl = "https://second.test")
    protected val groupRows = MutableStateFlow(listOf(first, second))
    protected val groups = mockk<SubscriptionGroupDao>()
    protected val profiles = mockk<ProxyProfileDao>()
    private val chain = mockk<ProxyChainDao>()
    protected val updater = mockk<RawUpdater>()
    protected val context = mockk<Context>()
    protected val seeder = mockk<GroupSeeder>(relaxUnitFun = true)
    protected val certificate = SubscriptionRefreshErrorCode.TLS_CERTIFICATE
    protected lateinit var model: SingboxEngineSettingsViewModel
    protected val state get() = model.state.value

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        every { groups.getAllFlow() } returns groupRows
        coEvery { groups.getAll() } answers { groupRows.value }
        coEvery { groups.getById(any()) } answers { groupRows.value.find { it.id == firstArg<Long>() } }
        every { profiles.getAllLimitedFlow(any()) } returns flowOf(emptyList())
        every { profiles.getByGroupIdLimitedFlow(any(), any()) } returns flowOf(emptyList(), emptyList())
        coEvery { profiles.getByGroupIdLimited(any(), any()) } returns emptyList()
        every { chain.getEditorStepsFlow() } returns flowOf(emptyList())
        val prefs = preferencesOf(
            stringSetPreferencesKey("singbox_dns_servers") to emptySet(),
            intPreferencesKey("singbox_sort_order") to Int.MAX_VALUE,
        )
        val store = mockk<DataStore<Preferences>> { every { data } returns flowOf(prefs) }
        model = SingboxEngineSettingsViewModel(context, store, groups, profiles, chain, updater, seeder, mockk())
        model.viewModelScope.launch { model.state.collect() }
    }

    @AfterEach
    fun cleanup() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }
}
