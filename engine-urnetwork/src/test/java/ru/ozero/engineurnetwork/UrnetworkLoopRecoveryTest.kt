package ru.ozero.engineurnetwork

import com.bringyour.sdk.ConnectViewController
import com.bringyour.sdk.DeviceLocal
import com.bringyour.sdk.IoLoop
import com.bringyour.sdk.IoLoopDoneCallback
import com.bringyour.sdk.Sdk
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class UrnetworkLoopRecoveryTest : UrnetworkBridgeFixture() {
    @Test
    fun `throwing loop creation remains unconfirmed until a late callback`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val callback = slot<IoLoopDoneCallback>()
        mockkStatic(Sdk::class) {
            every { Sdk.newIoLoop(device, 31, capture(callback)) } throws IllegalStateException("creation failed")
            assertIs<UrnetworkSdkBridge.AttachResult.Failed>(bridge.attachTun(31))
            bridge.stop()
            assertFalse(bridge.isStopConfirmed())
            callback.captured.ioLoopDone()
            assertTrue(bridge.isStopConfirmed())
        }
    }

    @Test
    fun `relay death permits consumer attachment on a fresh device without an intervening stop`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val retired = device
        val previous = controller
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachRelayTun(42))
        checkNotNull(retired.loop).close()
        assertFalse(bridge.isDeviceAvailable())
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertNotSame(retired, device)
        assertNull(previous.locationListener)
        assertNull(previous.statusListener)
        assertNull(retired.refreshListener)
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(43))
        assertEquals(1, controller.bestAttempts)
        assertTrue(bridge.runtimeSnapshot().tunnelStarted)
        bridge.stop()
        assertEquals(1, retired.closeCount)
        assertEquals(1, device.closeCount)
        assertEquals(listOf("io-loop-ended"), deaths)
    }

    @Test
    fun `location browsing after consumer death promotes only the replacement to relay`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(18))
        val retired = device
        checkNotNull(retired.loop).close()
        assertTrue(bridge.initDeviceForLocations("session", ""))
        val replacement = device
        assertNotSame(retired, replacement)
        assertFalse(bridge.isRunning())
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertSame(replacement, device)
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachRelayTun(19))
        assertEquals(19, checkNotNull(replacement.loop).fd)
        assertFalse(bridge.runtimeSnapshot().connectIssued)
        assertEquals(1, retired.closeCount)
    }

    @Test
    fun `late loop completion releases only the old device after a clean restart`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val retired = device
        val late = slot<IoLoopDoneCallback>()
        val oldLoop = mockk<IoLoop>(relaxed = true)
        mockkStatic(Sdk::class) {
            every { Sdk.newIoLoop(retired, 15, capture(late)) } returns oldLoop
            assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(15))
            bridge.stop()
            verify(exactly = 1) { oldLoop.close() }
            assertEquals(0, retired.closeCount)
        }
        space = UrnetworkRuntime.ensure(app)
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.AttachResult.Success, bridge.attachTun(16))
        late.captured.ioLoopDone()
        late.captured.ioLoopDone()
        assertEquals(1, retired.closeCount)
        assertTrue(bridge.isRunning())
        assertTrue(bridge.isDeviceAvailable())
        assertTrue(bridge.runtimeSnapshot().tunnelStarted)
        assertTrue(bridge.runtimeSnapshot().connectIssued)
        assertEquals(0, device.closeCount)
        assertTrue(deaths.isEmpty())
    }

    @Test
    fun `loop finishing before creation returns cannot publish a tunnel or issue a connect`() = session {
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val retired = device
        val previous = controller
        mockkStatic(Sdk::class) {
            every { Sdk.newIoLoop(retired, 33, any()) } answers {
                IoLoop(33, thirdArg()).also { it.close() }
            }
            assertIs<UrnetworkSdkBridge.AttachResult.Failed>(bridge.attachTun(33))
        }
        assertFalse(bridge.isRunning())
        assertFalse(retired.tunnelStarted)
        assertEquals(0, previous.bestAttempts)
        assertEquals(listOf("io-loop-ended"), deaths)
        bridge.stop()
        assertEquals(1, retired.closeCount)
    }

    @Test
    fun `consumer termination during the initial connection cannot publish success`() = session {
        val retired = DeviceLocal(networkSpace = space)
        retired.controller = object : ConnectViewController() {
            override fun connectBestAvailable() {
                checkNotNull(retired.loop).close()
            }
        }
        space.deviceFactory = { retired }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        assertEquals(UrnetworkSdkBridge.AttachResult.Failed("IoLoop ended during attach"), bridge.attachTun(34))
        assertEquals(1, retired.closeCount)
        assertEquals(listOf("io-loop-ended"), deaths)
        assertFalse(bridge.isRunning())
    }

    @Test
    fun `completion during tunnel activation blocks consumer connection and releases the device once`() = session {
        val retired = spyk(DeviceLocal(networkSpace = space))
        space.deviceFactory = { retired }
        assertEquals(UrnetworkSdkBridge.StartResult.Success, start())
        val previous = controller
        every { retired.tunnelStarted = true } answers { checkNotNull(retired.loop).close() }
        assertEquals(UrnetworkSdkBridge.AttachResult.Failed("IoLoop ended during attach"), bridge.attachTun(35))
        assertEquals(0, previous.bestAttempts)
        assertFalse(bridge.isRunning())
        bridge.stop()
        assertEquals(1, retired.closeCount)
        assertEquals(listOf("io-loop-ended"), deaths)
    }
}
