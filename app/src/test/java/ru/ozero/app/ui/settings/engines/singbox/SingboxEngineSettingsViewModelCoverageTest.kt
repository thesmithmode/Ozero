package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.lifecycle.viewModelScope
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.singboxsubscription.GroupSeeder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxEngineSettingsViewModelCoverageTest : SingboxSettingsViewModelTestFixture() {

    @Test
    fun `sort order defaults to BY_LATENCY when preference is absent`() = runTest {
        val harness = Harness()
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        assertEquals(SortOrder.BY_LATENCY, harness.viewModel.state.value.sortOrder)
    }

    @Test
    fun `invalid sort order preference falls back to BY_LATENCY and sorts by latency`() = runTest {
        val harness = Harness(
            initialPreferences = mutablePreferencesOf(sortOrderKey to 99),
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(
                profile(id = 11L, groupId = 1L, name = "Zulu", userOrder = 1, latencyMs = 80),
                profile(id = 12L, groupId = 1L, name = "alpha", userOrder = 0, latencyMs = 10),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        assertEquals(SortOrder.BY_LATENCY, harness.viewModel.state.value.sortOrder)
        assertEquals(listOf(12L, 11L), harness.viewModel.state.value.groupProfiles.getValue(1L).map { it.id })
    }

    @Test
    fun `onSortOrderChanged persists BY_NAME and resorts expanded group`() = runTest {
        val harness = Harness(
            initialGroups = listOf(group(id = 1L, userOrder = 0)),
            initialProfiles = listOf(
                profile(id = 21L, groupId = 1L, name = "Zulu", userOrder = 1, latencyMs = 1),
                profile(id = 22L, groupId = 1L, name = "alpha", userOrder = 0, latencyMs = 100),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onGroupExpand(1L)
        advanceUntilIdle()

        harness.viewModel.onSortOrderChanged(SortOrder.BY_NAME)
        advanceUntilIdle()

        assertEquals(SortOrder.BY_NAME, harness.viewModel.state.value.sortOrder)
        assertEquals(SortOrder.BY_NAME.ordinal, harness.prefsFlow.value[sortOrderKey])
        assertEquals(listOf(22L, 21L), harness.viewModel.state.value.groupProfiles.getValue(1L).map { it.id })
    }

    @Test
    fun `advanced preference write refusal keeps expanded order and allows retry`(@TempDir directory: File) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val actual = PreferenceDataStoreFactory.create(scope = scope) { directory.resolve("advanced.preferences_pb") }
        var rejected: Exception? = null
        val store = object : DataStore<Preferences> by actual {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                actual.updateData { current ->
                    val updated = transform(current)
                    rejected?.let {
                        rejected = null
                        throw it
                    }
                    updated
                }
        }
        val harness = Harness(
            initialGroups = listOf(group(id = 1, userOrder = 0)),
            initialProfiles = listOf(
                profile(id = 21L, groupId = 1L, name = "Zulu", userOrder = 1, latencyMs = 1),
                profile(id = 22L, groupId = 1L, name = "alpha", userOrder = 0, latencyMs = 100),
            ),
            dataStoreOverride = store,
        )
        val vm = harness.viewModel
        mockkObject(PersistentLoggers)
        try {
            every { PersistentLoggers.warn(any(), any(), any()) } returns Unit
            harness.startStateCollection(backgroundScope)
            advanceUntilIdle()
            vm.onGroupExpand(1L)
            advanceUntilIdle()
            fun orderedIds() = vm.state.value.groupProfiles.getValue(1L).map { it.id }
            assertEquals(listOf(21L, 22L), orderedIds())
            suspend fun refuseAndRetry(failure: Exception = IOException(), select: () -> Unit) {
                val before = actual.data.first()
                val displayed = vm.state.value
                rejected = failure
                select()
                advanceUntilIdle()
                assertNull(rejected)
                assertTrue(actual.data.first() == before, "Rejected write must leave persisted preferences unchanged")
                assertTrue(vm.state.value == displayed, "Rejected write must leave displayed settings unchanged")
                select()
                advanceUntilIdle()
            }
            refuseAndRetry { vm.onSortOrderChanged(SortOrder.BY_NAME) }
            assertEquals(SortOrder.BY_NAME.ordinal, actual.data.first()[sortOrderKey])
            assertEquals(SortOrder.BY_NAME, vm.state.value.sortOrder)
            assertEquals(listOf(22L, 21L), orderedIds())

            val preset = DnsPresets.ALL.first { it.id != vm.state.value.dnsPresetId }
            refuseAndRetry { vm.onDnsPresetChanged(preset.id) }
            assertEquals(preset.id, vm.state.value.dnsPresetId)
            assertEquals(preset.servers.toSet(), vm.state.value.dnsServers.toSet())
            assertTrue(actual.data.first()[stringSetPreferencesKey("singbox_dns_servers")] == preset.servers.toSet())

            val minimum = SingboxProbeService.MIN_PROBE_TIMEOUT_MS / 1_000
            val maximum = SingboxProbeService.MAX_PROBE_TIMEOUT_MS / 1_000
            val timeout = if (vm.state.value.probeTimeoutSeconds != minimum) minimum else maximum
            refuseAndRetry { vm.onProbeTimeoutSecondsChange(timeout) }
            assertEquals(timeout, vm.state.value.probeTimeoutSeconds)
            assertEquals(timeout * 1_000, actual.data.first()[SingboxProbeService.PROBE_TIMEOUT_MS_KEY])

            refuseAndRetry(CancellationException()) { vm.onSortOrderChanged(SortOrder.BY_LATENCY) }
            assertEquals(SortOrder.BY_LATENCY, vm.state.value.sortOrder)
            assertEquals(listOf(21L, 22L), orderedIds())
            assertEquals(SortOrder.BY_LATENCY.ordinal, actual.data.first()[sortOrderKey])
            assertTrue(harness.probeCalls.isEmpty())
            coVerify(exactly = 0) { harness.rawUpdater.refresh(any(), any()) }
            verify(exactly = 3) {
                PersistentLoggers.warn("SingboxEngineSettings", "settings write failed", null)
            }
        } finally {
            vm.viewModelScope.cancel()
            scope.cancel()
            unmockkObject(PersistentLoggers)
        }
    }

    @Test
    fun `restore defaults reads preset asset and clears restore error`() = runTest {
        val harness = Harness()
        val json = """
            {"groups":[
                {"name":"Preset A","url":"https://example.com/a"},
                {"name":"Preset B","url":"https://example.com/b"}
            ]}
        """.trimIndent()
        every { harness.appContext.assets.open("singbox/preset_groups.json") } returns
            ByteArrayInputStream(json.toByteArray())
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onRestoreDefaults()
        advanceUntilIdle()

        coVerify {
            harness.groupSeeder.seedPresets(
                listOf(
                    GroupSeeder.PresetGroup("Preset A", "https://example.com/a"),
                    GroupSeeder.PresetGroup("Preset B", "https://example.com/b"),
                ),
            )
        }
        assertFalse(harness.viewModel.state.value.isRestoringDefaults)
        assertNull(harness.viewModel.state.value.restoreError)
    }

    @Test
    fun `restore defaults stores error when preset asset is missing`() = runTest {
        val harness = Harness()
        every { harness.appContext.assets.open("singbox/preset_groups.json") } throws IllegalStateException("missing")
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onRestoreDefaults()
        advanceUntilIdle()

        assertFalse(harness.viewModel.state.value.isRestoringDefaults)
        assertEquals("missing", harness.viewModel.state.value.restoreError)
    }

    @Test
    fun `consume restore error clears restore error`() = runTest {
        val harness = Harness()
        every { harness.appContext.assets.open("singbox/preset_groups.json") } throws IllegalStateException("missing")
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onRestoreDefaults()
        advanceUntilIdle()
        harness.viewModel.consumeRestoreError()
        advanceUntilIdle()

        assertNull(harness.viewModel.state.value.restoreError)
    }
}
