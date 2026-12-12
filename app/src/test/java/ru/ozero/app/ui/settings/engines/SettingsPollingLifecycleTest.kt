package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.urnetwork.UrnetworkBalanceRepository
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaProxyServerCatalog
import ru.ozero.engineopera.OperaRegion
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsPollingLifecycleTest {
    private val dispatcher = StandardTestDispatcher()
    private val models = mutableListOf<ViewModel>()

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun cleanup() {
        models.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    @Test
    fun trafficPollingRetainsLastSampleOnFailureAndStopsAfterDisconnect() = runTest(dispatcher) {
        var samples = 0
        val bridge = object : UrnetworkSdkBridge by FakeUrnetworkBridge() {
            override fun unpaidByteCount(): Long = when (++samples) {
                1 -> 32L
                2 -> throw IOException("offline")
                else -> 64L
            }
        }
        var refreshes = 0
        val balance = object : UrnetworkBalanceRepository {
            override val state = MutableStateFlow(UrnetworkBalanceState.INITIAL)
            override suspend fun refresh() {
                if (++refreshes == 1) throw IOException("offline")
            }
        }
        val tunnel = activeTunnel()
        val store = InMemoryUrnetworkConfigStore()
        val model = UrnetworkEngineSettingsViewModel(bridge, store, tunnel, balance).also { models.add(it) }
        runCurrent()
        assertEquals(0, samples)
        val collector = backgroundScope.launch { model.sharedTrafficBytes.collect() }
        val poller = backgroundScope.launch { model.balanceState.collect() }
        runCurrent()
        assertEquals(32L, model.sharedTrafficBytes.value)
        assertEquals(1, refreshes)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(2, samples)
        assertEquals(32L, model.sharedTrafficBytes.value)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(64L, model.sharedTrafficBytes.value)
        tunnel.onDisconnecting()
        runCurrent()
        assertEquals(0L, model.sharedTrafficBytes.value)
        model.toggleFixedIpSize(true)
        runCurrent()
        assertTrue(store.snapshot.fixedIpSize)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(3, samples)
        assertEquals(2, refreshes)
        collector.cancel()
        poller.cancel()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, refreshes)
    }

    @Test
    fun regionChangeCancelsOutstandingLookupAndFailedRetryDoesNotKeepStaleServers() = runTest(dispatcher) {
        val repository = mockk<SettingsRepository>(relaxUnitFun = true) {
            every { settings } returns flowOf(SettingsModel.DEFAULT)
        }
        val server = OperaProxyServer("DE", "Germany", "local.test", "192.0.2.1", 443, 10L)
        val cancelled = CompletableDeferred<Unit>()
        val requested = mutableListOf<OperaRegion>()
        val catalog = OperaProxyServerCatalog { region ->
            requested += region
            when (region) {
                OperaRegion.EU -> listOf(server)
                OperaRegion.AM -> throw IOException("offline")
                OperaRegion.AS -> try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }
        val model = OperaEngineSettingsViewModel(repository, catalog).also { models.add(it) }
        model.selectRegion("AS")
        model.checkServers("unknown")
        runCurrent()
        assertTrue(requested.isEmpty())
        model.checkServers("AS")
        runCurrent()
        assertTrue(model.servers.value.loading)
        model.selectRegion("EU")
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertEquals(OperaEngineSettingsViewModel.ServerListState(), model.servers.value)
        coVerify(exactly = 1) { repository.setOperaRegion("EU") }
        model.checkServers("EU")
        runCurrent()
        assertEquals(listOf(server), model.servers.value.servers)
        model.checkServers("AM")
        runCurrent()
        assertTrue(model.servers.value.failed)
        assertTrue(model.servers.value.servers.isEmpty())
        model.checkServers("EU")
        runCurrent()
        assertFalse(model.servers.value.failed)
        assertEquals(listOf(server), model.servers.value.servers)
        assertEquals(listOf(OperaRegion.AS, OperaRegion.EU, OperaRegion.AM, OperaRegion.EU), requested)
    }

    @Test
    fun transientBootstrapLossAndBlankCredentialsRecoverWithoutPollingAnIdleTunnel() = runTest(dispatcher) {
        val config = InMemoryUrnetworkConfigStore(UrnetworkConfig(byClientJwt = " "))
        val fake = FakeUrnetworkBridge()
        val offline = UrnetworkLocationsViewModel(fake, FakeSettingsRepo(), config, idleTunnel())
        models.add(offline)
        runCurrent()
        config.inject { it.copy(byClientJwt = "") }
        runCurrent()
        assertIs<UrnetworkSettingsUiState.NotConnected>(offline.uiState.value)
        assertEquals(0, fake.initDeviceCallCount.get())
        val device = FakeUrnetworkBridge(deviceAvailable = true)
        val idle = UrnetworkLocationsViewModel(device, FakeSettingsRepo(), config, idleTunnel())
        models.add(idle)
        runCurrent()
        assertTrue(assertIs<UrnetworkSettingsUiState.Ready>(idle.uiState.value).providePaused)
        val startup = object : UrnetworkSdkBridge by fake {
            override suspend fun initDeviceForLocations(byClientJwt: String, walletAddress: String) = true
        }
        val recovered = UrnetworkLocationsViewModel(
            startup,
            FakeSettingsRepo(),
            fakeUrnetworkConfigStoreWithJwt(),
            activeTunnel(),
        )
        models.add(recovered)
        runCurrent()
        assertIs<UrnetworkSettingsUiState.NotConnected>(recovered.uiState.value)
        recovered.selectLocation(FakeLocationToken("DE"))
        recovered.selectLocation(FakeLocationToken("FR"))
        runCurrent()
        assertTrue(recovered.switchingCountry.value)
        assertEquals("FR", fake.lastPreferredLocation?.countryCode)
        assertEquals(1, fake.peerCountCallCount.get())
    }
}
