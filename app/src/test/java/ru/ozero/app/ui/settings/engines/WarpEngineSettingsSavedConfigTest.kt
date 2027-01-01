package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.WarpIniBuilder
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarpEngineSettingsSavedConfigTest : WarpEngineSettingsTestFixtures() {

    @Test
    fun `invalid numeric setting keeps the editor open without writing and can be corrected`() = runTest {
        val id = store.addSlot("S", sampleConfig)
        advanceUntilIdle()
        vm.onStartEdit(id)
        val original = assertNotNull(vm.uiState.value.editDraft)
        val invalid = original.copy(jc = "129")
        vm.onEditDraftChange(invalid)
        vm.onSaveEdit()
        advanceUntilIdle()
        assertEquals(invalid, vm.uiState.value.editDraft)
        assertTrue(assertNotNull(vm.uiState.value.errorMessage).contains("Jc"))
        assertNull(store.lastUpdateCall)

        vm.onEditDraftChange(original.copy(jc = "5"))
        vm.onSaveEdit()
        advanceUntilIdle()
        assertEquals(5, store.lastUpdateCall?.third?.awgParams?.junkPacketCount)
        assertNull(vm.uiState.value.editDraft)
        assertNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `headerless imported text falls back to canonical INI and keeps candidates for same endpoint`() = runTest {
        val candidates = listOf(sampleConfig.peerEndpoint, "192.0.2.41:2408")
        val id = store.addSlot("S", sampleConfig, "stray text\nEndpoint = old", candidates)
        advanceUntilIdle()
        vm.onStartEdit(id)
        val draft = assertNotNull(vm.uiState.value.editDraft)
        vm.onEditDraftChange(draft.copy(endpoint = "  ${draft.endpoint}  ", dns = "192.0.2.40"))
        vm.onSaveEdit()
        advanceUntilIdle()
        val config = assertNotNull(store.lastUpdateCall).third
        assertEquals(listOf("192.0.2.40"), config.dnsServers)
        assertEquals(WarpIniBuilder.build(config), store.lastUpdateRawIni)
        assertEquals(candidates, store.lastUpdateEndpointList)
    }

    @Test
    fun `onSaveEdit rebuilds rawIniOverride from updated config`() = runTest {
        val rawIni = "[Interface]\nPrivateKey = priv\n\n[Peer]\nPublicKey = peer\n"
        val id = store.addSlot("S", sampleConfig, rawIni)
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
        assertTrue(updatedRaw.contains("PrivateKey = ${sampleConfig.privateKey}"))
    }

    @Test
    fun `onSaveEdit preserves imported allowedIps in config and rawIniOverride`() = runTest {
        val restrictedAllowedIps = listOf("192.0.2.0/24", "2001:db8::/32")
        val rawIni = "[Interface]\nPrivateKey = priv\n\n[Peer]\n" +
            "PublicKey = peer\nAllowedIPs = 192.0.2.0/24, 2001:db8::/32\n"
        val id = store.addSlot("S", sampleConfig.copy(allowedIps = restrictedAllowedIps), rawIni)
        advanceUntilIdle()
        val previous = store.slots().first().single()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(name = "Renamed"))
        vm.onSaveEdit()
        advanceUntilIdle()

        val renamed = store.slots().first().single()
        assertTrue(renamed == previous.copy(name = "Renamed"), "Only the name should change")
        assertEquals(restrictedAllowedIps, renamed.config.allowedIps)
        assertTrue(rawIni == renamed.rawIniOverride, "Imported text must remain unchanged")
        assertNull(store.lastUpdateCall)
    }

    @Test
    fun `onSaveEdit preserves endpointList from existing slot`() = runTest {
        val endpoints = listOf("162.159.193.10:2408", "162.159.195.10:2408")
        val id = store.addSlot("S", sampleConfig, endpointList = endpoints)
        advanceUntilIdle()
        val previous = store.slots().first().single()
        vm.onStartEdit(id)
        vm.onEditDraftChange(vm.uiState.value.editDraft!!.copy(name = "Renamed"))
        vm.onSaveEdit()
        advanceUntilIdle()

        val renamed = store.slots().first().single()
        assertTrue(renamed == previous.copy(name = "Renamed"), "Only the name should change")
        assertEquals(endpoints, renamed.endpointList)
        assertNull(store.lastUpdateCall)
    }

    @Test
    fun `onSaveEdit replaces endpointList when endpoint changes`() = runTest {
        val endpoints = listOf("162.159.193.10:2408", "162.159.195.10:2408")
        val id = store.addSlot("S", sampleConfig, endpointList = endpoints)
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
        val id = store.addSlot("S", sampleConfig, rawIni)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onSaveEdit()
        advanceUntilIdle()

        val updatedRaw = store.lastUpdateRawIni ?: error("rawIni missing")
        assertTrue(updatedRaw.contains("PresharedKey = very-secret"), "unmodeled peer field must be preserved")
        assertTrue(updatedRaw.contains("PrivateKey = ${sampleConfig.privateKey}"))
    }

    @Test
    fun `onSaveEdit для слота без rawIniOverride передаёт null`() = runTest {
        val id = store.addSlot("S", sampleConfig, null)
        advanceUntilIdle()
        vm.onStartEdit(id)
        vm.onSaveEdit()
        advanceUntilIdle()
        assertNull(store.lastUpdateRawIni)
    }
}
