package ru.ozero.singboxprocess

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.ISingboxEngineProcess

class OperaTunBindingRollbackTest {
    private val context = mockk<Context>(relaxed = true)
    private val component = mockk<ComponentName>()
    private val binder = mockk<IBinder>()
    private val remote = mockk<ISingboxEngineProcess>(relaxed = true)
    private val bridge = OperaTunBridgeImpl(context)

    init {
        every { binder.isBinderAlive } returns true
        every { binder.queryLocalInterface(any()) } returns remote
        every { remote.runtimeRunning() } returns true
        every { remote.stopAndWait(any(), any()) } returns true
    }

    @Test
    fun `failed readiness and unbind exceptions release the owner and permit replacement`() = runTest {
        val connections = connectImmediately()
        every { remote.runtimeRunning() } throws IllegalStateException("service unavailable") andThen true
        every { context.unbindService(any()) } throws IllegalArgumentException("already unbound")
        mockkStatic(ParcelFileDescriptor::class) {
            val old = mockk<ParcelFileDescriptor>(relaxed = true)
            val next = mockk<ParcelFileDescriptor>(relaxed = true)
            every { ParcelFileDescriptor.fromFd(51) } returns old
            every { ParcelFileDescriptor.fromFd(52) } returns next
            assertFalse(bridge.start(51, "{}"))
            assertFalse(bridge.isRunning())
            verify(exactly = 1) { context.unbindService(connections.first()) }
            verify(exactly = 1) { remote.stopAndWait(any(), any()) }
            verify(exactly = 1) { old.close() }
            assertTrue(bridge.start(52, "{}"))
            assertTrue(bridge.isRunning())
            every { binder.isBinderAlive } returns false
            bridge.stop()
            bridge.stop()
            assertFalse(bridge.isRunning())
            assertEquals(2, connections.size)
            verify(exactly = 1) { context.unbindService(connections.last()) }
            verify(exactly = 1) { next.close() }
            verify(exactly = 1) { remote.stopAndWait(any(), any()) }
        }
    }

    @Test
    fun `permission denial before binding never unbinds and descriptor failure frees the retry binding`() = runTest {
        val denied = SecurityException("permission revoked")
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } throws denied
        assertSame(denied, assertFailsWith<SecurityException> { bridge.start(32, "{}") })
        verify(exactly = 0) { context.unbindService(any()) }
        val connections = connectImmediately()
        val failure = IOException("bad descriptor")
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(32) } throws failure
            assertSame(failure, assertFailsWith<IOException> { bridge.start(32, "{}") })
            assertFalse(bridge.isRunning())
            verify(exactly = 1) { context.unbindService(connections.single()) }
            verify(exactly = 0) { remote.startWithConfig(any(), any(), any(), any()) }
            verify(exactly = 0) { remote.stopAndWait(any(), any()) }
            val duplicate = mockk<ParcelFileDescriptor>(relaxed = true)
            every { ParcelFileDescriptor.fromFd(33) } returns duplicate
            assertTrue(bridge.start(33, "{}"))
            bridge.stop()
            assertEquals(2, connections.size)
            verify(exactly = 1) { context.unbindService(connections.last()) }
            verify(exactly = 1) { duplicate.close() }
            verify(exactly = 1) { remote.stopAndWait(any(), any()) }
        }
    }

    @Test
    fun `cancellation while waiting for bind ignores late delivery and leaves the next owner active`() = runTest {
        val waiting = CompletableDeferred<ServiceConnection>()
        every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
            waiting.complete(secondArg())
            true
        }
        val start = async { bridge.start(41, "{}") }
        val old = waiting.await()
        start.cancelAndJoin()
        verify(exactly = 1) { context.unbindService(old) }
        assertFalse(bridge.isRunning())

        val next = connectImmediately()
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(42) } returns mockk(relaxed = true)
            assertTrue(bridge.start(42, "{}"))
            old.onServiceConnected(component, binder)
            old.onBindingDied(component)
            assertTrue(bridge.isRunning())
            verify(exactly = 0) { context.unbindService(next.single()) }
            verify(exactly = 0) { ParcelFileDescriptor.fromFd(41) }
            bridge.stop()
            verify(exactly = 1) { context.unbindService(next.single()) }
            verify(exactly = 1) { remote.startWithConfig(any(), any(), any(), any()) }
        }
    }

    @Test
    fun `timed out readiness queries share the outstanding binder request`() = kotlinx.coroutines.runBlocking {
        connectImmediately()
        val shortBridge = OperaTunBridgeImpl(context, readinessRpcTimeoutMs = 100)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        mockkStatic(ParcelFileDescriptor::class) {
            every { ParcelFileDescriptor.fromFd(61) } returns mockk(relaxed = true)
            try {
                assertTrue(shortBridge.start(61, "{}"))
                every { remote.runtimeRunning() } answers {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    true
                }
                assertFalse(shortBridge.isRunning())
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertFalse(shortBridge.isRunning())
                verify(exactly = 2) { remote.runtimeRunning() }
            } finally {
                release.countDown()
                shortBridge.stop()
            }
        }
    }

    private fun connectImmediately(): List<ServiceConnection> {
        val connections = mutableListOf<ServiceConnection>()
        every { context.bindService(any<Intent>(), capture(connections), any<Int>()) } answers {
            secondArg<ServiceConnection>().onServiceConnected(component, binder)
            true
        }
        return connections
    }
}
