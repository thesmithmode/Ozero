package ru.ozero.app.ui.settings.engines.singbox

import android.database.sqlite.SQLiteException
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
import ru.ozero.app.di.AndroidCyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.singboxroom.dao.ChainEditorStep
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.GroupSeeder
import ru.ozero.singboxsubscription.PresetSeedHistory
import ru.ozero.singboxsubscription.RawUpdater
import ru.ozero.singboxsubscription.SubscriptionRefreshErrorCode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SingboxSettingsRecoveryPathsTest {
    private val dispatcher = StandardTestDispatcher()
    private val group = SubscriptionGroup(id = 3, name = "test", subscriptionUrl = "https://example.test")
    private val groups = mockk<SubscriptionGroupDao>(relaxUnitFun = true)
    private val history = mockk<PresetSeedHistory>()
    private val profiles = mockk<ProxyProfileDao>()
    private val chain = mockk<ProxyChainDao>(relaxUnitFun = true)
    private val chainSteps = MutableStateFlow<List<ChainEditorStep>>(emptyList())
    private val updater = mockk<RawUpdater>()
    private val probe = mockk<SingboxProbeService>()
    private val catalog = mockk<AndroidCyberportalCatalog>()
    private val dnsKey = stringSetPreferencesKey("singbox_dns_servers")
    private var failCountryWrite = false
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow<Preferences>(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            if (failCountryWrite) throw java.io.IOException("fixture") else transform(data.value).also { data.value = it }
    }
    private lateinit var vm: SingboxEngineSettingsViewModel

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        every { groups.getAllFlow() } returns flowOf(listOf(group))
        every { profiles.getAllLimitedFlow(any()) } returns flowOf(emptyList())
        every { chain.getEditorStepsFlow() } returns chainSteps
        coEvery { groups.getById(group.id) } returns group
        coEvery { profiles.getByGroupIdLimited(group.id, any()) } returns emptyList()
        every { history.keyFor(group.subscriptionUrl) } returns null
        val seeder = GroupSeeder(groups, history)
        vm = SingboxEngineSettingsViewModel(mockk(), store, groups, profiles, chain, updater, seeder, probe, catalog)
        vm.viewModelScope.launch { vm.state.collect() }
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun catalogImportRequiresExactAddress() = runTest(dispatcher) {
        coEvery { catalog.importCatalog() } returns Unit
        vm.onAddGroupFieldChanged(url = CyberportalCatalog.CATALOG_URL)
        vm.onAddGroupConfirm()
        advanceUntilIdle()
        coVerify(exactly = 1) { catalog.importCatalog() }
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } returns 1L
        vm.onAddGroupFieldChanged(url = "https://example.test/other")
        vm.onAddGroupConfirm()
        advanceUntilIdle()
        coVerify(exactly = 1) { catalog.importCatalog() }
        coVerify { groups.insert(match { it.subscriptionUrl == "https://example.test/other" }) }
    }

    @Test
    fun unchangedCatalogFieldsKeepAnInFlightImportAndDontStartADuplicate() = runTest(dispatcher) {
        val pending = CompletableDeferred<Unit>()
        coEvery { catalog.importCatalog() } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Catalog", url = CyberportalCatalog.CATALOG_URL)
        vm.onAddGroupConfirm()
        runCurrent()

        vm.onAddGroupFieldChanged(name = "Catalog", url = CyberportalCatalog.CATALOG_URL)
        vm.onAddGroupConfirm()
        runCurrent()
        coVerify(exactly = 1) { catalog.importCatalog() }
        assertTrue(vm.state.value.showAddGroupDialog)

        pending.complete(Unit)
        advanceUntilIdle()

        assertEquals(false, vm.state.value.showAddGroupDialog)
        assertFalse(vm.state.value.savingAddGroup)
        assertTrue(vm.state.value.addGroupName.isEmpty())
        assertTrue(vm.state.value.addGroupUrl.isEmpty())
    }

    @Test
    fun changedNameAloneInvalidatesAnOldCatalogCompletion() = runTest(dispatcher) {
        val pending = CompletableDeferred<Unit>()
        coEvery { catalog.importCatalog() } coAnswers { withContext(NonCancellable) { pending.await() } }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Old", url = CyberportalCatalog.CATALOG_URL)
        vm.onAddGroupConfirm()
        runCurrent()

        vm.onAddGroupFieldChanged(name = "New")
        pending.complete(Unit)
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("New", vm.state.value.addGroupName)
        assertEquals(CyberportalCatalog.CATALOG_URL, vm.state.value.addGroupUrl)
    }

    @Test
    fun namedUnavailableStepsStayInTheirSavedPositions() = runTest(dispatcher) {
        chainSteps.value = listOf(ChainEditorStep(9L, "Old server"), ChainEditorStep(5L, null))
        runCurrent()

        assertEquals(listOf(9L, 5L), vm.state.value.chainProfileIds)
        assertEquals(mapOf(9L to "Old server"), vm.state.value.unavailableChainNames)
    }

    @Test
    fun regularSubscriptionDialogWaitsForStorageBeforeClosing() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Local", url = "https://example.test/new")
        vm.onAddGroupConfirm()
        runCurrent()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertTrue(vm.state.value.savingAddGroup)
        assertEquals("Local", vm.state.value.addGroupName)
        coVerify(exactly = 1) { groups.insert(match { it.name == "Local" }) }
        pending.complete(8L)
        advanceUntilIdle()

        assertEquals(false, vm.state.value.showAddGroupDialog)
        assertTrue(vm.state.value.addGroupName.isEmpty())
    }

    @Test
    fun pendingRegularSubscriptionConfirmDoesNotInsertTwice() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        assertTrue(vm.state.value.savingAddGroup)
        vm.onAddGroupConfirm()
        runCurrent()
        pending.complete(8L)
        advanceUntilIdle()

        coVerify(exactly = 1) { groups.insert(match { it.name == "First" }) }
        assertFalse(vm.state.value.showAddGroupDialog)
        assertFalse(vm.state.value.savingAddGroup)
    }

    @Test
    fun regularSubscriptionCompletionDoesNotClearReopenedDraft() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { withContext(NonCancellable) { pending.await() } }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupDialog(false)
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Second", url = "https://example.test/second")
        pending.complete(8L)
        advanceUntilIdle()

        coVerify(exactly = 1) { groups.insert(match { it.name == "First" }) }
        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Second", vm.state.value.addGroupName)
        assertEquals("https://example.test/second", vm.state.value.addGroupUrl)
        assertFalse(vm.state.value.savingAddGroup)
        assertNull(vm.state.value.addGroupError)
    }

    @Test
    fun failedRegularSubscriptionWritePreservesDraftAndAllowsRetry() = runTest(dispatcher) {
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } throws java.io.IOException("fixture")
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Local", url = "https://example.test/local")
        vm.onAddGroupConfirm()
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Local", vm.state.value.addGroupName)
        assertEquals("https://example.test/local", vm.state.value.addGroupUrl)
        assertEquals("storage", vm.state.value.addGroupError)
        assertFalse(vm.state.value.savingAddGroup)
        coEvery { groups.insert(any()) } returns 9L
        vm.onAddGroupConfirm()
        advanceUntilIdle()
        assertFalse(vm.state.value.showAddGroupDialog)
        assertNull(vm.state.value.addGroupError)
        coVerify(exactly = 2) { groups.insert(match { it.name == "Local" }) }
    }

    @Test
    fun regularSubscriptionRoomFailureUsesExistingStorageFeedback() = runTest(dispatcher) {
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } throws SQLiteException("fixture database write failed")
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Local", url = "https://example.test/local")
        vm.onAddGroupConfirm()
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("storage", vm.state.value.addGroupError)
        assertFalse(vm.state.value.savingAddGroup)
        assertEquals("Local", vm.state.value.addGroupName)
    }

    @Test
    fun newRegularSubscriptionWaitsUntilPreviousSaveFinishes() = runTest(dispatcher) {
        val first = CompletableDeferred<Long>()
        val second = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(match { it.name == "First" }) } coAnswers { first.await() }
        coEvery { groups.insert(match { it.name == "Second" }) } coAnswers { second.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupDialog(false)
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Second", url = "https://example.test/second")
        vm.onAddGroupConfirm()
        runCurrent()
        coVerify(exactly = 0) { groups.insert(match { it.name == "Second" }) }
        assertTrue(vm.state.value.savingAddGroup)
        first.complete(8L)
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertFalse(vm.state.value.savingAddGroup)
        assertEquals("Second", vm.state.value.addGroupName)
        vm.onAddGroupConfirm()
        runCurrent()
        assertTrue(vm.state.value.savingAddGroup)
        second.complete(9L)
        advanceUntilIdle()
        assertFalse(vm.state.value.showAddGroupDialog)
        assertFalse(vm.state.value.savingAddGroup)
        coVerify(exactly = 1) { groups.insert(match { it.name == "First" }) }
        coVerify(exactly = 1) { groups.insert(match { it.name == "Second" }) }
        coVerify(exactly = 0) { groups.delete(any()) }
    }

    @Test
    fun oldRegularSubscriptionFailureDoesNotAlterEditedDraft() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupFieldChanged(name = "Revised")
        pending.completeExceptionally(java.io.IOException("fixture"))
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Revised", vm.state.value.addGroupName)
        assertFalse(vm.state.value.savingAddGroup)
        assertNull(vm.state.value.addGroupError)
        coEvery { groups.insert(any()) } returns 10L
        vm.onAddGroupConfirm()
        advanceUntilIdle()
        assertFalse(vm.state.value.showAddGroupDialog)
        coVerify(exactly = 1) { groups.insert(match { it.name == "Revised" }) }
    }

    @Test
    fun closedRegularSubscriptionFailureDoesNotReachReopenedDialog() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupDialog(false)
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "Second", url = "https://example.test/second")
        vm.onAddGroupConfirm()
        runCurrent()
        coVerify(exactly = 1) { groups.insert(any()) }
        pending.completeExceptionally(java.io.IOException("fixture"))
        advanceUntilIdle()

        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Second", vm.state.value.addGroupName)
        assertEquals("https://example.test/second", vm.state.value.addGroupUrl)
        assertNull(vm.state.value.addGroupError)
        assertFalse(vm.state.value.savingAddGroup)
    }

    @Test
    fun editedDraftCannotStartAnotherWriteWhilePreviousWriteIsPending() = runTest(dispatcher) {
        val pending = CompletableDeferred<Long>()
        coEvery { groups.getAll() } returns listOf(group)
        coEvery { groups.insert(any()) } coAnswers { pending.await() }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "First", url = "https://example.test/first")
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupFieldChanged(name = "Revised")
        vm.onAddGroupConfirm()
        runCurrent()

        coVerify(exactly = 1) { groups.insert(any()) }
        assertTrue(vm.state.value.savingAddGroup)
        pending.complete(8L)
        advanceUntilIdle()
        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("Revised", vm.state.value.addGroupName)
    }

    @Test
    fun catalogSuccessDoesNotCloseNewDialogOrOverwriteItsInput() = runTest(dispatcher) {
        val pending = CompletableDeferred<Unit>()
        coEvery { catalog.importCatalog() } coAnswers { withContext(NonCancellable) { pending.await() } }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(url = CyberportalCatalog.CATALOG_URL)
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupDialog(false)
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(name = "new name", url = "https://example.test/new")
        pending.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals("new name", vm.state.value.addGroupName)
        assertEquals("https://example.test/new", vm.state.value.addGroupUrl)
        assertNull(vm.state.value.addGroupError)
    }

    @Test
    fun catalogStorageFailurePreservesInputAndReportsStorageError() = runTest(dispatcher) {
        coEvery {
            catalog.importCatalog()
        } throws ru.ozero.app.di.CyberportalStorageException(IllegalStateException("fixture"))
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(url = CyberportalCatalog.CATALOG_URL)
        vm.onAddGroupConfirm()
        advanceUntilIdle()
        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals(CyberportalCatalog.CATALOG_URL, vm.state.value.addGroupUrl)
        assertEquals("storage", vm.state.value.addGroupError)
    }

    @Test
    fun catalogFailurePreservesInputAndDoesNotAffectChangedInput() = runTest(dispatcher) {
        val pending = CompletableDeferred<Unit>()
        coEvery { catalog.importCatalog() } coAnswers { withContext(NonCancellable) { pending.await() } }
        vm.onAddGroupDialog(true)
        vm.onAddGroupFieldChanged(url = CyberportalCatalog.CATALOG_URL)
        vm.onAddGroupConfirm()
        runCurrent()
        pending.completeExceptionally(java.io.IOException("fixture"))
        advanceUntilIdle()
        assertTrue(vm.state.value.showAddGroupDialog)
        assertEquals(CyberportalCatalog.CATALOG_URL, vm.state.value.addGroupUrl)
        assertEquals("network", vm.state.value.addGroupError)

        val next = CompletableDeferred<Unit>()
        coEvery { catalog.importCatalog() } coAnswers { withContext(NonCancellable) { next.await() } }
        vm.onAddGroupConfirm()
        runCurrent()
        vm.onAddGroupFieldChanged(url = "https://example.test/new")
        next.completeExceptionally(java.io.IOException("fixture"))
        advanceUntilIdle()
        assertEquals("https://example.test/new", vm.state.value.addGroupUrl)
        assertNull(vm.state.value.addGroupError)
    }

    @Test
    fun missingPinnedProfileCanBeUnpinnedWithoutSelectingAnotherProfile() = runTest(dispatcher) {
        store.edit {
            it[ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY] = 77L
            it[SingboxProbeService.SELECTED_PROFILE_KEY] = 77L
        }
        coEvery { profiles.getById(77L) } returns null
        vm.onUnpinProfile(77L)
        advanceUntilIdle()
        assertNull(store.data.value[ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY])
        assertNull(store.data.value[SingboxProbeService.SELECTED_PROFILE_KEY])
        assertNull(store.data.value[SingboxProbeService.BEAN_KEY])
    }

    @Test
    fun failedCountryWriteReturnsFailureAndCanBeRetried() = runTest(dispatcher) {
        failCountryWrite = true
        val failed = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        assertFalse(failed.await())
        failCountryWrite = false
        val retry = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        assertTrue(retry.await())
        assertEquals(setOf("FR"), store.data.value[ru.ozero.enginesingbox.singboxExcludedCountriesKey(group.id)])
    }

    @Test
    fun failedCountryLookupReturnsFailureAndCanBeRetried() = runTest(dispatcher) {
        coEvery { groups.getById(group.id) } throws android.database.sqlite.SQLiteException("fixture")
        val failed = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        assertFalse(failed.await())
        assertNull(store.data.value[ru.ozero.enginesingbox.singboxExcludedCountriesKey(group.id)])
        coEvery { groups.getById(group.id) } returns group
        val retry = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        assertTrue(retry.await())
        assertEquals(setOf("FR"), store.data.value[ru.ozero.enginesingbox.singboxExcludedCountriesKey(group.id)])
    }

    @Test
    fun cancelledCountryLookupDoesNotReportFailure() = runTest(dispatcher) {
        coEvery { groups.getById(group.id) } throws kotlinx.coroutines.CancellationException("fixture")
        val result = vm.onSetExcludedCountries(group.id, setOf("FR"))
        advanceUntilIdle()
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { result.await() }
    }

    @Test
    fun applyingCountrySelectionReplacesTheEntireSet() = runTest(dispatcher) {
        val key = ru.ozero.enginesingbox.singboxExcludedCountriesKey(group.id)
        store.edit { it[key] = setOf("DE") }
        vm.onSetExcludedCountries(group.id, setOf("FR", "IT"))
        advanceUntilIdle()
        assertEquals(setOf("FR", "IT"), store.data.value[key])
    }

    @Test
    fun failedPresetRecordingLeavesGroupAndSelectionIntact() = runTest(dispatcher) {
        val builtin = group.copy(isBuiltin = true)
        coEvery { groups.getById(group.id) } returns builtin
        every { history.keyFor(group.subscriptionUrl) } returns "preset"
        coEvery { history.keys() } returns emptySet()
        coEvery { history.remember("preset") } throws java.io.IOException()
        store.edit { it[SingboxProbeService.SELECTED_PROFILE_KEY] = 4L }
        coEvery { profiles.getIdsByGroupId(group.id) } returns listOf(4L)
        coEvery { chain.getAll() } returns emptyList()
        vm.onDeleteGroup(builtin)
        advanceUntilIdle()
        coVerify(exactly = 1) { history.remember("preset") }
        coVerify(exactly = 0) { groups.delete(any()) }
        coVerify(exactly = 0) { chain.replace(any()) }
        assertEquals(4L, store.data.value[SingboxProbeService.SELECTED_PROFILE_KEY])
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
    fun unsupportedImportsKeepTheDraftWithoutPublishingAnEmptyGroup() = runTest(dispatcher) {
        val link = "vless://12345678-1234-1234-1234-123456789abc@example.org:443?type=kcp"
        coEvery { groups.getAll() } returns listOf(group)

        vm.onManualLinksFieldChanged(input = link, groupName = "  Local  ")
        vm.onConfirmManualLinks()?.join()
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        assertEquals(link, vm.state.value.manualLinksInput)
        coVerify(exactly = 0) { groups.insert(any()) }

        vm.onManualLinksFieldChanged(input = "")
        vm.onImportFromFile(link, "Import.txt")
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        assertTrue(vm.state.value.showAddManualLinksDialog)
        coVerify(exactly = 0) { groups.insert(match { it.name == "Import" }) }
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
        assertEquals(SubscriptionRefreshErrorCode.UNKNOWN, vm.state.value.groupRefreshErrors[group.id])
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
        coEvery { profiles.countByGroupId(group.id) } returns 1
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
    fun unsupportedManualAndFileImportsNeverStartAWriteTransaction() = runTest(dispatcher) {
        val link = "vless://12345678-1234-1234-1234-123456789abc@example.org:443?type=kcp"
        coEvery { groups.getAll() } returns listOf(group)
        vm.onManualLinksFieldChanged(input = link)
        vm.onConfirmManualLinks()?.join()
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        assertEquals(link, vm.state.value.manualLinksInput)
        vm.onManualLinksFieldChanged(input = "")
        vm.onImportFromFile(link, null)
        advanceUntilIdle()
        assertEquals("unsupported", vm.state.value.manualLinksError)
        coVerify(exactly = 0) { groups.insert(any()) }
        coVerify(exactly = 0) { groups.delete(any()) }
        coVerify(exactly = 0) { groups.insertWithProfiles(any(), any()) }
        coVerify(exactly = 0) { profiles.insertAll(any()) }
    }

    @Test
    fun failedTransactionPreservesTheDraftAndADoubleTapDoesNotStartASecondSave() = runTest(dispatcher) {
        val link = "trojan://fixture@profile.invalid:443#Saved"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { groups.getAll() } returns listOf(group)
        val failure = mockk<SQLiteException>(relaxed = true)
        coEvery { groups.insertWithProfiles(any(), any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            throw failure
        }
        vm.onShowAddManualLinksDialog(true)
        vm.onManualLinksFieldChanged(input = link, groupName = "Home")
        val first = requireNotNull(vm.onConfirmManualLinks())
        entered.await()
        runCurrent()
        assertTrue(vm.state.value.savingManualLinks)
        assertTrue(first === vm.onConfirmManualLinks())
        release.complete(Unit)
        first.join()
        advanceUntilIdle()
        assertEquals("storage", vm.state.value.manualLinksError)
        assertEquals(link, vm.state.value.manualLinksInput)
        assertEquals("Home", vm.state.value.manualLinksGroupName)
        assertTrue(vm.state.value.showAddManualLinksDialog)
        coVerify(exactly = 1) { groups.insertWithProfiles(any(), any()) }
        coEvery { groups.insertWithProfiles(any(), any()) } returns Unit
        vm.onConfirmManualLinks()?.join()
        advanceUntilIdle()
        assertTrue(!vm.state.value.showAddManualLinksDialog)
        assertTrue(!vm.state.value.savingManualLinks)
        assertNull(vm.state.value.manualLinksError)
        coVerify(exactly = 2) { groups.insertWithProfiles(any(), any()) }
    }

    @Test
    fun dismissingTheDraftCancelsAnUnfinishedTransaction() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        coEvery { groups.getAll() } returns emptyList()
        coEvery { groups.insertWithProfiles(any(), any()) } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }
        vm.onShowAddManualLinksDialog(true)
        vm.onManualLinksFieldChanged(input = "trojan://fixture@profile.invalid:443#Local")
        val operation = requireNotNull(vm.onConfirmManualLinks())
        entered.await()
        vm.onShowAddManualLinksDialog(false)
        operation.join()
        advanceUntilIdle()
        assertTrue(operation.isCancelled)
        assertTrue(!vm.state.value.savingManualLinks)
        assertEquals("", vm.state.value.manualLinksInput)
        assertNull(vm.state.value.manualLinksError)
    }
}
