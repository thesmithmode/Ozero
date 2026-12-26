package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsPacketBrokerClientTest {
    @Test
    fun `packet startup reports fixed stages without changing the lease`() {
        val events = mutableListOf<String>()
        val stages = mutableListOf<String>()
        val client = WindowsNetworkBrokerClient { Pipe(events) }
        val packet = client.startPacketSession(WindowsPacketTunnelKind.FPTN, onStage = { stages.add(it) }) {
            Channel(events)
        }
        packet.lease.close()
        assertEquals(
            listOf(
                "control-open-started", "control-open-completed", "service-start-requested",
                "service-start-accepted", "data-open-started", "data-open-completed", "device-ready",
            ),
            stages,
        )
    }

    @Test
    fun `packet and route lease share control pipe until routes and data are stopped`() {
        val events = mutableListOf<String>()
        val pipe = Pipe(events)
        val client = WindowsNetworkBrokerClient { pipe }
        val channel = Channel(events)
        val packet = client.startPacketSession(WindowsPacketTunnelKind.URNETWORK) { channel }
        val route = client.activate(plan())
        assertThrows(IllegalStateException::class.java) { packet.lease.close() }
        route.close()
        assertEquals(0, pipe.closes)
        packet.lease.close()
        assertEquals(1, pipe.closes)
        assertEquals(
            listOf(
                "start-packet", "start-route", "stop-route", "data-close", "data-release", "stop-packet", "pipe-close",
            ),
            events,
        )
    }

    @Test
    fun `failed network startup cleans packet data and confirms packet stop on a new pipe`() {
        val events = mutableListOf<String>()
        val original = Pipe(events).apply { failRouteStart = true }
        val recovery = Pipe(events)
        val pipes = ArrayDeque(listOf(original, recovery))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val packet = client.startPacketSession(WindowsPacketTunnelKind.FPTN) { Channel(events) }
        assertThrows(RouteConfigurationException::class.java) { client.activate(plan()) }
        packet.lease.close()
        assertEquals(
            listOf(
                "start-packet", "start-route", "pipe-close", "data-close", "data-release", "stop-packet", "pipe-close",
            ),
            events,
        )
    }

    @Test
    fun `failed data setup retains cleanup and allows retry without abandoning packet lease`() {
        val events = mutableListOf<String>()
        val pipe = Pipe(events)
        val client = WindowsNetworkBrokerClient { pipe }
        var attempts = 0
        val failure = assertThrows(RouteConfigurationException::class.java) {
            client.startPacketSession(WindowsPacketTunnelKind.FPTN) {
                throw WindowsPacketStartFailure(
                    AutoCloseable {
                        attempts++
                        if (attempts == 1) error("busy")
                    },
                    IllegalStateException("data"),
                )
            }
        }
        assertNotNull(failure.pendingCleanup)
        failure.pendingCleanup!!.close()
        assertEquals(2, attempts)
        assertEquals(listOf("start-packet", "stop-packet", "pipe-close"), events)
    }

    @Test
    fun `failed native handover releases packet data and lease`() {
        val events = mutableListOf<String>()
        val pipe = Pipe(events)
        val denied = IllegalStateException("handover denied")
        val handover = object : WindowsBrokerHandover {
            override fun <T> run(consent: Boolean, onStage: (String) -> Unit, start: () -> T): T = throw denied
        }
        val client = WindowsNetworkBrokerClient(nativeHandoverEnabled = true, handover = handover) { pipe }
        val packet = client.startPacketSession(WindowsPacketTunnelKind.URNETWORK) { Channel(events) }
        assertEquals(denied, assertThrows(IllegalStateException::class.java) { client.activate(plan()) })
        packet.lease.close()
        assertEquals(listOf("start-packet", "data-close", "data-release", "stop-packet", "pipe-close"), events)
    }

    @Test
    fun `packet stop RPC failure retries on a new pipe and clears active ownership`() {
        val events = mutableListOf<String>()
        val original = Pipe(events).apply { failPacketStop = true }
        val recovery = Pipe(events)
        val next = Pipe(events)
        val pipes = ArrayDeque(listOf(original, recovery, next))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val first = client.startPacketSession(WindowsPacketTunnelKind.FPTN) { Channel(events) }
        assertThrows(IllegalStateException::class.java) { first.lease.close() }
        first.lease.close()
        val second = client.startPacketSession(WindowsPacketTunnelKind.FPTN) { Channel(events) }
        second.lease.close()
        assertEquals(1, original.closes)
        assertEquals(1, recovery.closes)
        assertEquals(1, next.closes)
    }

    @Test
    fun `failed data cleanup keeps the lease and defers service stop until retry`() {
        val events = mutableListOf<String>()
        val client = WindowsNetworkBrokerClient { Pipe(events) }
        val channel = Channel(events).apply { failClose = true }
        val first = client.startPacketSession(WindowsPacketTunnelKind.FPTN) { channel }
        assertThrows(IllegalStateException::class.java) { first.lease.close() }
        assertEquals(listOf("start-packet", "data-close-failed"), events)
        assertThrows(IllegalStateException::class.java) {
            client.startPacketSession(WindowsPacketTunnelKind.URNETWORK) { Channel(events) }
        }
        channel.failClose = false
        first.lease.close()
        assertEquals(
            listOf("start-packet", "data-close-failed", "data-close", "data-release", "stop-packet", "pipe-close"),
            events,
        )
    }

    @Test
    fun `confirmed packet stop is not repeated if releasing the control pipe fails`() {
        val events = mutableListOf<String>()
        val pipe = Pipe(events).apply { failClose = true }
        val client = WindowsNetworkBrokerClient { pipe }
        val first = client.startPacketSession(WindowsPacketTunnelKind.FPTN) { Channel(events) }
        assertThrows(IllegalStateException::class.java) { first.lease.close() }
        assertThrows(IllegalStateException::class.java) {
            client.startPacketSession(WindowsPacketTunnelKind.URNETWORK) { Channel(events) }
        }
        pipe.failClose = false
        first.lease.close()
        assertEquals(1, events.count { it == "stop-packet" })
        assertEquals(2, pipe.closes)
    }

    @Test
    fun `stalled packet health cancels the shared pipe and stop reconnects for cleanup`() {
        val events = mutableListOf<String>()
        val original = StalledHealthPipe(events)
        val recovery = Pipe(events)
        val pipes = ArrayDeque<WindowsNetworkBrokerTransport>(listOf(original, recovery))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val packet = client.startPacketSession(WindowsPacketTunnelKind.FPTN) { Channel(events) }
        val lease = packet.lease as WindowsBrokerPacketLease
        val executor = Executors.newFixedThreadPool(2)
        try {
            val health = executor.submit { lease.healthCheck(2_000) }
            assertTrue(original.entered.await(5, TimeUnit.SECONDS))
            val activationEntered = CountDownLatch(1)
            val activation = executor.submit {
                activationEntered.countDown()
                client.activate(plan())
            }
            assertTrue(activationEntered.await(5, TimeUnit.SECONDS))
            val failure = assertThrows(ExecutionException::class.java) { health.get(8, TimeUnit.SECONDS) }
            assertTrue(failure.cause is TimeoutException)
            assertTrue(original.cancels >= 1)
            assertEquals(1, original.closes)
            assertThrows(IllegalStateException::class.java) { lease.healthCheck(2_000) }
            assertThrows(IllegalStateException::class.java) { lease.borrow() }
            val routeFailure = assertThrows(ExecutionException::class.java) { activation.get(5, TimeUnit.SECONDS) }
            assertTrue(routeFailure.cause is IllegalStateException)
            assertEquals(1, original.healthRequests)
            packet.lease.close()
            assertEquals(1, recovery.closes)
            assertEquals(1, events.count { it == "stop-packet" })
        } finally {
            original.release.countDown()
            executor.shutdownNow()
        }
    }

    private fun plan() = RoutePlan(
        interfaceName = "ozero-fptn",
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    private class Pipe(private val events: MutableList<String>) : WindowsNetworkBrokerTransport {
        var closes = 0
        var failRouteStart = false
        var failPacketStop = false
        var failClose = false
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request) = exchange(request) {}
        override fun exchange(
            request: WindowsNetworkBrokerProtocol.Request,
            onStage: (String) -> Unit,
        ): WindowsNetworkBrokerProtocol.Response {
            when (request) {
                is WindowsNetworkBrokerProtocol.Request.StartPacket -> events += "start-packet"
                is WindowsNetworkBrokerProtocol.Request.Start -> {
                    events += "start-route"
                    if (failRouteStart) error("route failed")
                }
                is WindowsNetworkBrokerProtocol.Request.Stop -> events += "stop-route"
                is WindowsNetworkBrokerProtocol.Request.StopPacket -> {
                    events += "stop-packet"
                    if (failPacketStop) error("stop failed")
                }
                else -> error("Unexpected broker request")
            }
            return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
        }
        override fun close() {
            closes++
            events += "pipe-close"
            if (failClose) error("control close failed")
        }
    }

    private class StalledHealthPipe(private val events: MutableList<String>) :
        WindowsNetworkBrokerTransport, WindowsCancellableBrokerPipe {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var cancels = 0
        var closes = 0
        var healthRequests = 0

        override fun exchange(request: WindowsNetworkBrokerProtocol.Request) = exchange(request) {}

        override fun exchange(
            request: WindowsNetworkBrokerProtocol.Request,
            onStage: (String) -> Unit,
        ): WindowsNetworkBrokerProtocol.Response {
            if (request is WindowsNetworkBrokerProtocol.Request.Health) {
                healthRequests++
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                error("health cancelled")
            }
            events += "start-packet"
            return WindowsNetworkBrokerProtocol.Response(request.requestId, ok = true)
        }

        override fun cancelPendingIo() {
            cancels++
            release.countDown()
        }

        override fun close() {
            closes++
        }
    }

    private class Channel(private val events: MutableList<String>) : WindowsPacketClientChannel {
        private val inbound = PipedInputStream()
        private val peer = PipedOutputStream(inbound)
        override val input = DataInputStream(inbound)
        override val output = DataOutputStream(ByteArrayOutputStream())
        private var aborted = false
        private var released = false
        var failClose = false
        override fun close() {
            if (aborted) return
            if (failClose) {
                events += "data-close-failed"
                error("data close failed")
            }
            peer.close()
            input.close()
            events += "data-close"
            aborted = true
        }
        override fun release() {
            if (!released) {
                events += "data-release"
                released = true
            }
        }
    }
}
