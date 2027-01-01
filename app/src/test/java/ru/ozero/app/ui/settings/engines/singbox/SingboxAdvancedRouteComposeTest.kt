package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.RawUpdater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SingboxAdvancedRouteComposeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val group = SubscriptionGroup(id = 3, name = "Test", subscriptionUrl = "https://example.test")
    private val groups = mockk<SubscriptionGroupDao>()
    private val profiles = mockk<ProxyProfileDao>()
    private val chain = mockk<ProxyChainDao>()
    private val seeder = mockk<GroupSeeder>()
    private val updater = mockk<RawUpdater>()
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow<Preferences>(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }
    private val groupFlow = MutableStateFlow<List<SubscriptionGroup>>(emptyList())
    private lateinit var model: SingboxEngineSettingsViewModel
    private var backs = 0

    private fun render() {
        every { groups.getAllFlow() } returns groupFlow
        every { profiles.getAllLimitedFlow(any()) } returns flowOf(emptyList())
        every { chain.getEditorStepsFlow() } returns flowOf(emptyList())
        model = SingboxEngineSettingsViewModel(
            rule.activity.application, store, groups, profiles, chain, updater, seeder, mockk(),
        )
        rule.setContent { OzeroTheme { SingboxAdvancedSettingsScreen(onBack = { backs++ }, viewModel = model) } }
    }

    @Test
    fun pingKeepsItsLabelAndIsDisabledWhileChecking() {
        val viewModel = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val state = MutableStateFlow(SingboxSettingsUiState(groups = listOf(group)))
        every { viewModel.state } returns state
        rule.setContent { OzeroTheme { SingboxAdvancedSettingsScreen(onBack = {}, viewModel = viewModel) } }
        val ping = rule.onNodeWithTag("singbox_adv_ping_all")
        ping.performScrollTo().assertIsEnabled().performClick()
        verify(exactly = 1) { viewModel.onPing() }
        rule.runOnIdle { state.value = state.value.copy(isPinging = setOf(group.id)) }
        ping.assertIsNotEnabled()
        rule.onNodeWithText(rule.activity.getString(R.string.singbox_ping_all_button)).assertExists()
        rule.runOnIdle { state.value = state.value.copy(isPinging = emptySet()) }
        ping.assertIsEnabled().performClick()
        verify(exactly = 2) { viewModel.onPing() }
    }

    @Test
    fun missingPinMenuFollowsLiveProfileRecoveryAndUnpinsOnlyTheMissingSelection() {
        val row = ProxyProfile(
            id = 41L, groupId = group.id, name = "Saved route", protocolType = 2,
            beanBlob = KryoSerializer.serialize(
                TrojanBean().apply {
                    name = "Saved route"
                    serverAddress = "fixture.invalid"
                    serverPort = 443
                    password = "synthetic-fixture"
                },
            ),
        )
        val live = MutableStateFlow<ProxyProfile?>(row)
        every { profiles.getByIdFlow(row.id) } returns live
        coEvery { profiles.getById(row.id) } answers { live.value }
        groupFlow.value = listOf(group)
        val original = preferencesOf(
            SingboxProbeService.SELECTED_PROFILE_KEY to row.id,
            SINGBOX_PINNED_PROFILE_KEY to row.id,
            SingboxProbeService.BEAN_KEY to row.beanBlob,
            SINGBOX_AUTO_GROUP_KEY to group.id,
            singboxExcludedCountriesKey(group.id) to setOf("DE"),
        )
        store.data.value = original
        render()

        val options = rule.onNodeWithTag("singbox_advanced_more_button")
        val unpin = rule.onNodeWithText(rule.activity.getString(R.string.saved_strategy_unpin))
        rule.waitUntil(5_000) { model.state.value.pinnedProfile?.id == row.id }
        options.assertDoesNotExist()

        rule.runOnIdle { live.value = null }
        rule.waitUntil(5_000) { model.state.value.pinnedProfile == null }
        options.performClick()
        unpin.assertExists()

        rule.runOnIdle { live.value = row }
        rule.waitUntil(5_000) { model.state.value.pinnedProfile?.id == row.id }
        options.assertDoesNotExist()
        unpin.assertDoesNotExist()
        assertEquals(original, store.data.value)

        rule.runOnIdle { live.value = null }
        rule.waitUntil(5_000) { model.state.value.pinnedProfile == null }
        options.performClick()
        unpin.performClick()
        rule.waitUntil(5_000) { model.state.value.pinnedProfileId == null }
        options.assertDoesNotExist()
        val restored = store.data.value
        assertNull(restored[SINGBOX_PINNED_PROFILE_KEY])
        assertNull(restored[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(restored[SingboxProbeService.BEAN_KEY])
        assertEquals(group.id, restored[SINGBOX_AUTO_GROUP_KEY])
        assertEquals(setOf("DE"), restored[singboxExcludedCountriesKey(group.id)])
        assertEquals(listOf(group), model.state.value.groups)
    }

    @Test
    fun sortAndDnsChangesAreStoredAndBackUsesTheActualRoute() {
        render()
        rule.onNodeWithTag("singbox-sort-name").performScrollTo().performClick()
        rule.waitUntil(5_000) { model.state.value.sortOrder == SortOrder.BY_NAME }
        val current = DnsPresets.ALL.single { it.id == model.state.value.dnsPresetId }
        val previous = rule.onNodeWithText(current.name)
        val dns = DnsPresets.ALL.last { it.id != current.id }
        previous.performScrollTo().assertIsSelected()
        val next = rule.onNodeWithText(dns.name)
        next.performScrollTo().assertIsNotSelected().performClick()
        rule.waitUntil(5_000) { model.state.value.dnsPresetId == dns.id }
        rule.runOnIdle {
            assertEquals(dns.servers.toSet(), model.state.value.dnsServers.toSet())
        }
        next.assertIsSelected()
        previous.performScrollTo().assertIsNotSelected()
        rule.onNodeWithTag("singbox-sort-latency").performScrollTo().performClick()
        rule.waitUntil(5_000) { model.state.value.sortOrder == SortOrder.BY_LATENCY }
        rule.onNodeWithTag("singbox_advanced_back").performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun emptyGroupsDisableBulkActionsAndRestoreRequiresConfirmation() {
        val restored = CompletableDeferred<Unit>()
        coEvery { seeder.seedPresets(any()) } coAnswers {
            restored.complete(Unit)
            Unit
        }
        render()
        rule.onNodeWithTag("singbox_adv_ping_all").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("singbox_adv_refresh_all").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("singbox_restore_defaults_button").performScrollTo().performClick()
        rule.onNodeWithText(rule.activity.getString(R.string.singbox_restore_defaults_confirm)).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.singbox_cancel)).performClick()
        coVerify(exactly = 0) { seeder.seedPresets(any()) }
        rule.onNodeWithTag("singbox_restore_defaults_button").performScrollTo().performClick()
        rule.onNode(
            hasText(rule.activity.getString(R.string.singbox_restore_defaults_button)) and hasAnyAncestor(isDialog()),
        ).performClick()
        rule.waitUntil(5_000) { restored.isCompleted }
        coVerify(exactly = 1) { seeder.seedPresets(any()) }
        rule.runOnIdle { groupFlow.value = listOf(group) }
        rule.waitUntil(5_000) { model.state.value.groups.isNotEmpty() }
        rule.onNodeWithTag("singbox_adv_ping_all").performScrollTo().assertIsEnabled()
        rule.onNodeWithTag("singbox_adv_refresh_all").performScrollTo().assertIsEnabled()
    }

    @Test
    fun refreshDisablesTheButtonUntilTheRealUpdateCompletes() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        groupFlow.value = listOf(group)
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.getById(group.id) } returns group
        coEvery { profiles.getByGroupIdLimited(group.id, any()) } returns emptyList()
        coEvery { updater.refresh(group, false) } coAnswers {
            started.complete(Unit)
            release.await()
            Result.success(1)
        }
        render()
        rule.waitUntil(5_000) { model.state.value.groups.isNotEmpty() }
        rule.onNodeWithTag("singbox_adv_refresh_all").performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(5_000) { started.isCompleted && group.id in model.state.value.isRefreshing }
        rule.onNodeWithTag("singbox_adv_refresh_all").assertIsNotEnabled()
        rule.runOnIdle { release.complete(Unit) }
        rule.waitUntil(5_000) { model.state.value.isRefreshing.isEmpty() }
        rule.onNodeWithTag("singbox_adv_refresh_all").assertIsEnabled()
        coVerify(exactly = 1) { updater.refresh(group, false) }
    }

    @Test
    fun timeoutSliderPersistsThroughTheAndroidViewModel() {
        render()
        rule.onNodeWithTag("singbox_probe_timeout_slider").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(8f) }
        rule.waitUntil(5_000) { model.state.value.probeTimeoutSeconds == 8 }
        rule.runOnIdle {
            assertEquals(8_000, store.data.value[SingboxProbeService.PROBE_TIMEOUT_MS_KEY] ?: -1)
        }
        rule.onNodeWithText(rule.activity.getString(R.string.singbox_probe_timeout_value, 8)).assertExists()
        coVerify(exactly = 0) { seeder.seedPresets(any()) }
    }

    @Test
    fun failedRestoreShowsErrorAndAllowsASecondConfirmedAttempt() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        coEvery { seeder.seedPresets(any()) } coAnswers {
            attempts++
            if (attempts == 1) {
                started.complete(Unit)
                release.await()
                error("Restore failed")
            }
        }
        render()
        val button = rule.onNodeWithTag("singbox_restore_defaults_button")
        val confirmation = hasText(rule.activity.getString(R.string.singbox_restore_defaults_button)) and
            hasAnyAncestor(isDialog())
        button.performScrollTo().performClick()
        rule.onNode(confirmation).performClick()
        rule.waitUntil(5_000) { started.isCompleted && model.state.value.isRestoringDefaults }
        button.assertIsNotEnabled()
        rule.runOnIdle { release.complete(Unit) }
        rule.waitUntil(5_000) { !model.state.value.isRestoringDefaults }
        rule.onNodeWithText("Restore failed").assertExists()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Restore failed").fetchSemanticsNodes().isEmpty() }
        button.assertIsEnabled().performScrollTo().performClick()
        rule.onNode(confirmation).performClick()
        rule.waitUntil(5_000) { attempts == 2 && !model.state.value.isRestoringDefaults }
        button.assertIsEnabled()
        coVerify(exactly = 2) { seeder.seedPresets(any()) }
    }
}
