package ru.ozero.engineurnetwork

import com.bringyour.sdk.AsyncLocalState
import com.bringyour.sdk.ConnectGrid
import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectLocationId
import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.NetworkSpace
import com.bringyour.sdk.WindowStatus
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class UrnetworkSdkStateEdgeTest : UrnetworkBridgeFixture() {
    @Test
    fun `detached SDK space during browse promotion keeps the device usable without stale local writes`() = session {
        val active = spyk(DeviceLocal(networkSpace = space))
        space.deviceFactory = { active }
        assertTrue(bridge.initDeviceForLocations("session", ""))
        val previous = local.connectLocation
        every<NetworkSpace?> { active.networkSpace } returns null
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val target = ConnectLocation().apply { name = "Lyon" }
        bridge.connectTo(SdkLocationToken(target))
        assertSame(target, active.connectLocation)
        assertSame(previous, local.connectLocation)
        verifyDeviceModes(active)
        assertTrue(bridge.isRunning())
    }

    @Test
    fun `missing async storage while promoting a device does not block mode changes or location requests`() = session {
        val detached = spyk(NetworkSpace())
        val active = DeviceLocal(networkSpace = detached)
        space.deviceFactory = { active }
        assertTrue(bridge.initDeviceForLocations("session", ""))
        every<AsyncLocalState?> { detached.asyncLocalState } returns null
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val target = ConnectLocation().apply { name = "Lyon" }
        bridge.connectTo(SdkLocationToken(target))
        assertSame(target, active.defaultLocation)
        verifyDeviceModes(active)
    }

    @Test
    fun `controls remain usable when local state disappears and resume persistence on recovery`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val saved = local
        space.asyncLocalState.localState = null
        verifyDeviceModes(device)
        bridge.connectBestAvailable()
        assertEquals(1, controller.bestAttempts)
        space.asyncLocalState.localState = saved
        verifyDeviceModes(device)
        assertEquals("always", saved.provideControlMode)
        assertEquals("all", saved.provideNetworkMode)
        assertEquals(3L, saved.provideMode)
    }

    private fun verifyDeviceModes(active: DeviceLocal) {
        bridge.setProvideControlMode(UrnetworkProvideControlMode.ALWAYS)
        bridge.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        assertEquals("always", active.provideControlMode)
        assertEquals("all", active.provideNetworkMode)
        assertEquals(3L, active.provideMode)
    }

    @Test
    fun `absent SDK counters read as zero then recover without recreating the controller`() = session {
        val active = spyk(DeviceLocal(networkSpace = space))
        val cv = spyk(ConnectViewController())
        active.controller = cv
        space.deviceFactory = { active }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        every<ConnectGrid?> { cv.grid } returns null
        every<WindowStatus?> { active.windowStatus } returns null
        assertEquals(0, bridge.peerCount())
        val initial = bridge.runtimeSnapshot()
        assertEquals(0, initial.peers)
        assertEquals(0L, initial.providerStateAdded)
        every { cv.grid } returns ConnectGrid(7)
        every { active.windowStatus } returns WindowStatus(4)
        assertEquals(7, bridge.peerCount())
        assertEquals(4L, bridge.runtimeSnapshot().providerStateAdded)
        assertFalse(bridge.runtimeSnapshot().tunnelStarted)
    }

    @Test
    fun `a missing country code does not erase the location name or imply best available`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val target = spyk(ConnectLocation())
        every<String?> { target.countryCode } returns null
        every<String?> { target.region } returns null
        every<String?> { target.city } returns null
        every<String?> { target.name } returns null
        controller.selectedLocation = target
        val listener = assertNotNull(controller.locationListener)
        val previous = local.connectLocation
        listener.selectedLocationChanged(target)
        assertSame(previous, local.connectLocation)
        every { target.name } returns "Lyon"
        listener.selectedLocationChanged(target)
        assertSame(target, local.connectLocation)
        val info = assertNotNull(bridge.selectedLocationInfo())
        assertEquals("Lyon", info.name)
        assertNull(info.countryCode)
        target.connectLocationId = ConnectLocationId().apply { bestAvailable = false }
        assertFalse(assertNotNull(bridge.selectedLocation()).bestAvailable)
        bridge.setPreferredLocation(UrnetworkLocationSelection.EMPTY)
        bridge.connectPreferredLocation()
        assertEquals(0, controller.bestAttempts)
    }

    @Test
    fun `device setter failures do not replace the live location or prevent another selection`() = session {
        val active = spyk(DeviceLocal(networkSpace = space))
        space.deviceFactory = { active }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val target = ConnectLocation().apply { name = "Rouen" }
        every { active.connectLocation = target } throws IllegalStateException("detached")
        every { active.defaultLocation = target } throws IllegalStateException("detached")
        bridge.connectTo(SdkLocationToken(target))
        assertSame(target, controller.requested)
        assertSame(target, local.connectLocation)
        assertSame(target, local.defaultLocation)
        val next = ConnectLocation().apply { name = "Lille" }
        bridge.connectTo(SdkLocationToken(next))
        assertSame(next, active.defaultLocation)
    }
}
