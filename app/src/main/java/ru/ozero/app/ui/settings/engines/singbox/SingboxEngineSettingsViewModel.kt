package ru.ozero.app.ui.settings.engines.singbox

import ru.ozero.app.ui.settings.engines.singboxMoveChain
import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.ozero.app.di.bundledSingboxGroups
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.matchesSingboxPin
import ru.ozero.enginesingbox.singboxPinIdentity
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.enginesingbox.SingboxPrefs
import ru.ozero.enginesingbox.prioritizeSingboxAutoProfiles
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import ru.ozero.singboxsubscription.isSupportedSubscriptionUrl
import ru.ozero.singboxsubscription.parser.RawShareLinksParser
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

enum class SortOrder {
    BY_LATENCY,
    BY_NAME,
    ;

    companion object {
        fun fromOrdinal(value: Int): SortOrder = entries.getOrElse(value) { BY_LATENCY }
    }
}

data class SingboxSettingsUiState(
    val groups: List<SubscriptionGroup> = emptyList(),
    val allProfiles: List<ProxyProfile> = emptyList(),
    val expandedGroupId: Long? = null,
    val groupProfiles: Map<Long, List<ProxyProfile>> = emptyMap(),
    val selectedProfileId: Long? = null,
    val autoGroupId: Long? = null,
    val pinnedProfileId: Long? = null,
    val pinnedProfile: ProxyProfile? = null,
    val excludedCountriesByGroup: Map<Long, Set<String>> = emptyMap(),
    val chainProfileIds: List<Long> = emptyList(),
    val isRefreshing: Set<Long> = emptySet(),
    val isPinging: Set<Long> = emptySet(),
    val testingProfileIds: Set<Long> = emptySet(),
    val pendingProfileIds: Set<Long> = emptySet(),
    val isAutoSelecting: Boolean = false,
    val isAutoSelectMode: Boolean = false,
    val groupRefreshErrors: Map<Long, String> = emptyMap(),
    val sortOrder: SortOrder = SortOrder.BY_LATENCY,
    val isRestoringDefaults: Boolean = false,
    val dnsPresetId: String = DnsPresets.ALL.first().id,
    val dnsServers: List<String> = EngineConfig.Singbox.DEFAULT_DNS_SERVERS,
    val restoreError: String? = null,
    val showAddGroupDialog: Boolean = false,
    val addGroupName: String = "",
    val addGroupUrl: String = "",
    val addGroupError: String? = null,
    val showAddMenu: Boolean = false,
    val showAddManualLinksDialog: Boolean = false,
    val manualLinksInput: String = "",
    val manualLinksGroupName: String = "",
    val manualLinksError: String? = null,
    val savingManualLinks: Boolean = false,
    val pendingInsecureRefreshGroupId: Long? = null,
    val probeTimeoutSeconds: Int = SingboxProbeService.DEFAULT_PROBE_TIMEOUT_MS / 1_000,
)

internal val SubscriptionGroup.hasRefreshSource: Boolean get() = subscriptionUrl.isNotBlank()

private fun MutablePreferences.clearPin() {
    remove(SINGBOX_PINNED_PROFILE_KEY)
    remove(SINGBOX_PIN_IDENTITY_KEY)
}

private class GroupProbeCompletionTracker(
    profiles: List<ProxyProfile>,
    private val uiState: MutableStateFlow<SingboxSettingsUiState>,
    private val isCurrentGeneration: () -> Boolean,
) {
    private val profileGroupIds = profiles.associate { it.id to it.groupId }
    private val pendingByGroup = profiles
        .groupingBy { it.groupId }
        .eachCount()
        .mapValues { AtomicInteger(it.value) }
    private val completedProfiles = ConcurrentHashMap.newKeySet<Long>()

    val groupIds: Set<Long> = pendingByGroup.keys

    fun complete(profileId: Long) {
        if (!isCurrentGeneration() || !completedProfiles.add(profileId)) return
        val groupId = profileGroupIds[profileId] ?: return
        val groupCompleted = pendingByGroup[groupId]?.decrementAndGet() == 0
        uiState.update { state ->
            state.copy(
                isPinging = if (groupCompleted) state.isPinging - groupId else state.isPinging,
                pendingProfileIds = state.pendingProfileIds - profileId,
            )
        }
    }
}

@Suppress("LargeClass", "TooManyFunctions")
@HiltViewModel
class SingboxEngineSettingsViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    @SingboxPrefs private val dataStore: DataStore<Preferences>,
    private val groupDao: SubscriptionGroupDao,
    private val profileDao: ProxyProfileDao,
    private val proxyChainDao: ProxyChainDao,
    private val rawUpdater: RawUpdater,
    private val groupSeeder: GroupSeeder,
    private val probeService: SingboxProbeService,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SingboxSettingsUiState())
    private val testingProfileCounts = ConcurrentHashMap<Long, AtomicInteger>()
    private val pendingInsecureRefreshes = ArrayDeque<InsecureRefreshConsent>()
    private val confirmedInsecureRefreshes = ArrayDeque<InsecureRefreshConsent>()
    private val pendingInsecureRefreshLock = Any()
    private val secureRefreshGenerations = mutableMapOf<Long, Long>()
    private val probeGeneration = AtomicLong()
    private val probeMutex = Mutex()
    private var manualImportJob: Job? = null
    private var pingJob: Job? = null
    private var expandedGroupProfilesJob: Job? = null
    private val refreshingGroups = mutableSetOf<Long>()
    private var refreshJob: Job? = null
    private var insecureRetryJob: Job? = null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val preferencesWithPin = dataStore.data.flatMapLatest { prefs ->
        val pinnedId = prefs[SINGBOX_PINNED_PROFILE_KEY]
        if (pinnedId == null) {
            flowOf(prefs to null)
        } else {
            profileDao.getByIdFlow(pinnedId).map { profile ->
                prefs to profile?.takeIf { prefs.matchesSingboxPin(it) }
            }
        }
    }

    val state: StateFlow<SingboxSettingsUiState> = combine(
        groupDao.getAllFlow(),
        profileDao.getAllLimitedFlow(MAX_VISIBLE_PROFILES),
        proxyChainDao.getAllFlow(),
        preferencesWithPin,
        _uiState,
    ) { groups, profiles, chainSteps, (prefs, pinnedProfile), ui ->
        val sort = SortOrder.fromOrdinal(prefs[SORT_ORDER_KEY] ?: 0)
        val dnsServers = prefs[SINGBOX_DNS_SERVERS_KEY]?.toList()?.ifEmpty { null }
            ?: EngineConfig.Singbox.DEFAULT_DNS_SERVERS
        val dnsPresetId = DnsPresets.ALL.firstOrNull { it.servers.toSet() == dnsServers.toSet() }?.id
            ?: DnsPresets.ALL.first().id
        val sortedProfiles = ui.groupProfiles.mapValues { (groupId, profiles) ->
            if (groupId in ui.isPinging || profiles.any { it.id in ui.pendingProfileIds }) {
                profiles.sortedWith(
                    compareBy<ProxyProfile> {
                        when {
                            it.id in ui.testingProfileIds -> 1
                            it.id in ui.pendingProfileIds -> 2
                            it.latencyMs >= 0 -> 0
                            it.latencyMs == SingboxProbeService.LATENCY_UNTESTED -> 2
                            else -> 3
                        }
                    }.thenBy {
                        if (
                            it.id !in ui.testingProfileIds &&
                            it.id !in ui.pendingProfileIds &&
                            it.latencyMs >= 0
                        ) {
                            it.latencyMs
                        } else {
                            Int.MAX_VALUE
                        }
                    }.thenBy { it.userOrder },
                )
            } else {
                when (sort) {
                    SortOrder.BY_LATENCY -> profiles.sortedWith(
                        compareBy<ProxyProfile> { if (it.latencyMs < 0) Int.MAX_VALUE else it.latencyMs }
                            .thenBy { it.userOrder },
                    )
                    SortOrder.BY_NAME -> profiles.sortedBy { it.name.lowercase() }
                }
            }
        }
        ui.copy(
            groups = groups.sortedBy { it.userOrder },
            allProfiles = profiles,
            selectedProfileId = prefs[SingboxProbeService.SELECTED_PROFILE_KEY],
            autoGroupId = prefs[SINGBOX_AUTO_GROUP_KEY],
            pinnedProfileId = prefs[SINGBOX_PINNED_PROFILE_KEY],
            pinnedProfile = pinnedProfile,
            excludedCountriesByGroup = groups.associate {
                it.id to prefs[singboxExcludedCountriesKey(it.id)].orEmpty()
            },
            isAutoSelectMode = prefs[SingboxProbeService.SELECTED_PROFILE_KEY] == -1L,
            chainProfileIds = chainSteps.map { it.profileId },
            groupProfiles = sortedProfiles,
            sortOrder = sort,
            dnsPresetId = dnsPresetId,
            dnsServers = dnsServers,
            probeTimeoutSeconds = prefs[SingboxProbeService.PROBE_TIMEOUT_MS_KEY]
                .normalizedSingboxProbeTimeoutMs() / 1_000,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SingboxSettingsUiState())

    fun onGroupExpand(groupId: Long) {
        val isCollapsing = _uiState.value.expandedGroupId == groupId
        _uiState.update { it.copy(expandedGroupId = if (isCollapsing) null else groupId) }
        expandedGroupProfilesJob?.cancel()
        if (isCollapsing) return
        expandedGroupProfilesJob = viewModelScope.launch {
            var refreshRequested = false
            profileDao.getByGroupIdLimitedFlow(groupId, MAX_VISIBLE_PROFILES).collect { profiles ->
                _uiState.update { state ->
                    if (state.expandedGroupId == groupId) {
                        state.copy(groupProfiles = state.groupProfiles + (groupId to profiles))
                    } else {
                        state
                    }
                }
                if (profiles.isEmpty() && !refreshRequested) {
                    refreshRequested = true
                    if (refreshingGroups.add(groupId)) {
                        viewModelScope.launch {
                            try {
                                refreshGroupInternal(groupId)
                            } finally {
                                refreshingGroups.remove(groupId)
                            }
                        }
                    }
                }
            }
        }
    }

    fun onProfileSelect(profile: ProxyProfile) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = profile.id
                prefs.clearPin()
                prefs[SingboxProbeService.BEAN_KEY] = profile.beanBlob
            }
            PersistentLoggers.info(TAG, "manual selection persisted profileId=${profile.id}")
        }
    }

    fun onPinProfile(profile: ProxyProfile) {
        viewModelScope.launch {
            val identity = profile.singboxPinIdentity() ?: return@launch
            dataStore.edit { prefs ->
                val current = profileDao.getById(profile.id) ?: return@edit
                if (current.singboxPinIdentity() != identity) return@edit
                prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = profile.id
                prefs[SINGBOX_PINNED_PROFILE_KEY] = profile.id
                prefs[SINGBOX_PIN_IDENTITY_KEY] = identity
                prefs[SingboxProbeService.BEAN_KEY] = current.beanBlob
            }
        }
    }

    fun onUnpinProfile(profileId: Long) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                if (prefs[SINGBOX_PINNED_PROFILE_KEY] != profileId) return@edit
                val selected = prefs[SingboxProbeService.SELECTED_PROFILE_KEY]
                if (selected == profileId && !prefs.matchesSingboxPin(profileDao.getById(profileId))) {
                    prefs.remove(SingboxProbeService.SELECTED_PROFILE_KEY)
                    prefs.remove(SingboxProbeService.BEAN_KEY)
                }
                prefs.clearPin()
            }
        }
    }

    fun onSelectAutoGroup(groupId: Long) {
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[SINGBOX_AUTO_GROUP_KEY] = groupId
                prefs.clearPin()
                prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L
                prefs.remove(SingboxProbeService.BEAN_KEY)
            }
        }
    }

    fun onSetExcludedCountries(groupId: Long, countries: Set<String>) {
        val normalized = countries.map { ru.ozero.singboxfmt.normalizeSingboxCountry(it) ?: return }.toSet()
        viewModelScope.launch {
            dataStore.edit { prefs ->
                val key = singboxExcludedCountriesKey(groupId)
                if (normalized.isEmpty()) prefs.remove(key) else prefs[key] = normalized
            }
        }
    }

    fun onChainProfileAdd(profile: ProxyProfile) {
        if (profile.protocolType == PersistedProtocol.LOCAL_PROXY.id ||
            profile.protocolType == PersistedProtocol.ENTERPRISE_VPN.id
        ) return
        viewModelScope.launch {
            val current = proxyChainDao.getAll().map { it.profileId }
            if (profile.id !in current) {
                proxyChainDao.replace(current + profile.id)
            }
        }
    }

    fun onChainProfileRemove(profileId: Long) {
        viewModelScope.launch {
            proxyChainDao.replace(proxyChainDao.getAll().map { it.profileId }.filterNot { it == profileId })
        }
    }

    fun onChainProfileMove(profileId: Long, delta: Int) {
        viewModelScope.launch {
            val current = proxyChainDao.getAll().map { it.profileId }
            val snapshot = state.value
            val reordered = singboxMoveChain(
                current, snapshot.chainProfileIds, snapshot.allProfiles, { it.id },
                snapshot.selectedProfileId, profileId, delta,
            ) ?: return@launch
            proxyChainDao.replace(reordered)
        }
    }

    fun onProbeTimeoutSecondsChange(seconds: Int) {
        val normalizedSeconds = seconds.coerceIn(
            SingboxProbeService.MIN_PROBE_TIMEOUT_MS / 1_000,
            SingboxProbeService.MAX_PROBE_TIMEOUT_MS / 1_000,
        )
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[SingboxProbeService.PROBE_TIMEOUT_MS_KEY] = normalizedSeconds * 1_000
            }
        }
    }

    fun onSetAutoSelect(enabled: Boolean) {
        if (!enabled) return
        viewModelScope.launch {
            dataStore.edit { prefs ->
                prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L
                prefs.remove(SINGBOX_AUTO_GROUP_KEY)
                prefs.clearPin()
                prefs.remove(SingboxProbeService.BEAN_KEY)
            }
        }
    }

    fun onRefresh(groupId: Long? = null) {
        val previousJob = refreshJob
        refreshJob = viewModelScope.launch {
            previousJob?.cancelAndJoin()
            if (groupId != null) {
                refreshGroupInternal(groupId)
            } else {
                groupDao.getAll().filter(SubscriptionGroup::hasRefreshSource)
                    .map { group -> async { refreshGroupInternal(group.id) } }.awaitAll()
            }
        }
    }

    fun onConfirmInsecureRefresh(confirmed: Boolean) {
        val consent = consumePendingInsecureRefresh() ?: return
        if (!confirmed) return
        enqueueConfirmedInsecureRefresh(consent)
    }

    fun onCancel(ping: Boolean = false, refresh: Boolean = false) {
        if (ping) {
            probeGeneration.incrementAndGet()
            pingJob?.cancel()
            testingProfileCounts.clear()
            _uiState.update {
                it.copy(
                    isPinging = emptySet(),
                    testingProfileIds = emptySet(),
                    pendingProfileIds = emptySet(),
                    isAutoSelecting = false,
                )
            }
        }
        if (refresh) {
            refreshJob?.cancel()
            insecureRetryJob?.cancel()
            clearInsecureRefreshQueues()
            _uiState.update { it.copy(isRefreshing = emptySet()) }
        }
    }

    private fun launchProbe(block: suspend () -> Unit) {
        pingJob?.cancel()
        pingJob = viewModelScope.launch {
            probeMutex.withLock { block() }
        }
    }

    fun onPing(groupId: Long? = null) {
        launchProbe {
            val generation = probeGeneration.incrementAndGet()
            testingProfileCounts.clear()
            _uiState.update {
                it.copy(
                    isPinging = emptySet(),
                    testingProfileIds = emptySet(),
                    pendingProfileIds = emptySet(),
                    isAutoSelecting = false,
                )
            }
            val groupIds = if (groupId != null) {
                listOf(groupId)
            } else {
                groupDao.getAll().map { it.id }
            }
            var probeProfiles = emptyList<ProxyProfile>()
            try {
                probeProfiles = groupIds.flatMap { id -> profileDao.getByGroupId(id) }
                val completionTracker = GroupProbeCompletionTracker(
                    profiles = probeProfiles,
                    uiState = _uiState,
                    isCurrentGeneration = { generation == probeGeneration.get() },
                )
                _uiState.update { state ->
                    state.copy(
                        isPinging = state.isPinging + completionTracker.groupIds,
                        pendingProfileIds = state.pendingProfileIds + probeProfiles.map { it.id },
                    )
                }
                probeService.probeAndAutoSelect(
                    profiles = probeProfiles,
                    onProfileTestingChanged = { profileId, isTesting ->
                        onProfileTestingChanged(generation, profileId, isTesting)
                    },
                    onProfileCompleted = completionTracker::complete,
                    updateManualSelection = false,
                )
            } finally {
                if (generation != probeGeneration.get()) return@launchProbe
                val refreshed = groupIds.associateWith { id ->
                    profileDao.getByGroupIdLimited(id, MAX_VISIBLE_PROFILES)
                }
                _uiState.update {
                    it.copy(
                        isPinging = it.isPinging - groupIds.toSet(),
                        testingProfileIds = it.testingProfileIds -
                            probeProfiles.map { profile -> profile.id }.toSet(),
                        pendingProfileIds = it.pendingProfileIds -
                            probeProfiles.map { profile -> profile.id }.toSet(),
                        groupProfiles = it.groupProfiles + refreshed,
                    )
                }
            }
        }
    }

    fun onAutoSelectBest() {
        launchProbe {
            val generation = probeGeneration.incrementAndGet()
            testingProfileCounts.clear()
            _uiState.update {
                it.copy(
                    isAutoSelecting = true,
                    isPinging = emptySet(),
                    testingProfileIds = emptySet(),
                    pendingProfileIds = emptySet(),
                )
            }
            var probeProfiles = emptyList<ProxyProfile>()
            try {
                probeProfiles = prioritizeSingboxAutoProfiles(
                    groupDao.getAll().flatMap { profileDao.getAutoCandidatesByGroupId(it.id, MAX_PROFILE_SCAN) },
                    MAX_PROFILE_SCAN,
                )
                if (probeProfiles.isNotEmpty()) {
                    val completionTracker = GroupProbeCompletionTracker(
                        profiles = probeProfiles,
                        uiState = _uiState,
                        isCurrentGeneration = { generation == probeGeneration.get() },
                    )
                    _uiState.update { state ->
                        state.copy(
                            isPinging = state.isPinging + completionTracker.groupIds,
                            pendingProfileIds = state.pendingProfileIds + probeProfiles.map { it.id },
                        )
                    }
                    probeService.probeAndAutoSelect(
                        profiles = probeProfiles,
                        onProfileTestingChanged = { profileId, isTesting ->
                            onProfileTestingChanged(generation, profileId, isTesting)
                        },
                        onProfileCompleted = completionTracker::complete,
                    )
                    val groupIds = _uiState.value.groupProfiles.keys
                    val refreshed = groupIds.associateWith { gid ->
                        profileDao.getByGroupIdLimited(gid, MAX_VISIBLE_PROFILES)
                    }
                    _uiState.update { it.copy(groupProfiles = it.groupProfiles + refreshed) }
                }
            } finally {
                if (generation == probeGeneration.get()) {
                    val profileIds = probeProfiles.map { it.id }.toSet()
                    val groupIds = probeProfiles.map { it.groupId }.toSet()
                    _uiState.update { state ->
                        state.copy(
                            isAutoSelecting = false,
                            isPinging = state.isPinging - groupIds,
                            testingProfileIds = state.testingProfileIds - profileIds,
                            pendingProfileIds = state.pendingProfileIds - profileIds,
                        )
                    }
                }
            }
        }
    }

    private suspend fun refreshGroupInternal(groupId: Long, allowInsecureRetry: Boolean = false) {
        val group = groupDao.getById(groupId) ?: return
        if (!group.hasRefreshSource) return
        val secureRefreshGeneration = if (allowInsecureRetry) null else beginSecureRefresh(groupId)
        _uiState.update {
            it.copy(
                isRefreshing = it.isRefreshing + groupId,
                groupRefreshErrors = it.groupRefreshErrors - groupId,
            )
        }
        var errorMsg: String? = null
        try {
            val result = rawUpdater.refresh(group, allowInsecureRetry)
            val code = result.exceptionOrNull()?.let { failure ->
                groupDao.getById(groupId)?.lastRefreshErrorCode ?: failure.message ?: "refresh failed"
            }
            if (secureRefreshGeneration != null) {
                updateInsecureRefreshEligibility(group, code, secureRefreshGeneration)
            }
            errorMsg = code
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (secureRefreshGeneration != null) {
                removeInsecureRefreshIfCurrent(groupId, secureRefreshGeneration)
            }
            errorMsg = t.message ?: "refresh failed"
        } finally {
            val visibleProfiles = profileDao.getByGroupIdLimited(groupId, MAX_VISIBLE_PROFILES)
            _uiState.update {
                it.copy(
                    isRefreshing = it.isRefreshing - groupId,
                    groupProfiles = it.groupProfiles + (groupId to visibleProfiles),
                    groupRefreshErrors = if (errorMsg != null) {
                        it.groupRefreshErrors + (groupId to errorMsg)
                    } else {
                        it.groupRefreshErrors - groupId
                    },
                )
            }
        }
    }

    private fun beginSecureRefresh(groupId: Long): Long = synchronized(pendingInsecureRefreshLock) {
        val generation = (secureRefreshGenerations[groupId] ?: 0L) + 1L
        secureRefreshGenerations[groupId] = generation
        removeInsecureRefreshGroupLocked(groupId)
        generation
    }

    private fun updateInsecureRefreshEligibility(
        group: SubscriptionGroup,
        errorCode: String?,
        generation: Long,
    ) = synchronized(pendingInsecureRefreshLock) {
        if (secureRefreshGenerations[group.id] != generation) return@synchronized
        if (!group.isBuiltin && errorCode == SubscriptionRefreshErrorCode.TLS_CERTIFICATE) {
            enqueuePendingInsecureRefreshLocked(InsecureRefreshConsent(group.id, generation))
        } else {
            removeInsecureRefreshGroupLocked(group.id)
        }
    }

    private fun removeInsecureRefreshIfCurrent(groupId: Long, generation: Long) {
        synchronized(pendingInsecureRefreshLock) {
            if (secureRefreshGenerations[groupId] == generation) {
                removeInsecureRefreshGroupLocked(groupId)
            }
        }
    }

    private fun enqueuePendingInsecureRefreshLocked(consent: InsecureRefreshConsent) {
        if (pendingInsecureRefreshes.none { it.groupId == consent.groupId }) {
            pendingInsecureRefreshes.addLast(consent)
        }
        if (_uiState.value.pendingInsecureRefreshGroupId == null) {
            _uiState.update {
                it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
            }
        }
    }

    private fun consumePendingInsecureRefresh(): InsecureRefreshConsent? = synchronized(pendingInsecureRefreshLock) {
        val current = _uiState.value.pendingInsecureRefreshGroupId ?: return@synchronized null
        val consent = pendingInsecureRefreshes.firstOrNull { it.groupId == current }
            ?: return@synchronized null
        pendingInsecureRefreshes.removeFirstOccurrence(consent)
        _uiState.update {
            it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
        }
        consent
    }

    private fun enqueueConfirmedInsecureRefresh(consent: InsecureRefreshConsent) {
        synchronized(pendingInsecureRefreshLock) {
            if (secureRefreshGenerations[consent.groupId] != consent.secureGeneration) return
            if (confirmedInsecureRefreshes.none { it.groupId == consent.groupId }) {
                confirmedInsecureRefreshes.addLast(consent)
            }
            if (insecureRetryJob?.isActive == true) return
            insecureRetryJob = viewModelScope.launch {
                while (true) {
                    val nextConsent = pollConfirmedInsecureRefresh() ?: return@launch
                    refreshGroupInternal(nextConsent.groupId, allowInsecureRetry = true)
                }
            }
        }
    }

    private fun pollConfirmedInsecureRefresh(): InsecureRefreshConsent? = synchronized(pendingInsecureRefreshLock) {
        while (true) {
            val next = confirmedInsecureRefreshes.pollFirst()
            if (next == null) {
                insecureRetryJob = null
                return@synchronized null
            }
            if (secureRefreshGenerations[next.groupId] == next.secureGeneration) {
                return@synchronized next
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun removeInsecureRefreshGroupLocked(groupId: Long) {
        pendingInsecureRefreshes.firstOrNull { it.groupId == groupId }?.let {
            pendingInsecureRefreshes.removeFirstOccurrence(it)
        }
        confirmedInsecureRefreshes.firstOrNull { it.groupId == groupId }?.let {
            confirmedInsecureRefreshes.removeFirstOccurrence(it)
        }
        if (_uiState.value.pendingInsecureRefreshGroupId == groupId) {
            _uiState.update {
                it.copy(pendingInsecureRefreshGroupId = pendingInsecureRefreshes.peekFirst()?.groupId)
            }
        }
    }

    private fun clearInsecureRefreshQueues() {
        synchronized(pendingInsecureRefreshLock) {
            pendingInsecureRefreshes.clear()
            confirmedInsecureRefreshes.clear()
            _uiState.update { it.copy(pendingInsecureRefreshGroupId = null) }
        }
    }

    fun onAddGroupDialog(show: Boolean) = _uiState.update {
        if (show) {
            it.copy(showAddGroupDialog = true)
        } else {
            it.copy(showAddGroupDialog = false, addGroupName = "", addGroupUrl = "", addGroupError = null)
        }
    }

    fun onAddGroupFieldChanged(name: String? = null, url: String? = null) = _uiState.update {
        it.copy(
            addGroupName = name ?: it.addGroupName,
            addGroupUrl = url ?: it.addGroupUrl,
            addGroupError = if (url != null) null else it.addGroupError,
        )
    }

    fun onAddGroupConfirm() {
        val url = _uiState.value.addGroupUrl.trim()
        if (url.isEmpty()) {
            _uiState.update { it.copy(addGroupError = "empty") }
            return
        }
        if (!isSupportedSubscriptionUrl(url)) {
            _uiState.update { it.copy(addGroupError = "invalid_url") }
            return
        }
        val rawName = _uiState.value.addGroupName.trim()
        val name = rawName.ifEmpty { "Ozero-${state.value.groups.size + 1}" }
        viewModelScope.launch {
            groupDao.insert(
                SubscriptionGroup(name = name, subscriptionUrl = url, userOrder = nextGroupOrder()),
            )
            _uiState.update {
                it.copy(showAddGroupDialog = false, addGroupName = "", addGroupUrl = "", addGroupError = null)
            }
        }
    }

    fun onDeleteGroup(group: SubscriptionGroup) {
        viewModelScope.launch {
            val profileIds = profileDao.getIdsByGroupId(group.id).toSet()
            dataStore.edit { prefs ->
                if (prefs[SINGBOX_AUTO_GROUP_KEY] == group.id) prefs.remove(SINGBOX_AUTO_GROUP_KEY)
                prefs.remove(singboxExcludedCountriesKey(group.id))
                val selectedProfileId = prefs[SingboxProbeService.SELECTED_PROFILE_KEY]
                if (selectedProfileId != null && selectedProfileId in profileIds) {
                    if (prefs[SINGBOX_PINNED_PROFILE_KEY] != selectedProfileId) {
                        prefs.remove(SingboxProbeService.SELECTED_PROFILE_KEY)
                    }
                    prefs.remove(SingboxProbeService.BEAN_KEY)
                }
            }
            proxyChainDao.replace(
                proxyChainDao.getAll().map { it.profileId }.filterNot { it in profileIds },
            )
            groupDao.delete(group)
        }
    }

    fun onAllowInsecureSubscriptionTls(group: SubscriptionGroup, enabled: Boolean) {
        if (group.isBuiltin) return
        viewModelScope.launch { groupDao.updateAllowInsecureTls(group.id, enabled) }
    }

    fun onShowAddMenu(show: Boolean) = _uiState.update { it.copy(showAddMenu = show) }

    fun onShowAddManualLinksDialog(show: Boolean) {
        if (!show) manualImportJob?.cancel()
        _uiState.update {
            if (show) {
                it.copy(showAddManualLinksDialog = true, showAddMenu = false)
            } else {
                it.copy(
                    showAddManualLinksDialog = false,
                    manualLinksInput = "",
                    manualLinksGroupName = "",
                    manualLinksError = null,
                )
            }
        }
    }

    fun onManualLinksFieldChanged(input: String? = null, groupName: String? = null) = _uiState.update {
        it.copy(
            manualLinksInput = input ?: it.manualLinksInput,
            manualLinksGroupName = groupName ?: it.manualLinksGroupName,
            manualLinksError = if (input != null) null else it.manualLinksError,
        )
    }

    fun onConfirmManualLinks(): Job? {
        manualImportJob?.takeUnless { it.isCompleted }?.let { return it }
        val draft = _uiState.value
        if (draft.manualLinksInput.isBlank()) {
            _uiState.update { it.copy(manualLinksError = "empty") }
            return null
        }
        return viewModelScope.launch {
            _uiState.update { it.copy(savingManualLinks = true) }
            try {
                saveManualDraft(draft)
            } catch (_: SQLiteException) {
                _uiState.update { it.copy(manualLinksError = "storage") }
            } finally {
                _uiState.update { it.copy(savingManualLinks = false) }
            }
        }.also { manualImportJob = it }
    }

    private suspend fun saveManualDraft(draft: SingboxSettingsUiState) {
        val prepared = prepareLocalProfiles(draft.manualLinksInput)
        if (prepared.isNullOrEmpty()) {
            _uiState.update { it.copy(manualLinksError = if (prepared == null) "parse" else "unsupported") }
            return
        }
        insertLocalProfiles(draft.manualLinksGroupName.trim().ifEmpty { null }, prepared)
        _uiState.update {
            it.copy(
                showAddManualLinksDialog = false,
                manualLinksInput = "",
                manualLinksGroupName = "",
                manualLinksError = null,
            )
        }
    }

    // Large lists from either the clipboard or a document are decoded off the UI thread.
    private suspend fun prepareLocalProfiles(text: String): List<ProxyProfile>? = withContext(Dispatchers.Default) {
        val parsed = RawShareLinksParser.parse(text)
        if (parsed.isEmpty()) return@withContext null
        parsed.asSequence()
            .filter { ConfigBuilder.supportDecision(it) is BeanSupportDecision.Supported }
            .take(MAX_IMPORT_PROFILES)
            .mapIndexed { index, bean ->
                ProxyProfile(
                    groupId = 0L,
                    name = bean.name.ifBlank { "Server ${index + 1}" },
                    beanBlob = KryoSerializer.serialize(bean),
                    protocolType = RawUpdater.protocolTypeOf(bean),
                    userOrder = index,
                )
            }.toList()
    }

    suspend fun onImportFromFile(text: String, fileName: String?) {
        val prepared = prepareLocalProfiles(text)
        val name = fileName?.substringBeforeLast(".")?.trim()?.ifEmpty { null }
        if (prepared.isNullOrEmpty()) {
            _uiState.update {
                it.copy(
                    showAddManualLinksDialog = true,
                    manualLinksInput = text.take(2000),
                    manualLinksGroupName = name.orEmpty(),
                    manualLinksError = if (prepared == null) "parse" else "unsupported",
                )
            }
            return
        }
        insertLocalProfiles(name, prepared)
    }

    private suspend fun insertLocalProfiles(name: String?, prepared: List<ProxyProfile>) {
        val group = SubscriptionGroup(
            name = name ?: "Ozero-${state.value.groups.size + 1}",
            subscriptionUrl = "",
            autoUpdate = false,
            userOrder = nextGroupOrder(),
        )
        groupDao.insertWithProfiles(group) { groupId ->
            profileDao.insertAll(prepared.map { it.copy(groupId = groupId) })
        }
    }

    fun onSortOrderChanged(order: SortOrder) {
        viewModelScope.launch {
            dataStore.edit { prefs -> prefs[SORT_ORDER_KEY] = order.ordinal }
        }
    }

    fun onDnsPresetChanged(presetId: String) {
        val preset = DnsPresets.ALL.firstOrNull { it.id == presetId } ?: return
        viewModelScope.launch {
            dataStore.edit { prefs -> prefs[SINGBOX_DNS_SERVERS_KEY] = preset.servers.toSet() }
        }
    }

    fun onRestoreDefaults() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRestoringDefaults = true, restoreError = null) }
            val error = runCatching {
                groupSeeder.seedPresets(bundledSingboxGroups(appContext))
            }.exceptionOrNull()
            _uiState.update {
                it.copy(
                    isRestoringDefaults = false,
                    restoreError = error?.let { e -> e.message ?: e.javaClass.simpleName },
                )
            }
        }
    }

    fun consumeRestoreError() {
        _uiState.update { it.copy(restoreError = null) }
    }

    companion object {
        private const val TAG = "SingboxEngineSettings"
        private val SORT_ORDER_KEY = intPreferencesKey("singbox_sort_order")
        private val SINGBOX_DNS_SERVERS_KEY = stringSetPreferencesKey("singbox_dns_servers")
        private const val MAX_IMPORT_PROFILES = 2_000
        private const val MAX_PROFILE_SCAN = 2_000
        private const val MAX_VISIBLE_PROFILES = MAX_PROFILE_SCAN
    }

    private fun onProfileTestingChanged(generation: Long, profileId: Long, isTesting: Boolean) {
        if (generation != probeGeneration.get()) return
        if (isTesting) {
            val count = testingProfileCounts.compute(profileId) { _, current ->
                (current ?: AtomicInteger(0)).apply { incrementAndGet() }
            }?.get() ?: 0
            if (count <= 0) return
            _uiState.update {
                it.copy(
                    testingProfileIds = it.testingProfileIds + profileId,
                    pendingProfileIds = it.pendingProfileIds - profileId,
                )
            }
            return
        }
        val remaining = testingProfileCounts.computeIfPresent(profileId) { _, current ->
            if (current.decrementAndGet() <= 0) null else current
        }
        if (remaining != null) return
        _uiState.update {
            it.copy(
                testingProfileIds = it.testingProfileIds - profileId,
                pendingProfileIds = it.pendingProfileIds - profileId,
            )
        }
    }

    private suspend fun nextGroupOrder(): Int =
        (groupDao.getAll().maxOfOrNull { it.userOrder } ?: -1) + 1

    private data class InsecureRefreshConsent(
        val groupId: Long,
        val secureGeneration: Long,
    )
}
