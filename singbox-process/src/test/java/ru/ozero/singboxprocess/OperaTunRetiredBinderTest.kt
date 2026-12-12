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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import ru.ozero.enginesingbox.ISingboxEngineProcess

class OperaTunRetiredBinderTest {
    private val context = mockk<Context>(relaxed = true)
    private val component = mockk<ComponentName>()
    private val connections = mutableListOf<ServiceConnection>()
    private val oldBinder = mockk<IBinder>()
    private val nextBinder = mockk<IBinder>()
    private val oldRemote = mockk<ISingboxEngineProcess>(relaxed = true)
    private val nextRemote = mockk<ISingboxEngineProcess>(relaxed = true)
    private val release = CountDownLatch(1)
    private val entered = CountDownLatch(1)

    init {
        every { context.bindService(any<Intent>(), capture(connections), any<Int>()) } answers {
            val binder = if (connections.size == 1) oldBinder else nextBinder
            secondArg<ServiceConnection>().onServiceConnected(component, binder)
            true
        }
        every { oldBinder.queryLocalInterface(any()) } returns oldRemote
        every { nextBinder.queryLocalInterface(any()) } returns nextRemote
        every { oldBinder.isBinderAlive } returns true
        every { nextBinder.isBinderAlive } returns true
        every { oldRemote.runtimeRunning() } returns true
        every { nextRemote.runtimeRunning() } returns true
        every { nextRemote.stopAndWait(any(), any()) } returns true
    }

    @Test
    fun `a pending stop finishes during binder death detection without unbinding the next owner`() {
        every { oldRemote.stopAndWait(any(), any()) } answers {
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            false
        }
        val bridge = OperaTunBridgeImpl(context, stopRpcTimeoutMs = 100)
        checkHandoff(bridge, "pendingStop") {
            assertTrue(bridge.start(31, "{}"))
            bridge.stop()
        }
        verify(exactly = 1) { oldRemote.stopAndWait(any(), any()) }
    }

    @Test
    fun `an abandoned start finishes during binder death detection without probing a dead runtime`() {
        every { oldRemote.startWithConfig(any(), any(), any(), any()) } answers {
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
        }
        val bridge = OperaTunBridgeImpl(context, startRpcTimeoutMs = 500, abandonedCleanupTimeoutMs = 100)
        checkHandoff(bridge, "pendingStart") {
            assertFalse(bridge.start(31, "{}"))
        }
        verify(exactly = 0) { oldRemote.runtimeRunning() }
        verify(exactly = 0) { oldRemote.stopAndWait(any(), any()) }
    }

    private fun checkHandoff(bridge: OperaTunBridgeImpl, field: String, retire: suspend () -> Unit) = runBlocking {
        mockkStatic(ParcelFileDescriptor::class) {
            val oldFd = mockk<ParcelFileDescriptor>(relaxed = true)
            val newFd = mockk<ParcelFileDescriptor>(relaxed = true)
            every { ParcelFileDescriptor.fromFd(31) } returns oldFd
            every { ParcelFileDescriptor.fromFd(32) } returns newFd
            try {
                retire()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val finished = completionOf(bridge, field)
                every { oldBinder.isBinderAlive } answers {
                    // The abandoned start also checks liveness on its own cleanup thread.
                    if (release.count > 0) {
                        release.countDown()
                        runBlocking { withTimeout(5_000) { finished.await() } }
                    }
                    false
                }
                assertTrue(bridge.start(32, "{}"))
                assertTrue(finished.isCompleted)
                assertTrue(bridge.isRunning())
                assertEquals(2, connections.size)
                verify(exactly = 1) { context.unbindService(connections.first()) }
                verify(exactly = 0) { context.unbindService(connections.last()) }
                verify(exactly = 1) { oldFd.close() }
                verify(exactly = 1) { newFd.close() }
            } finally {
                release.countDown()
                bridge.stop()
            }
            verify(exactly = 1) { context.unbindService(connections.last()) }
            verify(exactly = 1) { nextRemote.stopAndWait(any(), any()) }
        }
    }

    // Observe the real worker's completion without forcing a pending state or guessing its duration.
    private fun completionOf(bridge: OperaTunBridgeImpl, field: String): Deferred<*> {
        val reference = bridge.javaClass.getDeclaredField(field).apply { isAccessible = true }
        val pending = requireNotNull((reference.get(bridge) as AtomicReference<*>).get())
        return pending.javaClass.getDeclaredField("finished").apply { isAccessible = true }.get(pending) as Deferred<*>
    }
}
