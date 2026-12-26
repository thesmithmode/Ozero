package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class WindowsBrokerHealthProbeTest {
    @Test
    fun `successful repeated checks reuse the same lease worker`() {
        val threads = mutableSetOf<Thread>()
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                threads += Thread.currentThread()
                return WindowsNetworkBrokerProtocol.Response(request.requestId, true)
            }
            override fun close() = Unit
        }
        WindowsBrokerHealthProbe().use { probe ->
            repeat(5) {
                probe.exchange(
                    pipe,
                    WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), UUID.randomUUID()),
                    5_000,
                )
            }
        }
        assertEquals(1, threads.size)
    }

    @Test
    fun `stalled active health revokes the old pipe and concurrent stop reconnects`() {
        val original = BlockingHealthPipe()
        val shared = WindowsSharedBrokerPipe(original)
        var recoveryStops = 0
        var recoveryCloses = 0
        val recovery = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                check(request is WindowsNetworkBrokerProtocol.Request.Stop)
                recoveryStops++
                return WindowsNetworkBrokerProtocol.Response(request.requestId, true)
            }
            override fun close() {
                recoveryCloses++
            }
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), shared.acquire(), UUID.randomUUID(), reconnect = { recovery },
        )
        val executor = Executors.newFixedThreadPool(2)
        try {
            val health = executor.submit { lease.healthCheck(2_000) }
            assertTrue(original.entered.await(5, TimeUnit.SECONDS))
            val stop = executor.submit { lease.close() }
            val failure = assertThrows(ExecutionException::class.java) { health.get(8, TimeUnit.SECONDS) }
            assertTrue(failure.cause is TimeoutException)
            stop.get(8, TimeUnit.SECONDS)
            assertTrue(original.cancelCount >= 1)
            assertEquals(1, original.closeCount)
            assertEquals(1, original.requests)
            assertEquals(1, recoveryStops)
            assertEquals(1, recoveryCloses)
            assertThrows(IllegalStateException::class.java) { lease.healthCheck(50) }
        } finally {
            original.release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `WARP health remains failed after lost pipe and ends quietly only after confirmed stop`() {
        var healthRequests = 0
        val original = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                healthRequests++
                throw IllegalStateException("lost pipe")
            }
            override fun close() = Unit
        }
        var stops = 0
        val recovery = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                check(request is WindowsNetworkBrokerProtocol.Request.Stop)
                stops++
                return WindowsNetworkBrokerProtocol.Response(request.requestId, true)
            }
            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(
            WindowsNetworkBrokerClient(), original, UUID.randomUUID(), reconnect = { recovery },
        )
        assertThrows(IllegalStateException::class.java) { lease.checkWarpHealth() }
        assertThrows(IllegalStateException::class.java) { lease.checkWarpHealth() }
        assertEquals(1, healthRequests)
        lease.close()
        lease.checkWarpHealth()
        assertEquals(1, stops)
    }

    @Test
    fun `late HEV poll failure cannot replace successful explicit stop`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(
                request: WindowsNetworkBrokerProtocol.Request,
            ): WindowsNetworkBrokerProtocol.Response {
                if (request is WindowsNetworkBrokerProtocol.Request.Stop) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                return WindowsNetworkBrokerProtocol.Response(request.requestId, true)
            }
            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(WindowsNetworkBrokerClient(), pipe, UUID.randomUUID())
        val handle = WindowsNetworkBrokerClient.BrokerHevProcessHandle(lease)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val close = executor.submit { handle.close() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            handle.recordHealthFailure(IllegalStateException("late poll"))
            assertFalse(handle.onExit.toCompletableFuture().isDone)
            release.countDown()
            close.get(5, TimeUnit.SECONDS)
            assertEquals(0, handle.onExit.toCompletableFuture().get(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `failed HEV stop stays unconfirmed until retry succeeds`() {
        var stopAccepted = false
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(request: WindowsNetworkBrokerProtocol.Request) =
                WindowsNetworkBrokerProtocol.Response(request.requestId, true)
            override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop) = stopAccepted
            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(WindowsNetworkBrokerClient(), pipe, UUID.randomUUID())
        val handle = WindowsNetworkBrokerClient.BrokerHevProcessHandle(lease)
        assertThrows(RouteConfigurationException::class.java) { handle.close() }
        handle.recordHealthFailure(IllegalStateException("late poll"))
        assertFalse(handle.onExit.toCompletableFuture().isDone)
        stopAccepted = true
        handle.close()
        assertEquals(0, handle.onExit.toCompletableFuture().get(5, TimeUnit.SECONDS))
    }

    @Test
    fun `HEV exit callback cannot deadlock concurrent close holding the proxy lock`() {
        val pipe = object : WindowsBrokerPipe {
            override fun exchange(request: WindowsNetworkBrokerProtocol.Request) =
                WindowsNetworkBrokerProtocol.Response(request.requestId, true)
            override fun close() = Unit
        }
        val lease = WindowsNetworkBrokerClient.BrokerLease(WindowsNetworkBrokerClient(), pipe, UUID.randomUUID())
        val handle = WindowsNetworkBrokerClient.BrokerHevProcessHandle(lease)
        val proxyLock = Any()
        val closeEntered = CountDownLatch(1)
        val callbackEntered = CountDownLatch(1)
        handle.onExit.whenComplete { _, _ ->
            callbackEntered.countDown()
            synchronized(proxyLock) { Unit }
        }
        val executor = Executors.newFixedThreadPool(2) { action ->
            Thread(action, "hev-close-race-test").apply { isDaemon = true }
        }
        try {
            val close = executor.submit {
                synchronized(proxyLock) {
                    closeEntered.countDown()
                    check(callbackEntered.await(5, TimeUnit.SECONDS))
                    handle.close()
                }
            }
            assertTrue(closeEntered.await(5, TimeUnit.SECONDS))
            val failure = executor.submit { handle.recordHealthFailure(IllegalStateException("poll failed")) }
            close.get(5, TimeUnit.SECONDS)
            failure.get(5, TimeUnit.SECONDS)
            assertThrows(ExecutionException::class.java) { handle.onExit.toCompletableFuture().get() }
        } finally {
            executor.shutdownNow()
        }
    }

    private class BlockingHealthPipe : WindowsCancellableBrokerPipe {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var requests = 0
        var cancelCount = 0
        var closeCount = 0

        override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response {
            requests++
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            error("cancelled")
        }

        override fun cancelPendingIo() {
            cancelCount++
            release.countDown()
        }

        override fun close() {
            closeCount++
        }
    }
}
