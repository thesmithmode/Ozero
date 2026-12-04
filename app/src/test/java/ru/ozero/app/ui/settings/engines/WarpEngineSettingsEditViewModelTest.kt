package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.R
import ru.ozero.enginewarp.DoHProvider
import ru.ozero.enginewarp.WarpConfig
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineSettingsEditViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: WarpEngineSettingsViewModelTest.FakeWarpStore
    private lateinit var auto: WarpEngineSettingsViewModelTest.FakeAutoConfig
    private lateinit var importer: WarpEngineSettingsViewModelTest.FakeFileImporter
    private lateinit var vm: WarpEngineSettingsViewModel

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = WarpEngineSettingsViewModelTest.FakeWarpStore()
        auto = WarpEngineSettingsViewModelTest.FakeAutoConfig()
        importer = WarpEngineSettingsViewModelTest.FakeFileImporter()
        vm = WarpEngineSettingsViewModel(store, auto, importer)
        vm.ioDispatcher = dispatcher
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `onStartEdit открывает draft с полями слота`() = runTest {
        val id = store.addSlot("MySlot", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        val draft = vm.uiState.value.editDraft
        assertNotNull(draft)
        assertEquals(id, draft.slotId)
        assertEquals("MySlot", draft.name)
        assertEquals(WarpEngineSettingsViewModelTest.SAMPLE.peerEndpoint, draft.endpoint)
        assertEquals(WarpEngineSettingsViewModelTest.SAMPLE.privateKey, draft.privateKey)
        assertEquals(WarpEngineSettingsViewModelTest.SAMPLE.interfaceAddressV4, draft.addressV4)
    }

    @Test
    fun `onStartEdit с неизвестным id — draft не открывается`() = runTest {
        advanceUntilIdle()
        vm.onStartEdit("unknown-id")
        assertNull(vm.uiState.value.editDraft)
    }

    @Test
    fun `onEditCancel закрывает draft`() = runTest {
        val id = store.addSlot("X", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        assertNotNull(vm.uiState.value.editDraft)
        vm.onEditCancel()
        assertNull(vm.uiState.value.editDraft)
    }

    @Test
    fun `onEditDraftChange обновляет draft`() = runTest {
        val id = store.addSlot("X", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        val draft = vm.uiState.value.editDraft!!
        vm.onEditDraftChange(draft.copy(name = "NewName", endpoint = "1.2.3.4:51820"))
        val updated = vm.uiState.value.editDraft!!
        assertEquals("NewName", updated.name)
        assertEquals("1.2.3.4:51820", updated.endpoint)
    }

    @Test
    fun `onSaveEdit вызывает store_updateSlot и закрывает draft`() = runTest {
        val id = store.addSlot("Old", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(name = "New", endpoint = "9.9.9.9:2408"))
        vm.onSaveEdit()
        advanceUntilIdle()
        assertNull(vm.uiState.value.editDraft)
        val call = store.lastUpdateCall
        assertNotNull(call)
        assertEquals(id, call.first)
        assertEquals("New", call.second)
        assertEquals("9.9.9.9:2408", call.third.peerEndpoint)
    }

    @Test
    fun `onSaveEdit показывает прогресс пока сохранение ожидает хранилище`() = runTest {
        val id = store.addSlot("Old", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        val updateStarted = CompletableDeferred<Unit>()
        val finishUpdate = CompletableDeferred<Unit>()
        store.beforeUpdateSlot = {
            updateStarted.complete(Unit)
            finishUpdate.await()
        }

        vm.onSaveEdit()
        assertTrue(vm.uiState.value.isSavingEdit)
        runCurrent()
        updateStarted.await()
        assertTrue(vm.uiState.value.isSavingEdit)
        vm.onEditCancel()
        assertNotNull(vm.uiState.value.editDraft)

        finishUpdate.complete(Unit)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isSavingEdit)
        assertNull(vm.uiState.value.editDraft)
    }

    @Test
    fun `onSaveEdit keeps edits made while the submitted snapshot is being saved`() = runTest {
        val id = store.addSlot("Old", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        val submittedDraft = vm.uiState.value.editDraft!!
        val updateStarted = CompletableDeferred<Unit>()
        val finishUpdate = CompletableDeferred<Unit>()
        store.beforeUpdateSlot = {
            updateStarted.complete(Unit)
            finishUpdate.await()
        }

        vm.onSaveEdit()
        runCurrent()
        updateStarted.await()
        val newerDraft = submittedDraft.copy(name = "Changed while saving")
        vm.onEditDraftChange(newerDraft)
        finishUpdate.complete(Unit)
        advanceUntilIdle()

        assertEquals("Old", store.lastUpdateCall?.second)
        assertEquals(newerDraft, vm.uiState.value.editDraft)
        assertFalse(vm.uiState.value.isSavingEdit)
    }

    @Test
    fun `onSaveEdit сохраняет черновик и сообщает об ошибке записи`() = runTest {
        val id = store.addSlot("Old", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        val draft = vm.uiState.value.editDraft!!.copy(name = "Changed")
        vm.onEditDraftChange(draft)
        store.updateSlotFailure = IOException("write failed")

        vm.onSaveEdit()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isSavingEdit)
        assertEquals(draft, vm.uiState.value.editDraft)
        assertEquals(R.string.warp_save_failed, vm.uiState.value.errorMessageRes)
    }

    @Test
    fun `onSaveEdit с невалидным MTU — использует DEFAULT_MTU`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(mtu = "not-a-number"))
        vm.onSaveEdit()
        advanceUntilIdle()
        assertEquals(WarpConfig.DEFAULT_MTU, store.lastUpdateCall?.third?.mtu)
    }

    @Test
    fun `onSaveEdit нормализует jmin_jmax — min всегда не больше max`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(jmin = "300", jmax = "100"))
        vm.onSaveEdit()
        advanceUntilIdle()
        val awg = store.lastUpdateCall?.third?.awgParams!!
        assertTrue(awg.junkPacketMinSize <= awg.junkPacketMaxSize)
        assertEquals(100, awg.junkPacketMinSize)
        assertEquals(300, awg.junkPacketMaxSize)
    }

    @Test
    fun `onSaveEdit с пустым именем — fallback WARP`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(name = "   "))
        vm.onSaveEdit()
        advanceUntilIdle()
        assertEquals("WARP", store.lastUpdateCall?.second)
    }

    @Test
    fun `onSaveEdit с пустым privateKey — не сохраняет и ставит errorMessage`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(privateKey = ""))
        vm.onSaveEdit()
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.editDraft, "draft должен оставаться открытым при ошибке валидации")
        assertNotNull(vm.uiState.value.errorMessageRes)
        assertNull(store.lastUpdateCall, "updateSlot не должен вызываться при невалидных данных")
    }

    @Test
    fun `onSaveEdit с пустым endpoint — не сохраняет`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(endpoint = "   "))
        vm.onSaveEdit()
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.editDraft)
        assertNull(store.lastUpdateCall)
    }

    @Test
    fun `onSaveEdit с пустым DNS — использует DEFAULT_DNS`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(dns = "   "))
        vm.onSaveEdit()
        advanceUntilIdle()
        assertEquals(WarpConfig.DEFAULT_DNS, store.lastUpdateCall?.third?.dnsServers)
    }

    @Test
    fun `onSaveEdit rebuilds rawIniOverride from updated config`() = runTest {
        val rawIni = "[Interface]\nPrivateKey = priv\n\n[Peer]\nPublicKey = peer\n"
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE, rawIni)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(
            vm.uiState.value.editDraft!!.copy(
                dns = "176.99.11.77, 80.78.247.254",
                endpoint = "162.159.192.1:4500",
            ),
        )
        vm.onSaveEdit()
        advanceUntilIdle()
        val updatedRaw = store.lastUpdateRawIni ?: error("rawIni missing")
        assertTrue(updatedRaw.contains("DNS = 176.99.11.77, 80.78.247.254"))
        assertTrue(updatedRaw.contains("Endpoint = 162.159.192.1:4500"))
        assertTrue(updatedRaw.contains("PrivateKey = ${WarpEngineSettingsViewModelTest.SAMPLE.privateKey}"))
    }

    @Test
    fun `onSaveEdit preserves imported allowedIps in config and rawIniOverride`() = runTest {
        val restrictedAllowedIps = listOf("192.0.2.0/24", "2001:db8::/32")
        val rawIni = "[Interface]\nPrivateKey = priv\n\n[Peer]\n" +
            "PublicKey = peer\nAllowedIPs = 192.0.2.0/24, 2001:db8::/32\n"
        val id = store.addSlot(
            "S",
            WarpEngineSettingsViewModelTest.SAMPLE.copy(allowedIps = restrictedAllowedIps),
            rawIni,
        )
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(name = "Renamed"))
        vm.onSaveEdit()
        advanceUntilIdle()

        assertEquals(restrictedAllowedIps, store.lastUpdateCall?.third?.allowedIps)
        assertTrue(store.lastUpdateRawIni?.contains("AllowedIPs = 192.0.2.0/24, 2001:db8::/32") == true)
    }

    @Test
    fun `onSaveEdit preserves endpointList from existing slot`() = runTest {
        val endpoints = listOf("162.159.193.10:2408", "162.159.195.10:2408")
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE, endpointList = endpoints)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(name = "Renamed"))
        vm.onSaveEdit()
        advanceUntilIdle()

        assertEquals(endpoints, store.lastUpdateEndpointList)
    }

    @Test
    fun `onSaveEdit replaces endpointList when endpoint changes`() = runTest {
        val endpoints = listOf("162.159.193.10:2408", "162.159.195.10:2408")
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE, endpointList = endpoints)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(endpoint = "9.9.9.9:2408"))
        vm.onSaveEdit()
        advanceUntilIdle()

        assertEquals(listOf("9.9.9.9:2408"), store.lastUpdateEndpointList)
    }

    @Test
    fun `onSaveEdit preserves unmodeled peer fields from rawIniOverride`() = runTest {
        val rawIni = "[Interface]\nPrivateKey = priv\nAddress = 10.0.0.1/32\nDNS = 1.1.1.1\n" +
            "[Peer]\nPublicKey = peer\nPresharedKey = very-secret\nEndpoint = engage.cloudflareclient.com:2408\n"
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE, rawIni)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onSaveEdit()
        advanceUntilIdle()

        val updatedRaw = store.lastUpdateRawIni ?: error("rawIni missing")
        assertTrue(updatedRaw.contains("PresharedKey = very-secret"), "unmodeled peer field must be preserved")
        assertTrue(updatedRaw.contains("PrivateKey = ${WarpEngineSettingsViewModelTest.SAMPLE.privateKey}"))
    }

    @Test
    fun `onSaveEdit для слота без rawIniOverride передаёт null`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE, null)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onSaveEdit()
        advanceUntilIdle()
        assertNull(store.lastUpdateRawIni)
    }

    @Test
    fun `onStartEdit открывает draft с doHProvider из слота`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE.copy(doHProvider = DoHProvider.GOOGLE_8888))
        advanceUntilIdle()
        vm.onStartEdit(id)
        assertEquals(DoHProvider.GOOGLE_8888, vm.uiState.value.editDraft?.doHProvider)
    }

    @Test
    fun `onSetDoHProvider обновляет doHProvider в draft`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onSetDoHProvider(DoHProvider.CLOUDFLARE_1111)
        assertEquals(DoHProvider.CLOUDFLARE_1111, vm.uiState.value.editDraft?.doHProvider)
    }

    @Test
    fun `onSetDoHProvider без открытого draft — ничего не меняет`() = runTest {
        advanceUntilIdle()
        vm.onSetDoHProvider(DoHProvider.CLOUDFLARE_1111)
        assertNull(vm.uiState.value.editDraft)
    }

    @Test
    fun `onSaveEdit сохраняет doHProvider в WarpConfig`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onSetDoHProvider(DoHProvider.ADGUARD)
        vm.onSaveEdit()
        advanceUntilIdle()
        assertEquals(DoHProvider.ADGUARD, store.lastUpdateCall?.third?.doHProvider)
    }

    @Test
    fun `selectedDoHProvider отражает doHProvider из draft`() = runTest {
        val id = store.addSlot("S", WarpEngineSettingsViewModelTest.SAMPLE.copy(doHProvider = DoHProvider.GOOGLE_8844))
        advanceUntilIdle()
        vm.onStartEdit(id)
        advanceUntilIdle()
        assertEquals(DoHProvider.GOOGLE_8844, vm.selectedDoHProvider.value)
    }

    @Test
    fun `selectedDoHProvider без draft использует Cloudflare DoH default как PORTAL WG`() = runTest {
        advanceUntilIdle()

        assertEquals(WarpConfig.DEFAULT_DOH_PROVIDER, vm.selectedDoHProvider.value)
    }

}
