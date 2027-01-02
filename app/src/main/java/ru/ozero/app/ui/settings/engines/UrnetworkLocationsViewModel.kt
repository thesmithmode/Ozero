package ru.ozero.app.ui.settings.engines

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bringyour.sdk.FilteredLocations
import com.bringyour.sdk.LocationsViewController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.engineurnetwork.SdkLocationToken
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.byClientJwt
import ru.ozero.engineurnetwork.setCachedLocations
import ru.ozero.engineurnetwork.setSelectedLocation
import ru.ozero.engineurnetwork.walletAddress
import ru.ozero.engineurnetwork.withUrnetworkLocationWrite
import java.util.Locale
import javax.inject.Inject

data class UrnetworkLocationItem(
    val location: UrnetworkSdkBridge.LocationToken,
    val name: String,
    val nameRu: String,
    val countryCode: String,
    val flag: String,
    val providerCount: Int,
    val isStable: Boolean = true,
    val isStrongPrivacy: Boolean = false,
)

sealed interface UrnetworkSettingsUiState {
    data object Loading : UrnetworkSettingsUiState
    data object NotConnected : UrnetworkSettingsUiState
    data class Ready(
        val countries: List<UrnetworkLocationItem>,
        val regions: List<UrnetworkLocationItem>,
        val cities: List<UrnetworkLocationItem>,
        val bestMatches: List<UrnetworkLocationItem>,
        val selectedLocation: UrnetworkSdkBridge.LocationToken?,
        val providePaused: Boolean,
    ) : UrnetworkSettingsUiState
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
@Suppress("TooManyFunctions")
class UrnetworkLocationsViewModel @Inject constructor(
    private val bridge: UrnetworkSdkBridge,
    private val settingsRepository: SettingsRepository,
    private val configStore: UrnetworkConfigStore,
    private val tunnelController: TunnelController,
) : ViewModel() {

    val isUrnetworkActive: StateFlow<Boolean> = tunnelController.state
        .map { s ->
            when (s) {
                is TunnelState.Connecting -> s.engineId == EngineId.URNETWORK
                is TunnelState.Connected -> s.engineId == EngineId.URNETWORK
                else -> false
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _uiState = MutableStateFlow<UrnetworkSettingsUiState>(UrnetworkSettingsUiState.Loading)
    val uiState: StateFlow<UrnetworkSettingsUiState> = _uiState.asStateFlow()

    private val _switchingCountry = MutableStateFlow(false)
    val switchingCountry: StateFlow<Boolean> = _switchingCountry.asStateFlow()

    val searchQuery = MutableStateFlow("")

    @Volatile private var locationsVc: LocationsViewController? = null
    private var listenerToken: CompletableDeferred<Boolean>? = null
    private var searchResult: LocationQueryResult? = null
    private var switchingJob: Job? = null
    private var allCountries: List<UrnetworkLocationItem> = emptyList()
    private var allRegions: List<UrnetworkLocationItem> = emptyList()
    private var allCities: List<UrnetworkLocationItem> = emptyList()
    private var allBestMatches: List<UrnetworkLocationItem> = emptyList()
    private var storedSelection: UrnetworkLocationSelection = UrnetworkLocationSelection.EMPTY

    @Volatile private var observedStoreSelection: UrnetworkLocationSelection? = null
    private var storeObservationRevision = 0L
    private var pendingOfflineSelection: UrnetworkLocationSelection? = null
    private val selectionWriteMutex = Mutex()
    private var latestSelectionWrite: UrnetworkLocationSelection? = null
    private var persistingDetailedSelection: UrnetworkLocationSelection? = null

    private val bootstrapJob: Job

    init {
        viewModelScope.launch {
            configStore.config().collectLatest { cfg ->
                // Compare confirmed store observations, not an optimistic selection awaiting its write.
                val normalizedSelection = cfg.selectedLocation.normalized()
                val observedChange = normalizedSelection != observedStoreSelection
                val ownWrite = persistingDetailedSelection?.let { it.normalized() == normalizedSelection } == true
                val pending = pendingOfflineSelection
                val olderOwnWrite = ownWrite && pending != null && pending.normalized() != normalizedSelection
                val selectionChanged = observedChange && !olderOwnWrite
                if (observedChange) storeObservationRevision++
                observedStoreSelection = normalizedSelection
                if (selectionChanged) pendingOfflineSelection = null
                storedSelection = pendingOfflineSelection ?: cfg.selectedLocation
                allCountries = cfg.cachedCountries.map { it.toLocationItem() }
                allRegions = cfg.cachedRegions.map { it.toLocationItem() }
                allCities = cfg.cachedCities.map { it.toLocationItem() }
                allBestMatches = cfg.cachedBestMatches.map { it.toLocationItem() }
                val hasBootstrapJwt = cfg.byClientJwt?.isNotBlank() == true
                if (hasCachedLocations(allCountries, allRegions, allCities, allBestMatches)) {
                    _uiState.update { current ->
                        when (current) {
                            UrnetworkSettingsUiState.Loading -> buildCachedReady()
                            is UrnetworkSettingsUiState.Ready -> current.copy(
                                countries = allCountries,
                                regions = allRegions,
                                cities = allCities,
                                bestMatches = if (searchQuery.value.isBlank()) emptyList() else allBestMatches,
                                selectedLocation = selectedLocationForUi(current.selectedLocation, selectionChanged),
                            ).withLocationQuery(searchQuery.value, searchResult)
                            is UrnetworkSettingsUiState.NotConnected -> buildCachedReady()
                        }
                    }
                } else {
                    _uiState.update { current ->
                        when (current) {
                            UrnetworkSettingsUiState.Loading ->
                                if (hasBootstrapJwt) current else UrnetworkSettingsUiState.NotConnected
                            is UrnetworkSettingsUiState.Ready ->
                                if (shouldKeepReadyWithoutConfigCache(current)) {
                                    current.copy(
                                        selectedLocation = selectedLocationForUi(
                                            current.selectedLocation, selectionChanged,
                                        ),
                                    )
                                } else {
                                    UrnetworkSettingsUiState.NotConnected
                                }
                            UrnetworkSettingsUiState.NotConnected -> current
                        }
                    }
                }
            }
        }
        bootstrapJob = viewModelScope.launch {
            val byClientJwt = configStore.byClientJwt().first()
            val wallet = configStore.walletAddress().first()
            if (!byClientJwt.isNullOrBlank()) {
                val ready = bridge.initDeviceForLocations(byClientJwt, wallet)
                if (ready && _uiState.value !is UrnetworkSettingsUiState.Ready) {
                    refreshOnce()
                    if (_uiState.value !is UrnetworkSettingsUiState.Ready) {
                        _uiState.value = buildEmptyReady()
                    }
                }
            }
        }
        viewModelScope.launch {
            isUrnetworkActive.collectLatest { active ->
                bootstrapJob.join()
                if (active) {
                    var attempt = 0
                    while (attempt < REFRESH_RETRY_ATTEMPTS && !isReadyWithLocations()) {
                        if (!isUrnetworkActive.value) break
                        refreshOnce()
                        if (isReadyWithLocations()) break
                        attempt++
                        if (attempt < REFRESH_RETRY_ATTEMPTS) delay(REFRESH_RETRY_DELAY_MS)
                    }
                } else {
                    if (bridge.isDeviceAvailable()) {
                        _uiState.update { current ->
                            if (current is UrnetworkSettingsUiState.Ready) {
                                current.copy(providePaused = true)
                            } else {
                                buildEmptyReady().copy(providePaused = true)
                            }
                        }
                    } else {
                        teardownLocationsVc()
                        if (hasCachedLocations(allCountries, allRegions, allCities, allBestMatches)) {
                            _uiState.update { current ->
                                if (current is UrnetworkSettingsUiState.Ready) {
                                    current.copy(providePaused = true)
                                } else {
                                    buildCachedReady()
                                }
                            }
                        } else {
                            _uiState.value = UrnetworkSettingsUiState.NotConnected
                        }
                    }
                }
            }
        }
    }

    fun refresh() {
        if (isDeviceUnavailable()) {
            _uiState.value = UrnetworkSettingsUiState.NotConnected
            return
        }
        viewModelScope.launch { refreshOnce() }
    }

    private suspend fun refreshOnce() {
        if (isDeviceUnavailable()) {
            _uiState.value = UrnetworkSettingsUiState.NotConnected
            return
        }
        Log.i(TAG, "refresh: openLocationsViewController")
        val vc = withContext(Dispatchers.Main.immediate) {
            runCatching { bridge.openLocationsViewController() }
                .getOrElse { t ->
                    PersistentLoggers.warn(TAG, "openLocationsViewController threw: ${t.message}")
                    null
                }
        }
        if (vc == null) {
            PersistentLoggers.warn(
                TAG,
                "refresh: openLocationsViewController вернул null — bridge не подключён или SDK не готов",
            )
            handleNullVcFallback()
            return
        }
        teardownLocationsVc()
        locationsVc = vc
        withContext(Dispatchers.Main.immediate) {
            // Registration and start may replay results inline, even if startup subsequently fails.
            val token = CompletableDeferred<Boolean>()
            runCatching {
                vc.addFilteredLocationsListener { filtered, query ->
                    viewModelScope.launch {
                        if (token.await() && listenerToken === token) updateLocations(filtered, query)
                    }
                }
                vc.start()
                vc.filterLocations("")
                listenerToken = token
                token.complete(true)
                Log.i(TAG, "refresh: locationsVc started, listener attached, initial filterLocations(\"\") triggered")
            }.onSuccess {
                val query = searchQuery.value
                if (query.isNotBlank()) {
                    runCatching { vc.filterLocations(query) }
                        .onFailure { PersistentLoggers.warn(TAG, "filterLocations threw: ${it.message}") }
                }
            }.onFailure {
                token.complete(false)
                teardownLocationsVc()
                PersistentLoggers.warn(TAG, "refresh: locationsVc setup threw: ${it.message}")
                _uiState.value = UrnetworkSettingsUiState.NotConnected
            }
        }
    }

    fun selectLocation(location: UrnetworkSdkBridge.LocationToken?) {
        val targetCountry = location?.countryCode
        val targetSelection = UrnetworkLocationSelection(
            countryCode = targetCountry,
            region = location?.region,
            city = location?.city,
        )
        val offlineWrite = targetSelection.takeIf { !isUrnetworkActive.value && !bridge.isRunning() }
        pendingOfflineSelection = offlineWrite
        latestSelectionWrite = targetSelection
        storedSelection = targetSelection
        if (isUrnetworkActive.value) {
            val previousCountry = bridge.selectedLocation()?.countryCode
            when (location) {
                null -> bridge.connectBestAvailable()
                is SdkLocationToken -> bridge.connectTo(location)
                else -> {
                    bridge.setPreferredLocation(targetSelection.normalized())
                    bridge.connectPreferredLocation()
                }
            }
            if (previousCountry != targetCountry) startSwitchingIndicator()
        }
        viewModelScope.launch {
            selectionWriteMutex.withLock {
                if (latestSelectionWrite !== targetSelection) return@withLock
                try {
                    persistSelection(targetSelection)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    recoverFailedOfflineSelection(offlineWrite)
                } finally {
                    if (latestSelectionWrite === targetSelection) latestSelectionWrite = null
                    if (pendingOfflineSelection === targetSelection &&
                        observedStoreSelection == targetSelection.normalized()
                    ) {
                        pendingOfflineSelection = null
                    }
                }
            }
        }
        runCatching { bridge.setPreferredLocation(targetSelection.normalized()) }
        _uiState.update { current ->
            when (current) {
                is UrnetworkSettingsUiState.Ready -> current.copy(selectedLocation = location)
                is UrnetworkSettingsUiState.Loading,
                is UrnetworkSettingsUiState.NotConnected -> readyState(
                    countries = allCountries,
                    regions = allRegions,
                    cities = allCities,
                    bestMatches = if (searchQuery.value.isBlank()) emptyList() else allBestMatches,
                    selectedLocation = location,
                )
            }
        }
    }

    private suspend fun persistSelection(selection: UrnetworkLocationSelection): Unit = withUrnetworkLocationWrite {
        if (latestSelectionWrite !== selection) return@withUrnetworkLocationWrite
        val normalized = selection.normalized()
        val country = normalized?.countryCode
        // The engine falls back to the legacy country only when detailed storage has no country.
        if (country == null) settingsRepository.setUrnetworkCountryCode(null)
        persistingDetailedSelection = selection
        val acknowledged = try {
            configStore.setSelectedLocation(selection)
            acknowledgeDetailedCommit(selection)
        } finally {
            persistingDetailedSelection = null
        }
        if (country != null && acknowledged) {
            // Detailed country is already authoritative; a failed compatibility mirror cannot undo it.
            runCatching {
                settingsRepository.setUrnetworkCountryCodeIfCurrent(country) { observedStoreSelection == normalized }
            }.onFailure {
                if (it is CancellationException) throw it
            }
        }
    }

    private suspend fun acknowledgeDetailedCommit(selection: UrnetworkLocationSelection): Boolean {
        // A long-lived observer may coalesce several commits. A fresh read retires this local
        // acknowledgement before a later external restore, without keeping previous write values.
        val revisionBeforeRead = storeObservationRevision
        val confirmed = runCatching { configStore.config().first().selectedLocation }.onFailure {
            if (it is CancellationException) throw it
        }.getOrNull() ?: return false
        val normalized = confirmed.normalized()
        if (normalized != selection.normalized()) return false
        // The fresh read may itself suspend while the observer accepts a newer external selection.
        if (storeObservationRevision != revisionBeforeRead && normalized != observedStoreSelection) return false
        val changed = normalized != observedStoreSelection
        if (changed) storeObservationRevision++
        observedStoreSelection = normalized
        if (pendingOfflineSelection === selection) pendingOfflineSelection = null
        storedSelection = pendingOfflineSelection ?: confirmed
        if (changed && pendingOfflineSelection == null) {
            _uiState.update { current ->
                if (current is UrnetworkSettingsUiState.Ready) {
                    current.copy(
                        selectedLocation = selectedLocationForUi(
                            current.selectedLocation, storedSelectionChanged = true,
                        ),
                    )
                } else {
                    current
                }
            }
        }
        return true
    }

    private fun recoverFailedOfflineSelection(request: UrnetworkLocationSelection?) {
        if (request == null || pendingOfflineSelection !== request) return
        pendingOfflineSelection = null
        storedSelection = observedStoreSelection ?: UrnetworkLocationSelection.EMPTY
        if (isUrnetworkActive.value || bridge.isRunning()) return
        _uiState.update { current ->
            if (current is UrnetworkSettingsUiState.Ready &&
                current.selectedLocation.toStoredSelection() == request.normalized()
            ) {
                current.copy(selectedLocation = selectedLocationFromStore())
            } else {
                current
            }
        }
    }

    private fun startSwitchingIndicator() {
        switchingJob?.cancel()
        _switchingCountry.value = true
        switchingJob = viewModelScope.launch {
            var elapsed = 0L
            while (elapsed < SWITCHING_INDICATOR_MAX_MS) {
                if (!isUrnetworkActive.value) break
                if (bridge.peerCount() > 0) break
                delay(SWITCHING_INDICATOR_POLL_MS)
                elapsed += SWITCHING_INDICATOR_POLL_MS
            }
            delay(SWITCHING_INDICATOR_SETTLE_MS)
            _switchingCountry.value = false
        }
    }

    fun setSearchQuery(query: String) {
        if (query != searchQuery.value) searchResult = null
        searchQuery.value = query
        applyFilter(query)
        val vc = locationsVc
        if (vc != null) {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                runCatching { vc.filterLocations(query) }
                    .onFailure { PersistentLoggers.warn(TAG, "filterLocations threw: ${it.message}") }
            }
        }
    }

    fun setProvidePaused(paused: Boolean) {
        if (isUrnetworkActive.value) {
            bridge.setProvidePaused(paused)
        }
        _uiState.update { current ->
            when (current) {
                is UrnetworkSettingsUiState.Ready -> current.copy(providePaused = paused)
                is UrnetworkSettingsUiState.Loading,
                is UrnetworkSettingsUiState.NotConnected -> readyState(
                    countries = allCountries,
                    regions = allRegions,
                    cities = allCities,
                    bestMatches = if (searchQuery.value.isBlank()) emptyList() else allBestMatches,
                    providePaused = paused,
                )
            }
        }
    }

    private fun updateLocations(filtered: FilteredLocations?, query: String?) {
        if (filtered == null || query == null) return
        if (query.isNotEmpty() && query != searchQuery.value) return
        val rows = LocationQueryResult(
            query, filtered.countries.toLocationItems(), filtered.regions.toLocationItems(),
            filtered.cities.toLocationItems(), filtered.bestMatches.toLocationItems(),
        )
        if (query.isEmpty()) {
            allCountries = rows.countries
            allRegions = rows.regions
            allCities = rows.cities
            allBestMatches = rows.bestMatches
            viewModelScope.launch {
                runCatching {
                    configStore.setCachedLocations(
                        countries = rows.countries.map { it.toCachedLocation() },
                        regions = rows.regions.map { it.toCachedLocation() },
                        cities = rows.cities.map { it.toCachedLocation() },
                        bestMatches = rows.bestMatches.map { it.toCachedLocation() },
                    )
                }
            }
        } else {
            searchResult = rows
        }
        Log.i(
            TAG,
            "updateLocations: countries=${rows.countries.size} regions=${rows.regions.size} " +
                "cities=${rows.cities.size} bestMatches=${rows.bestMatches.size}",
        )
        applyFilter(searchQuery.value)
    }

    private fun applyFilter(query: String) {
        _uiState.update { current ->
            val selectedLocation = if (current is UrnetworkSettingsUiState.Ready) {
                current.selectedLocation
            } else if (bridge.isDeviceAvailable()) {
                selectedLocationForUi()
            } else {
                selectedLocationFromStore()
            }
            val providePaused = if (current is UrnetworkSettingsUiState.Ready) {
                current.providePaused
            } else if (isUrnetworkActive.value) {
                bridge.isProvidePaused()
            } else {
                false
            }
            UrnetworkSettingsUiState.Ready(
                countries = allCountries,
                regions = allRegions,
                cities = allCities,
                bestMatches = allBestMatches,
                selectedLocation = selectedLocation,
                providePaused = providePaused,
            ).withLocationQuery(query, searchResult)
        }
    }

    private fun isReadyWithLocations(): Boolean {
        if (listenerToken == null || _uiState.value !is UrnetworkSettingsUiState.Ready) return false
        return hasCachedLocations(allCountries, allRegions, allCities, allBestMatches)
    }

    private fun isDeviceUnavailable(): Boolean = !bridge.isDeviceAvailable() && !bridge.isRunning()

    private fun shouldKeepReadyWithoutConfigCache(current: UrnetworkSettingsUiState.Ready): Boolean {
        if (bridge.isDeviceAvailable() || bridge.isRunning()) return true
        return shouldKeepPausedReadyWithoutConfigCache(current)
    }

    private fun handleNullVcFallback() {
        if (isDeviceUnavailable()) {
            _uiState.value = UrnetworkSettingsUiState.NotConnected
            return
        }
        _uiState.update { current ->
            if (current is UrnetworkSettingsUiState.Ready) current else buildEmptyReady()
        }
    }

    private fun buildEmptyReady(): UrnetworkSettingsUiState.Ready =
        readyState(
            countries = emptyList(),
            regions = emptyList(),
            cities = emptyList(),
            bestMatches = emptyList(),
        )

    private fun buildCachedReady(): UrnetworkSettingsUiState.Ready =
        readyState(
            countries = allCountries,
            regions = allRegions,
            cities = allCities,
            bestMatches = if (searchQuery.value.isBlank()) emptyList() else allBestMatches,
            providePaused = true,
        )

    private fun readyState(
        countries: List<UrnetworkLocationItem>,
        regions: List<UrnetworkLocationItem>,
        cities: List<UrnetworkLocationItem>,
        bestMatches: List<UrnetworkLocationItem>,
        selectedLocation: UrnetworkSdkBridge.LocationToken? = null,
        providePaused: Boolean? = null,
    ): UrnetworkSettingsUiState.Ready = UrnetworkSettingsUiState.Ready(
        countries = countries,
        regions = regions,
        cities = cities,
        bestMatches = bestMatches,
        selectedLocation = selectedLocation ?: selectedLocationForUi(),
        providePaused = providePaused ?: if (isUrnetworkActive.value) bridge.isProvidePaused() else false,
    ).withLocationQuery(searchQuery.value, searchResult)

    private fun teardownLocationsVc() {
        listenerToken = null
        searchResult = null
        locationsVc?.also {
            runCatching { it.stop() }
            runCatching { it.close() }
        }
        locationsVc = null
    }

    private fun selectedLocationForUi(
        current: UrnetworkSdkBridge.LocationToken? = null,
        storedSelectionChanged: Boolean = false,
    ): UrnetworkSdkBridge.LocationToken? {
        // Null is the actual Automatic choice, not an uninitialized selection, during an offline write.
        if (pendingOfflineSelection?.let { it.normalized() == null } == true &&
            !isUrnetworkActive.value &&
            !bridge.isRunning()
        ) {
            return null
        }
        val offlineStoreChanged = storedSelectionChanged && !isUrnetworkActive.value && !bridge.isRunning()
        if (current != null) {
            if (!offlineStoreChanged) return current
            val currentSelection = current.toStoredSelection()
            // Acknowledging our own write must not replace the actual token that the user selected.
            if (currentSelection == observedStoreSelection) return current
        }
        val sdkSelected = bridge.selectedLocation()
        if (sdkSelected != null && !sdkSelected.bestAvailable) return current ?: sdkSelected
        return selectedLocationFromStore()
    }

    private fun UrnetworkSdkBridge.LocationToken?.toStoredSelection(): UrnetworkLocationSelection? =
        UrnetworkLocationSelection(this?.countryCode, this?.region, this?.city).normalized()

    private fun selectedLocationFromStore(): UrnetworkSdkBridge.LocationToken? {
        val selection = storedSelection.normalized() ?: return null
        return findStoredLocation(selection) ?: UrnetworkCachedLocation(
            name = selection.summary(),
            countryCode = selection.countryCode,
            region = selection.region,
            city = selection.city,
        )
    }

    private fun findStoredLocation(selection: UrnetworkLocationSelection): UrnetworkSdkBridge.LocationToken? {
        val normalized = selection.normalized() ?: return null
        return (allBestMatches + allCountries + allRegions + allCities)
            .firstOrNull { item ->
                item.location.countryCode?.equals(normalized.countryCode, ignoreCase = true) == true &&
                    item.location.region == normalized.region &&
                    item.location.city == normalized.city
            }
            ?.location
    }

    override fun onCleared() {
        super.onCleared()
        teardownLocationsVc()
    }

    companion object {
        private const val TAG = "UrnetworkLocationsVM"
        private const val REFRESH_RETRY_ATTEMPTS = 15
        private const val REFRESH_RETRY_DELAY_MS = 2_000L
        private const val SWITCHING_INDICATOR_POLL_MS = 1_000L
        private const val SWITCHING_INDICATOR_MAX_MS = 15_000L
        private const val SWITCHING_INDICATOR_SETTLE_MS = 1_500L
    }
}

private data class LocationQueryResult(
    val query: String,
    val countries: List<UrnetworkLocationItem>,
    val regions: List<UrnetworkLocationItem>,
    val cities: List<UrnetworkLocationItem>,
    val bestMatches: List<UrnetworkLocationItem>,
)

private fun UrnetworkSettingsUiState.Ready.withLocationQuery(
    query: String,
    result: LocationQueryResult?,
): UrnetworkSettingsUiState.Ready {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return if (bestMatches.isEmpty()) this else copy(bestMatches = emptyList())
    if (result != null && result.query == query) {
        return copy(
            countries = result.countries, regions = result.regions,
            cities = result.cities, bestMatches = result.bestMatches,
        )
    }
    fun List<UrnetworkLocationItem>.matching() = filter { item ->
        item.name.lowercase().contains(q) ||
            item.nameRu.lowercase().contains(q) ||
            item.countryCode.lowercase().contains(q)
    }
    return copy(
        countries = countries.matching(),
        regions = regions.matching(),
        cities = cities.matching(),
        bestMatches = bestMatches.matching(),
    )
}

private fun hasCachedLocations(
    countries: List<UrnetworkLocationItem>,
    regions: List<UrnetworkLocationItem>,
    cities: List<UrnetworkLocationItem>,
    bestMatches: List<UrnetworkLocationItem>,
): Boolean = countries.isNotEmpty() || regions.isNotEmpty() || cities.isNotEmpty() || bestMatches.isNotEmpty()

private fun shouldKeepPausedReadyWithoutConfigCache(
    current: UrnetworkSettingsUiState.Ready,
): Boolean = current.providePaused &&
    !hasCachedLocations(
        current.countries,
        current.regions,
        current.cities,
        current.bestMatches,
    )

private fun com.bringyour.sdk.ConnectLocationList?.toLocationItems(): List<UrnetworkLocationItem> =
    buildList {
        val list = this@toLocationItems ?: return@buildList
        for (i in 0 until list.len()) {
            val loc = list.get(i) ?: continue
            val code = loc.countryCode ?: ""
            add(
                UrnetworkLocationItem(
                    location = SdkLocationToken(loc),
                    name = loc.name ?: loc.country ?: "Unknown",
                    nameRu = countryNameRu(code),
                    countryCode = code,
                    flag = countryCodeToFlag(code),
                    providerCount = loc.providerCount,
                    isStable = runCatching { loc.stable }.getOrDefault(true),
                    isStrongPrivacy = runCatching { loc.strongPrivacy }.getOrDefault(false),
                ),
            )
        }
    }

private fun UrnetworkCachedLocation.toLocationItem(): UrnetworkLocationItem =
    UrnetworkLocationItem(
        location = this,
        name = name,
        nameRu = countryNameRu(countryCode.orEmpty()),
        countryCode = countryCode.orEmpty(),
        flag = countryCodeToFlag(countryCode.orEmpty()),
        providerCount = providerCount,
        isStable = isStable,
        isStrongPrivacy = isStrongPrivacy,
    )

private fun UrnetworkLocationItem.toCachedLocation(): UrnetworkCachedLocation =
    UrnetworkCachedLocation(
        name = name,
        countryCode = countryCode,
        region = location.region,
        city = location.city,
        providerCount = providerCount,
        isStable = isStable,
        isStrongPrivacy = isStrongPrivacy,
    )

private fun countryNameRu(code: String): String {
    val normalized = normalizedCountryCode(code) ?: return ""
    return Locale("", normalized).getDisplayCountry(Locale("ru"))
}

private fun countryCodeToFlag(code: String): String {
    val normalized = normalizedCountryCode(code) ?: return ""
    val first = normalized[0].code - 'A'.code + 0x1F1E6
    val second = normalized[1].code - 'A'.code + 0x1F1E6
    return String(intArrayOf(first, second), 0, 2)
}

private fun normalizedCountryCode(code: String): String? {
    val normalized = code.uppercase(Locale.ROOT)
    return normalized.takeIf { it.length == 2 && it.all { ch -> ch in 'A'..'Z' } }
}
