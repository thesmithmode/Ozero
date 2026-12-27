package ru.ozero.app.ui.settings.engines.singbox

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.ozero.enginesingbox.prioritizeSingboxAutoProfiles
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile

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

internal class SingboxSettingsProbes(
    private val scope: CoroutineScope,
    private val _uiState: MutableStateFlow<SingboxSettingsUiState>,
    private val groupDao: SubscriptionGroupDao,
    private val profileDao: ProxyProfileDao,
    private val probeService: SingboxProbeService,
) {
    private val testingProfileCounts = ConcurrentHashMap<Long, AtomicInteger>()
    private val probeGeneration = AtomicLong()
    private val probeMutex = Mutex()
    private var pingJob: Job? = null

    fun cancel() {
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

    private fun launchProbe(block: suspend () -> Unit) {
        pingJob?.cancel()
        pingJob = scope.launch {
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

    private companion object {
        const val MAX_PROFILE_SCAN = 2_000
        const val MAX_VISIBLE_PROFILES = MAX_PROFILE_SCAN
    }
}
