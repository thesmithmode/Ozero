package ru.ozero.engineurnetwork

import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.NetworkSpace
import com.bringyour.sdk.NetworkSpaceManager
import com.bringyour.sdk.Sdk
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.verify
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId

@OptIn(ExperimentalCoroutinesApi::class)
internal class UrnetworkSessionConcurrencyEdgeTest : UrnetworkBridgeFixture() {
    @Test
    fun `two queued browse calls share one device and the first credential`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            space = UrnetworkRuntime.ensure(app)
            var created = 0
            space.deviceFactory = {
                created++
                DeviceLocal(networkSpace = space)
            }
            val first = async(start = CoroutineStart.UNDISPATCHED) { bridge.initDeviceForLocations("first", "") }
            val second = async(start = CoroutineStart.UNDISPATCHED) { bridge.initDeviceForLocations("second", "") }
            assertFalse(bridge.isDeviceAvailable())
            assertTrue(first.await())
            assertTrue(second.await())
            assertEquals(1, created)
            assertEquals("first", local.byClientJwt)
            assertFalse(bridge.isRunning())
        } finally {
            try {
                bridge.stop()
            } finally {
                Dispatchers.resetMain()
            }
        }
        assertNull(UrnetworkRuntime.space())
    }

    @Test
    fun `unreadable SDK state blocks both startup paths and allows a healthy retry`() = session {
        val missing = spyk(NetworkSpace())
        every<com.bringyour.sdk.AsyncLocalState?> { missing.asyncLocalState } returns null
        UrnetworkRuntime.release()
        val manager = spyk(NetworkSpaceManager())
        every { manager.updateNetworkSpace(any(), any()) } returns missing andThen missing andThen space
        mockkStatic(Sdk::class) {
            every { Sdk.newNetworkSpaceManager(any()) } returns manager
            assertFalse(bridge.initDeviceForLocations("first", ""))
            assertEquals(UrnetworkSdkBridge.StartResult.Failed("URnetwork localState not ready"), start())
            assertFalse(bridge.isDeviceAvailable())
            UrnetworkRuntime.release()
            assertFalse(bridge.initDeviceForLocations("second", ""))
            UrnetworkRuntime.release()
            assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
            assertSame(space, UrnetworkRuntime.space())
            verify(exactly = 3) { manager.updateNetworkSpace(any(), any()) }
        }
    }

    @Test
    fun `contract warnings follow only the current URnetwork connection and stop is idempotent`() = runTest {
        val state = MutableStateFlow<TunnelState>(TunnelState.Connecting(EngineId.BYEDPI))
        val tunnel = mockk<TunnelController>()
        every { tunnel.state } returns state
        val contract = MutableStateFlow(UrnetworkSdkBridge.ContractStatusSnapshot(true, false, false))
        val sdk = mockk<UrnetworkSdkBridge>()
        every { sdk.contractStatus() } returns contract
        val stops = mutableListOf<String>()
        val observer = UrnetworkContractStatusObserver(sdk, tunnel, { stops.add(it) }, backgroundScope)
        observer.stop()
        observer.start()
        testScheduler.runCurrent()
        assertTrue(stops.isEmpty())
        state.value = TunnelState.Connecting(EngineId.URNETWORK)
        testScheduler.runCurrent()
        assertEquals(listOf("urnetwork-insufficient-balance"), stops)
        observer.stop()
        observer.stop()
        state.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)
        testScheduler.runCurrent()
        assertEquals(1, stops.size)
    }
}
