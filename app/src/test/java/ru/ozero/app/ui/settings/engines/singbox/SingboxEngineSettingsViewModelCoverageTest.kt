package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxsubscription.GroupSeeder
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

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
