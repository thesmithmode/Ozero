package ru.ozero.app.ui.settings.engines.singbox

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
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
        every { chain.getAllFlow() } returns flowOf(emptyList())
        model = SingboxEngineSettingsViewModel(
            rule.activity.application, store, groups, profiles, chain, updater, seeder, mockk(),
        )
        rule.setContent { OzeroTheme { SingboxAdvancedSettingsScreen(onBack = { backs++ }, viewModel = model) } }
    }

    @Test
    fun sortAndDnsChangesAreStoredAndBackUsesTheActualRoute() {
        render()
        rule.onNodeWithTag("singbox-sort-name").performScrollTo().performClick()
        rule.waitUntil(5_000) { model.state.value.sortOrder == SortOrder.BY_NAME }
        val dns = DnsPresets.ALL.last()
        rule.onNodeWithText(dns.name).performScrollTo().performClick()
        rule.waitUntil(5_000) { model.state.value.dnsPresetId == dns.id }
        rule.runOnIdle {
            assertEquals(dns.servers.toSet(), model.state.value.dnsServers.toSet())
        }
        rule.onNodeWithTag("singbox-sort-latency").performScrollTo().performClick()
        rule.waitUntil(5_000) { model.state.value.sortOrder == SortOrder.BY_LATENCY }
        rule.onNodeWithTag("singbox_advanced_back").performClick()
        rule.runOnIdle { assertEquals(1, backs) }
    }

    @Test
    fun emptyGroupsDisableBulkActionsAndRestoreRequiresConfirmation() {
        val restored = CompletableDeferred<Unit>()
        coEvery { seeder.seedPresets(any()) } coAnswers { restored.complete(Unit); Unit }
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

}
