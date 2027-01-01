package ru.ozero.app.ui.settings.engines.singbox

import android.content.Context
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
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import ru.ozero.app.di.AndroidCyberportalCatalog
import ru.ozero.app.di.bundledSingboxGroups
import ru.ozero.app.di.withSingboxStorageCoordination
import ru.ozero.app.ui.settings.engines.singboxMoveChain
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.isCyberportalCatalogImport
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.SingboxPrefs
import ru.ozero.enginesingbox.matchesSingboxPin
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.enginesingbox.singboxPinIdentity
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import ru.ozero.singboxsubscription.isSupportedSubscriptionUrl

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
    val unavailableChainNames: Map<Long, String> = emptyMap(),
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
    val savingAddGroup: Boolean = false,
    val showAddMenu: Boolean = false,
    val showAddManualLinksDialog: Boolean = false,
    val manualLinksDialogGeneration: Long = 0,
    val manualLinksInput: String = "",
    val manualLinksGroupName: String = "",
    val manualLinksError: String? = null,
    val savingManualLinks: Boolean = false,
    val pendingInsecureRefreshGroupId: Long? = null,
    val probeTimeoutSeconds: Int = SingboxProbeService.DEFAULT_PROBE_TIMEOUT_MS / 1_000,
)

internal val SubscriptionGroup.hasRefreshSource: Boolean get() = subscriptionUrl.isNotBlank()

private fun CoroutineScope.saveAdvancedPreference(
    dataStore: DataStore<Preferences>,
    logTag: String,
    update: (MutablePreferences) -> Unit,
) {
    launch {
        try {
            dataStore.edit { update(it) }
        } catch (_: IOException) {
            PersistentLoggers.warn(logTag, "settings write failed")
        }
    }
}

private fun MutablePreferences.clearPin() {
    remove(SINGBOX_PINNED_PROFILE_KEY)
    remove(SINGBOX_PIN_IDENTITY_KEY)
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
    private val cyberportalCatalog: AndroidCyberportalCatalog? = null,
) : ViewModel(), SingboxManualImportActions {

    private val _uiState = MutableStateFlow(SingboxSettingsUiState())
    private val probes = SingboxSettingsProbes(viewModelScope, _uiState, groupDao, profileDao, probeService)
    private val insecureRetry = InsecureSubscriptionRetry(viewModelScope, _uiState) {
        refreshGroupInternal(it, allowInsecureRetry = true)
    }
    private var expandedGroupProfilesJob: Job? = null
    private val automaticRefreshJobs = mutableMapOf<Long, Job>()
    private val refreshOwners = SingboxRefreshOwnership { groupId ->
        _uiState.update { it.copy(isRefreshing = it.isRefreshing - groupId) }
    }
    private var refreshJob: Job? = null
    private val catalogImport = SingboxCyberportalImport(viewModelScope, _uiState, cyberportalCatalog)
    private val regularGroupSave = SingboxRegularGroupSave(viewModelScope, _uiState) { name, url ->
        groupDao.insert(SubscriptionGroup(name = name, subscriptionUrl = url, userOrder = nextGroupOrder()))
    }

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
        proxyChainDao.getEditorStepsFlow(),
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
            groups = groups.sortedBy { it.userOrder }.map { group ->
                group.copy(
                    lastRefreshErrorCode = group.lastRefreshErrorCode?.let(SubscriptionRefreshErrorCode::safeCode),
                )
            },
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
            unavailableChainNames = chainSteps.mapNotNull { step ->
                step.unavailableName?.let { step.profileId to it }
            }.toMap(),
            groupProfiles = sortedProfiles,
            sortOrder = sort,
            dnsPresetId = dnsPresetId,
            dnsServers = dnsServers,
            probeTimeoutSeconds = prefs[SingboxProbeService.PROBE_TIMEOUT_MS_KEY]
                .normalizedSingboxProbeTimeoutMs() / 1_000,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SingboxSettingsUiState())

    override val manualImport = SingboxManualImport(
        viewModelScope, _uiState, groupDao, profileDao,
        groupCount = { state.value.groups.size },
        nextGroupOrder = { nextGroupOrder() },
    )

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
                    if (automaticRefreshJobs[groupId]?.isCompleted != false) {
                        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                            refreshGroupInternal(groupId)
                        }
                        automaticRefreshJobs[groupId] = job
                        job.invokeOnCompletion {
                            viewModelScope.launch {
                                if (automaticRefreshJobs[groupId] === job) automaticRefreshJobs.remove(groupId)
                            }
                        }
                        job.start()
                    }
                }
            }
        }
    }

    fun onProfileSelect(profile: ProxyProfile) {
        viewModelScope.launch {
            var accepted = false
            withSingboxStorageCoordination {
                dataStore.edit { prefs ->
                    val current = profileDao.getById(profile.id) ?: return@edit
                    if (current.groupId != profile.groupId ||
                        current.protocolType != profile.protocolType ||
                        !current.beanBlob.contentEquals(profile.beanBlob)
                    ) {
                        return@edit
                    }
                    prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = current.id
                    prefs.clearPin()
                    prefs[SingboxProbeService.BEAN_KEY] = current.beanBlob
                    accepted = true
                }
            }
            if (accepted) PersistentLoggers.info(TAG, "manual selection persisted profileId=${profile.id}")
        }
    }

    fun onPinProfile(profile: ProxyProfile) {
        viewModelScope.launch {
            val identity = profile.singboxPinIdentity() ?: return@launch
            withSingboxStorageCoordination {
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
    }

    fun onUnpinProfile(profileId: Long) {
        viewModelScope.launch {
            withSingboxStorageCoordination {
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
    }

    fun onSelectAutoGroup(groupId: Long) {
        viewModelScope.launch {
            withSingboxStorageCoordination {
                dataStore.edit { prefs ->
                    if (groupDao.getById(groupId) == null) return@edit
                    prefs[SINGBOX_AUTO_GROUP_KEY] = groupId
                    prefs.clearPin()
                    prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L
                    prefs.remove(SingboxProbeService.BEAN_KEY)
                }
            }
        }
    }

    fun onSetExcludedCountries(groupId: Long, countries: Set<String>) = viewModelScope.async {
        val normalized = countries.map {
            ru.ozero.singboxfmt.normalizeSingboxCountry(it) ?: return@async false
        }.toSet()
        try {
            withSingboxStorageCoordination {
                var saved = false
                dataStore.edit { prefs ->
                    if (groupDao.getById(groupId) == null) return@edit
                    val key = singboxExcludedCountriesKey(groupId)
                    if (normalized.isEmpty()) prefs.remove(key) else prefs[key] = normalized
                    saved = true
                }
                saved
            }
        } catch (_: java.io.IOException) {
            false
        } catch (_: android.database.sqlite.SQLiteException) {
            false
        }
    }

    fun onChainProfileAdd(profile: ProxyProfile) {
        if (!profile.isChainEligible()) return
        viewModelScope.launch {
            withSingboxStorageCoordination {
                proxyChainDao.addIfCurrent(profile, profileDao)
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
        viewModelScope.saveAdvancedPreference(dataStore, TAG) { prefs ->
            prefs[SingboxProbeService.PROBE_TIMEOUT_MS_KEY] = normalizedSeconds * 1_000
        }
    }

    fun onSetAutoSelect(enabled: Boolean) {
        if (!enabled) return
        viewModelScope.launch {
            withSingboxStorageCoordination {
                dataStore.edit { prefs ->
                    prefs[SingboxProbeService.SELECTED_PROFILE_KEY] = -1L
                    prefs.remove(SINGBOX_AUTO_GROUP_KEY)
                    prefs.clearPin()
                    prefs.remove(SingboxProbeService.BEAN_KEY)
                }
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

    fun onConfirmInsecureRefresh(confirmed: Boolean) = insecureRetry.confirm(confirmed)

    fun onCancel(ping: Boolean = false, refresh: Boolean = false) {
        if (ping) probes.cancel()
        if (refresh) {
            refreshOwners.cancelAll()
            refreshJob?.cancel()
            // Keep each owner until it exits; reopening must not overlap an unfinished refresh.
            automaticRefreshJobs.values.toList().forEach { it.cancel() }
            insecureRetry.cancel()
            _uiState.update { it.copy(isRefreshing = emptySet()) }
        }
    }

    fun onPing(groupId: Long? = null) = probes.onPing(groupId)

    fun onAutoSelectBest() = probes.onAutoSelectBest()

    private suspend fun refreshGroupInternal(groupId: Long, allowInsecureRetry: Boolean = false) {
        val group = groupDao.getById(groupId) ?: return
        if (!group.hasRefreshSource) return
        val secureRefreshGeneration = if (allowInsecureRetry) null else insecureRetry.beginSecureRefresh(groupId)
        val owner = refreshOwners.begin(groupId)
        _uiState.update {
            it.copy(
                isRefreshing = it.isRefreshing + groupId,
                groupRefreshErrors = it.groupRefreshErrors - groupId,
            )
        }
        var errorMsg: String? = null
        try {
            val result = try {
                rawUpdater.refresh(group, allowInsecureRetry)
            } finally {
                refreshOwners.resultReady(groupId, owner)
            }
            val code = result.exceptionOrNull()?.let { failure ->
                SubscriptionRefreshErrorCode.safeCode(
                    groupDao.getById(groupId)?.lastRefreshErrorCode ?: failure.message,
                )
            }
            if (secureRefreshGeneration != null) {
                insecureRetry.updateInsecureRefreshEligibility(group, code, secureRefreshGeneration)
            }
            errorMsg = code
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (secureRefreshGeneration != null) {
                insecureRetry.removeInsecureRefreshIfCurrent(groupId, secureRefreshGeneration)
            }
            errorMsg = SubscriptionRefreshErrorCode.safeCode(t.message)
        } finally {
            try {
                publishRefreshResult(groupId, owner, errorMsg)
            } finally {
                refreshOwners.finish(groupId, owner)
            }
        }
    }

    private suspend fun publishRefreshResult(groupId: Long, owner: Any, errorMsg: String?) {
        currentCoroutineContext().ensureActive()
        val visibleProfiles = profileDao.getByGroupIdLimited(groupId, MAX_VISIBLE_PROFILES)
        currentCoroutineContext().ensureActive()
        if (!refreshOwners.claimPublication(groupId, owner)) return
        _uiState.update {
            it.copy(
                groupProfiles = it.groupProfiles + (groupId to visibleProfiles),
                groupRefreshErrors = if (errorMsg != null) {
                    it.groupRefreshErrors + (groupId to errorMsg)
                } else {
                    it.groupRefreshErrors - groupId
                },
            )
        }
    }

    fun onAddGroupDialog(show: Boolean) {
        catalogImport.invalidate()
        regularGroupSave.invalidate()
        _uiState.update {
            if (show) {
                it.copy(showAddGroupDialog = true)
            } else {
                it.copy(
                    showAddGroupDialog = false, addGroupName = "", addGroupUrl = "", addGroupError = null,
                )
            }
        }
    }

    fun onAddGroupFieldChanged(name: String? = null, url: String? = null) {
        val current = _uiState.value
        val nameChanged = name != null && name != current.addGroupName
        val urlChanged = url != null && url != current.addGroupUrl
        val changed = nameChanged || urlChanged
        if (changed) {
            catalogImport.invalidate()
            regularGroupSave.invalidate()
        }
        _uiState.update {
            it.copy(
                addGroupName = name ?: it.addGroupName,
                addGroupUrl = url ?: it.addGroupUrl,
                addGroupError = if (url != null) null else it.addGroupError,
            )
        }
    }

    fun onAddGroupConfirm() {
        val draft = _uiState.value
        if (draft.savingAddGroup) return
        val url = draft.addGroupUrl.trim()
        if (url.isEmpty()) {
            _uiState.update { it.copy(addGroupError = "empty") }
            return
        }
        if (!isSupportedSubscriptionUrl(url)) {
            _uiState.update { it.copy(addGroupError = "invalid_url") }
            return
        }
        if (isCyberportalCatalogImport(url)) {
            catalogImport.start()
            return
        }
        val name = draft.addGroupName.trim().ifEmpty { "Ozero-${state.value.groups.size + 1}" }
        regularGroupSave.start(name, url)
    }

    fun onDeleteGroup(group: SubscriptionGroup) {
        viewModelScope.launch {
            try {
                withSingboxStorageCoordination {
                    groupSeeder.deleteGroup(group) { clearGroupReferences(group.id) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                PersistentLoggers.warn(TAG, "Group deletion failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun clearGroupReferences(groupId: Long) {
        val profileIds = profileDao.getIdsByGroupId(groupId).toSet()
        dataStore.edit { prefs ->
            if (prefs[SINGBOX_AUTO_GROUP_KEY] == groupId) prefs.remove(SINGBOX_AUTO_GROUP_KEY)
            prefs.remove(singboxExcludedCountriesKey(groupId))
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
    }

    fun onAllowInsecureSubscriptionTls(group: SubscriptionGroup, enabled: Boolean) {
        if (group.isBuiltin) return
        viewModelScope.launch { groupDao.updateAllowInsecureTls(group.id, enabled) }
    }

    fun onShowAddMenu(show: Boolean) = _uiState.update { it.copy(showAddMenu = show) }

    fun onSortOrderChanged(order: SortOrder) {
        viewModelScope.saveAdvancedPreference(dataStore, TAG) { prefs ->
            prefs[SORT_ORDER_KEY] = order.ordinal
        }
    }

    fun onDnsPresetChanged(presetId: String) {
        val preset = DnsPresets.ALL.firstOrNull { it.id == presetId } ?: return
        viewModelScope.saveAdvancedPreference(dataStore, TAG) { prefs ->
            prefs[SINGBOX_DNS_SERVERS_KEY] = preset.servers.toSet()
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
        private const val MAX_PROFILE_SCAN = 2_000
        private const val MAX_VISIBLE_PROFILES = MAX_PROFILE_SCAN
    }

    private suspend fun nextGroupOrder(): Int =
        (groupDao.getAll().maxOfOrNull { it.userOrder } ?: -1) + 1
}
