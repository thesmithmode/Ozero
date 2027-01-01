package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopSupport
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.opera.OperaDesktopServerListState
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpFirstConnect
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.session.DesktopByeDpiTrafficSource
import ru.ozero.desktop.session.DesktopConnectionMonitor
import ru.ozero.desktop.session.DesktopEngineSnapshots
import ru.ozero.desktop.session.DesktopTrafficHistoryTracker
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingEditorState
import ru.ozero.desktop.settings.DesktopRoutingBackupBoundary
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.engines.singbox.DesktopSingboxAutomaticCatalog
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopTrafficElapsedClock
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.desktopGfVpnServerOptions
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.defaultKaringHandover
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.singboxfmt.SubscriptionRoutePolicy

internal typealias DesktopEngineStarter =
    (String, Boolean, DesktopWarpProfileSlot?) -> CompletableFuture<DesktopEngineStartOutcome>
internal typealias DesktopEngineAttemptStarter = (String, Boolean) -> CompletableFuture<DesktopEngineStartOutcome>

internal class DesktopAppFactories(
    val gfVpnController: (DesktopGfVpnSettingsStore) -> DesktopGfVpnController = { DesktopGfVpnController(it) },
    private val subscriptionClient: (() -> DesktopSubscriptionClient)? = null,
) {
    fun createSubscriptionClient(
        owner: DesktopManualProxyOwner,
        secureClient: () -> OkHttpClient = { DesktopSubscriptionClient.buildSecureClient() },
    ): DesktopSubscriptionClient = subscriptionClient?.invoke() ?: DesktopSubscriptionClient(
        secureClient = secureClient(),
        routePolicy = { SubscriptionRoutePolicy.DIRECT_THEN_PROXY },
        proxySession = owner::subscriptionSession,
    )
}

internal class DesktopAppSetup(
    val byeDpiCapabilities: ByeDpiDesktopCapabilities = ByeDpiDesktopSupport.currentCapabilities(),
    val routingEditor: DesktopRoutingEditorState? = null,
    val factories: DesktopAppFactories = DesktopAppFactories(),
)

internal class DesktopAppState(
    val connection: SingboxDesktopConnection,
    val warpConnection: DesktopWarpConnection,
    val byeDpiRuntime: LinuxDesktopVpnRuntime,
    val fptnConnection: FptnDesktopConnection,
    val desktopTrafficStatsStore: DesktopTrafficStatsStore,
    val autoConnectCoordinator: DesktopAutoConnectCoordinator,
    val urNetworkConnection: UrnetworkDesktopConnection,
    val policyRuntime: DesktopPolicyRuntime,
    val routingPolicyStore: DesktopRoutingPolicyStore,
    val desktopLogStore: DesktopLogStore,
    val navigationState: DesktopAppNavigationState,
    val initialOnboarding: Boolean,
    setup: DesktopAppSetup = DesktopAppSetup(),
    val manualProxyOwner: DesktopManualProxyOwner = DesktopManualProxyOwner(),
) {
    val byeDpiCapabilities = setup.byeDpiCapabilities
    val routingEditor = setup.routingEditor ?: DesktopRoutingEditorState(routingPolicyStore)
    private val factories = setup.factories
    var karingHandover = defaultKaringHandover
    val takeoverBaseline = MutableStateFlow<DesktopTakeoverBaseline?>(null)
    var takeoverRouteSnapshot: () -> Set<DesktopVpnRouteOwner>? = DesktopVpnRoutes::preflightSnapshot
    private val uiState = mutableStateOf<DesktopAppUiOverrides?>(null)
    var singboxServerProbe = ru.ozero.desktop.engines.singbox.DesktopSingboxServerProbe()
        private set
    var byeDpiStrategyScan = ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyScan()
        private set
    val byeDpiStrategyOptions by lazy {
        DesktopStrategyOptions(ru.ozero.desktop.settings.DesktopPaths.current.byeDpiStrategySettings())
    }
    var byeDpiStrategyState by mutableStateOf(DesktopByeDpiStrategyState())
    val byeDpiStrategyHistoryStore by lazy {
        ru.ozero.desktop.engines.byedpi.DesktopByeDpiStrategyHistoryStore()
    }
    var byeDpiStrategyHistoryChecked = false
    var byeDpiStrategyJob: Job? = null
    var byeDpiStrategyReservation: AutoCloseable? = null
    var ui: DesktopAppUiOverrides
        get() = checkNotNull(uiState.value)
        set(value) {
            if (uiState.value == null) {
                singboxServerProbe = value.singboxServerProbe
                byeDpiStrategyScan = value.byeDpiStrategyScan
            }
            uiState.value = value
        }
    lateinit var settingsScrollState: LazyListState
    lateinit var singboxSettingsScrollState: LazyListState
    lateinit var fptnSettingsScrollState: ScrollState
    lateinit var gfVpnSettingsScrollState: LazyListState
    lateinit var warpSettingsScrollState: ScrollState
    lateinit var masqueSettingsScrollState: ScrollState
    lateinit var splitTunnelScrollState: ScrollState
    lateinit var operaSettingsScrollState: ScrollState
    lateinit var trafficStatsListState: LazyListState
    private val backupDialogLauncherState = mutableStateOf<DesktopBackupDialogLauncher?>(null)
    var backupDialogLauncher: DesktopBackupDialogLauncher
        get() = checkNotNull(backupDialogLauncherState.value)
        set(value) {
            backupDialogLauncherState.value = value
        }
    var warpProbeGeneration by mutableIntStateOf(0)
    private val warpRuntimeSupportState = mutableStateOf<DesktopWarpRuntimeSupport?>(null)
    var warpRuntimeSupport: DesktopWarpRuntimeSupport
        get() = checkNotNull(warpRuntimeSupportState.value)
        set(value) {
            warpRuntimeSupportState.value = value
        }
    var policyProbe by mutableStateOf<DesktopPolicyProbe?>(null)
    lateinit var coroutineScope: CoroutineScope
    val autoContinuation = AtomicReference<DesktopAutoContinuation?>()
    var selectedTab by navigationState.selectedTabState
    val ruleSetStore = run { DesktopRuleSetStore(DesktopPaths.current.ruleSets()) }
    val routingBackupBoundary = run { DesktopRoutingBackupBoundary(routingPolicyStore) }
    var onboarding by run { mutableStateOf(initialOnboarding) }
    val preferencesStore = run { DesktopPreferencesStore() }
    val autoHistory = DesktopAutoHistory()
    var physicalNetwork: () -> List<String>? = { DesktopPhysicalNetworkFingerprint.currentForPolicy() }
    private fun <T> invalidatingConfigState(
        initial: T,
        changed: (T, T) -> Boolean = { old, new -> old != new },
    ): kotlin.properties.ReadWriteProperty<Any?, T> {
        val state = mutableStateOf(initial)
        return object : kotlin.properties.ReadWriteProperty<Any?, T> {
            override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T = state.value
            override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: T) {
                if (changed(state.value, value)) autoHistory.configurationChanged()
                state.value = value
            }
        }
    }
    val gfVpnHomeInputRevision = AtomicLong()
    val progressOwner = AtomicReference<Pair<DesktopEngineSwitch.Cancellation, DesktopConnectProgress>?>(null)
    val operaAttemptGeneration = AtomicLong()
    val operaAttemptLock = Any()
    private val userPreferencesState = mutableStateOf(
        runCatching {
            if (initialOnboarding) preferencesStore.load() else preferencesStore.loadMigratingLegacySetup()
        }.getOrDefault(DesktopUserPreferences()),
    )
    var userPreferences: DesktopUserPreferences
        get() = userPreferencesState.value
        set(value) {
            publishUserPreferences(value)
        }

    fun publishUserPreferences(value: DesktopUserPreferences, firstWarpProfileId: String? = null) {
        synchronized(operaAttemptLock) {
            val old = userPreferencesState.value
            if (old != value) gfVpnHomeInputRevision.incrementAndGet()
            // First connect commits its own slot. Any other input change must still invalidate the attempt.
            val expected = firstWarpProfileId?.let {
                old.copy(lastEngineId = WARP_ENGINE_ID, selectedServerId = WARP_PROFILE_ID_PREFIX + it)
            } ?: old
            if (desktopAutoConfigurationChanged(expected, value)) {
                autoHistory.configurationChanged()
            } else if (
                old.manualEngineId != value.manualEngineId || old.engineAutoPriority != value.engineAutoPriority
            ) {
                autoHistory.selectionChanged()
            }
            if (old.operaAttemptInputs() != value.operaAttemptInputs()) operaAttemptGeneration.incrementAndGet()
            userPreferencesState.value = value
        }
    }

    var settingsDestination by navigationState.settingsDestinationState
    val singboxProfileStore = DesktopSingboxProfileStore()
    val singboxAutomaticCatalog = DesktopSingboxAutomaticCatalog()
    val singboxCandidateMemory = DesktopSingboxCandidateMemory {
        autoHistory.identity(physicalNetwork())
    }
    var singboxImportError by run { mutableStateOf<String?>(null) }
    var singboxManualFileImport by mutableStateOf<Pair<String, String>?>(null)
    var singboxGroupFileImportInProgress by mutableStateOf(false)
    var singboxManualDialogOpen = false
    var singboxManualDialogGeneration = 0L
    val profileErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var profileError by profileErrorMessage
    var homeDismissedFailure by run { mutableStateOf(false) }
    var handoverPrompt by run { mutableStateOf<DesktopRouteConflictPrompt?>(null) }

    @Volatile
    var handoverActiveControl: DesktopHandoverRetryControl? = null

    var handoverRetryGuard: Pair<DesktopRouteConflictPrompt, DesktopEngineSwitch.RetryGuard>? = null
    var handoverSelectionCurrent: Pair<DesktopRouteConflictPrompt, () -> Boolean>? = null
    var handoverOperaGuard: Pair<DesktopRouteConflictPrompt, OperaAttemptGuard>? = null
    var handoverRetryInProgress by run { mutableStateOf(false) }
    var handoverRetryError by run { mutableStateOf<String?>(null) }
    val subscriptionStore = run { DesktopSubscriptionStore() }
    val loadedSubscriptionGroups = run {
        runCatching { subscriptionStore.load() }.onFailure { failure ->
            DesktopApplicationExceptionLogging.recordCaught("sing-box", "Load saved subscriptions", failure)
        }
    }
    var subscriptionStoreAvailable by run { mutableStateOf(loadedSubscriptionGroups.isSuccess) }
    var subscriptionGroups: List<DesktopSubscriptionGroup> by
        invalidatingConfigState(loadedSubscriptionGroups.getOrDefault(emptyList())) { old, updated ->
            // Refresh timestamps, error codes and traffic counters do not affect the connection plan.
            old.size != updated.size ||
                old.indices.any { index ->
                    val before = old[index]
                    val after = updated[index]
                    before.id != after.id || before.userOrder != after.userOrder || before.profiles != after.profiles
                }
        }
    private val initialProfile: SingboxDesktopProfile? = run {
        if (userPreferences.isLocalSingboxSelection()) {
            try {
                singboxProfileStore.load()?.takeIf { userPreferences.singboxSelectionId == it.desktopSelectionId() }
            } catch (_: Exception) {
                singboxImportError = "Не удалось загрузить сохранённый профиль sing-box."
                null
            }
        } else {
            val id = userPreferences.selectedSingboxSubscriptionId()
            subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
                .firstOrNull { it.id == id }
                ?.let { runCatching { SingboxDesktopProfile.parse(it.profileJson) }.getOrNull() }
        }
    }
    var profile: SingboxDesktopProfile? by invalidatingConfigState(initialProfile)
    var importedSingboxProfile: WeakReference<SingboxDesktopProfile>? by mutableStateOf(null)

    // Endpoint-based selection IDs survive edits; Save must reflect the committed config, not just the endpoint.
    var persistedLocalSingboxProfile by mutableStateOf(profile?.takeIf { userPreferences.isLocalSingboxSelection() })
    var refreshingSubscriptionId by run { mutableStateOf<String?>(null) }
    var subscriptionRefreshJob by mutableStateOf<Job?>(null)

    // A failed catalogue write cannot persist its attempt time; keep a bounded session-only retry guard.
    val unpersistedSubscriptionAttempts = mutableMapOf<String, Long>()
    var subscriptionCatalogCommitting by mutableStateOf(false)
    val subscriptionErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }.apply {
        if (loadedSubscriptionGroups.isFailure) setResource("desktop_action_subscriptions_load")
    }
    var subscriptionError by subscriptionErrorMessage
    val addSubscriptionErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var addSubscriptionError by addSubscriptionErrorMessage
    val backgroundRefreshError = DesktopLocalizedMessageState { userPreferences.languageTag }
    var manualImportErrorKey by mutableStateOf<String?>(null)
    var singboxManualFileImportErrorKey by mutableStateOf<String?>(null)
    var singboxManualImportSuccess by mutableStateOf<Pair<String, String>?>(null)
    var singboxManualImportInProgress by mutableStateOf(false)
    val subscriptionClient = factories.createSubscriptionClient(manualProxyOwner)
    var singboxProbeJob: Job? = null
    var singboxProbeReservation: AutoCloseable? = null
    var singboxProbeRunning by mutableStateOf(false)
    var singboxProbeCleanupPending by mutableStateOf(false)
    var singboxProbeResults by mutableStateOf(
        emptyMap<String, ru.ozero.desktop.engines.singbox.DesktopServerProbeResult>(),
    )
    var singboxProbePendingIds by mutableStateOf(emptySet<String>())
    var singboxProbeTotal by mutableIntStateOf(0)
    val singboxProbeErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var singboxProbeError by singboxProbeErrorMessage
    var singboxProbeIpv6 by mutableStateOf<Boolean?>(null)
    var singboxProbeGeneration = 0L

    val desktopIpInfoProvider = run { DesktopIpInfoProvider() }
    val autoStartManager = run { DesktopAutoStartManager() }
    val autoStartErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var autoStartError by autoStartErrorMessage
    val autoConnectAtLaunch = run { !initialOnboarding && userPreferences.autoConnect }
    var autoConnectStartupHandled by run { mutableStateOf(false) }
    var splitTunnelError by run { mutableStateOf<String?>(null) }
    val warpProfileStore = run { DesktopWarpProfileStore() }
    val loadedWarpProfiles = run { runCatching { warpProfileStore.load() } }
    var warpProfileStoreAvailable by mutableStateOf(loadedWarpProfiles.isSuccess)
    private val warpProfilesState = mutableStateOf(loadedWarpProfiles.getOrDefault(emptyList()))
    var warpProfiles: List<DesktopWarpProfileSlot>
        get() = warpProfilesState.value
        set(value) {
            if (warpProfilesState.value != value) autoHistory.configurationChanged()
            warpProfilesState.value = value
        }

    fun publishFirstWarpProfile(slot: DesktopWarpProfileSlot) {
        check(warpProfiles.isEmpty())
        warpProfilesState.value = listOf(slot)
    }

    val masqueProfileStore = run { DesktopMasqueProfileStore() }
    val loadedMasqueSettings = run { runCatching { masqueProfileStore.load() } }
    var masqueSettings: DesktopMasqueSettings by
        invalidatingConfigState(loadedMasqueSettings.getOrDefault(DesktopMasqueSettings()))
    var masqueBusy by run { mutableStateOf(false) }
    val masqueErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }.apply {
        if (loadedMasqueSettings.isFailure) setResource("desktop_engine_masque_load")
    }
    var masqueError by masqueErrorMessage
    val fptnTokenStore = run { DesktopFptnTokenStore() }
    val loadedFptnToken = run { runCatching { fptnTokenStore.load() } }
    var fptnRawToken: String? by invalidatingConfigState(loadedFptnToken.getOrNull()?.rawToken)
    val gfVpnSettingsStore = run { DesktopGfVpnSettingsStore() }
    val gfVpnController = run { factories.gfVpnController(gfVpnSettingsStore) }
    val loadedGfVpnSettings = run { gfVpnController.load() }
    private val gfVpnSettingsState = mutableStateOf(loadedGfVpnSettings.getOrDefault(GfVpnV2Settings()))
    private var publishingInitialGfVpnRefresh = false
    fun publishInitialGfVpnSettings(value: GfVpnV2Settings) {
        publishingInitialGfVpnRefresh = true
        try {
            gfVpnSettings = value
        } finally {
            publishingInitialGfVpnRefresh = false
        }
    }
    var gfVpnSettings: GfVpnV2Settings
        get() = gfVpnSettingsState.value
        set(value) {
            if (gfVpnSettingsState.value != value) {
                gfVpnHomeInputRevision.incrementAndGet()
                if (publishingInitialGfVpnRefresh) {
                    autoHistory.clearFailures()
                } else {
                    autoHistory.configurationChanged()
                }
            }
            gfVpnSettingsState.value = value
        }
    val gfVpnStartGeneration = AtomicLong()
    var gfVpnPreHandoverRefresh: GfVpnRefreshResult? = null
    var gfVpnStartInputs: GfVpnAttemptInputs? = null
    var gfVpnStartOwner by mutableStateOf<DesktopEngineSwitch.Cancellation?>(null)
    val operaAttemptInputsByOwner = mutableMapOf<DesktopEngineSwitch.Cancellation, OperaAttemptInputs>()
    var gfVpnStartCancelling by mutableStateOf(false)
    var gfVpnLatencies by run { mutableStateOf<Map<String, Long?>>(emptyMap()) }
    var gfVpnBusy by run { mutableStateOf(false) }
    var gfVpnPublicPacks by run { mutableStateOf<List<GfVpnCyberportalPack>>(emptyList()) }
    var gfVpnPublicPacksLoading by run { mutableStateOf(false) }
    var gfVpnAutoRefreshPending by mutableStateOf(false)
    val gfVpnAutoRefreshErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var gfVpnAutoRefreshError by gfVpnAutoRefreshErrorMessage
    var gfVpnLastAutoRefreshAttemptMs = 0L
    val gfVpnStatusMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var gfVpnMessage by gfVpnStatusMessage
    val gfVpnErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }.apply {
        if (loadedGfVpnSettings.isFailure) setResource("desktop_engine_gfvpn_load")
    }
    var gfVpnError by gfVpnErrorMessage
    var preferredWarpProfileId by run { mutableStateOf(savedWarpProfileId) }
    var warpImportSuccessCount by mutableStateOf(0)
    val warpProfileErrorMessage = DesktopLocalizedMessageState(
        if (loadedWarpProfiles.isFailure) "Не удалось загрузить сохранённые WARP-профили." else null,
    ) { userPreferences.languageTag }
    var warpProfileError by warpProfileErrorMessage
    val warpAutoConfig = run { DesktopWarpAutoConfig() }
    val warpFirstConnect = run { DesktopWarpFirstConnect(warpAutoConfig) }
    var fptnTokenImportJob: Job? = null
    var singboxProfileImportJob: Job? = null
    var warpProfileImportJob: Job? = null
    var warpRegistrationInProgress by run { mutableStateOf(false) }
    var warpRegistrationProgress by run { mutableStateOf<String?>(null) }
    var warpRegistrationCurrent by run { mutableStateOf(0) }
    var warpRegistrationTotal by run { mutableStateOf(0) }
    var warpCooldownRemainingMs by run { mutableStateOf(warpAutoConfig.remainingCooldownMs()) }
    var warpRegistrationJob by run { mutableStateOf<Job?>(null) }
    val warpFirstConnectCancellation = run { AtomicReference<AtomicBoolean?>(null) }
    val warpFirstConnectRegistration = run { AtomicReference<Job?>(null) }
    val profileSaveErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var profileSaveError by profileSaveErrorMessage
    val operaSaveErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    val operaAutoSaveErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    val dnsSaveErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var dnsSaveError by dnsSaveErrorMessage
    val ipv6SaveErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var ipv6SaveError by ipv6SaveErrorMessage
    var operaServerList by run { mutableStateOf(OperaDesktopServerListState()) }
    var operaServerListJob by run { mutableStateOf<Job?>(null) }
    val operaServerListGeneration = run { AtomicLong() }
    var connectionSnapshot by run { mutableStateOf(connection.snapshot()) }
    var warpConnectionSnapshot by run { mutableStateOf(warpConnection.snapshot()) }
    var desktopConnectionIpMetadata by run { mutableStateOf<DesktopConnectionIpMetadata?>(null) }
    val desktopIpMetadataRequestGeneration = run { AtomicLong() }
    val desktopIpMetadataLookup = run { AtomicReference<DesktopIpMetadataLookup?>(null) }
    var proxyConnectionSnapshot by run { mutableStateOf(policyRuntime.snapshot()) }
    var byeDpiState by run { mutableStateOf(byeDpiRuntime.state) }
    val byeDpiFailureMessage =
        DesktopLocalizedMessageState(byeDpiRuntime.failure?.message) {
            userPreferences.languageTag
        }
    var byeDpiFailure by byeDpiFailureMessage
    var byeDpiOperationPending by run { mutableStateOf(false) }
    val byeDpiSettingsStore = run { DesktopByeDpiSettingsStore() }
    val loadedByeDpiSettings = run { runCatching { byeDpiSettingsStore.load() } }
    var byeDpiSettings: DesktopByeDpiSettings by
        invalidatingConfigState(loadedByeDpiSettings.getOrDefault(DesktopByeDpiSettings()))
    val byeDpiSettingsErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }.apply {
        if (loadedByeDpiSettings.isFailure) setResource("desktop_pref_byedpi_load")
    }
    var byeDpiSettingsError by byeDpiSettingsErrorMessage
    var connectProgress by mutableStateOf<DesktopConnectProgress?>(null)
    var autoConnectPending by run { mutableStateOf(false) }
    var homeFailureCleanupComplete by mutableStateOf(false)
    var homeCancelledAttempt by mutableStateOf(false)
    var homeSwitchSelection by run { mutableStateOf<DesktopHomeSwitchSelection?>(null) }
    var homeSwitchQueued by run { mutableStateOf(false) }
    var fptnSnapshot by run { mutableStateOf(fptnConnection.snapshot()) }
    var urNetworkSnapshot by run { mutableStateOf(urNetworkConnection.snapshot()) }
    var fptnToken by run {
        mutableStateOf(loadedFptnToken.getOrNull()?.token)
    }
    var selectedFptnServer by run {
        mutableStateOf(
            FptnDesktopServerSelection.resolve(
                userPreferences.fptnServerId,
                loadedFptnToken.getOrNull()?.token?.servers.orEmpty(),
            ).server,
        )
    }
    var fptnSni by run { mutableStateOf(userPreferences.fptnSniDomain) }
    var fptnSniDraft by run { mutableStateOf(userPreferences.fptnSniDomain) }
    val fptnSniErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var fptnSniError by fptnSniErrorMessage
    val fptnConnectionErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var fptnConnectionError by fptnConnectionErrorMessage
    val fptnImportErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }.apply {
        if (loadedFptnToken.isFailure) setResource("desktop_engine_fptn_load")
    }
    var fptnImportError by fptnImportErrorMessage
    val fptnServerPreferenceErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var fptnServerPreferenceError by fptnServerPreferenceErrorMessage
    val coroutineExceptionHandler = run {
        DesktopApplicationExceptionLogging.coroutineExceptionHandler(desktopLogStore)
    }
    val diagnosticQueue = DesktopDiagnosticQueue()
    var readDesktopLog: () -> List<String> = { desktopLogStore.readRecent() }
    var desktopLogEntries by run {
        mutableStateOf(runCatching { desktopLogStore.readRecent() }.getOrDefault(emptyList()))
    }
    val logErrorMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var desktopLogError by logErrorMessage
    val logActionMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var desktopLogActionMessage by logActionMessage
    val initialTrafficHistory = run { runCatching { desktopTrafficStatsStore.loadForPublication() } }
    var lastPublishedTrafficHistoryRevision = initialTrafficHistory.getOrNull()?.revision ?: 0L
    var desktopTrafficSessions by run {
        mutableStateOf(initialTrafficHistory.getOrNull()?.sessions.orEmpty())
    }
    var desktopTrafficStatsError by run {
        mutableStateOf(if (initialTrafficHistory.isFailure) "Не удалось загрузить историю статистики." else null)
    }
    var liveTraffic by run { mutableStateOf(DesktopLiveTraffic.EMPTY) }
    val backupMessage = DesktopLocalizedMessageState { userPreferences.languageTag }
    var desktopBackupMessage by backupMessage
    var desktopBackupBusy by run { mutableStateOf(false) }
    var desktopBackupRestoring by run { mutableStateOf(false) }
    var desktopBackupRecoveryRequired by run { mutableStateOf(false) }
    val desktopGfVpnServers = run { desktopGfVpnServerOptions() }
    var selectedDesktopServerId by run { mutableStateOf(savedDesktopServerId) }
    var desktopServerSelectionError by run { mutableStateOf<String?>(null) }

    val connectionMonitor = run {
        DesktopConnectionMonitor(
            singboxState = connection.observedState,
            fptnState = fptnConnection.observedState,
            warpState = warpConnection.observedState,
            elapsedClock = DesktopTrafficElapsedClock::now,
            read = {
                DesktopEngineSnapshots.read(
                    singbox = connection::refreshSnapshot,
                    warp = warpConnection::snapshot,
                    proxy = policyRuntime::snapshot,
                    byeDpiState = { byeDpiRuntime.state },
                    byeDpiFailure = { byeDpiRuntime.failure },
                    fptn = fptnConnection::snapshot,
                    urNetwork = urNetworkConnection::snapshot,
                )
            },
            traffic = DesktopTrafficHistoryTracker(
                store = desktopTrafficStatsStore,
                recorder = desktopTrafficStatsStore.sessionRecorder(),
                byeDpi = object : DesktopByeDpiTrafficSource {
                    override val selectedEngineId get() = byeDpiRuntime.selectedEngineId
                    override val tunnelInterfaceName get() = byeDpiRuntime.tunnelInterfaceName
                },
                linuxHost = System.getProperty("os.name").startsWith("Linux", ignoreCase = true),
            ),
        )
    }
    var manualProxySnapshot by mutableStateOf(manualProxyOwner.snapshot())
    val engineSwitch = run { DesktopEngineSwitch() }
    val switchSessionsByOwner = run {
        linkedMapOf(
            "MANUAL_PROXY" to DesktopEngineSwitch.Session(
                readState = { manualProxyOwner.snapshot().state },
                cancelStart = { manualProxyOwner.cancelStart() },
                stop = {
                    withContext(Dispatchers.IO) { manualProxyOwner.stop() }
                    Unit
                },
            ),
            "POLICY" to DesktopEngineSwitch.Session(
                readState = { policyRuntime.snapshot().state },
                cancelStart = { policyRuntime.cancelConnect() },
                stop = { policyRuntime.disconnect().await() },
            ),
            "CONNECTION" to DesktopEngineSwitch.Session(
                readState = {
                    val current = connection.snapshot()
                    when {
                        current.disconnecting -> DesktopVpnController.State.STOPPING
                        current.operationPending -> DesktopVpnController.State.STARTING
                        else -> current.state
                    }
                },
                cancelStart = { connection.cancelConnect() },
                stop = { connection.disconnect() },
            ),
            "WARP" to DesktopEngineSwitch.Session(
                readState = {
                    val current = warpConnection.snapshot()
                    when {
                        current.operationPending && current.state == DesktopWarpConnection.State.STOPPED ->
                            DesktopVpnController.State.STOPPING
                        !current.sessionPresent && current.state == DesktopWarpConnection.State.FAILED ->
                            DesktopVpnController.State.STOPPED
                        current.sessionPresent && current.state == DesktopWarpConnection.State.STOPPED ->
                            DesktopVpnController.State.FAILED
                        else -> current.state.toVpnControllerState()
                    }
                },
                cancelStart = { warpConnection.cancelConnect() },
                stop = { warpConnection.disconnect() },
            ),
            "FPTN" to DesktopEngineSwitch.Session(
                readState = {
                    val current = fptnConnection.snapshot()
                    if (current.operationPending && current.state == DesktopVpnController.State.STOPPED) {
                        DesktopVpnController.State.STOPPING
                    } else {
                        current.state
                    }
                },
                cancelStart = { fptnConnection.cancelConnect() },
                stop = { fptnConnection.disconnect() },
            ),
            "BYEDPI" to DesktopEngineSwitch.Session(
                readState = { byeDpiRuntime.state },
                cancelStart = { byeDpiRuntime.cancelConnect() },
                stop = { runInterruptible(Dispatchers.IO) { byeDpiRuntime.stop() } },
            ),
            "URNETWORK" to DesktopEngineSwitch.Session(
                readState = { urNetworkConnection.snapshot().state.toVpnControllerState() },
                cancelStart = { urNetworkConnection.cancelConnect() },
                stop = { runInterruptible(Dispatchers.IO) { urNetworkConnection.disconnect() } },
            ),
        )
    }
    var previousActiveEngineId by run { mutableStateOf(activeEngineId) }
}

internal const val SUBSCRIPTION_AUTO_UPDATE_TICK_MS = 60_000L
internal const val WARP_COOLDOWN_POLL_MS = 1_000L
internal const val MAX_FPTN_TOKEN_BYTES = 2L * 1024 * 1024
internal const val MAX_WARP_PROFILE_BYTES = 65_536
internal const val MAX_DESKTOP_WARP_PROFILES = 50
internal const val SINGBOX_ENGINE_ID = "singbox"
internal const val GFVPN_ENGINE_ID = "gfvpn"
internal const val WARP_ENGINE_ID = "warp"
internal const val SINGBOX_PROFILE_ID_PREFIX = "sb-"
internal const val SINGBOX_AUTOMATIC_SELECTION_ID = "sb-auto"
internal const val WARP_PROFILE_ID_PREFIX = "warp-profile-"

internal fun DesktopUserPreferences.selectedSingboxSubscriptionId(): String? = singboxSelectionId
    ?.takeUnless { singboxAutoSelect || it == SINGBOX_AUTOMATIC_SELECTION_ID }
    ?.takeIf { it.startsWith(SINGBOX_PROFILE_ID_PREFIX) }
    ?.removePrefix(SINGBOX_PROFILE_ID_PREFIX)

internal fun DesktopUserPreferences.isLocalSingboxSelection(): Boolean {
    val id = selectedSingboxSubscriptionId() ?: return false
    return id.isLocalSingboxFingerprint()
}

internal fun String.isLocalSingboxFingerprint(): Boolean = length == 48 && all { it in '0'..'9' || it in 'a'..'f' }

internal fun SingboxDesktopProfile.desktopSelectionId(): String {
    val safeMetadata = buildString {
        append(socksHost)
        append(':')
        append(socksPort)
        append('\n')
        upstreamHosts.sorted().forEach { host ->
            append(host)
            append('\n')
        }
    }
    // The selection ID contains only a fingerprint. Explicitly saved local profiles use a private file.
    val digest = MessageDigest.getInstance("SHA-256").digest(safeMetadata.toByteArray(Charsets.UTF_8))
    val fingerprint = digest.take(24).joinToString(separator = "") { byte ->
        String.format(Locale.ROOT, "%02x", byte.toInt() and 0xff)
    }
    return SINGBOX_PROFILE_ID_PREFIX + fingerprint
}
