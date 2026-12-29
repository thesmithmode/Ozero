package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

class WindowsNetworkBrokerClientActivationMatrixTest {
    @Test
    fun `captured HEV verifier rejects a closed or replaced service lease`() {
        val first = RecordingTransport(tunnelInterfaceName = "ozero")
        val second = RecordingTransport(tunnelInterfaceName = "ozero")
        val pipes = ArrayDeque(listOf(first, second))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val original = client.startHevSession(hevRequest())
        val verifier = client.captureHevLeaseVerifier("ozero")
        assertEquals("ozero", verifier())
        original.close()
        val replacement = client.startHevSession(hevRequest())
        try {
            assertThrows(IllegalStateException::class.java) { verifier() }
            assertEquals("ozero", client.captureHevLeaseVerifier("ozero")())
            assertEquals(1, first.requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.VerifyLease>().size)
            assertEquals(1, second.requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.VerifyLease>().size)
        } finally {
            replacement.close()
        }
    }

    @Test
    fun `egress only WARP does not attempt native VPN handover even when enabled`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient(nativeHandoverEnabled = true) { pipe }
        val stages = mutableListOf<String>()

        client.startWarpSession(
            "[Interface]",
            bypassLan = false,
            egressOnly = true,
            consentHandover = false,
            onStage = { stages += it },
        ).close()

        assertEquals(listOf("StartWarp", "Stop"), pipe.requests.map { it::class.simpleName })
        assertTrue("native-handover-completed" in stages)
        assertTrue(stages.none { it.startsWith("ras-probe-") })
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `HEV polling continues after a healthy response until the service confirms exit`() {
        val polls = java.util.concurrent.atomic.AtomicInteger()
        val pipe = RecordingTransport().apply {
            health = { if (polls.incrementAndGet() == 1) null else 31 }
        }
        val client = WindowsNetworkBrokerClient { stage ->
            stage("service-identity-verified")
            pipe
        }

        client.startHevSession(hevRequest()).use { handle ->
            assertTrue(handle.awaitExit(5_000))
            assertEquals(31, handle.exitCodeOrNull())
            assertEquals(2, polls.get())
        }
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `normal HEV close lets an in-flight healthy poll finish before stop`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pipe = RecordingTransport().apply {
            health = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                null
            }
        }
        val client = WindowsNetworkBrokerClient { pipe }
        val handle = client.startHevSession(hevRequest())
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val closeStarted = CountDownLatch(1)
            val close = executor.submit {
                closeStarted.countDown()
                handle.close()
            }
            assertTrue(closeStarted.await(5, TimeUnit.SECONDS))
            release.countDown()
            close.get(5, TimeUnit.SECONDS)
            assertEquals(0, handle.onExit.toCompletableFuture().get(5, TimeUnit.SECONDS))
            assertEquals(1, pipe.closeCalls)
            assertEquals(1, pipe.requests.count { it is WindowsNetworkBrokerProtocol.Request.Stop })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `route activation starts and closes one broker lease`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { stages ->
            stages("wait-pipe-entered")
            pipe
        }

        val lease = client.activate(plan())
        lease.close()

        assertEquals(listOf("Start", "Stop"), pipe.requests.map { it::class.simpleName })
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `route activation rejects Linux marked and untyped WARP plans before opening pipe`() {
        val client = WindowsNetworkBrokerClient { error("Pipe must not open") }
        val marked = plan().copy(fwmark = 4)
        assertThrows(IllegalArgumentException::class.java) { client.activate(marked) }

        val warp = plan().copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozeroWarp", "149.154.175.50/32")))
        assertThrows(IllegalArgumentException::class.java) { client.activate(warp) }
    }

    @Test
    fun `route activation closes pipe and wraps protocol failure`() {
        val pipe = RecordingTransport(failure = IOException("service rejected start"))
        val client = WindowsNetworkBrokerClient { pipe }

        val failure = assertThrows(RouteConfigurationException::class.java) { client.activate(plan()) }

        assertEquals("Windows network service could not activate the route lease", failure.message)
        assertTrue(failure.cause is IOException)
        assertEquals(listOf("Start"), pipe.requests.map { it::class.simpleName })
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `active lease only accepts typed WARP policy attachment`() {
        val pipe = RecordingTransport()
        var opens = 0
        val client = WindowsNetworkBrokerClient {
            opens++
            pipe
        }
        val session = client.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)

        assertThrows(IllegalArgumentException::class.java) { client.activate(plan()) }
        val attached = client.activate(
            plan().copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozeroWarp", "149.154.175.50/32"))),
        )
        attached.close()
        session.close()

        assertEquals(1, opens)
        assertEquals(
            listOf("StartWarp", "AttachWarpPolicy", "DetachWarpPolicy", "Stop"),
            pipe.requests.map { it::class.simpleName },
        )
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `WARP start wraps request failure and closes pipe`() {
        val pipe = RecordingTransport(failure = IOException("start response lost"))
        val client = WindowsNetworkBrokerClient { pipe }

        val failure = assertThrows(RouteConfigurationException::class.java) {
            client.startWarpSession("[Interface]", bypassLan = true, egressOnly = false)
        }

        assertEquals("Windows network service could not start the WARP tunnel", failure.message)
        assertTrue(failure.cause is IOException)
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `WARP route lease accepts a typed policy attachment and detaches it before stop`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        val session = client.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)
        val attached = client.activate(
            plan().copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozeroWarp", "149.154.175.50/32"))),
        )

        attached.close()
        session.close()

        assertEquals(
            listOf("StartWarp", "AttachWarpPolicy", "DetachWarpPolicy", "Stop"),
            pipe.requests.map { it::class.simpleName },
        )
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `WARP start closes pipe when service omits tunnel identity`() {
        val pipe = RecordingTransport(tunnelInterfaceName = null)
        val client = WindowsNetworkBrokerClient { pipe }

        val failure = assertThrows(RouteConfigurationException::class.java) {
            client.startWarpSession("[Interface]", bypassLan = true, egressOnly = false)
        }

        assertEquals("Windows network service could not start the WARP tunnel", failure.message)
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `HEV start owns a service lease and health failure is observable`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        val handle = client.startHevSession(hevRequest())

        assertTrue(handle.ownsRoutePlan)
        assertTrue(handle.isAlive())
        handle.close()

        assertTrue(pipe.requests.any { it is WindowsNetworkBrokerProtocol.Request.StartHev })
        assertTrue(pipe.requests.any { it is WindowsNetworkBrokerProtocol.Request.Stop })
        assertEquals(1, pipe.closeCalls)

        val failedPipe = RecordingTransport(failure = IOException("request failed"))
        val failedClient = WindowsNetworkBrokerClient { failedPipe }
        val failure = assertThrows(RouteConfigurationException::class.java) {
            failedClient.startHevSession(hevRequest())
        }
        assertEquals("Windows network service could not start HEV", failure.message)
        assertEquals(1, failedPipe.closeCalls)
    }

    @Test
    fun `HEV timeout and interruption leave polling active until an exit code arrives`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        client.startHevSession(hevRequest()).use { handle ->
            assertEquals(null, handle.exitCodeOrNull())
            assertEquals(false, handle.awaitExit(0))
            assertThrows(IllegalArgumentException::class.java) { handle.awaitExit(-1) }
            try {
                Thread.currentThread().interrupt()
                val failure = assertThrows(IllegalStateException::class.java) { handle.awaitExit(5000) }
                assertTrue(failure.cause is InterruptedException)
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
            pipe.health = { 17 }
            assertEquals(false, handle.isAlive())
            assertTrue(handle.awaitExit(5000))
            assertEquals(17, handle.exitCodeOrNull())
            assertEquals(false, handle.isAlive())
        }
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `HEV status failure remains observable after close and permits a fresh lease`() {
        val cause = IOException("poll failed")
        val pipe = RecordingTransport().apply { health = { throw cause } }
        val recovery = RecordingTransport()
        val next = RecordingTransport()
        val pipes = ArrayDeque(listOf(pipe, recovery, next))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val request = hevRequest()
        val handle = client.startHevSession(request)
        handle.use {
            val failure = assertThrows(IllegalStateException::class.java) { it.awaitExit(5000) }
            assertEquals(cause, failure.cause)
        }
        val failure = assertThrows(IllegalStateException::class.java) { handle.exitCodeOrNull() }
        assertEquals(cause, failure.cause)
        client.activate(plan()).close()
        assertEquals(1, pipe.closeCalls)
        val stop = recovery.requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.Stop>().single()
        assertEquals(request.leaseId, stop.leaseId)
        assertEquals(1, recovery.closeCalls)
        assertEquals(1, next.closeCalls)
    }

    @Test
    fun `duplicate start cannot replace or close the active connection`() {
        val pipes = List(3) { RecordingTransport() }
        val available = ArrayDeque(pipes)
        val client = WindowsNetworkBrokerClient { available.removeFirst() }
        client.activate(plan()).use {
            assertThrows(RouteConfigurationException::class.java) { client.startHevSession(hevRequest()) }
            assertThrows(RouteConfigurationException::class.java) {
                client.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)
            }
            client.healthCheck()
            assertEquals(listOf(0, 0, 0), pipes.map { it.closeCalls })
        }
        assertEquals(listOf("Start", "Health", "Stop"), pipes.first().requests.map { it::class.simpleName })
        assertEquals(listOf(1, 0, 0), pipes.map { it.closeCalls })
    }

    @Test
    fun `concurrent startup is rejected before opening another pipe`() {
        val pipe = RecordingTransport()
        lateinit var client: WindowsNetworkBrokerClient
        var openings = 0
        client = WindowsNetworkBrokerClient {
            openings++
            assertThrows(RouteConfigurationException::class.java) { client.activate(plan()) }
            pipe
        }
        client.activate(plan()).use {
            client.healthCheck()
            assertEquals(1, openings)
            assertEquals(0, pipe.closeCalls)
        }
        assertEquals(1, pipe.closeCalls)
        assertEquals(listOf("Start", "Health", "Stop"), pipe.requests.map { it::class.simpleName })
    }

    @Test
    fun `busy broker rejects HEV and WARP before native handover`() {
        val pipe = RecordingTransport()
        var handovers = 0
        val handover = object : WindowsBrokerHandover {
            override fun <T> run(consent: Boolean, onStage: (String) -> Unit, start: () -> T): T {
                handovers++
                return start()
            }
        }
        val client = WindowsNetworkBrokerClient(nativeHandoverEnabled = true, handover = handover) { pipe }
        client.activate(plan()).use {
            assertEquals(1, handovers)
            assertThrows(RouteConfigurationException::class.java) { client.startHevSession(hevRequest()) }
            assertThrows(RouteConfigurationException::class.java) {
                client.startWarpSession("[Interface]", false, false, consentHandover = true)
            }
            assertEquals(1, handovers)
            assertEquals(0, pipe.closeCalls)
            client.healthCheck()
        }
        assertEquals(listOf("Start", "Health", "Stop"), pipe.requests.map { it::class.simpleName })
    }

    @Test
    fun `startup reservation excludes competing handover until activation completes`() {
        val pipe = RecordingTransport()
        lateinit var client: WindowsNetworkBrokerClient
        var handovers = 0
        val handover = object : WindowsBrokerHandover {
            override fun <T> run(consent: Boolean, onStage: (String) -> Unit, start: () -> T): T {
                handovers++
                assertThrows(RouteConfigurationException::class.java) { client.startHevSession(hevRequest()) }
                assertThrows(RouteConfigurationException::class.java) {
                    client.startWarpSession("[Interface]", false, false, consentHandover = true)
                }
                return start()
            }
        }
        client = WindowsNetworkBrokerClient(nativeHandoverEnabled = true, handover = handover) { pipe }
        client.activate(plan()).use {
            assertEquals(1, handovers)
            client.healthCheck()
        }
        assertEquals(listOf("Start", "Health", "Stop"), pipe.requests.map { it::class.simpleName })
    }

    @Test
    fun `closing lease blocks new operations and parent stop invalidates both child handles`() {
        val pipe = RecordingTransport()
        val client = WindowsNetworkBrokerClient { pipe }
        val flow = WindowsEgressGuard.WarpTelegramFlow("ozeroWarp", 12, "10.0.0.1", 50000, "149.154.175.50")
        assertThrows(IllegalStateException::class.java) { client.permitWarpTelegramFlow(flow) }
        val session = client.startWarpSession("[Interface]", bypassLan = false, egressOnly = true)
        val policy = plan().copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozeroWarp", "149.154.175.50/32")))
        val attachment = client.activate(policy)
        assertThrows(IllegalStateException::class.java) { client.activate(policy) }
        val permit = client.permitWarpTelegramFlow(flow)
        pipe.acceptStop = false
        assertThrows(RouteConfigurationException::class.java) { session.close() }
        assertThrows(IllegalStateException::class.java) { client.activate(policy) }
        assertThrows(IllegalStateException::class.java) { client.permitWarpTelegramFlow(flow) }
        assertThrows(IllegalStateException::class.java) { client.healthCheck() }
        pipe.acceptStop = true
        session.close()
        attachment.close()
        permit.close()
        assertEquals(
            listOf("StartWarp", "AttachWarpPolicy", "PermitWarpFlow", "Stop", "Stop"),
            pipe.requests.map { it::class.simpleName },
        )
        assertEquals(1, pipe.closeCalls)
    }

    @Test
    fun `rejected HEV stop retains ownership until confirmation and preserves observed process status`() {
        listOf(0, -1, Int.MAX_VALUE).forEach { status ->
            val pipe = RecordingTransport().apply { health = { status } }
            val replacement = RecordingTransport()
            val available = ArrayDeque(listOf(pipe, replacement))
            val client = WindowsNetworkBrokerClient { available.removeFirst() }
            val request = hevRequest()
            val handle = client.startHevSession(request)
            try {
                assertTrue(handle.awaitExit(5_000))
                pipe.acceptStop = false
                val failure = assertThrows(RouteConfigurationException::class.java) { handle.close() }
                assertTrue(failure.cause is DefinitiveWindowsBrokerStopRejection)
                assertEquals(0, pipe.closeCalls)
                assertThrows(IllegalStateException::class.java) { client.healthCheck() }
                assertEquals(status, handle.exitCodeOrNull())
            } finally {
                pipe.acceptStop = true
                handle.close()
            }

            handle.close()
            assertEquals(status, handle.onExit.toCompletableFuture().getNow(null))
            val stops = pipe.requests.filterIsInstance<WindowsNetworkBrokerProtocol.Request.Stop>()
            assertEquals(listOf(request.leaseId, request.leaseId), stops.map { it.leaseId })
            assertEquals(2, stops.map { it.requestId }.distinct().size)
            assertEquals(1, pipe.closeCalls)
            client.healthCheck()
            assertTrue(replacement.requests.single() is WindowsNetworkBrokerProtocol.Request.Health)
            assertEquals(1, replacement.closeCalls)
        }
    }

    @Test
    fun `protected HEV transfers before the handle closes and stop removes the guard`() {
        val first = RecordingTransport()
        val cleanup = RecordingTransport()
        val pipes = ArrayDeque(listOf(first, cleanup))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val guard = client.newAutoGuard()
        val request = hevRequest().copy(autoProtected = true)
        assertEquals(null, guard.beginStart(request.leaseId))
        val handle = client.startHevSession(request, guard)

        guard.transfer()
        handle.close()
        guard.close()

        assertEquals(listOf("StartHev", "TransferHevToGuard"), first.requests.map { it::class.simpleName })
        assertEquals(
            request.leaseId, (cleanup.requests.single() as WindowsNetworkBrokerProtocol.Request.StopHevGuard).leaseId,
        )
    }

    @Test
    fun `lost transfer response retries using the same lease id`() {
        val first = RecordingTransport()
        val retry = RecordingTransport()
        val cleanup = RecordingTransport()
        val pipes = ArrayDeque(listOf(first, retry, cleanup))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val guard = client.newAutoGuard()
        val request = hevRequest().copy(autoProtected = true)
        guard.beginStart(request.leaseId)
        val handle = client.startHevSession(request, guard)
        first.failure = IOException("response lost")
        assertThrows(IOException::class.java) { guard.transfer() }
        guard.transfer()
        handle.close()
        guard.close()
        assertEquals(
            request.leaseId,
            (retry.requests.single() as WindowsNetworkBrokerProtocol.Request.TransferHevToGuard).leaseId,
        )
        assertEquals(
            request.leaseId, (cleanup.requests.single() as WindowsNetworkBrokerProtocol.Request.StopHevGuard).leaseId,
        )
    }

    @Test
    fun `confirmed transfer can retry a failed pipe close without repeating the request`() {
        val first = RecordingTransport().apply { closeFailures = 1 }
        val cleanup = RecordingTransport()
        val pipes = ArrayDeque(listOf(first, cleanup))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val guard = client.newAutoGuard()
        val request = hevRequest().copy(autoProtected = true)
        guard.beginStart(request.leaseId)
        val handle = client.startHevSession(request, guard)
        assertThrows(IOException::class.java) { guard.transfer() }
        guard.transfer()
        handle.close()
        guard.close()
        assertEquals(1, first.requests.count { it is WindowsNetworkBrokerProtocol.Request.TransferHevToGuard })
        assertEquals(2, first.closeCalls)
        assertEquals(
            request.leaseId, (cleanup.requests.single() as WindowsNetworkBrokerProtocol.Request.StopHevGuard).leaseId,
        )
    }

    @Test
    fun `explicit stop can retire a pipe after confirmed transfer close failed`() {
        val first = RecordingTransport().apply { closeFailures = 1 }
        val stop = RecordingTransport()
        val cleanup = RecordingTransport()
        val pipes = ArrayDeque(listOf(first, stop, cleanup))
        val client = WindowsNetworkBrokerClient { pipes.removeFirst() }
        val guard = client.newAutoGuard()
        val request = hevRequest().copy(autoProtected = true)
        guard.beginStart(request.leaseId)
        val handle = client.startHevSession(request, guard)
        assertThrows(IOException::class.java) { guard.transfer() }
        guard.prepareStop()
        handle.close()
        guard.close()
        assertEquals(request.leaseId, (stop.requests.single() as WindowsNetworkBrokerProtocol.Request.Stop).leaseId)
        assertEquals(
            request.leaseId, (cleanup.requests.single() as WindowsNetworkBrokerProtocol.Request.StopHevGuard).leaseId,
        )
    }

    private fun plan() = RoutePlan(
        interfaceName = "ozero-policy",
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    private fun hevRequest() = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.randomUUID(),
        leaseId = UUID.randomUUID(),
        proxyHost = "127.0.0.1",
        proxyPort = 1080,
        interfaceName = "ozero",
        mtu = 1500,
        ipv4Address = "198.18.0.1",
        ipv6Address = "fc00::1",
        udpMode = true,
        wintunRingCapacityBytes = 4_194_304,
        startupGraceMillis = 250,
        routePlan = plan().copy(interfaceName = "ozero"),
    )
}
