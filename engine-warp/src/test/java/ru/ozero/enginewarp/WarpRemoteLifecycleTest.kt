package ru.ozero.enginewarp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class WarpRemoteLifecycleTest {
    private val context = mockk<Context>(relaxed = true)
    private val component = ComponentName("ru.ozero.test", "WarpService")
    private val binder = mockk<IBinder>()
    private val process = mockk<IWarpEngineProcess>(relaxed = true)
    private val recipient = slot<IBinder.DeathRecipient>()
    private val connections = mutableListOf<ServiceConnection>()
    private var deaths = 0
    private val runtime = RemoteAwgRuntime(context, component) { deaths++ }

    init {
        every { context.bindService(any<Intent>(), capture(connections), any<Int>()) } answers {
            connections.last().onServiceConnected(component, binder)
            true
        }
        every { binder.queryLocalInterface(any()) } returns process
        justRun { binder.linkToDeath(capture(recipient), 0) }
        every { binder.unlinkToDeath(any(), 0) } returns true
        every { process.version() } returns "ready"
        every { process.startProxy(any(), any(), any(), any()) } returns 0
    }

    private fun start() = runtime.startProxy("wg", "ini", "dir", 2080) { true }

    @Test
    fun disconnectedLiveProxyCannotBeReportedStoppedForRetry() {
        assertEquals(0, start())
        connections.single().onServiceDisconnected(component)
        runtime.stopProxy()
        assertFalse(runtime.isStopConfirmed())
    }

    @Test
    fun deadBindingWithLiveTunCannotBeReportedStoppedForRetry() {
        val copy = mockk<ParcelFileDescriptor>(relaxed = true)
        every { process.turnOn(copy, "wg", "ini", "dir") } returns 17
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(19) } returns copy
            assertEquals(17, runtime.turnOn("wg", 19, "ini", "dir"))
        }
        connections.single().onBindingDied(component)
        runtime.turnOff(17)
        assertFalse(runtime.isStopConfirmed())
    }

    @Test
    fun disconnectBeforeAnyRemoteHandleDoesNotBlockRetry() {
        every { context.bindService(any<Intent>(), capture(connections), any<Int>()) } answers {
            connections.last().onServiceConnected(component, binder)
            connections.last().onServiceDisconnected(component)
            true
        }
        assertFailsWith<IllegalStateException> { start() }
        runtime.stopProxy()
        runtime.forceTerminate()
        assertTrue(runtime.isStopConfirmed())
    }

    @Test
    fun failedResetWithoutStartedProxyDoesNotClaimOwnership() {
        every { process.startProxy(any(), any(), any(), any()) } returns -1
        every { process.resetProxyGlobals() } throws IllegalStateException("reset")
        every { process.stopProxy() } throws IllegalStateException("stop")
        assertEquals(-1, start())
        runtime.resetProxyGlobals()
        runtime.stopProxy()
        assertTrue(runtime.isStopConfirmed())
    }

    @Test
    fun successfulStopAndConfirmedProcessDeathReleaseOwnership() {
        assertEquals(0, start())
        runtime.stopProxy()
        assertTrue(runtime.isStopConfirmed())
        assertEquals(0, start())
        recipient.captured.binderDied()
        runtime.stopProxy()
        assertTrue(runtime.isStopConfirmed())
    }

    @Test
    fun staleDeathAfterDisconnectCannotReleaseUnconfirmedOwner() {
        assertEquals(0, start())
        val oldDeath = recipient.captured
        connections.single().onServiceDisconnected(component)
        oldDeath.binderDied()
        assertFalse(runtime.isStopConfirmed())
    }

    @Test
    fun staleDeathDoesNotReleaseNewProxyOwner() {
        assertEquals(0, start())
        val oldDeath = recipient.captured
        runtime.stopProxy()
        runtime.close()
        assertEquals(0, start())
        oldDeath.binderDied()
        assertFalse(runtime.isStopConfirmed())
        runtime.stopProxy()
        assertTrue(runtime.isStopConfirmed())
    }

    @Test
    fun combinedStartTransfersSocketsAndClosesOnlyTheTemporaryTunCopy() {
        val copy = mockk<ParcelFileDescriptor>(relaxed = true)
        val v4 = mockk<ParcelFileDescriptor> { every { detachFd() } returns 41 }
        val v6 = mockk<ParcelFileDescriptor> { every { detachFd() } returns 61 }
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(17) } returns copy
            every { process.turnOnAndGetSockets(copy, "wg", "ini", "dir") } returnsMany listOf(
                WarpTurnOnResult(0, v4, v6),
                WarpTurnOnResult(-1, null, null),
            )
            assertEquals(AwgTurnOnResult(0, 41, 61), runtime.turnOnAndGetSockets("wg", 17, "ini", "dir"))
            runtime.turnOff(0)
            assertEquals(AwgTurnOnResult(-1, -1, -1), runtime.turnOnAndGetSockets("wg", 17, "ini", "dir"))
            verify(exactly = 2) { copy.close() }
            verify(exactly = 1) { v4.detachFd() }
            verify(exactly = 1) { v6.detachFd() }
            verify(exactly = 1) { process.turnOff(0) }
        }
        runtime.close()
        assertEquals(1, connections.size)
        verify(exactly = 1) { context.unbindService(connections.single()) }
    }

    @Test
    fun bothStartPathsReleaseCopiesEvenWhenRemoteAndCloseThrow() {
        val copy = mockk<ParcelFileDescriptor>()
        every { copy.close() } throws IllegalStateException("closing")
        every { process.turnOn(copy, any(), any(), any()) } throws IllegalArgumentException("single")
        every { process.turnOnAndGetSockets(copy, any(), any(), any()) } throws IllegalArgumentException("combined")
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(18) } returns copy
            val single = assertFailsWith<IllegalArgumentException> { runtime.turnOn("wg", 18, "ini", "dir") }
            val combined = assertFailsWith<IllegalArgumentException> {
                runtime.turnOnAndGetSockets("wg", 18, "ini", "dir")
            }
            assertEquals("single", single.message)
            assertEquals("combined", combined.message)
            verify(exactly = 2) { copy.close() }
        }
        runtime.close()
        assertEquals("disconnected", runtime.version())
    }

    @Test
    fun separateSocketsDetachOnSuccessAndDisappearAfterProcessDeath() {
        assertEquals(-1, runtime.getSocketV4(0))
        assertEquals(-1, runtime.getSocketV6(0))
        val copy = mockk<ParcelFileDescriptor>(relaxed = true)
        every { process.turnOn(copy, "wg", "ini", "dir") } returns 0
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(19) } returns copy
            assertEquals(0, runtime.turnOn("wg", 19, "ini", "dir"))
            verify(exactly = 1) { copy.close() }
        }
        val four = mockk<ParcelFileDescriptor> { every { detachFd() } returns 4 }
        val six = mockk<ParcelFileDescriptor> { every { detachFd() } returns 6 }
        every { process.socketV4Fd(0) } returns four
        every { process.socketV6Fd(0) } returns six
        assertEquals(4, runtime.getSocketV4(0))
        assertEquals(6, runtime.getSocketV6(0))
        every { process.socketV4Fd(0) } throws IllegalStateException()
        every { process.socketV6Fd(0) } throws IllegalStateException()
        assertEquals(-1, runtime.getSocketV4(0))
        assertEquals(-1, runtime.getSocketV6(0))

        recipient.captured.binderDied()
        assertEquals(1, deaths)
        assertEquals("disconnected", runtime.version())
        runtime.turnOff(0)
        runtime.stopProxy()
        runtime.resetProxyGlobals()
        verify(exactly = 0) { process.turnOff(any()) }
        verify(exactly = 0) { process.stopProxy() }
        verify(exactly = 0) { process.resetProxyGlobals() }
        assertEquals(0, start())
        assertEquals(2, connections.size)
        assertEquals("ready", runtime.version())
        runtime.close()
        verify(exactly = 2) { context.unbindService(any()) }
    }

    @Test
    fun failingCleanupDoesNotKeepDeadRuntimeOrPreventRebind() {
        every { context.startForegroundService(any()) } throws SecurityException()
        every { binder.linkToDeath(any(), 0) } throws IllegalStateException()
        every { binder.unlinkToDeath(any(), 0) } throws IllegalStateException()
        every { process.version() } throws IllegalStateException()
        every { process.resetProxyGlobals() } throws IllegalStateException()
        every { process.stopProxy() } throws IllegalStateException()
        every { process.turnOff(3) } throws IllegalStateException()
        every { process.forceTerminate() } throws IllegalStateException()
        every { context.unbindService(any()) } throws IllegalArgumentException()
        every { context.stopService(any()) } throws SecurityException()
        assertEquals(0, start())
        assertEquals("error", runtime.version())
        runtime.resetProxyGlobals()
        runtime.stopProxy()
        runtime.turnOff(3)
        runtime.forceTerminate()
        assertFalse(runtime.isStopConfirmed())
        assertEquals("disconnected", runtime.version())
        verifyOrder {
            process.resetProxyGlobals()
            process.stopProxy()
            process.turnOff(3)
            binder.unlinkToDeath(any(), 0)
            process.forceTerminate()
            context.unbindService(any())
            context.stopService(any())
        }
        assertEquals(0, start())
        runtime.close()
        assertEquals(2, connections.size)
        assertEquals("disconnected", runtime.version())
    }

    @Test
    fun disconnectBeforeBindingReturnsFailsImmediatelyAndNextSessionCanStart() {
        every { context.bindService(any<Intent>(), capture(connections), any<Int>()) } answers {
            val connection = connections.last()
            connection.onServiceConnected(component, binder)
            if (connections.size == 1) connection.onServiceDisconnected(component)
            true
        }
        assertFailsWith<IllegalStateException> { start() }
        assertEquals(1, deaths)
        verify(exactly = 1) { context.unbindService(connections.first()) }
        assertEquals(0, start())
        assertEquals(2, connections.size)
        runtime.close()
        assertEquals("disconnected", runtime.version())
    }

    @Test
    @Config(sdk = [24])
    fun legacyServiceStartAndRepeatedCloseUseOnlyOneBinding() {
        assertEquals(0, start())
        verify(exactly = 1) {
            context.startService(
                match { it.component == component && it.action == WarpEngineServiceActions.START_SESSION },
            )
        }
        runtime.close()
        runtime.close()
        runtime.forceTerminate()
        verify(exactly = 1) { context.unbindService(connections.single()) }
        verify(exactly = 1) { binder.unlinkToDeath(recipient.captured, 0) }
        verify(exactly = 0) { process.forceTerminate() }
        assertEquals("disconnected", runtime.version())
    }

    @Test
    fun deathNotificationAfterCloseCannotReleaseConnectionTwice() {
        assertEquals(0, start())
        val staleRecipient = recipient.captured
        val staleConnection = connections.single()
        runtime.close()
        staleRecipient.binderDied()
        staleConnection.onBindingDied(component)
        verify(exactly = 1) { context.unbindService(staleConnection) }
        assertEquals("disconnected", runtime.version())
        assertEquals(0, start())
        assertEquals("ready", runtime.version())
        runtime.close()
    }

    @Test
    fun interruptedConnectionWaitReleasesStaleBindingBeforeRetry() {
        every { context.bindService(any<Intent>(), capture(connections), any<Int>()) } answers {
            if (connections.size == 1) {
                Thread.currentThread().interrupt()
            } else {
                connections.last().onServiceConnected(component, binder)
            }
            true
        }
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val caller = Thread {
            failure.set(runCatching { start() }.exceptionOrNull())
        }
        caller.start()
        caller.join(5_000)
        assertIs<InterruptedException>(failure.get())
        assertEquals(0, start())
        assertEquals(2, connections.size)
        verify(exactly = 1) { context.unbindService(connections.first()) }
        assertEquals("ready", runtime.version())
        runtime.close()
    }

    @Test
    fun missingRemoteVersionFallsBackWithoutDroppingUsableConnection() {
        every { process.version() } returns null
        assertEquals(0, start())
        assertEquals("disconnected", runtime.version())
        every { process.version() } returns "recovered"
        assertEquals("recovered", runtime.version())
        assertEquals(1, connections.size)
        runtime.close()
    }

    @Test
    fun silentBindingTimesOutAndRetryOwnsOnlyTheFreshConnection() {
        every { context.bindService(any<Intent>(), capture(connections), any<Int>()) } answers {
            if (connections.size > 1) connections.last().onServiceConnected(component, binder)
            true
        }
        val error = assertFailsWith<IllegalStateException> { start() }
        assertEquals("WarpEngineService connect timeout after 5s", error.message)
        assertEquals("disconnected", runtime.version())
        verify(exactly = 1) { context.unbindService(connections.single()) }
        verify(exactly = 0) { process.startProxy(any(), any(), any(), any()) }

        assertEquals(0, start())
        assertEquals(2, connections.size)
        runtime.close()
        verify(exactly = 1) { context.unbindService(connections.first()) }
        verify(exactly = 1) { context.unbindService(connections.last()) }
    }
}
