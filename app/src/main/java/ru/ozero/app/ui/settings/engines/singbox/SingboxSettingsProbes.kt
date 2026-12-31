package ru.ozero.app.ui.settings.engines.singbox

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginesingbox.prioritizeSingboxAutoProfiles
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile

private class GroupProbeCompletionTracker(
    profiles: List<ProxyProfile>,
    private val uiState: MutableStateFlow<SingboxSettingsUiState>,
    private val isCurrentGeneration: () -> Boolean,
    private val progressLock: Any,
) {
    private val profileGroupIds = profiles.associate { it.id to it.groupId }
    private val pendingByGroup = profiles
        .groupingBy { it.groupId }
        .eachCount()
        .mapValues { AtomicInteger(it.value) }
    private val completedProfiles = ConcurrentHashMap.newKeySet<Long>()

    val groupIds: Set<Long> = pendingByGroup.keys

    fun complete(profileId: Long) = synchronized(progressLock) {
        if (!isCurrentGeneration() || !completedProfiles.add(profileId)) return@synchronized
        val groupId = profileGroupIds[profileId] ?: return@synchronized
        val groupCompleted = pendingByGroup[groupId]?.decrementAndGet() == 0
        uiState.update { state ->
            state.copy(
                isPinging = if (groupCompleted) state.isPinging - groupId else state.isPinging,
                pendingProfileIds = state.pendingProfileIds - profileId,
            )
        }
    }
}

internal class SingboxSettingsProbes(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<SingboxSettingsUiState>,
    private val groupDao: SubscriptionGroupDao,
    private val profileDao: ProxyProfileDao,
    private val probeService: SingboxProbeService,
) {
    private val testingProfileCounts = ConcurrentHashMap<Long, AtomicInteger>()
    private val probeGeneration = AtomicLong()

    // IO callbacks and Main-thread cancellation must share one state-publication boundary.
    private val progressLock = Any()
    private val probeMutex = Mutex()
    private var pingJob: Job? = null
    private var probeRequestSequence = 0L
    private var acceptedProbeRequest = 0L

    fun cancel() {
        acceptedProbeRequest = ++probeRequestSequence
        val previous = pingJob
        resetProgress(autoSelecting = false)
        previous?.cancel()
    }

    private fun launchProbe(request: Long = ++probeRequestSequence, block: suspend () -> Unit) {
        if (request <= acceptedProbeRequest) return
        acceptedProbeRequest = request
        synchronized(progressLock) { probeGeneration.incrementAndGet() }
        pingJob?.cancel()
        pingJob = scope.launch {
            probeMutex.withLock { block() }
        }
    }

    fun onPing(groupId: Long? = null) {
        val request = ++probeRequestSequence
        if (groupId == null) {
            launchGroupProbe(groupId, request)
            return
        }
        // Only an available group may supersede useful work; a late lookup must not replace a newer request.
        scope.launch {
            val count = try {
                profileDao.countByGroupId(groupId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                PersistentLoggers.warn("SingboxSettingsProbes", "Group lookup failed: ${error.javaClass.simpleName}")
                return@launch
            }
            if (count == 0) return@launch
            ensureActive()
            launchGroupProbe(groupId, request)
        }
    }

    private fun launchGroupProbe(groupId: Long?, request: Long) {
        launchProbe(request) {
            val generation = resetProgress(autoSelecting = false)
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
                    uiState = uiState,
                    isCurrentGeneration = { generation == probeGeneration.get() },
                    progressLock = progressLock,
                )
                updateCurrentProgress(generation) { state ->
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
                updateCurrentProgress(generation) {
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
            val generation = resetProgress(autoSelecting = true)
            var probeProfiles = emptyList<ProxyProfile>()
            try {
                probeProfiles = prioritizeSingboxAutoProfiles(
                    groupDao.getAll().flatMap { profileDao.getAutoCandidatesByGroupId(it.id, MAX_PROFILE_SCAN) },
                    MAX_PROFILE_SCAN,
                )
                if (probeProfiles.isNotEmpty()) {
                    val completionTracker = GroupProbeCompletionTracker(
                        profiles = probeProfiles,
                        uiState = uiState,
                        isCurrentGeneration = { generation == probeGeneration.get() },
                        progressLock = progressLock,
                    )
                    updateCurrentProgress(generation) { state ->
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
                    val groupIds = uiState.value.groupProfiles.keys
                    val refreshed = groupIds.associateWith { gid ->
                        profileDao.getByGroupIdLimited(gid, MAX_VISIBLE_PROFILES)
                    }
                    updateCurrentProgress(generation) { it.copy(groupProfiles = it.groupProfiles + refreshed) }
                }
            } finally {
                if (generation == probeGeneration.get()) {
                    val profileIds = probeProfiles.map { it.id }.toSet()
                    val groupIds = probeProfiles.map { it.groupId }.toSet()
                    updateCurrentProgress(generation) { state ->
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

    private fun resetProgress(autoSelecting: Boolean): Long = synchronized(progressLock) {
        val generation = probeGeneration.incrementAndGet()
        testingProfileCounts.clear()
        uiState.update {
            it.copy(
                isPinging = emptySet(),
                testingProfileIds = emptySet(),
                pendingProfileIds = emptySet(),
                isAutoSelecting = autoSelecting,
            )
        }
        generation
    }

    private fun updateCurrentProgress(
        generation: Long,
        update: (SingboxSettingsUiState) -> SingboxSettingsUiState,
    ) {
        synchronized(progressLock) {
            if (generation == probeGeneration.get()) uiState.update(update)
        }
    }

    private fun onProfileTestingChanged(
        generation: Long,
        profileId: Long,
        isTesting: Boolean,
    ) = synchronized(progressLock) {
        if (generation != probeGeneration.get()) return@synchronized
        if (isTesting) {
            val count = testingProfileCounts.compute(profileId) { _, current ->
                (current ?: AtomicInteger(0)).apply { incrementAndGet() }
            }?.get() ?: 0
            if (count <= 0) return@synchronized
            uiState.update {
                it.copy(
                    testingProfileIds = it.testingProfileIds + profileId,
                    pendingProfileIds = it.pendingProfileIds - profileId,
                )
            }
            return@synchronized
        }
        val remaining = testingProfileCounts.computeIfPresent(profileId) { _, current ->
            if (current.decrementAndGet() <= 0) null else current
        }
        if (remaining != null) return@synchronized
        uiState.update {
            it.copy(
                testingProfileIds = it.testingProfileIds - profileId,
                pendingProfileIds = it.pendingProfileIds - profileId,
            )
        }
    }

    private companion object {
        const val MAX_PROFILE_SCAN = 2_000
        const val MAX_VISIBLE_PROFILES = MAX_PROFILE_SCAN
    }
}
