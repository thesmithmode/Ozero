package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsSharedBrokerPipeTest {
    @Test
    fun `network release keeps authenticated pipe alive until packet lease stops`() {
        val root = FakePipe()
        val shared = WindowsSharedBrokerPipe(root)
        val packet = shared.acquire()
        val network = shared.acquire()
        val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())
        network.exchange(request)
        network.close()
        assertEquals(0, root.closes)
        packet.exchange(request)
        packet.close()
        packet.close()
        assertEquals(1, root.closes)
        assertThrows(IllegalStateException::class.java) { shared.acquire() }
    }

    @Test
    fun `failure revokes every borrower and failed underlying close can be retried`() {
        val root = FakePipe().apply { closeFailures = 1 }
        val shared = WindowsSharedBrokerPipe(root)
        val packet = shared.acquire()
        val network = shared.acquire()
        val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())
        assertThrows(IllegalStateException::class.java) { network.abort() }
        assertThrows(IllegalStateException::class.java) { packet.exchange(request) }
        assertThrows(IllegalStateException::class.java) { shared.acquire() }
        network.abort()
        network.close()
        packet.close()
        assertEquals(2, root.closes)
    }

    @Test
    fun `abort cancels a blocked RPC without closing its handle before the RPC exits`() {
        val root = BlockingPipe()
        val shared = WindowsSharedBrokerPipe(root)
        val packet = shared.acquire()
        val network = shared.acquire()
        val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit { network.exchange(request) }
            assertTrue(root.entered.await(5, TimeUnit.SECONDS))
            val queued = executor.submit { packet.exchange(request) }
            assertThrows(IllegalStateException::class.java) { network.close() }
            packet.abort()
            assertThrows(ExecutionException::class.java) { first.get(5, TimeUnit.SECONDS) }
            assertThrows(ExecutionException::class.java) { queued.get(5, TimeUnit.SECONDS) }
            assertTrue(root.cancelCalls >= 2)
            assertEquals(1, root.exchangeCalls)
            assertEquals(1, root.closes)
            network.close()
            packet.close()
        } finally {
            root.release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent abort cannot close handle while cancellation is in progress`() {
        val root = AbortRacePipe()
        val shared = WindowsSharedBrokerPipe(root)
        val firstHandle = shared.acquire()
        val secondHandle = shared.acquire()
        val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID())
        val executor = Executors.newFixedThreadPool(3)
        try {
            val call = executor.submit { firstHandle.exchange(request) }
            assertTrue(root.readEntered.await(5, TimeUnit.SECONDS))
            val firstAbort = executor.submit { firstHandle.abort() }
            assertTrue(root.cancelEntered.await(5, TimeUnit.SECONDS))
            root.releaseRead.countDown()
            call.get(5, TimeUnit.SECONDS)
            val secondStarted = CountDownLatch(1)
            val secondAbort = executor.submit {
                secondStarted.countDown()
                secondHandle.abort()
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            assertEquals(0, root.closes)
            root.releaseCancel.countDown()
            firstAbort.get(5, TimeUnit.SECONDS)
            secondAbort.get(5, TimeUnit.SECONDS)
            assertEquals(1, root.closes)
            firstHandle.close()
            secondHandle.close()
        } finally {
            root.releaseRead.countDown()
            root.releaseCancel.countDown()
            executor.shutdownNow()
        }
    }

    private class AbortRacePipe : WindowsCancellableBrokerPipe {
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        private val inCancel = AtomicBoolean(false)
        var closes = 0
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response {
            readEntered.countDown()
            check(releaseRead.await(5, TimeUnit.SECONDS))
            return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
        }
        override fun cancelPendingIo() {
            inCancel.set(true)
            cancelEntered.countDown()
            try {
                check(releaseCancel.await(5, TimeUnit.SECONDS))
            } finally {
                inCancel.set(false)
            }
        }
        override fun close() {
            check(!inCancel.get()) { "Closed handle during cancellation" }
            closes++
        }
    }

    private class BlockingPipe : WindowsCancellableBrokerPipe {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val running = AtomicBoolean(false)
        var cancelCalls = 0
        var exchangeCalls = 0
        var closes = 0
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response {
            exchangeCalls++
            running.set(true)
            entered.countDown()
            try {
                check(release.await(5, TimeUnit.SECONDS))
                error("cancelled")
            } finally {
                running.set(false)
            }
        }
        override fun cancelPendingIo() {
            cancelCalls++
            // Simulates cancellation racing just before the synchronous native call starts.
            if (cancelCalls >= 2) release.countDown()
        }
        override fun close() {
            check(!running.get()) { "Underlying pipe closed during an RPC" }
            closes++
        }
    }

    private class FakePipe : WindowsBrokerPipe {
        var closes = 0
        var closeFailures = 0
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request) =
            WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
        override fun close() {
            closes++
            if (closeFailures > 0) {
                closeFailures--
                error("busy")
            }
        }
    }
}
