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

class SingboxEngineSettingsViewModelRefreshTest : SingboxSettingsViewModelTestFixture() {

    @Test
    fun `onCancel clears pinging and refreshing state`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(profile(id = 61L, groupId = 1L, name = "Ping", userOrder = 0)),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onPing(groupId = 1L)
        advanceUntilIdle()
        harness.viewModel.onRefresh(groupId = 1L)
        advanceUntilIdle()
        harness.viewModel.onCancel(ping = true, refresh = true)
        advanceUntilIdle()

        assertTrue(harness.viewModel.state.value.isPinging.isEmpty())
        assertTrue(harness.viewModel.state.value.testingProfileIds.isEmpty())
        assertTrue(harness.viewModel.state.value.isRefreshing.isEmpty())
    }

    @Test
    fun `onDeleteGroup removes group from source and state`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 1L, userOrder = 0)))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onDeleteGroup(group(id = 1L, userOrder = 0))
        advanceUntilIdle()

        assertTrue(harness.groupsFlow.value.isEmpty())
        assertTrue(harness.viewModel.state.value.groups.isEmpty())
    }

    @Test
    fun `onCancel can clear only ping state and keep refresh marker`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 1L, userOrder = 0)))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onRefresh(1L)
        harness.viewModel.onCancel(ping = true, refresh = false)
        advanceUntilIdle()

        assertTrue(harness.viewModel.state.value.isPinging.isEmpty())
        assertTrue(harness.viewModel.state.value.testingProfileIds.isEmpty())
    }

    @Test
    fun `onGroupExpand toggles expanded group without duplicate refresh`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(profile(id = 71L, groupId = 1L, name = "Existing", userOrder = 0)),
        )
        coEvery { harness.rawUpdater.refresh(any()) } returns Result.success(1)
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        assertEquals(1L, harness.viewModel.state.value.expandedGroupId)
        assertEquals(listOf(71L), harness.viewModel.state.value.groupProfiles.getValue(1L).map { it.id })

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        assertNull(harness.viewModel.state.value.expandedGroupId)
        coVerify(exactly = 0) { harness.rawUpdater.refresh(any()) }
    }

    @Test
    fun `onGroupExpand switches live group observer and keeps cached profiles`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0), group(id = 2L, userOrder = 1)),
            initialProfiles = listOf(
                profile(id = 71L, groupId = 1L, name = "First", userOrder = 0),
                profile(id = 72L, groupId = 2L, name = "Second", userOrder = 0),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()
        harness.viewModel.onGroupExpand(2L)
        advanceUntilIdle()

        assertEquals(2L, harness.viewModel.state.value.expandedGroupId)
        assertEquals(listOf(71L), harness.viewModel.state.value.groupProfiles.getValue(1L).map { it.id })
        assertEquals(listOf(72L), harness.viewModel.state.value.groupProfiles.getValue(2L).map { it.id })
    }

    @Test
    fun `onGroupExpand stops observing collapsed group`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(profile(id = 71L, groupId = 1L, name = "Existing", userOrder = 0)),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()
        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        harness.profilesFlow.value = harness.profilesFlow.value.map { profile ->
            if (profile.id == 71L) profile.copy(name = "Changed") else profile
        }
        advanceUntilIdle()

        assertNull(harness.viewModel.state.value.expandedGroupId)
        assertEquals("Existing", harness.viewModel.state.value.groupProfiles.getValue(1L).single().name)
    }

    @Test
    fun `state and expanded group cap visible profile lists`() = runTest {
        val profiles = (1L..600L).map { id ->
            profile(id = id, groupId = 1L, name = "P$id", userOrder = id.toInt())
        }
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = profiles,
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        assertEquals(600, harness.viewModel.state.value.allProfiles.size)
        assertEquals(600, harness.viewModel.state.value.groupProfiles.getValue(1L).size)
    }

    @Test
    fun `onGroupExpand refreshes empty group and records updater error`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 1L, userOrder = 0)))
        coEvery { harness.rawUpdater.refresh(any()) } returns Result.failure(IllegalStateException("network down"))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        assertEquals(1L, harness.viewModel.state.value.expandedGroupId)
        assertEquals("network down", harness.viewModel.state.value.groupRefreshErrors[1L])
        assertTrue(harness.viewModel.state.value.isRefreshing.isEmpty())
        coVerify(exactly = 1) { harness.rawUpdater.refresh(match { it.id == 1L }) }
    }

    @Test
    fun `empty group refresh continues after collapse`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 1L, userOrder = 0)))
        val refreshStarted = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        var refreshCancelled = false
        coEvery { harness.rawUpdater.refresh(any()) } coAnswers {
            refreshStarted.complete(Unit)
            try {
                releaseRefresh.await()
                Result.success(1)
            } catch (error: CancellationException) {
                refreshCancelled = true
                throw error
            }
        }
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        runCurrent()
        refreshStarted.await()
        harness.viewModel.onGroupExpand(1L)
        runCurrent()

        assertNull(harness.viewModel.state.value.expandedGroupId)
        assertFalse(refreshCancelled)
        releaseRefresh.complete(Unit)
        advanceUntilIdle()

        assertFalse(refreshCancelled)
        coVerify(exactly = 1) { harness.rawUpdater.refresh(match { it.id == 1L }) }
    }

    @Test
    fun `onRefresh updates subscriptions without implicit profile probing`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(profile(id = 101L, groupId = 1L, name = "Probe", userOrder = 0)),
        )
        coEvery { harness.rawUpdater.refresh(any()) } returns Result.success(1)
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onRefresh(1L)
        advanceUntilIdle()

        coVerify(exactly = 1) { harness.rawUpdater.refresh(match { it.id == 1L }) }
        assertTrue(harness.probeCalls.isEmpty())
    }

    @Test
    fun `onRefresh stores thrown updater error and still refreshes visible group profiles`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(profile(id = 91L, groupId = 1L, name = "Visible", userOrder = 0)),
        )
        coEvery { harness.rawUpdater.refresh(any()) } throws IllegalArgumentException("bad payload")
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()
        harness.viewModel.onRefresh(1L)
        advanceUntilIdle()

        assertEquals("bad payload", harness.viewModel.state.value.groupRefreshErrors[1L])
        assertEquals(listOf(91L), harness.viewModel.state.value.groupProfiles.getValue(1L).map { it.id })
        assertTrue(harness.viewModel.state.value.isRefreshing.isEmpty())
    }

    @Test
    fun `successful refresh clears the previous error without changing another group error`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 1L, userOrder = 0), group(id = 2L, userOrder = 1)))
        coEvery { harness.rawUpdater.refresh(any()) } returns Result.failure(IllegalStateException("offline"))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onRefresh()
        advanceUntilIdle()
        assertEquals(mapOf(1L to "offline", 2L to "offline"), harness.viewModel.state.value.groupRefreshErrors)

        coEvery { harness.rawUpdater.refresh(match { it.id == 1L }) } returns Result.success(1)
        harness.viewModel.onRefresh(1L)
        advanceUntilIdle()
        assertEquals(mapOf(2L to "offline"), harness.viewModel.state.value.groupRefreshErrors)
        assertTrue(harness.viewModel.state.value.isRefreshing.isEmpty())
    }

    @Test
    fun `refresh prefers stored error code and falls back when failure has no message`() = runTest {
        val harness = Harness(
            initialGroups = listOf(
                group(id = 1L, userOrder = 0).copy(lastRefreshErrorCode = "stored error"),
                group(id = 2L, userOrder = 1),
            ),
        )
        coEvery { harness.rawUpdater.refresh(any()) } returns Result.failure(IllegalStateException())
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onRefresh()
        advanceUntilIdle()

        assertEquals(
            mapOf(1L to "stored error", 2L to "refresh failed"),
            harness.viewModel.state.value.groupRefreshErrors,
        )
        assertTrue(harness.viewModel.state.value.isRefreshing.isEmpty())
    }

    @Test
    fun `onAutoSelectBest probes all groups and refreshes expanded profiles`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0), group(id = 2L, userOrder = 1)),
            initialProfiles = listOf(
                profile(id = 101L, groupId = 1L, name = "One", userOrder = 0),
                profile(id = 201L, groupId = 2L, name = "Two", userOrder = 0),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        harness.viewModel.onAutoSelectBest()
        runCurrent()
        advanceUntilIdle()

        assertEquals(listOf("One.example.com", "Two.example.com"), harness.probeCalls.sorted())
        assertEquals(listOf(101L), harness.viewModel.state.value.groupProfiles.getValue(1L).map { it.id })
        assertFalse(harness.viewModel.state.value.isAutoSelecting)
    }

    @Test
    fun `expanding or refreshing missing group is no-op`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(99L)
        harness.viewModel.onRefresh(99L)
        advanceUntilIdle()

        assertEquals(99L, harness.viewModel.state.value.expandedGroupId)
        assertTrue(harness.viewModel.state.value.groupProfiles.getValue(99L).isEmpty())
        assertTrue(harness.viewModel.state.value.groupRefreshErrors.isEmpty())
        coVerify(exactly = 0) { harness.rawUpdater.refresh(any()) }
    }

    @Test
    fun `onPing probes current expanded snapshot and refreshes group profiles`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(profile(id = 121L, groupId = 1L, name = "Before", userOrder = 0)),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        harness.profilesFlow.value = listOf(profile(id = 121L, groupId = 1L, name = "After", userOrder = 0))
        advanceUntilIdle()
        harness.viewModel.onPing(1L)
        advanceUntilIdle()

        assertEquals(listOf("After.example.com"), harness.probeCalls.toList())
        assertEquals("After", harness.viewModel.state.value.groupProfiles.getValue(1L).single().name)
        assertTrue(harness.viewModel.state.value.testingProfileIds.isEmpty())
    }
}
