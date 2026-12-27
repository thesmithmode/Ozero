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

class SingboxEngineSettingsViewModelProbeTest : SingboxSettingsViewModelTestFixture() {

    @Test
    fun `ping results reorder live while active and queued profiles have no spinner`() = runTest {
        val probe = LiveOrderingBatchProbe()
        val harness = Harness(
            initialPreferences = mutablePreferencesOf(sortOrderKey to SortOrder.BY_NAME.ordinal),
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(
                profile(id = 1L, groupId = 1L, name = "Zulu", userOrder = 0, latencyMs = 100),
                profile(id = 2L, groupId = 1L, name = "Alpha", userOrder = 1, latencyMs = 1),
                profile(id = 3L, groupId = 1L, name = "Beta", userOrder = 2, latencyMs = 1),
                profile(id = 4L, groupId = 1L, name = "Gamma", userOrder = 3, latencyMs = -2),
            ),
            profileProbeOverride = probe,
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        harness.viewModel.onPing(1L)
        runCurrent()
        probe.secondTargetStarted.await()
        runCurrent()

        val inProgress = harness.viewModel.state.value
        assertEquals(SortOrder.BY_NAME, inProgress.sortOrder)
        assertEquals(setOf(2L), inProgress.testingProfileIds)
        assertEquals(setOf(3L, 4L), inProgress.pendingProfileIds)
        assertEquals(setOf(1L), inProgress.isPinging)
        assertEquals(listOf(1L, 2L, 3L, 4L), inProgress.groupProfiles.getValue(1L).map { it.id })

        probe.releaseSecondTarget.complete(Unit)
        advanceUntilIdle()

        assertTrue(harness.viewModel.state.value.testingProfileIds.isEmpty())
        assertTrue(harness.viewModel.state.value.pendingProfileIds.isEmpty())
        assertTrue(harness.viewModel.state.value.isPinging.isEmpty())
    }

    @Test
    fun `onProbeTimeoutSecondsChange clamps and persists milliseconds`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onProbeTimeoutSecondsChange(45)
        advanceUntilIdle()

        assertEquals(10_000, harness.prefsFlow.value[SingboxProbeService.PROBE_TIMEOUT_MS_KEY])
        assertEquals(10, harness.viewModel.state.value.probeTimeoutSeconds)
    }

    @Test
    fun `state clamps migrated probe timeout before rendering slider`() = runTest {
        val harness = Harness()
        harness.prefsFlow.value = mutablePreferencesOf(
            SingboxProbeService.PROBE_TIMEOUT_MS_KEY to 30_000,
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        assertEquals(10, harness.viewModel.state.value.probeTimeoutSeconds)
    }

    @Test
    fun `onPing ignores empty groups and clears previous pinging state`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 1L, userOrder = 0)))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onPing(groupId = 1L)
        advanceUntilIdle()

        assertTrue(harness.probeCalls.isEmpty())
        assertTrue(harness.viewModel.state.value.isPinging.isEmpty())
    }

    @Test
    fun `onAutoSelectBest skips probe when no profiles exist`() = runTest {
        val harness = Harness(initialGroups = listOf(group(id = 1L, userOrder = 0)))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAutoSelectBest()
        advanceUntilIdle()

        assertTrue(harness.probeCalls.isEmpty())
        assertFalse(harness.viewModel.state.value.isAutoSelecting)
    }

    @Test
    fun `onAutoSelectBest probes every available candidate`() = runTest {
        val profiles = (1L..70L).map { id ->
            profile(id = id, groupId = 1L, name = "P$id", userOrder = id.toInt())
        }
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = profiles,
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onAutoSelectBest()
        advanceUntilIdle()

        assertEquals(70, harness.probeCalls.size)
    }

    @Test
    fun `onPing without group probes every non empty group`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0), group(id = 2L, userOrder = 1)),
            initialProfiles = listOf(
                profile(id = 111L, groupId = 1L, name = "One", userOrder = 0),
                profile(id = 222L, groupId = 2L, name = "Two", userOrder = 0),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onPing()
        advanceUntilIdle()

        assertEquals(listOf("One.example.com", "Two.example.com"), harness.probeCalls.sorted())
        assertTrue(harness.viewModel.state.value.isPinging.isEmpty())
        assertTrue(harness.viewModel.state.value.testingProfileIds.isEmpty())
    }

    @Test
    fun `onPing clears a completed group while another group is still running`() = runTest {
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val probe = object : SingboxProfileProbe {
            override suspend fun probeLatencyMs(
                bean: AbstractBean,
                settings: SingboxProfileProbeSettings,
            ): Int {
                if (bean.serverAddress == "Two.example.com") {
                    secondStarted.complete(Unit)
                    releaseSecond.await()
                }
                return 1
            }
        }
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0), group(id = 2L, userOrder = 1)),
            initialProfiles = listOf(
                profile(id = 111L, groupId = 1L, name = "One", userOrder = 0),
                profile(id = 222L, groupId = 2L, name = "Two", userOrder = 0),
            ),
            profileProbeOverride = probe,
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onPing()
        secondStarted.await()
        runCurrent()

        assertEquals(setOf(2L), harness.viewModel.state.value.isPinging)
        releaseSecond.complete(Unit)
        advanceUntilIdle()
        assertTrue(harness.viewModel.state.value.isPinging.isEmpty())
    }
}
