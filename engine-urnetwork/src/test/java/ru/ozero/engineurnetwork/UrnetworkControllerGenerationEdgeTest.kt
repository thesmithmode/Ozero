package ru.ozero.engineurnetwork

import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import io.mockk.clearMocks
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

internal class UrnetworkControllerGenerationEdgeTest : UrnetworkBridgeFixture() {
    @Test
    fun `old selections cannot replace a new session location after stop and restart`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val previous = controller
        val delayed = assertNotNull(previous.locationListener)
        bridge.stop()
        space = UrnetworkRuntime.ensure(app)
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val current = ConnectLocation().apply { countryCode = "DE" }
        bridge.connectTo(SdkLocationToken(current))
        assertSame(current, local.connectLocation)
        val stale = ConnectLocation().apply { countryCode = "BE" }
        previous.selectedLocation = stale
        delayed.selectedLocationChanged(stale)
        assertSame(current, local.connectLocation)
        assertSame(current, local.defaultLocation)
        val confirmed = ConnectLocation().apply { countryCode = "FR" }
        controller.selectedLocation = confirmed
        assertNotNull(controller.locationListener).selectedLocationChanged(confirmed)
        assertSame(confirmed, local.connectLocation)
        assertSame(confirmed, local.defaultLocation)
        assertSame(current, device.connectLocation)
    }

    @Test
    fun `detached callbacks never read a closed controller even when it is later reused`() = session {
        val shared = spyk(ConnectViewController())
        space.deviceFactory = { DeviceLocal(networkSpace = space).apply { controller = shared } }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val status = assertNotNull(shared.statusListener)
        val location = assertNotNull(shared.locationListener)
        val target = ConnectLocation().apply { name = "Berlin" }
        bridge.stop()
        assertFalse(bridge.isRunning())
        assertNull(shared.statusListener)
        assertNull(shared.locationListener)
        fun delayedCallbacks() {
            clearMocks(shared, answers = false)
            status.connectionStatusChanged()
            location.selectedLocationChanged(target)
            verify(exactly = 0) { shared.connectionStatus }
            verify(exactly = 0) { shared.selectedLocation }
        }
        delayedCallbacks()
        space = UrnetworkRuntime.ensure(app)
        space.deviceFactory = { DeviceLocal(networkSpace = space).apply { controller = shared } }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        shared.connectionStatus = "connected"
        shared.selectedLocation = target
        delayedCallbacks()
        assertNotNull(shared.statusListener).connectionStatusChanged()
        assertNotNull(shared.locationListener).selectedLocationChanged(target)
        verify(exactly = 1) { shared.connectionStatus }
        verify(exactly = 1) { shared.selectedLocation }
        assertSame(target, local.connectLocation)
        assertEquals("connected", bridge.connectionStatus())
    }
}
