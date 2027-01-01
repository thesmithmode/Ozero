package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import com.bringyour.sdk.LocationsViewController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkLocationsRetryCancellationTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun disconnectDuringRetryDelayStopsRequestsUntilTheEngineReconnects() = runTest(dispatcher) {
        val tunnel = activeTunnel()
        val fake = FakeUrnetworkBridge(deviceAvailable = true)
        var opens = 0
        val bridge = object : UrnetworkSdkBridge by fake {
            override fun openLocationsViewController(): LocationsViewController? {
                opens++
                return null
            }
        }
        val model = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), fakeUrnetworkConfigStore(), tunnel)
        try {
            runCurrent()
            assertTrue(model.isUrnetworkActive.value)
            assertEquals(1, opens)
            tunnel.onDisconnecting()
            runCurrent()
            assertFalse(model.isUrnetworkActive.value)
            advanceTimeBy(30_001)
            runCurrent()
            assertEquals(1, opens)
            tunnel.reset()
            tunnel.onProbing()
            tunnel.onConnecting(ru.ozero.enginescore.EngineId.URNETWORK)
            runCurrent()
            assertTrue(model.isUrnetworkActive.value)
            assertEquals(2, opens)
        } finally {
            model.viewModelScope.cancel()
        }
    }
}
