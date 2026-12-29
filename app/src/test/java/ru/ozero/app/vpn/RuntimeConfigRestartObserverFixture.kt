package ru.ozero.app.vpn

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EngineRuntimeConfigProvider
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile

@OptIn(ExperimentalCoroutinesApi::class)
abstract class RuntimeConfigRestartObserverFixture {
    protected val dispatcher = StandardTestDispatcher()
    protected val singboxSelectedProfileKey = longPreferencesKey("singbox_selected_profile_id")
    protected val singboxBeanKey = byteArrayPreferencesKey("singbox_vless_bean")

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    protected fun readSource(path: String): String =
        java.io.File(
            System.getProperty("user.dir") ?: ".",
            path,
        ).readText()

    protected fun flowDataStore(flow: MutableStateFlow<Preferences>): DataStore<Preferences> =
        object : DataStore<Preferences> {
            override val data = flow

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                val updated = transform(flow.value)
                flow.value = updated
                return updated
            }
        }

    protected fun staticSettingsRepository(): SettingsRepository = object : SettingsRepository {
        override val settings: Flow<SettingsModel> = MutableStateFlow(SettingsModel.DEFAULT)
        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
        override suspend fun setAutoStart(enabled: Boolean) = Unit
        override suspend fun setTrafficMode(mode: TrafficMode) = Unit
        override suspend fun setManualEngine(engine: EngineId?) = Unit
        override suspend fun setEngineAutoPriority(priority: List<EngineId>) = Unit
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setByedpiWinningArgs(args: String?) = Unit
        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
        override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit
    }

    protected fun fakeProfileDao(
        flow: MutableStateFlow<List<ProxyProfile>>,
        lookupById: (Long) -> ProxyProfile? = { id -> flow.value.firstOrNull { it.id == id } },
    ): ProxyProfileDao =
        object : ProxyProfileDao {
            override suspend fun insert(profile: ProxyProfile): Long = profile.id
            override suspend fun insertAll(profiles: List<ProxyProfile>) = Unit
            override suspend fun insertAllIgnoringConflicts(profiles: List<ProxyProfile>): List<Long> =
                profiles.map { it.id.takeIf { id -> id != 0L } ?: 1L }
            override suspend fun getChainMembersForRefresh(groupId: Long) = emptyList<ProxyProfile>()
            override suspend fun getById(id: Long): ProxyProfile? = lookupById(id)
            override fun getByIdFlow(id: Long): Flow<ProxyProfile?> = flow.map { lookupById(id) }
            override fun getAllFlow() = flow
            override fun getAllLimitedFlow(limit: Int) = flow.map { it.take(limit) }
            override fun getAutoCandidatesFlow(limit: Int) = flow.map { it.sortedByAutoPriority().take(limit) }
            override fun getByGroupIdFlow(groupId: Long) = flow
            override fun getByGroupIdLimitedFlow(groupId: Long, limit: Int) =
                flow.map { profiles -> profiles.filter { it.groupId == groupId }.take(limit) }
            override suspend fun getByGroupId(groupId: Long): List<ProxyProfile> =
                flow.value.filter { it.groupId == groupId }
            override suspend fun getByGroupIdLimited(groupId: Long, limit: Int): List<ProxyProfile> =
                flow.value.filter { it.groupId == groupId }.take(limit)
            override suspend fun getAutoCandidatesByGroupId(groupId: Long, limit: Int): List<ProxyProfile> =
                flow.value.filter { it.groupId == groupId }.sortedByAutoPriority().take(limit)
            override suspend fun deleteByGroupId(groupId: Long) = Unit
            override suspend fun getIdsByGroupId(groupId: Long): List<Long> =
                flow.value.filter { it.groupId == groupId }.map { it.id }
            override suspend fun deleteByIds(ids: List<Long>) = Unit
            override suspend fun updateProbeResult(id: Long, latency: Int, probeError: String?, lastProbeAt: Long) =
                Unit
            override suspend fun updateProbeResultIfCurrent(
                id: Long,
                protocolType: Int,
                beanBlob: ByteArray,
                latency: Int,
                probeError: String?,
                lastProbeAt: Long,
            ): Int = 0
            override suspend fun countByGroupId(groupId: Long): Int = flow.value.count { it.groupId == groupId }
            override suspend fun update(profile: ProxyProfile) = Unit
            override suspend fun delete(profile: ProxyProfile) = Unit

            private fun List<ProxyProfile>.sortedByAutoPriority(): List<ProxyProfile> =
                sortedWith(
                    compareBy<ProxyProfile> {
                        when {
                            it.latencyMs >= 0 -> 0
                            it.latencyMs == -1 -> 1
                            else -> 2
                        }
                    }
                        .thenBy { if (it.latencyMs >= 0) it.latencyMs else it.userOrder }
                        .thenBy { it.groupId }
                        .thenBy { it.userOrder }
                        .thenBy { it.id },
                )
        }

    protected fun fakeProxyChainDao(flow: MutableStateFlow<List<ProxyChainStep>>): ProxyChainDao =
        object : ProxyChainDao {
            override fun getAllFlow() = flow
            override suspend fun getAll(): List<ProxyChainStep> = flow.value
            override fun getEditorStepsFlow(): Nothing = error("No editor")
            override suspend fun deleteUnusedReferences() = Unit
            override suspend fun deleteSteps() {
                flow.value = emptyList()
            }
            override suspend fun deleteStepsByProfileIds(profileIds: Set<Long>) {
                flow.value = flow.value.filterNot { it.profileId in profileIds }
            }
            override suspend fun insertAll(steps: List<ProxyChainStep>) {
                flow.value = steps
            }
        }

    protected fun proxyProfile(id: Long, blob: ByteArray): ProxyProfile =
        ProxyProfile(
            id = id,
            groupId = 1,
            name = "profile-$id",
            beanBlob = blob,
            protocolType = 0,
        )

    protected fun validSingboxBlob(seed: Long): ByteArray = KryoSerializer.serialize(
        VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-${seed.toString().padStart(12, '0')}"
            serverAddress = "s$seed.example.com"
            serverPort = 443
            type = "tcp"
            security = "none"
        },
    )

    protected fun namedSingboxBlob(name: String): ByteArray = KryoSerializer.serialize(
        VLESSBean().apply {
            this.name = name
            uuid = "12345678-1234-1234-1234-123456789012"
            serverAddress = "server.example.com"
            serverPort = 443
            type = "tcp"
            security = "none"
        },
    )

    protected fun newObserver() = EngineRuntimeConfigRestartObserver(
        providers = emptySet(),
    )

    protected fun TestScope.observerScope(): CoroutineScope =
        CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))

    protected fun fakeProvider(
        providerEngineId: EngineId,
        configChanges: MutableStateFlow<Any?>,
        providerIncludeStarting: Boolean,
        providerReplayAfterStarting: Boolean,
        providerAdoptedBaselineFrom: Any?,
        providerRestartReason: String,
    ): EngineRuntimeConfigProvider = object : EngineRuntimeConfigProvider {
        override val engineId = providerEngineId
        override val changes = configChanges
        override val includeStarting = providerIncludeStarting
        override val replayAfterStarting = providerReplayAfterStarting
        override val adoptedBaselineFrom = providerAdoptedBaselineFrom
        override val restartReason = providerRestartReason
    }
}
