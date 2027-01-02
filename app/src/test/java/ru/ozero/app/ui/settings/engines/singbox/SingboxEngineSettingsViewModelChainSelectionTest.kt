package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.io.TempDir
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.mockk.coEvery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxsubscription.RawUpdater
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxEngineSettingsViewModelChainSelectionTest : SingboxSettingsViewModelTestFixture() {

    @Test
    fun `chain move ignores missing steps and movements past either edge`() = runTest {
        val first = profile(1L, 1L, "First", 0)
        val second = profile(2L, 1L, "Second", 1)
        val harness = Harness(
            initialProfiles = listOf(first, second),
            initialChain = listOf(chainStep(first.id, 0), chainStep(second.id, 1)),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onChainProfileMove(99L, 1)
        harness.viewModel.onChainProfileMove(first.id, -1)
        harness.viewModel.onChainProfileMove(second.id, 1)
        advanceUntilIdle()

        assertEquals(listOf(first.id, second.id), harness.viewModel.state.value.chainProfileIds)
        assertTrue(harness.chainDao.replaceCalls.isEmpty())

        harness.viewModel.onChainProfileMove(first.id, 1)
        advanceUntilIdle()
        assertEquals(listOf(listOf(second.id, first.id)), harness.chainDao.replaceCalls)
    }

    @Test
    fun `adding a profile removed or replaced since selection leaves chain unchanged`() = runTest {
        val selected = profile(9L, 1L, "selected", 0)
        val harness = Harness(initialProfiles = listOf(selected))
        harness.profilesFlow.value = emptyList()
        harness.viewModel.onChainProfileAdd(selected)
        advanceUntilIdle()
        assertTrue(harness.chainDao.replaceCalls.isEmpty())

        harness.profilesFlow.value = listOf(selected.copy(groupId = 2L))
        harness.viewModel.onChainProfileAdd(selected)
        advanceUntilIdle()
        assertTrue(harness.chainDao.replaceCalls.isEmpty())

        harness.profilesFlow.value = listOf(selected.copy(beanBlob = byteArrayOf(1, 2, 3)))
        harness.viewModel.onChainProfileAdd(selected)
        advanceUntilIdle()
        assertTrue(harness.chainDao.replaceCalls.isEmpty())
    }

    @Test
    fun `manual profiles cannot be added to chain`() = runTest {
        val manual = profile(9L, 1L, "manual", 0).copy(
            protocolType = PersistedProtocol.LOCAL_PROXY.id,
            beanBlob = KryoSerializer.serialize(
                LocalProxyBean().apply {
                    protocol = "tor"
                    serverPort = 9050
                },
            ),
        )
        val enterprise = profile(10L, 1L, "enterprise", 1).copy(
            protocolType = PersistedProtocol.ENTERPRISE_VPN.id,
        )
        val harness = Harness(initialProfiles = listOf(manual, enterprise))
        harness.viewModel.onChainProfileAdd(manual)
        harness.viewModel.onChainProfileAdd(enterprise)
        advanceUntilIdle()
        assertTrue(harness.chainDao.replaceCalls.isEmpty())
    }

    @Test
    fun `chain profile ids keep profiles outside visible state`() = runTest {
        val harness = Harness(
            initialProfiles = listOf(
                profile(id = 10L, groupId = 1L, name = "First", userOrder = 0),
                profile(id = 20L, groupId = 1L, name = "Second", userOrder = 1),
            ),
            initialChain = listOf(
                chainStep(profileId = 10L, userOrder = 0),
                chainStep(profileId = 99L, userOrder = 1),
                chainStep(profileId = 20L, userOrder = 2),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        assertEquals(listOf(10L, 99L, 20L), harness.viewModel.state.value.chainProfileIds)
    }

    @Test
    fun `onChainProfileAdd appends unseen profile once`() = runTest {
        val harness = Harness(
            initialChain = listOf(
                chainStep(profileId = 1L, userOrder = 0),
                chainStep(profileId = 2L, userOrder = 1),
            ),
            initialProfiles = listOf(
                profile(id = 1L, groupId = 1L, name = "One", userOrder = 0),
                profile(id = 2L, groupId = 1L, name = "Two", userOrder = 1),
                profile(id = 3L, groupId = 1L, name = "Three", userOrder = 2),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onChainProfileAdd(profile(id = 3L, groupId = 1L, name = "Three", userOrder = 2))
        advanceUntilIdle()
        harness.viewModel.onChainProfileAdd(profile(id = 3L, groupId = 1L, name = "Three", userOrder = 2))
        advanceUntilIdle()

        assertEquals(listOf(1L, 2L, 3L), harness.chainDao.lastReplace())
        assertEquals(1, harness.chainDao.replaceCalls.size)
        assertEquals(listOf(1L, 2L, 3L), harness.viewModel.state.value.chainProfileIds)
    }

    @Test
    fun `onChainProfileRemove drops requested profile and ignores missing id`() = runTest {
        val harness = Harness(
            initialChain = listOf(
                chainStep(profileId = 1L, userOrder = 0),
                chainStep(profileId = 2L, userOrder = 1),
                chainStep(profileId = 3L, userOrder = 2),
            ),
            initialProfiles = listOf(
                profile(id = 1L, groupId = 1L, name = "One", userOrder = 0),
                profile(id = 2L, groupId = 1L, name = "Two", userOrder = 1),
                profile(id = 3L, groupId = 1L, name = "Three", userOrder = 2),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onChainProfileRemove(2L)
        advanceUntilIdle()
        harness.viewModel.onChainProfileRemove(99L)
        advanceUntilIdle()

        assertEquals(listOf(1L, 3L), harness.chainDao.lastReplace())
        assertEquals(2, harness.chainDao.replaceCalls.size)
        assertEquals(listOf(1L, 3L), harness.viewModel.state.value.chainProfileIds)
    }

    @Test
    fun `onChainProfileMove clamps movement at bounds`() = runTest {
        val harness = Harness(
            initialChain = listOf(
                chainStep(profileId = 1L, userOrder = 0),
                chainStep(profileId = 2L, userOrder = 1),
                chainStep(profileId = 3L, userOrder = 2),
            ),
            initialProfiles = listOf(
                profile(id = 1L, groupId = 1L, name = "One", userOrder = 0),
                profile(id = 2L, groupId = 1L, name = "Two", userOrder = 1),
                profile(id = 3L, groupId = 1L, name = "Three", userOrder = 2),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onChainProfileMove(1L, -10)
        advanceUntilIdle()
        harness.viewModel.onChainProfileMove(3L, 10)
        advanceUntilIdle()

        assertTrue(harness.chainDao.replaceCalls.isEmpty())
        assertEquals(listOf(1L, 2L, 3L), harness.viewModel.state.value.chainProfileIds)
    }

    @Test
    fun `onChainProfileMove reorders profile within bounds`() = runTest {
        val harness = Harness(
            initialChain = listOf(
                chainStep(profileId = 1L, userOrder = 0),
                chainStep(profileId = 2L, userOrder = 1),
                chainStep(profileId = 3L, userOrder = 2),
            ),
            initialProfiles = listOf(
                profile(id = 1L, groupId = 1L, name = "One", userOrder = 0),
                profile(id = 2L, groupId = 1L, name = "Two", userOrder = 1),
                profile(id = 3L, groupId = 1L, name = "Three", userOrder = 2),
            ),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onChainProfileMove(2L, -1)
        advanceUntilIdle()

        assertEquals(listOf(2L, 1L, 3L), harness.chainDao.lastReplace())
        assertEquals(1, harness.chainDao.replaceCalls.size)
        assertEquals(listOf(2L, 1L, 3L), harness.viewModel.state.value.chainProfileIds)
    }

    @Test
    fun `pin outside the global window follows the row and unpin clears a missing selection`() = runTest {
        val first = profile(1, 1, "First", 0)
        val window = (1L..2_000L).map { first.copy(id = it) }
        val target = profile(2_001, 2, "Target", 0)
        val harness = Harness(initialProfiles = window + target)
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()
        harness.viewModel.onPinProfile(target)
        advanceUntilIdle()
        assertTrue(harness.viewModel.state.value.allProfiles.none { it.id == target.id })
        assertEquals(target.id, harness.viewModel.state.value.pinnedProfile?.id)
        assertEquals(target.id, harness.prefsFlow.value[SINGBOX_PINNED_PROFILE_KEY])
        harness.profilesFlow.value = window
        advanceUntilIdle()
        assertNull(harness.viewModel.state.value.pinnedProfile)
        assertEquals(target.id, harness.viewModel.state.value.pinnedProfileId)
        harness.viewModel.onUnpinProfile(target.id)
        advanceUntilIdle()
        val prefs = harness.prefsFlow.value
        assertNull(prefs[SINGBOX_PINNED_PROFILE_KEY])
        assertNull(prefs[SINGBOX_PIN_IDENTITY_KEY])
        assertNull(prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(prefs[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun `unpin keeps an existing selection and never overrides a later manual choice`() = runTest {
        val first = profile(1, 1, "First", 0)
        val second = profile(2, 1, "Second", 1)
        val harness = Harness(initialProfiles = listOf(first, second))
        harness.viewModel.onPinProfile(first)
        harness.viewModel.onUnpinProfile(first.id)
        advanceUntilIdle()
        assertNull(harness.prefsFlow.value[SINGBOX_PINNED_PROFILE_KEY])
        assertEquals(first.id, harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        harness.viewModel.onPinProfile(first)
        harness.viewModel.onProfileSelect(second)
        harness.viewModel.onUnpinProfile(first.id)
        advanceUntilIdle()
        val prefs = harness.prefsFlow.value
        assertNull(prefs[SINGBOX_PIN_IDENTITY_KEY])
        assertEquals(second.id, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(second.beanBlob.contentEquals(prefs[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun `manual selection ignores a removed or changed row without clearing the current pin`() = runTest {
        val current = profile(1, 1, "Current", 0)
        val stale = profile(2, 1, "Stale", 1)
        val harness = Harness(initialProfiles = listOf(current, stale))
        harness.viewModel.onPinProfile(current)
        advanceUntilIdle()
        val pinned = harness.prefsFlow.value

        for (updated in listOf(null, stale.copy(groupId = 2), profile(2, 1, "Changed", 1))) {
            harness.profilesFlow.value = listOfNotNull(current, updated)
            harness.viewModel.onProfileSelect(stale)
            advanceUntilIdle()
            assertEquals(pinned, harness.prefsFlow.value)
        }

        harness.profilesFlow.value = listOf(current, stale.copy(latencyMs = 20))
        harness.viewModel.onProfileSelect(stale)
        advanceUntilIdle()
        val selected = harness.prefsFlow.value
        assertEquals(stale.id, selected[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(selected[SINGBOX_PINNED_PROFILE_KEY])
        assertTrue(stale.beanBlob.contentEquals(selected[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun `a restored row with a different protocol cannot reuse an old visible profile selection`() = runTest {
        val current = profile(1L, 1L, "Current", 0)
        val stale = profile(2L, 1L, "Original", 1)
        val restored = stale.copy(
            name = "Restored",
            protocolType = RawUpdater.PROTOCOL_TROJAN,
            beanBlob = KryoSerializer.serialize(
                TrojanBean().apply {
                    serverAddress = "restored.example"
                    serverPort = 443
                    password = "fixture-value"
                },
            ),
        )
        val harness = Harness(initialProfiles = listOf(current, stale))
        harness.viewModel.onPinProfile(current)
        advanceUntilIdle()
        val pinned = harness.prefsFlow.value

        harness.profilesFlow.value = listOf(current, restored)
        harness.viewModel.onProfileSelect(stale)
        advanceUntilIdle()
        assertEquals(pinned, harness.prefsFlow.value)

        harness.viewModel.onProfileSelect(restored)
        advanceUntilIdle()
        val selected = harness.prefsFlow.value
        assertEquals(restored.id, selected[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(selected[SINGBOX_PINNED_PROFILE_KEY])
        assertTrue(restored.beanBlob.contentEquals(selected[SingboxProbeService.BEAN_KEY]))
    }

    @Test
    fun `automatic selection ignores a group deleted while its card was visible`() = runTest {
        val current = profile(1, 1, "Current", 0)
        val first = group(1, 0)
        val stale = group(2, 1)
        val harness = Harness(initialProfiles = listOf(current), initialGroups = listOf(first, stale))
        harness.viewModel.onPinProfile(current)
        advanceUntilIdle()
        val pinned = harness.prefsFlow.value

        harness.groupsFlow.value = listOf(first)
        harness.viewModel.onSelectAutoGroup(stale.id)
        advanceUntilIdle()
        assertEquals(pinned, harness.prefsFlow.value)

        harness.viewModel.onSelectAutoGroup(first.id)
        advanceUntilIdle()
        val automatic = harness.prefsFlow.value
        assertEquals(first.id, automatic[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(-1L, automatic[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(automatic[SINGBOX_PINNED_PROFILE_KEY])
        harness.viewModel.onSelectAutoGroup(stale.id)
        advanceUntilIdle()
        assertEquals(automatic, harness.prefsFlow.value)
    }

    @Test
    fun `selection cannot restore references between deletion cleanup and database removal`() = runTest {
        val keep = group(1, 0)
        val remove = group(2, 1)
        val current = profile(1, keep.id, "Current", 0)
        val removed = profile(2, remove.id, "Removed", 1)
        val harness = Harness(initialProfiles = listOf(current, removed), initialGroups = listOf(keep, remove))
        harness.viewModel.onPinProfile(current)
        advanceUntilIdle()
        val pinned = harness.prefsFlow.value

        val cleaned = CompletableDeferred<Unit>()
        val finishDeletion = CompletableDeferred<Unit>()
        coEvery { harness.groupSeeder.deleteGroup(remove, any()) } coAnswers {
            secondArg<suspend () -> Unit>()()
            cleaned.complete(Unit)
            finishDeletion.await()
            harness.groupsFlow.value = listOf(keep)
            harness.profilesFlow.value = listOf(current)
        }
        harness.viewModel.onDeleteGroup(remove)
        cleaned.await()
        harness.viewModel.onProfileSelect(removed)
        harness.viewModel.onSelectAutoGroup(remove.id)
        runCurrent()
        finishDeletion.complete(Unit)
        advanceUntilIdle()
        assertEquals(pinned, harness.prefsFlow.value)
    }

    @Test
    fun `country policy callbacks cannot persist references for a deleted group`(@TempDir directory: File) = runTest {
        val keep = group(1, 0)
        val remove = group(2, 1)
        val keepKey = singboxExcludedCountriesKey(keep.id)
        val removeKey = singboxExcludedCountriesKey(remove.id)
        val file = directory.resolve("policy.preferences_pb")
        fun storageScope() = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        fun openStore(scope: CoroutineScope) = PreferenceDataStoreFactory.create(scope = scope) { file }
        var scope = storageScope()
        try {
            val store = openStore(scope)
            val harness = Harness(initialGroups = listOf(keep, remove), dataStoreOverride = store)
            harness.viewModel.onSetExcludedCountries(keep.id, setOf("DE"))
            harness.viewModel.onSetExcludedCountries(remove.id, setOf("JP"))
            advanceUntilIdle()
            assertEquals(setOf("DE"), store.data.first()[keepKey])
            assertEquals(setOf("JP"), store.data.first()[removeKey])

            val cleaned = CompletableDeferred<Unit>()
            val finishDeletion = CompletableDeferred<Unit>()
            coEvery { harness.groupSeeder.deleteGroup(remove, any()) } coAnswers {
                secondArg<suspend () -> Unit>()()
                cleaned.complete(Unit)
                finishDeletion.await()
                harness.groupsFlow.value = listOf(keep)
            }
            harness.viewModel.onDeleteGroup(remove)
            cleaned.await()
            harness.viewModel.onSetExcludedCountries(remove.id, setOf("FR"))
            runCurrent()
            finishDeletion.complete(Unit)
            advanceUntilIdle()
            assertEquals(setOf("DE"), store.data.first()[keepKey])
            scope.coroutineContext.job.cancelAndJoin()

            scope = storageScope()
            val reopened = openStore(scope)
            assertNull(reopened.data.first()[removeKey])
            assertEquals(setOf("DE"), reopened.data.first()[keepKey])

            val current = Harness(initialGroups = listOf(keep), dataStoreOverride = reopened)
            current.viewModel.onSetExcludedCountries(remove.id, setOf("IT"))
            current.viewModel.onSetExcludedCountries(keep.id, setOf("GB"))
            advanceUntilIdle()
            assertNull(reopened.data.first()[removeKey])
            assertEquals(setOf("GB"), reopened.data.first()[keepKey])
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun `deleting the old auto group clears its filters and preserves the manual server`() = runTest {
        val selected = profile(2, 2, "Selected", 0)
        val harness = Harness(
            initialGroups = listOf(group(1, 0), group(2, 1)),
            initialProfiles = listOf(selected),
        )
        harness.viewModel.onSelectAutoGroup(1)
        harness.viewModel.onSetExcludedCountries(1, setOf("DE"))
        harness.viewModel.onSetExcludedCountries(2, setOf("JP"))
        harness.viewModel.onProfileSelect(selected)
        advanceUntilIdle()
        harness.viewModel.onDeleteGroup(group(1, 0))
        advanceUntilIdle()
        val prefs = harness.prefsFlow.value
        assertNull(prefs[SINGBOX_AUTO_GROUP_KEY])
        assertNull(prefs[singboxExcludedCountriesKey(1)])
        assertEquals(setOf("JP"), prefs[singboxExcludedCountriesKey(2)])
        assertEquals(selected.id, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
    }

    @Test
    fun `deleting another subscription preserves the selected auto group and its filters`() = runTest {
        val harness = Harness(initialGroups = listOf(group(1, 0), group(2, 1)))
        harness.viewModel.onSelectAutoGroup(2)
        harness.viewModel.onSetExcludedCountries(1, setOf("DE"))
        harness.viewModel.onSetExcludedCountries(2, setOf("JP"))
        advanceUntilIdle()

        harness.viewModel.onDeleteGroup(group(1, 0))
        advanceUntilIdle()

        val prefs = harness.prefsFlow.value
        assertEquals(2L, prefs[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(-1L, prefs[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(prefs[singboxExcludedCountriesKey(1)])
        assertEquals(setOf("JP"), prefs[singboxExcludedCountriesKey(2)])
    }

    @Test
    fun `onProfileSelect persists selected profile id and bean blob`() = runTest {
        val profile = profile(id = 41L, groupId = 1L, name = "Chosen", userOrder = 0)
        val harness = Harness(initialProfiles = listOf(profile))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onProfileSelect(profile)
        advanceUntilIdle()

        assertEquals(41L, harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertTrue(
            harness.prefsFlow.value[SingboxProbeService.BEAN_KEY]?.contentEquals(profile.beanBlob) == true,
        )
    }

    @Test
    fun `onSetAutoSelect behaves as one-way radio selection and clears bean`() = runTest {
        val profile = profile(id = 51L, groupId = 1L, name = "Chosen", userOrder = 0)
        val harness = Harness(initialProfiles = listOf(profile))
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onProfileSelect(profile)
        advanceUntilIdle()
        harness.viewModel.onSetAutoSelect(true)
        advanceUntilIdle()

        assertEquals(-1L, harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(harness.prefsFlow.value[SingboxProbeService.BEAN_KEY])

        harness.viewModel.onSetAutoSelect(false)
        advanceUntilIdle()

        assertEquals(-1L, harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(harness.prefsFlow.value[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun `onDeleteGroup clears selection and removes only that groups chain profiles`() = runTest {
        val selected = profile(id = 11L, groupId = 1L, name = "Selected", userOrder = 0)
        val retained = profile(id = 22L, groupId = 2L, name = "Retained", userOrder = 0)
        val harness = Harness(
            initialPreferences = mutablePreferencesOf(
                SingboxProbeService.SELECTED_PROFILE_KEY to selected.id,
                SingboxProbeService.BEAN_KEY to selected.beanBlob,
            ),
            initialGroups = listOf(group(id = 1L, userOrder = 0), group(id = 2L, userOrder = 1)),
            initialProfiles = listOf(selected, retained),
            initialChain = listOf(chainStep(selected.id, 0), chainStep(retained.id, 1)),
        )
        harness.startStateCollection(backgroundScope)
        advanceUntilIdle()

        harness.viewModel.onDeleteGroup(group(id = 1L, userOrder = 0))
        advanceUntilIdle()

        assertNull(harness.prefsFlow.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(harness.prefsFlow.value[SingboxProbeService.BEAN_KEY])
        assertEquals(listOf(retained.id), harness.chainDao.lastReplace())
        assertEquals(listOf(retained.id), harness.viewModel.state.value.chainProfileIds)
    }
}
