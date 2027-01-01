package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxProbeGenerationTest {
    private val dispatcher = StandardTestDispatcher()
    private val group = SubscriptionGroup(id = 3, name = "test", subscriptionUrl = "https://example.test")
    private val groups = mockk<SubscriptionGroupDao>(relaxUnitFun = true)
    private val profiles = mockk<ProxyProfileDao>()
    private val chain = mockk<ProxyChainDao>(relaxUnitFun = true)
    private val probe = mockk<SingboxProbeService>()
    private val row = ProxyProfile(21, group.id, "first", byteArrayOf(3), 0)
    private val updater = mockk<RawUpdater>()
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow<Preferences>(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }
    private lateinit var vm: SingboxEngineSettingsViewModel

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        every { groups.getAllFlow() } returns flowOf(listOf(group))
        every { profiles.getAllLimitedFlow(any()) } returns flowOf(emptyList())
        every { chain.getEditorStepsFlow() } returns flowOf(emptyList())
        coEvery { groups.getById(group.id) } returns group
        coEvery { profiles.getByGroupIdLimited(group.id, any()) } returns emptyList()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { profiles.getByGroupId(group.id) } returns listOf(row)
        coEvery { profiles.countByGroupId(group.id) } returns 1
        coEvery { profiles.getAutoCandidatesByGroupId(group.id, any()) } returns listOf(row)
        val seeder = GroupSeeder(groups)
        vm = SingboxEngineSettingsViewModel(mockk(), store, groups, profiles, chain, updater, seeder, probe)
        vm.viewModelScope.launch { vm.state.collect() }
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun replacingManualProbeWithAutoThenCancellingRejectsCallbacksFromBothRuns() = runTest(dispatcher) {
        val starts = mutableListOf<(Long, Boolean) -> Unit>()
        val finishes = mutableListOf<(Long) -> Unit>()
        val cancelled = mutableListOf<Boolean>()
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), any()) } coAnswers {
            starts.add(arg(1))
            finishes.add(arg(2))
            val auto = arg<Boolean>(3)
            try {
                awaitCancellation()
            } finally {
                cancelled.add(auto)
            }
        }
        vm.onPing(group.id)
        advanceUntilIdle()
        assertEquals(setOf(row.id), vm.state.value.pendingProfileIds)
        vm.onAutoSelectBest()
        advanceUntilIdle()
        assertEquals(listOf(false), cancelled)
        starts.first()(row.id, true)
        finishes.first()(row.id)
        advanceUntilIdle()
        assertTrue(vm.state.value.isAutoSelecting)
        assertTrue(vm.state.value.testingProfileIds.isEmpty())
        assertEquals(setOf(row.id), vm.state.value.pendingProfileIds)
        starts.last()(row.id, true)
        advanceUntilIdle()
        assertEquals(setOf(row.id), vm.state.value.testingProfileIds)
        vm.onCancel(ping = true)
        advanceUntilIdle()
        assertEquals(listOf(false, true), cancelled)
        vm.onPing(group.id)
        advanceUntilIdle()
        starts[1](row.id, true)
        finishes[1](row.id)
        advanceUntilIdle()
        assertEquals(setOf(row.id), vm.state.value.pendingProfileIds)
        assertTrue(vm.state.value.testingProfileIds.isEmpty())
        assertEquals(setOf(group.id), vm.state.value.isPinging)
        vm.onCancel(ping = true)
        advanceUntilIdle()
        assertEquals(listOf(false, true, false), cancelled)
        assertTrue(vm.state.value.isPinging.isEmpty())
        assertTrue(vm.state.value.pendingProfileIds.isEmpty())
    }

    @Test
    fun overlappingMeasurementsKeepTheProfileBusyUntilTheLastOneFinishes() = runTest(dispatcher) {
        lateinit var progress: (Long, Boolean) -> Unit
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), false) } coAnswers {
            progress = arg(1)
            awaitCancellation()
        }

        vm.onPing(group.id)
        advanceUntilIdle()
        progress(row.id, true)
        progress(row.id, true)
        progress(row.id, false)
        advanceUntilIdle()
        assertEquals(setOf(row.id), vm.state.value.testingProfileIds)
        assertTrue(vm.state.value.pendingProfileIds.isEmpty())

        progress(row.id, false)
        advanceUntilIdle()
        assertTrue(vm.state.value.testingProfileIds.isEmpty())
        assertEquals(setOf(group.id), vm.state.value.isPinging)
        vm.onCancel(ping = true)
    }

    @Test
    fun duplicateAndUnknownCompletionsCannotFinishAnotherPendingProfile() = runTest(dispatcher) {
        val second = row.copy(id = 22, name = "second")
        coEvery { profiles.getByGroupId(group.id) } returns listOf(row, second)
        coEvery { profiles.countByGroupId(group.id) } returns 2
        lateinit var complete: (Long) -> Unit
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), false) } coAnswers {
            complete = arg(2)
            awaitCancellation()
        }

        vm.onPing(group.id)
        advanceUntilIdle()
        assertEquals(setOf(row.id, second.id), vm.state.value.pendingProfileIds)
        complete(999L)
        complete(row.id)
        complete(row.id)
        advanceUntilIdle()
        assertEquals(setOf(second.id), vm.state.value.pendingProfileIds)
        assertEquals(setOf(group.id), vm.state.value.isPinging)

        complete(second.id)
        advanceUntilIdle()
        assertTrue(vm.state.value.pendingProfileIds.isEmpty())
        assertTrue(vm.state.value.isPinging.isEmpty())
        vm.onCancel(ping = true)
    }

    @Test
    fun completingOneGroupThenReplacingProbeIgnoresOldGroupCallbacks() = runTest(dispatcher) {
        val otherGroup = group.copy(id = 6, name = "other")
        val otherRow = row.copy(id = 22, groupId = otherGroup.id)
        coEvery { groups.getAll() } returns listOf(group, otherGroup)
        coEvery { profiles.getByGroupId(otherGroup.id) } returns listOf(otherRow)
        coEvery { profiles.countByGroupId(otherGroup.id) } returns 1
        coEvery { profiles.getByGroupIdLimited(otherGroup.id, any()) } returns listOf(otherRow)
        val progress = mutableListOf<(Long, Boolean) -> Unit>()
        val complete = mutableListOf<(Long) -> Unit>()
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), false) } coAnswers {
            progress += arg<(Long, Boolean) -> Unit>(1)
            complete += arg<(Long) -> Unit>(2)
            awaitCancellation()
        }

        vm.onPing()
        advanceUntilIdle()
        assertEquals(setOf(group.id, otherGroup.id), vm.state.value.isPinging)
        assertEquals(setOf(row.id, otherRow.id), vm.state.value.pendingProfileIds)
        complete[0](row.id)
        advanceUntilIdle()
        assertEquals(setOf(otherGroup.id), vm.state.value.isPinging)
        assertEquals(setOf(otherRow.id), vm.state.value.pendingProfileIds)

        vm.onPing(otherGroup.id)
        advanceUntilIdle()
        progress[0](otherRow.id, true)
        complete[0](otherRow.id)
        advanceUntilIdle()
        assertEquals(setOf(otherGroup.id), vm.state.value.isPinging)
        assertEquals(setOf(otherRow.id), vm.state.value.pendingProfileIds)
        assertTrue(vm.state.value.testingProfileIds.isEmpty())
        progress[1](otherRow.id, true)
        complete[1](otherRow.id)
        progress[1](otherRow.id, false)
        advanceUntilIdle()
        assertTrue(vm.state.value.isPinging.isEmpty())
        assertTrue(vm.state.value.pendingProfileIds.isEmpty())
        assertTrue(vm.state.value.testingProfileIds.isEmpty())
        vm.onCancel(ping = true)
    }

    @Test
    fun pendingProfileMovedToAnotherGroupKeepsItsProbeOrderingUntilCancellation() = runTest(dispatcher) {
        val destination = group.copy(id = 6, name = "destination")
        val pending = row.copy(groupId = destination.id, name = "Alpha", latencyMs = 1)
        val measured = pending.copy(id = 22, name = "Zulu", latencyMs = 50)
        every { profiles.getByGroupIdLimitedFlow(destination.id, any()) } returns flowOf(listOf(pending, measured))
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), false) } coAnswers { awaitCancellation() }

        vm.onPing(group.id)
        advanceUntilIdle()
        vm.onGroupExpand(destination.id)
        advanceUntilIdle()

        assertEquals(setOf(group.id), vm.state.value.isPinging)
        assertEquals(setOf(row.id), vm.state.value.pendingProfileIds)
        assertEquals(listOf(measured, pending), vm.state.value.groupProfiles[destination.id])
        vm.onCancel(ping = true)
        advanceUntilIdle()
        assertEquals(listOf(pending, measured), vm.state.value.groupProfiles[destination.id])
    }

    @Test
    fun liveResultsSortMeasuredRowsBeforeTestingThenUntestedAndFailedRows() = runTest(dispatcher) {
        val displayed = listOf(
            row,
            row.copy(id = 22, latencyMs = 62),
            row.copy(id = 23, latencyMs = SingboxProbeService.LATENCY_FAILED),
            row.copy(id = 24, latencyMs = SingboxProbeService.LATENCY_UNTESTED),
            row.copy(id = 25, latencyMs = 12),
            row.copy(id = 26, latencyMs = SingboxProbeService.LATENCY_UNTESTED),
        )
        every { profiles.getByGroupIdLimitedFlow(group.id, any()) } returns flowOf(displayed)
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), false) } coAnswers {
            arg<(Long, Boolean) -> Unit>(1)(row.id, true)
            awaitCancellation()
        }
        vm.onGroupExpand(group.id)
        vm.onPing(group.id)
        advanceUntilIdle()
        assertEquals(
            listOf(25L, 22L, 21L, 24L, 26L, 23L),
            vm.state.value.groupProfiles.getValue(group.id).map {
                it.id
            }
        )
        vm.onCancel(ping = true)
        advanceUntilIdle()
        assertTrue(vm.state.value.testingProfileIds.isEmpty())
    }

    @Test
    fun removingUnknownChainStepAndDeletingUnselectedGroupPreserveSelection() = runTest(dispatcher) {
        coEvery { chain.getAll() } returns emptyList()
        coEvery { profiles.getIdsByGroupId(group.id) } returns listOf(row.id)
        vm.onChainProfileMove(55, -1)
        advanceUntilIdle()
        coVerify(exactly = 0) { chain.replace(any()) }
        vm.onDeleteGroup(group)
        advanceUntilIdle()
        assertNull(store.data.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        coVerify(exactly = 1) { groups.delete(group) }
    }

    @Test
    fun rapidReplacementsWaitForCancelledProbeToFinishWriting() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), any()) } coAnswers {
            if (arg<Boolean>(3)) {
                writes.add("success")
            } else {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        release.await()
                        writes.add("cancelled")
                    }
                }
            }
            Unit
        }
        vm.onPing(group.id)
        advanceUntilIdle()
        vm.onPing(group.id)
        advanceUntilIdle()
        vm.onAutoSelectBest()
        advanceUntilIdle()
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("cancelled", "success"), writes)
        assertTrue(vm.state.value.isPinging.isEmpty())
    }

    @Test
    fun failedRefreshWithoutMessageReportsErrorAndSuccessfulRetryClearsIt() = runTest(dispatcher) {
        coEvery { updater.refresh(group, false) } returns Result.failure(java.io.IOException())
        vm.onRefresh(group.id)
        advanceUntilIdle()
        assertEquals(SubscriptionRefreshErrorCode.UNKNOWN, vm.state.value.groupRefreshErrors[group.id])
        coEvery { updater.refresh(group, false) } returns Result.success(1)
        vm.onRefresh(group.id)
        advanceUntilIdle()
        assertTrue(vm.state.value.groupRefreshErrors.isEmpty())
    }
}
