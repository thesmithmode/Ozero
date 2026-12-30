package ru.ozero.engineurnetwork

import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.Sub
import io.mockk.every
import io.mockk.spyk
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Test

internal class UrnetworkBridgePartialSessionTest : UrnetworkBridgeFixture() {
    @Suppress("UNCHECKED_CAST")
    private fun <T> reference(name: String): AtomicReference<T?> {
        val field = RealUrnetworkSdkBridge::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(bridge) as AtomicReference<T?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> stateReference(name: String): AtomicReference<T?> {
        val state = RealUrnetworkSdkBridge::class.java.getDeclaredField("state")
            .apply { isAccessible = true }.get(bridge)
        return state.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(state) as AtomicReference<T?>
    }

    private suspend fun whileDetached(name: String, block: suspend () -> Unit) {
        val ref = reference<Any>(name)
        val saved = assertNotNull(ref.getAndSet(null))
        try {
            block()
        } finally {
            assertTrue(ref.compareAndSet(null, saved))
        }
    }

    @Test
    fun `controller loss prevents requests and attachment until the controller returns`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val target = ConnectLocation().apply { countryCode = "FR" }
        controller.selectedLocation = target
        controller.connectionStatus = "connected"
        controller.grid.windowCurrentSize = 9
        val previous = local.connectLocation
        bridge.setPreferredLocation(UrnetworkLocationSelection("FR", null, null))
        whileDetached("connectVcRef") {
            bridge.connectTo(SdkLocationToken(target))
            bridge.connectPreferredLocation()
            bridge.connectBestAvailable()
            assertNull(bridge.selectedLocation())
            assertNull(bridge.selectedLocationInfo())
            assertNull(bridge.connectionStatus())
            assertEquals(0, bridge.peerCount())
            assertEquals(UrnetworkSdkBridge.RuntimeSnapshot(), bridge.runtimeSnapshot())
            assertEquals(
                UrnetworkSdkBridge.AttachResult.Failed("ConnectViewController not initialised - call start() first"),
                bridge.attachTun(42),
            )
            assertNull(controller.requested)
            assertEquals(0, controller.bestAttempts)
            assertSame(previous, local.connectLocation)
            assertNull(device.loop)
        }
        assertEquals(9, bridge.peerCount())
        assertEquals("connected", bridge.connectionStatus())
        assertEquals("FR", bridge.selectedLocationInfo()?.countryCode)
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachRelayTun(43))
    }

    @Test
    fun `missing device keeps controller routing independent of device policy and persistence`() = session {
        assertTrue(bridge.isProvidePaused())
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        bridge.setProvidePaused(false)
        val original = local.connectLocation
        bridge.setProvideControlMode(UrnetworkProvideControlMode.AUTO)
        val policy = local.provideControlMode
        val network = local.provideNetworkMode
        val target = ConnectLocation().apply { name = "Lille" }
        bridge.setPreferredLocation(UrnetworkLocationSelection("FR", null, "Lille"))
        whileDetached("deviceRef") {
            assertFalse(bridge.isDeviceAvailable())
            assertNull(bridge.openLocationsViewController())
            assertNull(bridge.fetchSubscriptionBalance())
            bridge.fetchTransferStats()
            bridge.setProvidePaused(true)
            bridge.setProvideControlMode(UrnetworkProvideControlMode.ALWAYS)
            bridge.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
            bridge.applyPerformanceProfile(UrnetworkWindowType.SPEED, true, false)
            assertTrue(bridge.isProvidePaused())
            assertFalse(device.providePaused)
            assertEquals(policy, local.provideControlMode)
            assertEquals(network, local.provideNetworkMode)
            bridge.connectPreferredLocation()
            assertEquals(UrnetworkSdkBridge.RuntimeSnapshot(), bridge.runtimeSnapshot())
            assertEquals(
                UrnetworkSdkBridge.AttachResult.Failed("DeviceLocal not initialised - call start() first"),
                bridge.attachRelayTun(41),
            )
            bridge.connectTo(SdkLocationToken(target))
            assertSame(target, controller.requested)
            assertSame(original, local.connectLocation)
            assertTrue(bridge.runtimeSnapshot().connectIssued)
        }
        assertFalse(bridge.isProvidePaused())
        bridge.connectTo(SdkLocationToken(target))
        assertSame(target, device.defaultLocation)
        assertSame(target, local.connectLocation)
    }

    @Test
    fun `stale subscriptions cannot block new listeners or shutdown after completed jobs`() = session {
        val closed = mutableListOf<String>()
        fun stale(label: String) = Sub {
            closed += label
            error("already detached")
        }
        stateReference<Sub>("connectionStatusSubRef").set(stale("status"))
        stateReference<Sub>("selectedLocationSubRef").set(stale("location"))
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(listOf("status", "location"), closed)
        val active = controller
        val target = ConnectLocation().apply { countryCode = "DE" }
        active.selectedLocation = target
        assertNotNull(active.locationListener).selectedLocationChanged(target)
        assertSame(target, local.connectLocation)
        active.connectionStatus = "connected"
        assertNotNull(active.statusListener).connectionStatusChanged()
        assertEquals("connected", bridge.connectionStatus())
        val completed = Job().apply { complete() }
        val cancelled = Job().apply { cancel() }
        reference<Job>("startJobRef").set(completed)
        reference<Job>("attachJobRef").set(cancelled)
        bridge.stop()
        assertNull(active.statusListener)
        assertNull(active.locationListener)
        assertTrue(active.closed)
        assertTrue(completed.isCompleted && !completed.isCancelled)
        assertTrue(cancelled.isCancelled)
        assertNull(reference<Job>("startJobRef").get())
        assertNull(reference<Job>("attachJobRef").get())
    }

    @Test
    fun `selection refresh ignores a missing controller and recovers after a failed read`() = session {
        val locations = RealUrnetworkSdkBridge::class.java.getDeclaredField("locations")
            .apply { isAccessible = true }.get(bridge)
        val refresh = UrnetworkBridgeLocations::class.java.getDeclaredMethod(
            "refreshSelectedLocation",
            ConnectViewController::class.java,
        ).apply { isAccessible = true }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val previous = local.connectLocation
        refresh.invoke(locations, null)
        assertSame(previous, local.connectLocation)
        val transient = spyk(ConnectViewController())
        every { transient.selectedLocation } throws IllegalStateException("unavailable")
        refresh.invoke(locations, transient)
        assertSame(previous, local.connectLocation)
        val current = ConnectLocation().apply { countryCode = "CA" }
        every { transient.selectedLocation } returns current
        refresh.invoke(locations, transient)
        assertSame(current, local.connectLocation)
        assertSame(current, local.defaultLocation)
    }

    @Test
    fun `guarded operations skip inactive sessions and isolate a failed operation from later work`() = session {
        val control = RealUrnetworkSdkBridge::class.java.getDeclaredField("provideControl")
            .apply { isAccessible = true }.get(bridge)
        val method = UrnetworkProvideControl::class.java.getDeclaredMethod(
            "guardedRun",
            String::class.java,
            Function0::class.java,
        ).apply { isAccessible = true }
        val calls = mutableListOf<String>()
        fun run(label: String, fail: Boolean = false) {
            val action: () -> Unit = {
                calls += label
                check(!fail)
            }
            method.invoke(control, label, action)
        }
        run("before")
        assertTrue(calls.isEmpty())
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        run("rejected", true)
        run("accepted")
        bridge.stop()
        run("after")
        assertEquals(listOf("rejected", "accepted"), calls)
    }
}
