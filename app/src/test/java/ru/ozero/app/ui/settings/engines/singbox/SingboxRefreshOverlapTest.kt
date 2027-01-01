package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxRefreshOverlapTest : SingboxRefreshTestFixture() {
    @Test
    fun deletedGroupCannotStartRefreshFromLateGroupLookup() = runTest(dispatcher) {
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        val remaining = kotlinx.coroutines.flow.MutableStateFlow(listOf(first, second))
        var deleted = false
        var firstLookup = true
        every { groups.getAllFlow() } returns remaining
        coEvery { groups.getById(first.id) } coAnswers {
            if (firstLookup) {
                firstLookup = false
                lookupStarted.complete(Unit)
                releaseLookup.await()
                first
            } else {
                if (deleted) null else first
            }
        }
        coEvery { seeder.deleteGroup(first, any()) } coAnswers {
            deleted = true
            remaining.value = listOf(second)
        }
        coEvery { updater.refresh(any(), any()) } returns Result.failure(IOException(certificate))

        model.onRefresh(first.id)
        advanceUntilIdle()
        assertTrue(lookupStarted.isCompleted)
        model.onDeleteGroup(first)
        advanceUntilIdle()
        assertTrue(deleted)
        assertEquals(listOf(second.id), state.groups.map { it.id })
        releaseLookup.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { seeder.deleteGroup(first, any()) }
        coVerify(exactly = 0) { updater.refresh(any(), any()) }
        assertNull(state.pendingInsecureRefreshGroupId)
        assertTrue(state.isRefreshing.isEmpty())
    }

    @Test
    fun switchingGroupsDuringDeliveryIgnoresThePreviousObserversLateSnapshot() = runTest(dispatcher) {
        val old = ProxyProfile(1L, first.id, "Old", byteArrayOf(1), 0)
        val current = ProxyProfile(2L, second.id, "Current", byteArrayOf(2), 0)
        every { profiles.getByGroupIdLimitedFlow(first.id, any()) } returns
            flowOf(listOf(old)).onEach { model.onGroupExpand(second.id) }
        every { profiles.getByGroupIdLimitedFlow(second.id, any()) } returns flowOf(listOf(current))

        model.onGroupExpand(first.id)
        advanceUntilIdle()

        assertEquals(second.id, state.expandedGroupId)
        assertEquals(mapOf(second.id to listOf(current)), state.groupProfiles)
        coVerify(exactly = 0) { updater.refresh(any(), any()) }
    }

    @Test
    fun replacingManualRefreshClearsTheCancelledGroupEvenIfItsRoomQueryCannotRun() = runTest(dispatcher) {
        coEvery { profiles.getByGroupIdLimited(first.id, any()) } coAnswers {
            currentCoroutineContext().ensureActive()
            emptyList()
        }
        var oldCancelled = false
        coEvery { updater.refresh(first, false) } coAnswers {
            try {
                awaitCancellation()
            } finally {
                oldCancelled = true
            }
        }
        coEvery { updater.refresh(second, false) } returns Result.failure(IOException("offline"))

        model.onRefresh(first.id)
        advanceUntilIdle()
        assertEquals(setOf(first.id), state.isRefreshing)
        model.onRefresh(second.id)
        advanceUntilIdle()

        assertTrue(oldCancelled)
        assertTrue(state.isRefreshing.isEmpty())
        assertEquals(mapOf(second.id to SubscriptionRefreshErrorCode.UNKNOWN), state.groupRefreshErrors)
    }

    @Test
    fun lateAutomaticPublicationCannotReplaceNewerCompletedManualResult() = runTest(dispatcher) {
        val old = ProxyProfile(10L, first.id, "Old", byteArrayOf(1), 0)
        val latest = ProxyProfile(11L, first.id, "Latest", byteArrayOf(2), 0)
        val oldSnapshotReady = CompletableDeferred<Unit>()
        val releaseOldSnapshot = CompletableDeferred<Unit>()
        var reads = 0
        var refreshes = 0
        coEvery { updater.refresh(first, false) } coAnswers {
            if (++refreshes == 1) Result.failure(IOException("timeout")) else Result.success(1)
        }
        coEvery { profiles.getByGroupIdLimited(first.id, any()) } coAnswers {
            if (++reads == 1) {
                oldSnapshotReady.complete(Unit)
                releaseOldSnapshot.await()
                listOf(old)
            } else {
                listOf(latest)
            }
        }

        try {
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            assertTrue(oldSnapshotReady.isCompleted)
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, refreshes)
            assertEquals(listOf(latest), state.groupProfiles[first.id])
            assertTrue(state.groupRefreshErrors.isEmpty())
            assertEquals(setOf(first.id), state.isRefreshing)
        } finally {
            releaseOldSnapshot.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(listOf(latest), state.groupProfiles[first.id])
        assertTrue(state.groupRefreshErrors.isEmpty())
        assertTrue(state.isRefreshing.isEmpty())
    }

    @Test
    fun earlierWaiterCanRequestTlsConsentForItsLaterRefreshResult() = runTest(dispatcher) {
        val earlierStarted = CompletableDeferred<Unit>()
        val releaseEarlier = CompletableDeferred<Unit>()
        var secureCalls = 0
        coEvery { updater.refresh(first, false) } coAnswers {
            if (++secureCalls == 1) {
                earlierStarted.complete(Unit)
                releaseEarlier.await()
                Result.failure(IOException(certificate))
            } else {
                Result.success(1)
            }
        }
        coEvery { updater.refresh(first, true) } returns Result.success(1)

        try {
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            assertTrue(earlierStarted.isCompleted)
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, secureCalls)
            assertNull(state.pendingInsecureRefreshGroupId)
        } finally {
            releaseEarlier.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(certificate, state.groupRefreshErrors[first.id])
        assertEquals(first.id, state.pendingInsecureRefreshGroupId)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        coVerify(exactly = 1) { updater.refresh(first, true) }
        assertNull(state.pendingInsecureRefreshGroupId)
        assertFalse(first.id in state.groupRefreshErrors)
    }

    @Test
    fun earlierStartedRefreshMayPublishAfterLaterStartedRefreshHasCompleted() = runTest(dispatcher) {
        val firstResult = ProxyProfile(10L, first.id, "First result", byteArrayOf(1), 0)
        val latestResult = ProxyProfile(11L, first.id, "Latest result", byteArrayOf(2), 0)
        val releaseEarlier = CompletableDeferred<Unit>()
        var stored = listOf(firstResult)
        var refreshes = 0
        coEvery { updater.refresh(first, false) } coAnswers {
            if (++refreshes == 1) {
                releaseEarlier.await()
                stored = listOf(latestResult)
                Result.success(1)
            } else {
                Result.failure(IOException(certificate))
            }
        }
        coEvery { profiles.getByGroupIdLimited(first.id, any()) } answers { stored }

        try {
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, refreshes)
            assertEquals(listOf(firstResult), state.groupProfiles[first.id])
            assertEquals(certificate, state.groupRefreshErrors[first.id])
            assertEquals(first.id, state.pendingInsecureRefreshGroupId)
            assertEquals(setOf(first.id), state.isRefreshing)
        } finally {
            releaseEarlier.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(listOf(latestResult), state.groupProfiles[first.id])
        assertTrue(state.groupRefreshErrors.isEmpty())
        assertTrue(state.isRefreshing.isEmpty())
        assertNull(state.pendingInsecureRefreshGroupId)
        model.onConfirmInsecureRefresh(true)
        advanceUntilIdle()
        coVerify(exactly = 0) { updater.refresh(first, true) }
    }

    @Test
    fun completingAnAutomaticRefreshKeepsTheSimultaneouslyActiveManualSpinner() = runTest(dispatcher) {
        verifySpinnerOwnership(cancelOld = false)
    }

    @Test
    fun aCancelledAutomaticRefreshCannotClearTheNewManualSpinner() = runTest(dispatcher) {
        verifySpinnerOwnership(cancelOld = true)
    }

    private suspend fun TestScope.verifySpinnerOwnership(cancelOld: Boolean) {
        val oldRelease = CompletableDeferred<Unit>()
        val newRelease = CompletableDeferred<Unit>()
        var launches = 0
        var oldExited = false
        coEvery { updater.refresh(first, false) } coAnswers {
            if (++launches == 1) {
                try {
                    withContext(NonCancellable) { oldRelease.await() }
                    if (cancelOld) Result.failure(IOException("old")) else Result.success(1)
                } finally {
                    oldExited = true
                }
            } else {
                newRelease.await()
                Result.failure(IOException("offline"))
            }
        }

        try {
            model.onGroupExpand(first.id)
            advanceUntilIdle()
            assertEquals(setOf(first.id), state.isRefreshing)
            if (cancelOld) model.onCancel(refresh = true)
            model.onRefresh(first.id)
            advanceUntilIdle()
            assertEquals(2, launches)
            assertEquals(setOf(first.id), state.isRefreshing)

            oldRelease.complete(Unit)
            advanceUntilIdle()
            assertTrue(oldExited)
            assertEquals(setOf(first.id), state.isRefreshing)
            assertTrue(state.groupRefreshErrors.isEmpty())
        } finally {
            oldRelease.complete(Unit)
            newRelease.complete(Unit)
        }
        advanceUntilIdle()
        assertTrue(state.isRefreshing.isEmpty())
        assertEquals(mapOf(first.id to SubscriptionRefreshErrorCode.UNKNOWN), state.groupRefreshErrors)
    }

    @Test
    fun restoreWithoutExceptionMessageShowsTypeThenReplaysValidBundledGroups() = runTest(dispatcher) {
        val json = """{"groups":[{"name":"Sample","url":"https://sample.test"}]}"""
        every { context.assets.open("singbox/preset_groups.json") } throws IOException()
        model.onRestoreDefaults()
        advanceUntilIdle()
        assertEquals("IOException", state.restoreError)
        assertFalse(state.isRestoringDefaults)
        every { context.assets.open("singbox/preset_groups.json") } returns json.byteInputStream()
        model.onRestoreDefaults()
        advanceUntilIdle()
        assertNull(state.restoreError)
        assertFalse(state.isRestoringDefaults)
        coVerify(exactly = 1) { seeder.seedPresets(listOf(GroupSeeder.PresetGroup("Sample", "https://sample.test"))) }
    }
}
