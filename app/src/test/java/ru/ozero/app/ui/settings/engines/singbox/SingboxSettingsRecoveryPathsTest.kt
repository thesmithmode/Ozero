package ru.ozero.app.ui.settings.engines.singbox

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.coVerifySequence
import io.mockk.every
import io.mockk.mockk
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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.RawUpdater
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxSettingsRecoveryPathsTest {
    private val dispatcher = StandardTestDispatcher()
    private val group = SubscriptionGroup(id = 3, name = "test", subscriptionUrl = "https://example.test")
    private val groups = mockk<SubscriptionGroupDao>(relaxUnitFun = true)
    private val profiles = mockk<ProxyProfileDao>()
    private val chain = mockk<ProxyChainDao>(relaxUnitFun = true)
    private val updater = mockk<RawUpdater>()
    private val probe = mockk<SingboxProbeService>()
    private val dnsKey = stringSetPreferencesKey("singbox_dns_servers")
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
        every { chain.getAllFlow() } returns flowOf(emptyList())
        coEvery { groups.getById(group.id) } returns group
        coEvery { profiles.getByGroupIdLimited(group.id, any()) } returns emptyList()
        vm = SingboxEngineSettingsViewModel(mockk(), store, groups, profiles, chain, updater, mockk(), probe)
        vm.viewModelScope.launch { vm.state.collect() }
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun deletingSelectedGroupClearsBeanAndPreservesUnrelatedChainOrder() = runTest(dispatcher) {
        store.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = 4L
            it[SingboxProbeService.BEAN_KEY] = byteArrayOf(1, 2)
        }
        coEvery { profiles.getIdsByGroupId(group.id) } returns listOf(4L, 7L)
        coEvery { chain.getAll() } returns listOf(6L, 4L, 7L, 1L).mapIndexed { i, id ->
            ProxyChainStep(profileId = id, userOrder = i)
        }
        advanceUntilIdle()
        assertEquals(4L, vm.state.value.selectedProfileId)
        vm.onDeleteGroup(group)
        advanceUntilIdle()
        assertNull(vm.state.value.selectedProfileId)
        assertNull(store.data.value[SingboxProbeService.BEAN_KEY])
        coVerifyOrder {
            chain.replace(listOf(6L, 1L))
            groups.delete(group)
        }
    }

    @Test
    fun deletingAnotherGroupPreservesTheSelectedProfileAndItsSerializedBean() = runTest(dispatcher) {
        val bean = byteArrayOf(1, 2)
        store.edit {
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = 9L
            it[SingboxProbeService.BEAN_KEY] = bean
        }
        coEvery { profiles.getIdsByGroupId(group.id) } returns listOf(4L, 7L)
        coEvery { chain.getAll() } returns emptyList()

        vm.onDeleteGroup(group)
        advanceUntilIdle()

        assertEquals(9L, vm.state.value.selectedProfileId)
        assertTrue(bean.contentEquals(store.data.value[SingboxProbeService.BEAN_KEY]))
        coVerify(exactly = 1) { groups.delete(group) }
    }

    @Test
    fun unsupportedImportsKeepTheDraftWhenTheInsertedGroupHasAlreadyDisappeared() = runTest(dispatcher) {
        val link = "vless://12345678-1234-1234-1234-123456789abc@example.org:443?type=kcp"
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } returns 9L
        coEvery { groups.getById(9L) } returns null

        vm.onManualLinksFieldChanged(input = link, groupName = "  Local  ")
        vm.onConfirmManualLinks()
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        assertEquals(link, vm.state.value.manualLinksInput)
        coVerify { groups.insert(match { it.name == "Local" }) }

        vm.onManualLinksFieldChanged(input = "")
        vm.onImportFromFile(link, "Import.txt")
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        coVerify { groups.insert(match { it.name == "Import" }) }
        coVerify(exactly = 0) { groups.delete(any()) }
        coVerify(exactly = 0) { profiles.insertAll(any()) }
    }

    @Test
    fun unknownDnsAndPresetDoNotOverwriteCustomResolversThenValidPresetPersists() = runTest(dispatcher) {
        store.edit { it[dnsKey] = setOf("192.0.2.1") }
        advanceUntilIdle()
        assertEquals(DnsPresets.ALL.first().id, vm.state.value.dnsPresetId)
        vm.onDnsPresetChanged("missing")
        advanceUntilIdle()
        assertEquals(listOf("192.0.2.1"), vm.state.value.dnsServers)
        val next = DnsPresets.ALL.last()
        vm.onDnsPresetChanged(next.id)
        vm.onSortOrderChanged(SortOrder.BY_NAME)
        advanceUntilIdle()
        assertEquals(next.servers.toSet(), store.data.value[dnsKey])
        assertEquals(next.id, vm.state.value.dnsPresetId)
        assertEquals(SortOrder.BY_NAME, vm.state.value.sortOrder)
    }

    @Test
    fun cancelledRefreshClearsProgressAndAllowsSecureRetry() = runTest(dispatcher) {
        coEvery { updater.refresh(group, false) } coAnswers { awaitCancellation() }
        vm.onRefresh(group.id)
        runCurrent()
        assertEquals(setOf(group.id), vm.state.value.isRefreshing)
        vm.onCancel(refresh = true)
        advanceUntilIdle()
        assertTrue(vm.state.value.isRefreshing.isEmpty())
        assertTrue(vm.state.value.groupRefreshErrors.isEmpty())
        coEvery { updater.refresh(group, false) } throws IllegalStateException()
        vm.onRefresh(group.id)
        advanceUntilIdle()
        assertEquals("refresh failed", vm.state.value.groupRefreshErrors[group.id])
        coEvery { updater.refresh(group, false) } returns Result.success(2)
        vm.onRefresh(group.id)
        advanceUntilIdle()
        assertTrue(vm.state.value.groupRefreshErrors.isEmpty())
        coVerify(exactly = 0) { updater.refresh(any(), true) }
    }

    @Test
    fun lateProbeCallbacksAfterCancellationCannotRestoreProgress() = runTest(dispatcher) {
        val profile = ProxyProfile(4L, group.id, "server", byteArrayOf(1), 0)
        val release = CompletableDeferred<Unit>()
        coEvery { profiles.getByGroupId(group.id) } returns listOf(profile)
        coEvery { probe.probeAndAutoSelect(any(), any(), any(), false) } coAnswers {
            val testing = arg<(Long, Boolean) -> Unit>(1)
            val complete = arg<(Long) -> Unit>(2)
            testing(profile.id, true)
            withContext(NonCancellable) {
                release.await()
                testing(profile.id, true)
                complete(profile.id)
            }
        }

        vm.onPing(group.id)
        runCurrent()
        assertEquals(setOf(group.id), vm.state.value.isPinging)
        assertEquals(setOf(profile.id), vm.state.value.testingProfileIds)
        vm.onCancel(ping = true)
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(vm.state.value.isPinging.isEmpty())
        assertTrue(vm.state.value.testingProfileIds.isEmpty())
        assertTrue(vm.state.value.pendingProfileIds.isEmpty())
    }

    @Test
    fun builtInTlsPolicyIsImmutableAndCustomConsentCanBeRevoked() = runTest(dispatcher) {
        vm.onAllowInsecureSubscriptionTls(group.copy(isBuiltin = true), true)
        vm.onAllowInsecureSubscriptionTls(group, true)
        vm.onAllowInsecureSubscriptionTls(group, false)
        advanceUntilIdle()
        coVerifySequence {
            groups.getAllFlow()
            groups.updateAllowInsecureTls(group.id, true)
            groups.updateAllowInsecureTls(group.id, false)
        }
    }

    @Test
    fun unsupportedTransportRollsBackNewGroupForBothImportSources() = runTest(dispatcher) {
        val link = "vless://12345678-1234-1234-1234-123456789abc@example.org:443?type=kcp"
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } returns 9L
        val created = group.copy(id = 9L, subscriptionUrl = "", autoUpdate = false)
        coEvery { groups.getById(9L) } returns created
        vm.onManualLinksFieldChanged(input = link)
        vm.onConfirmManualLinks()
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        assertEquals(link, vm.state.value.manualLinksInput)
        vm.onManualLinksFieldChanged(input = "")
        vm.onImportFromFile(link, null)
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        coVerify(exactly = 2) { groups.delete(created) }
        coVerify(exactly = 0) { profiles.insertAll(any()) }
    }
}
