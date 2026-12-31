package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxEngineSettingsSelectionRegressionTest : SingboxSettingsViewModelTestFixture() {
    @Test
    fun `invalid and stale pin requests preserve the previous selection`() = runTest {
        val selected = profile(1, 1, "Selected", 0)
        val current = profile(2, 1, "Current", 1)
        val harness = Harness(initialProfiles = listOf(selected, current))
        harness.viewModel.onPinProfile(selected)
        advanceUntilIdle()
        val identity = harness.prefsFlow.value[SINGBOX_PIN_IDENTITY_KEY]

        harness.viewModel.onPinProfile(current.copy(beanBlob = byteArrayOf()))
        harness.viewModel.onPinProfile(profile(3, 1, "Missing", 2))
        harness.viewModel.onPinProfile(profile(2, 1, "Stale", 1))
        advanceUntilIdle()

        val prefs = harness.prefsFlow.value
        assertEquals(selected.id, prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(identity, prefs[SINGBOX_PIN_IDENTITY_KEY])
        assertEquals(selected.id, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(selected.beanBlob.contentEquals(prefs[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun `unpin ignores another id and clears a selection whose identity changed`() = runTest {
        val pinned = profile(1, 1, "Original", 0)
        val harness = Harness(initialProfiles = listOf(pinned))
        harness.viewModel.onPinProfile(pinned)
        advanceUntilIdle()
        harness.viewModel.onUnpinProfile(2)
        advanceUntilIdle()
        assertEquals(pinned.id, harness.prefsFlow.value[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(pinned.id, harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])

        harness.profilesFlow.value = listOf(profile(1, 1, "Replacement", 0))
        harness.viewModel.onUnpinProfile(pinned.id)
        advanceUntilIdle()
        val prefs = harness.prefsFlow.value
        assertNull(prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertNull(prefs[SINGBOX_PIN_IDENTITY_KEY])
        assertNull(prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(prefs[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun `unpin clears a stale stored pin without disturbing a separate selection`() = runTest {
        val selected = profile(2, 1, "Selected", 0)
        val harness = Harness(
            initialPreferences = mutablePreferencesOf(
                SINGBOX_PINNED_PROFILE_KEY to 1L,
                SINGBOX_PIN_IDENTITY_KEY to "old-pin",
                SingboxProbeService.SELECTED_PROFILE_KEY to selected.id,
                SingboxProbeService.BEAN_KEY to selected.beanBlob,
            ),
            initialProfiles = listOf(selected),
        )
        harness.viewModel.onUnpinProfile(1L)
        advanceUntilIdle()

        val prefs = harness.prefsFlow.value
        assertNull(prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertNull(prefs[SINGBOX_PIN_IDENTITY_KEY])
        assertEquals(selected.id, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(selected.beanBlob.contentEquals(prefs[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun `unpin clears a stale stored pin even without a selected server`() = runTest {
        val harness = Harness(
            initialPreferences = mutablePreferencesOf(
                SINGBOX_PINNED_PROFILE_KEY to 1L,
                SINGBOX_PIN_IDENTITY_KEY to "old-pin",
            ),
        )
        harness.viewModel.onUnpinProfile(1L)
        advanceUntilIdle()

        val prefs = harness.prefsFlow.value
        assertNull(prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertNull(prefs[SINGBOX_PIN_IDENTITY_KEY])
        assertNull(prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(prefs[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun `country exclusions normalize atomically and empty set removes only its group`() = runTest {
        val harness = Harness(initialGroups = listOf(group(1, 0), group(2, 1)))
        harness.viewModel.onSetExcludedCountries(1, setOf(" uk ", "de"))
        harness.viewModel.onSetExcludedCountries(2, setOf("JP"))
        advanceUntilIdle()
        assertEquals(setOf("GB", "DE"), harness.prefsFlow.value[singboxExcludedCountriesKey(1)])

        harness.viewModel.onSetExcludedCountries(1, setOf("FR", "ZZ"))
        advanceUntilIdle()
        assertEquals(setOf("GB", "DE"), harness.prefsFlow.value[singboxExcludedCountriesKey(1)])
        harness.viewModel.onSetExcludedCountries(1, emptySet())
        advanceUntilIdle()
        assertNull(harness.prefsFlow.value[singboxExcludedCountriesKey(1)])
        assertEquals(setOf("JP"), harness.prefsFlow.value[singboxExcludedCountriesKey(2)])
    }

    @Test
    fun `selecting the same auto group again clears a later pin`() = runTest {
        val pinned = profile(1, 1, "Pinned", 0)
        val harness = Harness(initialGroups = listOf(group(1, 0)), initialProfiles = listOf(pinned))
        harness.viewModel.onSelectAutoGroup(1)
        advanceUntilIdle()
        assertEquals(1L, harness.prefsFlow.value[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(-1L, harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])

        harness.viewModel.onPinProfile(pinned)
        advanceUntilIdle()
        assertEquals(1L, harness.prefsFlow.value[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(pinned.id, harness.prefsFlow.value[SINGBOX_PINNED_PROFILE_KEY])

        harness.viewModel.onSelectAutoGroup(1)
        advanceUntilIdle()
        val prefs = harness.prefsFlow.value
        assertEquals(1L, prefs[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(-1L, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertNull(prefs[SINGBOX_PIN_IDENTITY_KEY])
        assertNull(prefs[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun `deleting a pinned group preserves its selection id for recovery`() = runTest {
        val pinned = profile(1, 1, "Pinned", 0)
        val harness = Harness(initialGroups = listOf(group(1, 0)), initialProfiles = listOf(pinned))
        harness.viewModel.onPinProfile(pinned)
        advanceUntilIdle()
        harness.viewModel.onDeleteGroup(group(1, 0))
        advanceUntilIdle()
        val prefs = harness.prefsFlow.value
        assertEquals(pinned.id, prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(pinned.id, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(prefs[SingboxProbeService.BEAN_KEY])
    }
}
