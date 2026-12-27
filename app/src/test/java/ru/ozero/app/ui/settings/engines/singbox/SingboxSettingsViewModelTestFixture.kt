package ru.ozero.app.ui.settings.engines.singbox

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

abstract class SingboxSettingsViewModelTestFixture {
    protected val sortOrderKey = intPreferencesKey("singbox_sort_order")
    private val dispatcher = StandardTestDispatcher()
    protected val stateCollectionJobs = mutableListOf<Job>()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        stateCollectionJobs.forEach { it.cancel() }
        stateCollectionJobs.clear()
        Dispatchers.resetMain()
    }

    protected fun group(id: Long, userOrder: Int): SubscriptionGroup =
        SubscriptionGroup(
            id = id,
            name = "Group $id",
            subscriptionUrl = "https://example.test/groups/$id",
            userOrder = userOrder,
        )

    protected fun profile(
        id: Long,
        groupId: Long,
        name: String,
        userOrder: Int,
        latencyMs: Int = -1,
    ): ProxyProfile =
        ProxyProfile(
            id = id,
            groupId = groupId,
            name = name,
            beanBlob = KryoSerializer.serialize(
                VLESSBean().apply {
                    uuid = "12345678-1234-1234-1234-123456789abc"
                    serverAddress = "$name.example.com"
                    serverPort = 443
                    type = "tcp"
                },
            ),
            protocolType = 0,
            userOrder = userOrder,
            latencyMs = latencyMs,
        )

    protected fun chainStep(profileId: Long, userOrder: Int): ProxyChainStep =
        ProxyChainStep(
            profileId = profileId,
            userOrder = userOrder,
        )

    protected inner class Harness(
        initialPreferences: Preferences = mutablePreferencesOf(),
        initialGroups: List<SubscriptionGroup> = emptyList(),
        initialProfiles: List<ProxyProfile> = emptyList(),
        initialChain: List<ProxyChainStep> = emptyList(),
        profileProbeOverride: SingboxProfileProbe? = null,
    ) {
        val prefsFlow = MutableStateFlow(initialPreferences)
        val groupsFlow = MutableStateFlow(initialGroups)
        val profilesFlow = MutableStateFlow(initialProfiles)
        val chainFlow = MutableStateFlow(initialChain)
        val insertedGroups = mutableListOf<SubscriptionGroup>()
        val probeCalls = ConcurrentLinkedQueue<String>()
        val viewModel: SingboxEngineSettingsViewModel
        val appContext: Context
        val groupDao: SubscriptionGroupDao
        val profileDao: RecordingProxyProfileDao
        val chainDao: RecordingProxyChainDao
        val groupSeeder: GroupSeeder
        val rawUpdater: RawUpdater

        private var nextGroupId = 1L

        init {
            appContext = mockk(relaxed = true)
            groupSeeder = mockk(relaxed = true)
            coEvery { groupSeeder.seedPresets(any()) } returns Unit
            groupDao = object : SubscriptionGroupDao {
                override fun getAllFlow(): Flow<List<SubscriptionGroup>> = groupsFlow

                override suspend fun getAll(): List<SubscriptionGroup> = groupsFlow.value

                override suspend fun getAllForRefresh(): List<SubscriptionGroup> = groupsFlow.value

                override suspend fun getById(id: Long): SubscriptionGroup? = groupsFlow.value.find { it.id == id }

                override suspend fun getByUrl(url: String): SubscriptionGroup? = null

                override suspend fun getBuiltins(): List<SubscriptionGroup> = emptyList()

                override suspend fun getProfileIdsByGroupId(groupId: Long): List<Long> = emptyList()

                override suspend fun count(): Int = groupsFlow.value.size

                override suspend fun insert(group: SubscriptionGroup): Long {
                    insertedGroups += group
                    val id = if (group.id == 0L) nextGroupId++ else group.id
                    groupsFlow.value = groupsFlow.value + group.copy(id = id)
                    return id
                }

                override suspend fun update(group: SubscriptionGroup) = Unit

                override suspend fun updateAllowInsecureTls(id: Long, enabled: Boolean) = Unit

                override suspend fun tryBeginRefresh(
                    id: Long,
                    expectedGeneration: Long,
                    attemptAt: Long,
                ): Int = 0

                override suspend fun commitRefresh(
                    id: Long,
                    refreshGeneration: Long,
                    lastUpdated: Long,
                    lastAttemptAt: Long,
                    lastRefreshErrorCode: String?,
                    lastServerCount: Int,
                    bytesUsed: Long,
                    bytesRemaining: Long,
                    expiryDate: Long,
                ): Int = 0

                override suspend fun delete(group: SubscriptionGroup) {
                    groupsFlow.value = groupsFlow.value.filterNot { it.id == group.id }
                }
            }
            profileDao = RecordingProxyProfileDao(profilesFlow)
            chainDao = RecordingProxyChainDao(chainFlow)
            rawUpdater = mockk(relaxed = true)
            coEvery { rawUpdater.refresh(any()) } returns Result.success(0)
            val probeService = SingboxProbeService(
                profileDao = profileDao,
                dataStore = dataStore(),
                profileProbe = profileProbeOverride ?: RecordingProfileProbe(probeCalls),
                probeDispatcher = Dispatchers.Main,
            )
            viewModel = SingboxEngineSettingsViewModel(
                appContext = appContext,
                dataStore = dataStore(),
                groupDao = groupDao,
                profileDao = profileDao,
                proxyChainDao = chainDao,
                rawUpdater = rawUpdater,
                groupSeeder = groupSeeder,
                probeService = probeService,
            )
        }

        fun startStateCollection(scope: CoroutineScope) {
            stateCollectionJobs += scope.launch(Dispatchers.Main) {
                viewModel.state.collect { }
            }
        }

        private fun dataStore(): DataStore<Preferences> =
            object : DataStore<Preferences> {
                override val data: Flow<Preferences> = prefsFlow

                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                    val updated = transform(prefsFlow.value)
                    prefsFlow.value = updated
                    return updated
                }
            }
    }

    protected inner class RecordingProxyProfileDao(
        private val flow: MutableStateFlow<List<ProxyProfile>>,
    ) : ProxyProfileDao {
        val insertedProfiles = mutableListOf<ProxyProfile>()

        override fun getAllFlow(): Flow<List<ProxyProfile>> = flow

        override fun getAllLimitedFlow(limit: Int): Flow<List<ProxyProfile>> =
            flow.map { it.take(limit) }

        override fun getAutoCandidatesFlow(limit: Int): Flow<List<ProxyProfile>> =
            flow.map { it.sortedByAutoPriority().take(limit) }

        override fun getByGroupIdFlow(groupId: Long): Flow<List<ProxyProfile>> =
            flow.map { profiles -> profiles.filter { it.groupId == groupId } }

        override fun getByGroupIdLimitedFlow(groupId: Long, limit: Int): Flow<List<ProxyProfile>> =
            flow.map { profiles -> profiles.filter { it.groupId == groupId }.take(limit) }

        override suspend fun getByGroupId(groupId: Long): List<ProxyProfile> =
            flow.value.filter { it.groupId == groupId }

        override suspend fun getByGroupIdLimited(groupId: Long, limit: Int): List<ProxyProfile> {
            return flow.value.filter { it.groupId == groupId }.take(limit)
        }

        override suspend fun getAutoCandidatesByGroupId(groupId: Long, limit: Int): List<ProxyProfile> =
            flow.value.filter { it.groupId == groupId }.sortedByAutoPriority().take(limit)

        override suspend fun getById(id: Long): ProxyProfile? = flow.value.find { it.id == id }

        override fun getByIdFlow(id: Long): Flow<ProxyProfile?> =
            flow.map { profiles -> profiles.find { it.id == id } }

        override suspend fun insert(profile: ProxyProfile): Long {
            insertedProfiles += profile
            val id = if (profile.id == 0L) (flow.value.maxOfOrNull { it.id } ?: 0L) + 1 else profile.id
            flow.value = flow.value + profile.copy(id = id)
            return id
        }

        override suspend fun insertAll(profiles: List<ProxyProfile>) {
            insertedProfiles += profiles
            flow.value = flow.value + profiles.mapIndexed { index, profile ->
                profile.copy(
                    id = if (profile.id ==
                        0L
                    ) {
                        (flow.value.maxOfOrNull { it.id } ?: 0L) + index + 1
                    } else {
                        profile.id
                    }
                )
            }
        }

        override suspend fun insertAllIgnoringConflicts(profiles: List<ProxyProfile>): List<Long> =
            profiles.map { profile ->
                if (profile.id != 0L && flow.value.any { it.id == profile.id }) {
                    -1L
                } else {
                    insert(profile)
                }
            }

        override suspend fun deleteByGroupId(groupId: Long) {
            flow.value = flow.value.filterNot { it.groupId == groupId }
        }

        override suspend fun getIdsByGroupId(groupId: Long): List<Long> =
            flow.value.filter { it.groupId == groupId }.map { it.id }

        override suspend fun deleteByIds(ids: List<Long>) {
            val idSet = ids.toSet()
            flow.value = flow.value.filterNot { it.id in idSet }
        }

        override suspend fun updateProbeResult(id: Long, latency: Int, probeError: String?, lastProbeAt: Long) =
            Unit

        override suspend fun updateProbeResultIfCurrent(
            id: Long,
            protocolType: Int,
            beanBlob: ByteArray,
            latency: Int,
            probeError: String?,
            lastProbeAt: Long,
        ): Int {
            val current = flow.value.firstOrNull { profile ->
                profile.id == id && profile.protocolType == protocolType && profile.beanBlob.contentEquals(beanBlob)
            } ?: return 0
            flow.value = flow.value.map { profile ->
                if (profile.id == current.id) {
                    profile.copy(latencyMs = latency, probeError = probeError, lastProbeAt = lastProbeAt)
                } else {
                    profile
                }
            }
            return 1
        }

        override suspend fun countByGroupId(groupId: Long): Int = flow.value.count { it.groupId == groupId }

        override suspend fun update(profile: ProxyProfile) = Unit

        override suspend fun delete(profile: ProxyProfile) {
            flow.value = flow.value.filterNot { it.id == profile.id }
        }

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

    protected inner class RecordingProxyChainDao(
        private val flow: MutableStateFlow<List<ProxyChainStep>>,
    ) : ProxyChainDao {
        val replaceCalls = mutableListOf<List<Long>>()

        override fun getAllFlow(): Flow<List<ProxyChainStep>> = flow

        override suspend fun getAll(): List<ProxyChainStep> = flow.value

        override suspend fun clear() {
            flow.value = emptyList()
        }

        override suspend fun deleteByProfileIds(profileIds: Set<Long>) {
            flow.value = flow.value.filterNot { it.profileId in profileIds }
        }

        override suspend fun insertAll(steps: List<ProxyChainStep>) {
            flow.value = steps
        }

        suspend fun lastReplace(): List<Long> = replaceCalls.last()

        override suspend fun replace(profileIds: List<Long>) {
            replaceCalls += profileIds
            flow.value = profileIds.mapIndexed { index, profileId ->
                ProxyChainStep(profileId = profileId, userOrder = index)
            }
        }
    }

    protected class RecordingProfileProbe(
        private val calls: ConcurrentLinkedQueue<String>,
    ) : SingboxProfileProbe {
        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int {
            calls += bean.serverAddress
            return 1
        }
    }

    protected class LiveOrderingBatchProbe : SingboxProfileProbe, SingboxBatchProfileProbe {
        val secondTargetStarted = CompletableDeferred<Unit>()
        val releaseSecondTarget = CompletableDeferred<Unit>()

        override suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int =
            SingboxProbeService.LATENCY_FAILED

        override suspend fun probeBatch(
            targets: List<SingboxProfileProbeTarget>,
            settings: SingboxProfileProbeSettings,
            onTargetStarted: (Long) -> Unit,
            onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
        ): Map<Long, SingboxProbeOutcome> {
            val fast = targets[0]
            val inProgress = targets[1]
            val fastOutcome = SingboxProbeOutcome.Success(90)
            val inProgressOutcome = SingboxProbeOutcome.Success(50)

            onTargetStarted(fast.profileId)
            onTargetCompleted(fast.profileId, fastOutcome)
            onTargetStarted(inProgress.profileId)
            secondTargetStarted.complete(Unit)
            releaseSecondTarget.await()
            onTargetCompleted(inProgress.profileId, inProgressOutcome)

            return targets.associate { target ->
                target.profileId to when (target.profileId) {
                    fast.profileId -> fastOutcome
                    inProgress.profileId -> inProgressOutcome
                    else -> SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_FAILED)
                }
            }
        }
    }

    protected val VMESS_LINK =
            "vmess://eyJhZGQiOiJ2bWVzcy5leGFtcGxlLmNvbSIsInBvcnQiOjQ0MywiaWQiOiIxMjM0NTY3OC0" +
                "xMjM0LTEyMzQtMTIzNC0xMjM0NTY3ODlhYmMiLCJhaWQiOjAsIm5ldCI6InRjcCIsInR5cGUiOiJu" +
                "b25lIiwicHMiOiJWTWVzcyJ9"
}
