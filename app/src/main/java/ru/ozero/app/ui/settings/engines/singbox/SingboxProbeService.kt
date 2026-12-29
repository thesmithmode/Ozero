package ru.ozero.app.ui.settings.engines.singbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.ParcelFileDescriptor
import android.os.IBinder
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.LogSanitizer
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginesingbox.ISingboxEngineProcess
import ru.ozero.enginesingbox.ISingboxProtector
import ru.ozero.enginesingbox.RoutedProbeCancellation
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SingboxCandidateMemory
import ru.ozero.enginesingbox.SingboxHttp204RoutedProbe
import ru.ozero.enginesingbox.SingboxPrefs
import ru.ozero.enginesingbox.logAndroidRoutedProbe
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.ManualProfileBean
import ru.ozero.singboxfmt.SingboxCandidateHistory
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyProfile
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

@Singleton
class SingboxProbeService internal constructor(
    private val profileDao: ProxyProfileDao,
    @SingboxPrefs private val dataStore: DataStore<Preferences>,
    private val profileProbe: SingboxProfileProbe,
    private val settingsRepository: SettingsRepository? = null,
    private val probeDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val candidateMemory: SingboxCandidateMemory? = null,
) {

    @Inject
    constructor(
        profileDao: ProxyProfileDao,
        @SingboxPrefs dataStore: DataStore<Preferences>,
        @ApplicationContext context: Context,
        settingsRepository: SettingsRepository,
        candidateMemory: SingboxCandidateMemory,
    ) : this(
        profileDao = profileDao,
        dataStore = dataStore,
        profileProbe = SingboxServiceProfileProbe(context),
        settingsRepository = settingsRepository,
        candidateMemory = candidateMemory,
    )

    suspend fun probeAndAutoSelect(
        profiles: List<ProxyProfile>,
        onProfileTestingChanged: (Long, Boolean) -> Unit = { _, _ -> },
        onProfileCompleted: (Long) -> Unit = {},
        updateManualSelection: Boolean = true,
    ) {
        val prefs = dataStore.data.first()
        val selectedProfileAtStart = prefs[SELECTED_PROFILE_KEY]
        val selectedManual = selectedProfileAtStart?.let { profileDao.getById(it) }?.let { profile ->
            profile.protocolType == PersistedProtocol.LOCAL_PROXY.id ||
                profile.protocolType == PersistedProtocol.ENTERPRISE_VPN.id
        } == true
        val settings = settingsRepository?.settings?.first() ?: SettingsModel.DEFAULT
        val probeSettings = SingboxProfileProbeSettings(
            timeoutMs = prefs[PROBE_TIMEOUT_MS_KEY].normalizedSingboxProbeTimeoutMs(),
            dnsServers = prefs[SINGBOX_DNS_SERVERS_KEY]?.sorted()?.ifEmpty { null }
                ?: EngineConfig.Singbox.DEFAULT_DNS_SERVERS,
            ipv6Enabled = settings.ipv6Enabled,
        )
        val completedProfiles = ConcurrentHashMap.newKeySet<Long>()
        val notifyProfileCompleted: (Long) -> Unit = { profileId ->
            if (completedProfiles.add(profileId)) onProfileCompleted(profileId)
        }
        val probeCandidates = recoverProbeCandidates(profiles, notifyProfileCompleted)
        val results = ConcurrentLinkedQueue<ProbeResult>()
        val pending = ConcurrentHashMap<Long, ProxyProfile>().apply {
            probeCandidates.forEach { (profile, _) -> put(profile.id, profile) }
        }
        val indexedCandidates = probeCandidates.mapIndexed { index, candidate ->
            IndexedProbeCandidate(
                index = index,
                profile = candidate.first,
                bean = candidate.second,
            )
        }
        var pendingTerminalError = PROBE_ERROR_FAILED
        try {
            probeCandidateBatches(
                indexedCandidates = indexedCandidates,
                settings = probeSettings,
                onProfileTestingChanged = onProfileTestingChanged,
                onProfileCompleted = notifyProfileCompleted,
                results = results,
                pending = pending,
            )
        } catch (error: CancellationException) {
            pendingTerminalError = PROBE_ERROR_CANCELLED
            throw error
        } finally {
            persistPendingTerminalResults(
                pending,
                pendingTerminalError,
                onProfileTestingChanged,
                notifyProfileCompleted,
            )
        }
        val best = results
            .filter { it.latency >= 0 }
            .minWithOrNull(
                compareBy<ProbeResult> { it.latency }
                    .thenBy { it.index },
            )
            ?.profile
            ?: return
        if (!updateManualSelection) return
        val currentBest = profileDao.getById(best.id)
            ?.takeIf { it.sameProbeIdentity(best) }
            ?: return
        dataStore.edit { prefs ->
            if (selectedManual) return@edit
            if (prefs[SINGBOX_PINNED_PROFILE_KEY] != null) return@edit
            if (selectedProfileAtStart == SELECTED_AUTO || prefs[SELECTED_PROFILE_KEY] != selectedProfileAtStart) {
                return@edit
            }
            prefs[SELECTED_PROFILE_KEY] = currentBest.id
            prefs[BEAN_KEY] = currentBest.beanBlob
        }
    }

    private suspend fun recoverProbeCandidates(
        profiles: List<ProxyProfile>,
        onProfileCompleted: (Long) -> Unit,
    ): List<Pair<ProxyProfile, AbstractBean>> {
        val rejectedProfiles = mutableListOf<RejectedProfile>()
        val candidates = mutableListOf<Pair<ProxyProfile, AbstractBean>>()
        profiles.forEach { profile ->
            when (val recovered = PersistedProfileRecovery.recover(profile.beanBlob, profile.protocolType)) {
                is RecoveryResult.Failure -> {
                    recordRejectedProfile(profile, recovered, rejectedProfiles)
                    onProfileCompleted(profile.id)
                }
                is RecoveryResult.Success -> {
                    if (recovered.bean is ManualProfileBean) {
                        onProfileCompleted(profile.id)
                    } else {
                        candidates += profile to recovered.bean
                    }
                }
            }
        }
        logRejectedProfiles(rejectedProfiles)
        return candidates
    }

    private suspend fun recordRejectedProfile(
        profile: ProxyProfile,
        recovered: RecoveryResult.Failure,
        rejectedProfiles: MutableList<RejectedProfile>,
    ) {
        rejectedProfiles += RejectedProfile(
            protocol = PersistedProtocol.fromId(profile.protocolType)?.label ?: "unknown",
            schema = recovered.detectedSchemas.joinToString("+") { it.name }.ifEmpty { "none" },
            reason = recovered.category.name,
        )
        try {
            profileDao.updateProbeResultIfCurrent(
                expected = profile,
                latency = LATENCY_FAILED,
                error = PROBE_ERROR_UNSUPPORTED,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logProbeFailure("persistUnsupportedProbeResult", error, profile.id)
        }
    }

    private suspend fun probeCandidateBatches(
        indexedCandidates: List<IndexedProbeCandidate>,
        settings: SingboxProfileProbeSettings,
        onProfileTestingChanged: (Long, Boolean) -> Unit,
        onProfileCompleted: (Long) -> Unit,
        results: ConcurrentLinkedQueue<ProbeResult>,
        pending: MutableMap<Long, ProxyProfile>,
    ) {
        val batchProbe = profileProbe as? SingboxBatchProfileProbe
        indexedCandidates.chunked(MAX_PROBE_RUNTIME_TARGETS).forEach { batch ->
            val session = candidateMemory?.begin(settings.ipv6Enabled)
            val probes = if (session != null) {
                batch.associate { it.profile.id to candidateMemory?.startProbe(session, it.profile) }
            } else {
                emptyMap()
            }
            try {
                val batchResults = if (batchProbe != null) {
                    probeBatch(
                        batch,
                        settings,
                        batchProbe,
                        onProfileTestingChanged,
                        onProfileCompleted,
                        results,
                        pending,
                    )
                } else {
                    probeLegacyBatch(
                        batch,
                        settings,
                        onProfileTestingChanged,
                        onProfileCompleted,
                        results,
                        pending,
                    )
                }
                processBatchOutcomes(batch, batchResults, results, pending, onProfileTestingChanged, onProfileCompleted)
                recordConfirmedProbes(probes, batchResults.historyOutcomes, settings.ipv6Enabled)
            } finally {
                if (session != null) candidateMemory?.cancel(session)
            }
        }
    }

    private suspend fun processBatchOutcomes(
        batch: List<IndexedProbeCandidate>,
        batchResults: ProbeBatchResults,
        results: ConcurrentLinkedQueue<ProbeResult>,
        pending: MutableMap<Long, ProxyProfile>,
        onProfileTestingChanged: (Long, Boolean) -> Unit,
        onProfileCompleted: (Long) -> Unit,
    ) {
        batch.forEach candidateLoop@{ candidate ->
            val profileId = candidate.profile.id
            val outcome = batchResults.outcomes[profileId]
                ?: SingboxProbeOutcome.Failure(PROBE_ERROR_FAILED)
            if (profileId in batchResults.persistedProfileIds) return@candidateLoop
            val saved = persistProbeOutcome(candidate, outcome, results)
            if (saved) pending.remove(profileId)
            onProfileTestingChanged(profileId, false)
            onProfileCompleted(profileId)
        }
    }

    private suspend fun recordConfirmedProbes(
        probes: Map<Long, SingboxCandidateHistory.Probe?>,
        outcomes: Map<Long, SingboxProbeOutcome>,
        initialIpv6: Boolean,
    ) {
        val memory = candidateMemory ?: return
        val confirmed = probes.mapNotNull { (profileId, probe) ->
            if (probe == null) return@mapNotNull null
            val outcome = outcomes[profileId]
            val record = when {
                outcome is SingboxProbeOutcome.Success -> memory::success
                outcome is SingboxProbeOutcome.Failure && outcome.confirmedNetworkFailure -> memory::failure
                else -> return@mapNotNull null
            }
            try {
                val current = profileDao.getById(profileId)
                val ipv6 = settingsRepository?.settings?.first()?.ipv6Enabled ?: initialIpv6
                val commit: () -> Unit = { record(probe, ipv6, current) }
                commit
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
        coroutineContext.ensureActive()
        confirmed.forEach { it() }
    }

    private suspend fun persistProbeOutcome(
        candidate: IndexedProbeCandidate,
        outcome: SingboxProbeOutcome,
        results: ConcurrentLinkedQueue<ProbeResult>,
    ): Boolean = try {
        when (outcome) {
            is SingboxProbeOutcome.Success -> {
                profileDao.updateProbeResultIfCurrent(candidate.profile, outcome.latencyMs, null)
                results.add(ProbeResult(candidate.index, candidate.profile, outcome.latencyMs))
            }
            is SingboxProbeOutcome.Failure -> {
                profileDao.updateProbeResultIfCurrent(candidate.profile, LATENCY_FAILED, outcome.error)
                results.add(ProbeResult(candidate.index, candidate.profile, LATENCY_FAILED))
            }
            SingboxProbeOutcome.SkippedActiveRuntime -> {
                profileDao.updateProbeResultIfCurrent(
                    candidate.profile,
                    LATENCY_FAILED,
                    PROBE_ERROR_RUNTIME_BUSY,
                )
            }
        }
        true
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logProbeFailure("persistProbeResult", error, candidate.profile.id)
        false
    }

    private suspend fun persistPendingTerminalResults(
        pending: Map<Long, ProxyProfile>,
        terminalError: String,
        onProfileTestingChanged: (Long, Boolean) -> Unit,
        onProfileCompleted: (Long) -> Unit,
    ) {
        if (pending.isEmpty()) return
        withContext(NonCancellable) {
            pending.values.toList().forEach { profile ->
                try {
                    profileDao.updateProbeResultIfCurrent(profile, LATENCY_FAILED, terminalError)
                } catch (error: Exception) {
                    logProbeFailure("persistPendingTerminalResult", error, profile.id)
                } finally {
                    runCatching { onProfileTestingChanged(profile.id, false) }.onFailure { callbackError ->
                        logProbeFailure("clearProfileTestingState", callbackError, profile.id)
                    }
                    runCatching { onProfileCompleted(profile.id) }.onFailure { callbackError ->
                        logProbeFailure("completeProfileTesting", callbackError, profile.id)
                    }
                }
            }
        }
    }

    private suspend fun probeBatch(
        candidates: List<IndexedProbeCandidate>,
        settings: SingboxProfileProbeSettings,
        batchProbe: SingboxBatchProfileProbe,
        onProfileTestingChanged: (Long, Boolean) -> Unit,
        onProfileCompleted: (Long) -> Unit,
        results: ConcurrentLinkedQueue<ProbeResult>,
        pending: MutableMap<Long, ProxyProfile>,
    ): ProbeBatchResults {
        val candidatesById = candidates.associateBy { it.profile.id }
        val observedOutcomes = ConcurrentHashMap<Long, SingboxProbeOutcome>()
        val persistedProfiles = ConcurrentHashMap.newKeySet<Long>()
        return try {
            val outcomes = batchProbe.probeBatch(
                candidates.map { SingboxProfileProbeTarget(it.profile.id, it.bean) },
                settings,
                onTargetStarted = { profileId ->
                    if (profileId in candidatesById && profileId !in persistedProfiles) {
                        onProfileTestingChanged(profileId, true)
                    }
                },
                onTargetCompleted = { profileId, outcome ->
                    val candidate = candidatesById[profileId]
                    if (candidate != null && observedOutcomes.putIfAbsent(profileId, outcome) == null) {
                        if (persistProbeOutcome(candidate, outcome, results)) {
                            pending.remove(profileId)
                            if (persistedProfiles.add(profileId)) {
                                onProfileTestingChanged(profileId, false)
                                onProfileCompleted(profileId)
                            }
                        }
                    }
                },
            )
            ProbeBatchResults(outcomes + observedOutcomes, persistedProfiles, historyOutcomes = outcomes)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logProbeFailure("probeBatch", error)
            ProbeBatchResults(
                outcomes = candidates.associate { candidate ->
                    val outcome = observedOutcomes[candidate.profile.id]
                        ?: SingboxProbeOutcome.Failure(PROBE_ERROR_FAILED)
                    candidate.profile.id to outcome
                },
                persistedProfileIds = persistedProfiles,
                historyOutcomes = emptyMap(),
            )
        }
    }

    private suspend fun probeLegacyBatch(
        candidates: List<IndexedProbeCandidate>,
        settings: SingboxProfileProbeSettings,
        onProfileTestingChanged: (Long, Boolean) -> Unit,
        onProfileCompleted: (Long) -> Unit,
        results: ConcurrentLinkedQueue<ProbeResult>,
        pending: MutableMap<Long, ProxyProfile>,
    ): ProbeBatchResults = coroutineScope {
        val limiter = Semaphore(MAX_PARALLEL_HTTP_PROBES)
        val persistedProfiles = ConcurrentHashMap.newKeySet<Long>()
        val outcomes = candidates.map { candidate ->
            async(probeDispatcher) {
                limiter.withPermit {
                    onProfileTestingChanged(candidate.profile.id, true)
                    val outcome = try {
                        val latency = withTimeoutOrNull(settings.timeoutMs.toLong()) {
                            profileProbe.probeLatencyMs(candidate.bean, settings)
                        } ?: LATENCY_TIMED_OUT
                        latency.toProbeOutcome()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        logProbeFailure("probeLatency", error, candidate.profile.id)
                        SingboxProbeOutcome.Failure(PROBE_ERROR_FAILED)
                    }
                    if (persistProbeOutcome(candidate, outcome, results)) {
                        pending.remove(candidate.profile.id)
                        persistedProfiles.add(candidate.profile.id)
                        onProfileTestingChanged(candidate.profile.id, false)
                        onProfileCompleted(candidate.profile.id)
                    }
                    candidate.profile.id to outcome
                }
            }
        }.awaitAll().toMap()
        ProbeBatchResults(outcomes, persistedProfiles)
    }

    private suspend fun ProxyProfileDao.updateProbeResultIfCurrent(
        expected: ProxyProfile,
        latency: Int,
        error: String?,
    ) {
        updateProbeResultIfCurrent(
            id = expected.id,
            protocolType = expected.protocolType,
            beanBlob = expected.beanBlob,
            latency = latency,
            probeError = error,
            lastProbeAt = System.currentTimeMillis(),
        )
    }

    private data class ProbeResult(
        val index: Int,
        val profile: ProxyProfile,
        val latency: Int,
    )

    private data class ProbeBatchResults(
        val outcomes: Map<Long, SingboxProbeOutcome>,
        val persistedProfileIds: Set<Long>,
        val historyOutcomes: Map<Long, SingboxProbeOutcome> = outcomes,
    )

    private data class IndexedProbeCandidate(
        val index: Int,
        val profile: ProxyProfile,
        val bean: AbstractBean,
    )

    companion object {
        val BEAN_KEY = byteArrayPreferencesKey("singbox_vless_bean")
        val SELECTED_PROFILE_KEY = longPreferencesKey("singbox_selected_profile_id")
        const val LATENCY_UNTESTED = -1
        const val LATENCY_FAILED = -2
        private const val SELECTED_AUTO = -1L
        const val MAX_PARALLEL_HTTP_PROBES = 10
        const val MAX_PROBE_RUNTIME_TARGETS = 50
        const val MAX_CONCURRENT_PROFILE_PROBES = MAX_PARALLEL_HTTP_PROBES
        const val PROBE_ERROR_UNSUPPORTED = "unsupported"
        const val PROBE_ERROR_FAILED = "probe failed"
        const val PROBE_ERROR_PROCESS_DIED = "PROCESS_DIED"
        const val PROBE_ERROR_TIMEOUT = "timeout"
        const val PROBE_ERROR_TLS = "tls"
        const val PROBE_ERROR_CANCELLED = "cancelled"
        const val PROBE_ERROR_RUNTIME_BUSY = "runtime_busy"
        const val PROBE_ERROR_CONFIG_TOO_LARGE = "config too large"
        const val DEFAULT_PROBE_TIMEOUT_MS = 3_000
        const val MIN_PROBE_TIMEOUT_MS = 1_000
        const val MAX_PROBE_TIMEOUT_MS = 10_000
        val PROBE_TIMEOUT_MS_KEY = intPreferencesKey("singbox_probe_timeout_ms")
        val SINGBOX_DNS_SERVERS_KEY = stringSetPreferencesKey("singbox_dns_servers")
    }
}

private fun ProxyProfile.sameProbeIdentity(other: ProxyProfile): Boolean =
    id == other.id && protocolType == other.protocolType && beanBlob.contentEquals(other.beanBlob)

internal fun interface SingboxProfileProbe {
    suspend fun probeLatencyMs(bean: AbstractBean, settings: SingboxProfileProbeSettings): Int
}

internal interface SingboxBatchProfileProbe {
    suspend fun probeBatch(
        targets: List<SingboxProfileProbeTarget>,
        settings: SingboxProfileProbeSettings,
        onTargetStarted: (Long) -> Unit,
        onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
    ): Map<Long, SingboxProbeOutcome>
}

internal data class SingboxProfileProbeTarget(
    val profileId: Long,
    val bean: AbstractBean,
)

internal sealed interface SingboxProbeOutcome {
    data class Success(val latencyMs: Int) : SingboxProbeOutcome

    data class Failure(val error: String, val confirmedNetworkFailure: Boolean = false) : SingboxProbeOutcome

    data object SkippedActiveRuntime : SingboxProbeOutcome
}

internal data class SingboxProfileProbeSettings(
    val timeoutMs: Int,
    val dnsServers: List<String>,
    val ipv6Enabled: Boolean,
)

internal const val LATENCY_SKIPPED_ACTIVE_RUNTIME = Int.MIN_VALUE
internal const val LATENCY_TIMED_OUT = Int.MIN_VALUE + 1
private fun Int.toProbeOutcome(): SingboxProbeOutcome = when {
    this >= 0 -> SingboxProbeOutcome.Success(this)
    this == LATENCY_SKIPPED_ACTIVE_RUNTIME -> SingboxProbeOutcome.SkippedActiveRuntime
    this == LATENCY_TIMED_OUT -> SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_TIMEOUT)
    else -> SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_FAILED)
}

internal fun Int?.normalizedSingboxProbeTimeoutMs(): Int =
    (this ?: SingboxProbeService.DEFAULT_PROBE_TIMEOUT_MS).coerceIn(
        SingboxProbeService.MIN_PROBE_TIMEOUT_MS,
        SingboxProbeService.MAX_PROBE_TIMEOUT_MS,
    )

internal class SingboxServiceProfileProbe(
    private val context: Context,
) : SingboxProfileProbe, SingboxBatchProfileProbe {
    private val mutex = Mutex()

    override suspend fun probeLatencyMs(
        bean: AbstractBean,
        settings: SingboxProfileProbeSettings,
    ): Int {
        val outcome = probeBatch(
            listOf(SingboxProfileProbeTarget(SINGLE_PROFILE_ID, bean)),
            settings,
            onTargetStarted = {},
            onTargetCompleted = { _, _ -> },
        )[SINGLE_PROFILE_ID]
        return when (outcome) {
            is SingboxProbeOutcome.Success -> outcome.latencyMs
            is SingboxProbeOutcome.Failure, null -> SingboxProbeService.LATENCY_FAILED
            SingboxProbeOutcome.SkippedActiveRuntime -> LATENCY_SKIPPED_ACTIVE_RUNTIME
        }
    }

    override suspend fun probeBatch(
        targets: List<SingboxProfileProbeTarget>,
        settings: SingboxProfileProbeSettings,
        onTargetStarted: (Long) -> Unit,
        onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
    ): Map<Long, SingboxProbeOutcome> = mutex.withLock {
        withContext(Dispatchers.IO) {
            isolateProbeBatchFailures(targets, MAX_RUNTIME_START_SPLITS) { batch ->
                probeBatchAttempt(batch, settings, onTargetStarted, onTargetCompleted)
            }
        }
    }

    private suspend fun probeBatchAttempt(
        targets: List<SingboxProfileProbeTarget>,
        settings: SingboxProfileProbeSettings,
        onTargetStarted: (Long) -> Unit,
        onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
    ): ProbeBatchAttempt {
        if (targets.isEmpty()) return ProbeBatchAttempt(emptyMap())
        coroutineContext.ensureActive()
        val ports = allocateProbePorts(targets.size)
        val config = buildProbeConfig(targets, ports, settings)
            ?: return ProbeBatchAttempt(failedOutcomes(targets))
        if (config.toByteArray(Charsets.UTF_8).size > MAX_PROBE_CONFIG_BYTES) {
            logProbeStateFailure("buildConfig", "config_too_large")
            return ProbeBatchAttempt(
                outcomes = outcomes(
                    targets,
                    SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_CONFIG_TOO_LARGE),
                ),
                splitReason = ProbeBatchSplitReason.CONFIG_SIZE,
            )
        }
        val binding = bindProcess()
            ?: return ProbeBatchAttempt(failedOutcomes(targets))
        return runProbeRuntime(
            targets,
            ports,
            settings,
            config,
            binding,
            onTargetStarted,
            onTargetCompleted,
        )
    }

    private fun buildProbeConfig(
        targets: List<SingboxProfileProbeTarget>,
        ports: List<Int>,
        settings: SingboxProfileProbeSettings,
    ): String? = try {
        ConfigBuilder.buildProbeConfig(
            targets.zip(ports).map { (target, port) ->
                ConfigBuilder.ProbeTarget(target.bean, port)
            },
            dnsServers = settings.dnsServers,
            ipv6Enabled = settings.ipv6Enabled,
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        logProbeFailure("buildConfig", error)
        null
    }

    private suspend fun runProbeRuntime(
        targets: List<SingboxProfileProbeTarget>,
        ports: List<Int>,
        settings: SingboxProfileProbeSettings,
        config: String,
        binding: Binding,
        onTargetStarted: (Long) -> Unit,
        onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
    ): ProbeBatchAttempt {
        val ownerId = UUID.randomUUID().mostSignificantBits
        val localProtector = ProfileProbeProtector()
        var shouldStop = false
        val cleaned: Boolean
        val attempt = try {
            when (startProbeRuntime(binding, ownerId, config, localProtector)) {
                ProbeRuntimeStart.STARTED -> {
                    shouldStop = true
                    val outcomes = if (isProbeRuntimeReady(binding)) {
                        probeTargets(
                            targets,
                            ports,
                            settings,
                            binding,
                            onTargetStarted,
                            onTargetCompleted,
                        )
                    } else {
                        failedOutcomes(targets, processDied = binding.processDied.get())
                    }
                    ProbeBatchAttempt(outcomes)
                }
                ProbeRuntimeStart.BUSY -> ProbeBatchAttempt(
                    outcomes(targets, SingboxProbeOutcome.SkippedActiveRuntime),
                )
                ProbeRuntimeStart.PROCESS_DIED -> ProbeBatchAttempt(failedOutcomes(targets, processDied = true))
                ProbeRuntimeStart.FAILED -> ProbeBatchAttempt(
                    outcomes = failedOutcomes(targets),
                    splitReason = ProbeBatchSplitReason.RUNTIME_START,
                )
            }
        } finally {
            cleaned = cleanupProbeRuntime(binding, ownerId, shouldStop)
        }
        if (!cleaned || localProtector.failed || binding.processDied.get()) {
            return ProbeBatchAttempt(failedOutcomes(targets, processDied = binding.processDied.get()))
        }
        return attempt
    }

    private suspend fun startProbeRuntime(
        binding: Binding,
        ownerId: Long,
        config: String,
        protector: ProfileProbeProtector,
    ): ProbeRuntimeStart {
        if (binding.processDied.get()) return ProbeRuntimeStart.PROCESS_DIED
        coroutineContext.ensureActive()
        val started = try {
            binding.process.startProxyModeIfIdle(ownerId, config, protector)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logProbeFailure("startProxyModeIfIdle", error)
            return if (binding.processDied.get()) ProbeRuntimeStart.PROCESS_DIED else ProbeRuntimeStart.FAILED
        }
        return when {
            binding.processDied.get() -> ProbeRuntimeStart.PROCESS_DIED
            started -> ProbeRuntimeStart.STARTED
            else -> ProbeRuntimeStart.BUSY
        }
    }

    private suspend fun isProbeRuntimeReady(binding: Binding): Boolean {
        coroutineContext.ensureActive()
        if (!waitWhileProcessAlive(binding, PROBE_START_DELAY_MS) || binding.processDied.get()) return false
        val running = try {
            binding.process.runtimeRunning()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logProbeFailure("runtimeRunning", error)
            false
        }
        return running && !binding.processDied.get()
    }

    private suspend fun probeTargets(
        targets: List<SingboxProfileProbeTarget>,
        ports: List<Int>,
        settings: SingboxProfileProbeSettings,
        binding: Binding,
        onTargetStarted: (Long) -> Unit,
        onTargetCompleted: suspend (Long, SingboxProbeOutcome) -> Unit,
    ): Map<Long, SingboxProbeOutcome> {
        val limiter = Semaphore(SingboxProbeService.MAX_PARALLEL_HTTP_PROBES)
        val results = coroutineScope {
            targets.zip(ports).map { (target, port) ->
                async(Dispatchers.IO) {
                    limiter.withPermit {
                        onTargetStarted(target.profileId)
                        val deadlineNanos = System.nanoTime() +
                            TimeUnit.MILLISECONDS.toNanos(settings.timeoutMs.toLong())
                        val outcome = probeRouted(
                            port,
                            settings.timeoutMs,
                            deadlineNanos,
                            binding.processDied,
                            binding.probeCancellation,
                        )
                        onTargetCompleted(target.profileId, outcome)
                        target.profileId to outcome
                    }
                }
            }.awaitAll().toMap()
        }
        return if (binding.processDied.get()) {
            failedOutcomes(targets, processDied = true)
        } else {
            results
        }
    }

    private suspend fun cleanupProbeRuntime(binding: Binding, ownerId: Long, shouldStop: Boolean): Boolean {
        val stopped = !shouldStop ||
            withContext(NonCancellable) {
                runCatching { binding.process.stopAndWait(ownerId, REMOTE_STOP_TIMEOUT_MS) }.onFailure {
                    logProbeFailure("stopAndWait", it)
                }.getOrDefault(false)
            }
        val unlinked = runCatching { binding.binder.unlinkToDeath(binding.deathRecipient, 0) }.onFailure {
            logProbeFailure("unlinkToDeath", it)
        }.getOrDefault(false)
        val unbound = runCatching { context.unbindService(binding.connection) }.onFailure {
            logProbeFailure("unbindService", it)
        }.isSuccess
        return stopped && unlinked && unbound
    }

    private suspend fun probeRouted(
        port: Int,
        timeoutMs: Int,
        deadlineNanos: Long,
        processDied: AtomicBoolean,
        probeCancellation: RoutedProbeCancellation,
    ): SingboxProbeOutcome {
        val probe = SingboxHttp204RoutedProbe(
            timeoutMs = timeoutMs.normalizedSingboxProbeTimeoutMs(),
            diagnostic = ::logAndroidRoutedProbe,
        )
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (processDied.get()) {
            return SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
        }
        if (remainingTimeoutMs(deadlineNanos) == null) {
            return SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_TIMEOUT)
        }
        return when (val result = probe.probeUntil(port, deadlineNanos, probeCancellation)) {
            is ru.ozero.enginesingbox.RoutedProbeResult.Success -> {
                SingboxProbeOutcome.Success(
                    result.latencyMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                )
            }
            is ru.ozero.enginesingbox.RoutedProbeResult.Failure -> {
                if (processDied.get()) {
                    SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
                } else {
                    result.reason.profileProbeFailure(timedOut = remainingTimeoutMs(deadlineNanos) == null)
                }
            }
        }
    }

    private fun failedOutcomes(
        targets: List<SingboxProfileProbeTarget>,
        processDied: Boolean = false,
    ): Map<Long, SingboxProbeOutcome> = outcomes(
        targets,
        SingboxProbeOutcome.Failure(
            if (processDied) {
                SingboxProbeService.PROBE_ERROR_PROCESS_DIED
            } else {
                SingboxProbeService.PROBE_ERROR_FAILED
            },
        ),
    )

    private fun outcomes(
        targets: List<SingboxProfileProbeTarget>,
        outcome: SingboxProbeOutcome,
    ): Map<Long, SingboxProbeOutcome> = targets.associate { it.profileId to outcome }

    private fun bindProcess(): Binding? {
        val latch = CountDownLatch(1)
        var process: ISingboxEngineProcess? = null
        var binder: IBinder? = null
        val processDied = AtomicBoolean(false)
        val processDeath = CompletableDeferred<Unit>()
        val probeCancellation = RoutedProbeCancellation()
        val markProcessDied = { operation: String ->
            if (processDied.compareAndSet(false, true)) {
                logProbeStateFailure(operation, "binder_death")
            }
            processDeath.complete(Unit)
            probeCancellation.cancel()
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                process = ISingboxEngineProcess.Stub.asInterface(service)
                binder = service
                latch.countDown()
            }

            override fun onNullBinding(name: ComponentName) {
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                process = null
                markProcessDied("onServiceDisconnected")
                latch.countDown()
            }

            override fun onBindingDied(name: ComponentName?) {
                process = null
                markProcessDied("onBindingDied")
                latch.countDown()
            }
        }
        val component = ComponentName(context, "ru.ozero.singboxprocess.SingboxProbeEngineService")
        val intent = Intent().apply { this.component = component }
        val bound = runCatching {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrElse {
            logProbeFailure("bindService", it)
            return null
        }
        if (!bound) {
            logProbeStateFailure("bindService", "bind_rejected")
            unbindProbeService(connection, "bindRejected")
            return null
        }
        if (!latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            logProbeStateFailure("bindService", "bind_timeout")
            unbindProbeService(connection, "bindTimeout")
            return null
        }
        val connectedProcess = process ?: run {
            logProbeStateFailure("bindService", "process_null")
            unbindProbeService(connection, "processNull")
            return null
        }
        val connectedBinder = binder ?: run {
            logProbeStateFailure("bindService", "binder_null")
            unbindProbeService(connection, "binderNull")
            return null
        }
        val recipient = IBinder.DeathRecipient { markProcessDied("deathRecipient") }
        if (runCatching { connectedBinder.linkToDeath(recipient, 0) }.onFailure {
                logProbeFailure("linkToDeath", it)
            }.isFailure
        ) {
            markProcessDied("linkToDeath")
        }
        return Binding(
            connectedProcess,
            connection,
            connectedBinder,
            recipient,
            processDied,
            processDeath,
            probeCancellation,
        )
    }

    private fun unbindProbeService(connection: ServiceConnection, operation: String) {
        runCatching { context.unbindService(connection) }.onFailure {
            logProbeFailure("unbindService.$operation", it)
        }
    }

    private suspend fun waitWhileProcessAlive(binding: Binding, delayMs: Long): Boolean {
        if (binding.processDied.get()) return false
        if (delayMs <= 0L) return !binding.processDied.get()
        val died = withTimeoutOrNull(delayMs) {
            binding.processDeath.await()
            true
        } ?: false
        return !died
    }

    private fun allocateProbePorts(count: Int): List<Int> {
        val sockets = List(count) { ServerSocket(0, 1, InetAddress.getLoopbackAddress()) }
        return try {
            sockets.map { it.localPort }
        } finally {
            sockets.forEach { it.close() }
        }
    }

    private fun remainingTimeoutMs(deadlineNanos: Long): Long? {
        val remainingNanos = deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0) return null
        return TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
    }

    private data class Binding(
        val process: ISingboxEngineProcess,
        val connection: ServiceConnection,
        val binder: IBinder,
        val deathRecipient: IBinder.DeathRecipient,
        val processDied: AtomicBoolean,
        val processDeath: CompletableDeferred<Unit>,
        val probeCancellation: RoutedProbeCancellation,
    )

    private enum class ProbeRuntimeStart {
        STARTED,
        BUSY,
        PROCESS_DIED,
        FAILED,
    }

    private companion object {
        const val PROBE_START_DELAY_MS = 150L
        const val REMOTE_STOP_TIMEOUT_MS = 3_000L
        const val BIND_TIMEOUT_MS = 5_000L
        const val SINGLE_PROFILE_ID = 0L
        const val MAX_PROBE_CONFIG_BYTES = 256 * 1024
        const val MAX_RUNTIME_START_SPLITS = 12
    }
}

internal fun ru.ozero.enginesingbox.RoutedProbeResult.Reason.profileProbeStatus(): String = when (this) {
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.TLS_CERTIFICATE,
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.TLS_HANDSHAKE,
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.TLS,
    -> SingboxProbeService.PROBE_ERROR_TLS
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.TIMEOUT -> SingboxProbeService.PROBE_ERROR_TIMEOUT
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.REMOTE_CLOSED,
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.SOCKS_REPLY,
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.DNS,
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.UNEXPECTED_RESPONSE,
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.CONNECT,
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.IO,
    ru.ozero.enginesingbox.RoutedProbeResult.Reason.SOCKS_NOT_READY,
    -> SingboxProbeService.PROBE_ERROR_FAILED
}

internal fun RoutedProbeResult.Reason.profileProbeFailure(timedOut: Boolean = false): SingboxProbeOutcome.Failure {
    val status = if (timedOut) SingboxProbeService.PROBE_ERROR_TIMEOUT else profileProbeStatus()
    return SingboxProbeOutcome.Failure(status, confirmedNetworkFailure)
}

internal class ProfileProbeProtector : ISingboxProtector.Stub() {
    private val modeLogged = AtomicBoolean(false)
    private val failureLogged = AtomicBoolean(false)
    val failed: Boolean get() = failureLogged.get()

    override fun protect(socket: ParcelFileDescriptor): Boolean = socket.use {
        val result = when (VpnSocketProtectorHolder.protectIfBound(it.fd)) {
            null -> {
                logModeOnce("no Ozero VPN, protection not required")
                true
            }
            true -> {
                logModeOnce("active VPN protector")
                true
            }
            false -> {
                logModeOnce("active VPN protector")
                if (failureLogged.compareAndSet(false, true)) {
                    PersistentLoggers.warn("SingboxProbeService", "active VPN protect failed")
                }
                false
            }
        }
        result
    }

    private fun logModeOnce(mode: String) {
        if (modeLogged.compareAndSet(false, true)) {
            PersistentLoggers.info("SingboxProbeService", "profile probe protector: $mode")
        }
    }
}
private data class RejectedProfile(val protocol: String, val schema: String, val reason: String)

private fun logProbeFailure(operation: String, failure: Throwable, profileId: Long? = null) {
    PersistentLoggers.warn(
        "SingboxProbeService",
        "operation=$operation stableCategory=probe exceptionClass=${failure::class.java.simpleName} " +
            "sanitizedMessage=${LogSanitizer.sanitize(failure.message.orEmpty())} " +
            "generation=probe processId=unknown profileId=${profileId ?: "unknown"}",
    )
}

private fun logProbeStateFailure(operation: String, stableCategory: String) {
    PersistentLoggers.warn(
        "SingboxProbeService",
        "operation=$operation stableCategory=$stableCategory exceptionClass=none " +
            "sanitizedMessage=$stableCategory generation=probe processId=unknown profileId=unknown",
    )
}

private fun logRejectedProfiles(rejectedProfiles: List<RejectedProfile>) {
    if (rejectedProfiles.isEmpty()) return
    val protocols = rejectedProfiles.groupingBy { it.protocol }.eachCount().toStableDiagnosticString()
    val schemas = rejectedProfiles.groupingBy { it.schema }.eachCount().toStableDiagnosticString()
    val reasons = rejectedProfiles.groupingBy { it.reason }.eachCount().toStableDiagnosticString()
    PersistentLoggers.warn(
        "SingboxProbeService",
        "singbox profiles rejected count=${rejectedProfiles.size} " +
            "byProtocol=$protocols bySchema=$schemas byReason=$reasons",
    )
}

private fun Map<String, Int>.toStableDiagnosticString(): String =
    entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { "${it.key}=${it.value}" }
