package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.localWarpSlot
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Request
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Response

/** Real broker frames, lease registry and handshake parser. Only native I/O and persistent state are local. */
class WindowsWarpBrokerLeaseIntegrationTest {
    private val owner = WindowsPipeCaller("S-1-5-21-1-2-3-1001", 1, 44, true)
    private val events = mutableListOf<String>()
    private val requests = mutableListOf<Request>()
    private val stages = mutableListOf<WindowsWarpStartupStage>()
    private val failures = mutableMapOf<String, Throwable>()
    private var stopped = false
    private var stale = false
    private var dropNextResponse = false
    private var cancelRead = false
    private var writeCount = 0

    private fun record(event: String) {
        events += event
        failures.remove(event)?.let { throw it }
    }

    private val journal = object : WindowsNetworkLeaseJournal, WindowsWarpTunnelJournal {
        override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = record("routes.pending")
        override fun markActive(leaseId: UUID) = record("routes.active")
        override fun clear(leaseId: UUID) = record("routes.clear")
        override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = record("warp.pending")
        override fun markWarpActive(leaseId: UUID) = record("warp.active")
        override fun clearWarp(leaseId: UUID) = record("warp.clear")
        override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = record("recover.orphan")
        override fun recordWarpStartupStage(stage: WindowsWarpStartupStage) {
            stages += stage
        }
    }

    private val routes = object : RouteConfigurator {
        override fun activate(plan: RoutePlan): AutoCloseable {
            record("routes.install")
            return AutoCloseable { record("routes.close") }
        }
    }

    private val tunnel = object : WindowsWarpTunnelBackend {
        override fun validateAndBuildPlan(
            configIni: String,
            tunnelName: String,
            bypassLan: Boolean,
            egressOnly: Boolean,
        ) = RoutePlan(
            interfaceName = tunnelName,
            fwmark = null,
            tunnelRoutes = if (egressOnly) emptyList() else listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
            egressOnly = egressOnly,
            bypassLan = bypassLan,
        )

        override fun install(configIni: String, tunnelName: String): AutoCloseable {
            record("warp.install")
            stopped = false
            return AutoCloseable {
                if (!stopped) {
                    record("warp.stop")
                    stopped = true
                }
            }
        }

        override fun recover(tunnelName: String) = record("warp.recover")

        override fun awaitHandshake(tunnelName: String, installedAt: Long): Boolean {
            var nanos = 0L
            val timestamp = if (stale) installedAt - 1 else installedAt
            val response = "last_handshake_time_sec=$timestamp\nerrno=0\n\n".toByteArray()
            return WindowsWarpHandshake(
                open = {
                    object : WindowsWarpHandshake.Pipe {
                        override fun request() = true
                        override fun read(buffer: Memory, offset: Int, remaining: Int): Int {
                            val count = minOf(7, response.size - offset)
                            buffer.write(offset.toLong(), response, offset, count)
                            if (cancelRead && offset > 0) throw CancellationException("client left")
                            return count
                        }
                        override fun close() = record("handshake.close")
                    }
                },
                nanoTime = { nanos },
                epochSeconds = { installedAt },
                sleep = { nanos += it * 1_000_000L },
            ).await(tunnelName, installedAt)
        }
    }

    private val service = WindowsNetworkLeaseService(routes, journal, warpJournal = journal, warpBackend = tunnel)

    private inner class MemoryPipe : WindowsNetworkBrokerClient.Api() {
        private val request = ByteArrayOutputStream()
        private var reply = byteArrayOf()
        private var offset = 0
        override fun waitNamedPipe(name: WString, timeout: Int) = 1
        override fun createFile(
            name: WString, access: Int, share: Int, security: Pointer?,
            creation: Int, flags: Int, template: Pointer?,
        ) = Pointer(17)
        override fun verifyServiceServer(pipe: Pointer, onStage: (String) -> Unit) = record("pipe.open")
        override fun write(handle: Pointer, memory: Memory, length: Int): Int {
            writeCount++
            val count = minOf(length, 4093)
            request.write(memory.getByteArray(0, count))
            return count
        }
        override fun read(handle: Pointer, memory: Memory, length: Int): Int {
            if (request.size() > 0) {
                val input = DataInputStream(request.toByteArray().inputStream())
                request.reset()
                val decoded = WindowsNetworkBrokerProtocol.decodeRequest(WindowsNetworkBrokerProtocol.readFrame(input))
                assertEquals(0, input.available())
                requests += decoded
                val response = dispatch(decoded)
                if (dropNextResponse) {
                    dropNextResponse = false
                    return 0
                }
                reply = ByteArrayOutputStream().also {
                    WindowsNetworkBrokerProtocol.writeFrame(
                        DataOutputStream(it),
                        WindowsNetworkBrokerProtocol.encode(response),
                    )
                }.toByteArray()
                offset = 0
            }
            val count = minOf(length, 3, reply.size - offset)
            memory.write(0, reply, offset, count)
            offset += count
            return count
        }
        override fun close(handle: Pointer) {
            record("pipe.close")
            service.releaseAfterPipeDisconnect(owner)
        }
    }

    private fun dispatch(request: Request): Response {
        var stageCode = 0
        return try {
            val name = when (request) {
                is Request.StartWarp -> service.startWarp(
                    owner, request.leaseId, request.configIni, request.bypassLan, request.egressOnly,
                ) { if (it.responseCode != 0) stageCode = it.responseCode }
                is Request.Stop -> {
                    service.stop(owner, request.leaseId)
                    null
                }
                is Request.Health -> {
                    service.hevExitCode(owner, request.leaseId)
                    null
                }
                is Request.VerifyLease -> service.verifyLease(owner, request.leaseId, request.kind)
                else -> throw AssertionError("Unexpected broker request")
            }
            Response(request.requestId, true, tunnelInterfaceName = name)
        } catch (_: Exception) {
            Response(request.requestId, false, errorCode = stageCode.takeIf { it > 0 } ?: 1)
        }
    }

    private val client = WindowsNetworkBrokerClient { report ->
        WindowsNetworkBrokerClient.PipeConnection.open(MemoryPipe(), report, requireWindows = false)
    }

    @Test
    fun `lost WARP pipe fails the active session and confirms cleanup only for the original lease`() {
        val profile = localWarpSlot("Offline").profile
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                val session = client.startWarpSession("fixture", false, false)
                dropNextResponse = requests.size == 1
                DesktopWarpConnection.StartupOutcome.Started(session, interfaceName = session.interfaceName)
            },
        )
        connection.use {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile, "First").get(5, TimeUnit.SECONDS),
            )
            val failed = runBlocking {
                withTimeout(5_000) {
                    connection.observedState.first { it.snapshot.state == DesktopWarpConnection.State.FAILED }.snapshot
                }
            }
            assertTrue(failed.errorMessage.orEmpty().contains("Трафик может идти без VPN"))
            assertTrue(failed.sessionPresent)
            assertFalse(connection.markVerified())
            assertTrue(requests.last() is Request.Health)
            assertEquals(1, events.count { it == "pipe.open" })
            assertEquals(1, events.count { it == "warp.stop" })
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.NotStarted,
                connection.connect(profile, "Blocked").get(5, TimeUnit.SECONDS),
            )
            connection.closeEgressSession()
            assertTrue(requests.last() is Request.Stop)
            assertEquals(1, requests.map { it.leaseId }.distinct().size)
            assertEquals(2, events.count { it == "pipe.open" })
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile, "Replacement").get(5, TimeUnit.SECONDS),
            )
            connection.closeEgressSession()
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(null, connection.snapshot().errorMessage)
            assertEquals(2, requests.map { it.leaseId }.distinct().size)
            assertEquals(2, events.count { it == "warp.stop" })
        }
    }

    @Test
    fun `verified WARP lease is tied to its owner and cannot follow a replacement`() {
        val first = client.startWarpSession("fixture", false, false)
        repeat(2) { assertEquals(first.interfaceName, first.verifyWarpLease()) }
        first.close()
        val second = client.startWarpSession("replacement", false, false)
        try {
            assertThrows(IllegalStateException::class.java) { first.verifyWarpLease() }
            assertEquals(second.interfaceName, second.verifyWarpLease())
            assertEquals(3, requests.filterIsInstance<Request.VerifyLease>().size)
            assertEquals(2, requests.filterIsInstance<Request.VerifyLease>().map { it.leaseId }.distinct().size)
        } finally {
            second.close()
        }
    }

    @Test
    fun `WARP egress only lease cannot be verified as standalone full tunnel`() {
        val session = client.startWarpSession("fixture", false, true)
        try {
            assertThrows(RouteConfigurationException::class.java) { session.verifyWarpLease() }
            assertEquals(1, requests.filterIsInstance<Request.VerifyLease>().size)
        } finally {
            session.close()
        }
        assertTrue(requests.last() is Request.Stop)
    }

    @Test
    fun `large fragmented start and health share a single lease through rejected stop and retry`() {
        val config = "[Interface]\n" + "# пример\n".repeat(3000)
        val session = client.startWarpSession(config, bypassLan = false, egressOnly = false) {
            throw CancellationException("diagnostic observer closed")
        }
        assertTrue(session.interfaceName.matches(Regex("ozero[a-z0-9]{9}")))
        assertTrue(writeCount > 10)
        assertEquals(config, (requests.single() as Request.StartWarp).configIni)
        assertTrue(WindowsWarpStartupStage.HANDSHAKE_CONFIRMED in stages)
        client.healthCheck()
        failures["warp.stop"] = IOException("service busy")
        assertThrows(RouteConfigurationException::class.java) { session.close() }
        assertThrows(IllegalStateException::class.java) { client.healthCheck() }
        assertFalse("routes.close" in events)
        assertFalse("pipe.close" in events)
        session.close()
        session.close()
        assertEquals(
            listOf("warp.stop", "warp.stop", "routes.close", "routes.clear", "warp.clear", "pipe.close"),
            events.takeLast(6),
        )
        assertEquals(1, requests.map { it.leaseId }.distinct().size)
        assertEquals(4, requests.map { it.requestId }.distinct().size)
        assertEquals(1, events.count { it == "pipe.open" })
        client.healthCheck()
        assertEquals(2, events.count { it == "pipe.open" })
    }

    @Test
    fun `disconnect before start acknowledgement releases installed lease and subsequent session is independent`() {
        dropNextResponse = true
        val error = assertThrows(RouteConfigurationException::class.java) {
            client.startWarpSession("lost response", false, false)
        }
        assertTrue(error.cause is java.io.EOFException)
        assertEquals(
            listOf("pipe.close", "warp.stop", "routes.close", "routes.clear", "warp.clear"),
            events.takeLast(5),
        )
        events.clear()
        stale = true
        client.startWarpSession("retry", false, true).use { client.healthCheck() }
        assertEquals(20, events.count { it == "handshake.close" })
        assertTrue(WindowsWarpStartupStage.HANDSHAKE_UNVERIFIED in stages)
        assertFalse(events.any { it.startsWith("routes.") })
        assertEquals(2, requests.map { it.leaseId }.distinct().size)
        assertEquals(listOf("warp.stop", "warp.clear", "pipe.close"), events.takeLast(3))
    }

    @Test
    fun `cancel during fragmented handshake closes pipe and a failed first rollback is retried on disconnect`() {
        cancelRead = true
        failures["warp.stop"] = IOException("service busy")
        val trace = mutableListOf<String>()
        assertThrows(RouteConfigurationException::class.java) {
            client.startWarpSession("private test material", false, false, trace::add)
        }
        assertTrue(WindowsWarpStartupStage.FAILURE_CLEANUP_INCOMPLETE in stages)
        assertTrue("response-rejected-code-12" in trace)
        assertFalse(trace.any { it.contains("private") })
        assertFalse("warp.active" in events)
        assertEquals(
            listOf(
                "handshake.close",
                "warp.stop",
                "pipe.close",
                "warp.stop",
                "routes.close",
                "routes.clear",
                "warp.clear",
            ),
            events.takeLast(7),
        )
        cancelRead = false
        client.startWarpSession("retry", false, false).close()
        assertEquals(1, events.count { it == "warp.active" })
    }

    @Test
    fun `failed install with interrupted recovery must reconcile the original tunnel before a new start`() {
        failures["warp.install"] = IOException("install")
        failures["warp.recover"] = CancellationException("cleanup")
        assertThrows(RouteConfigurationException::class.java) { client.startWarpSession("fixture", false, false) }
        assertEquals(2, events.count { it == "warp.recover" })
        assertTrue(events.lastIndexOf("warp.recover") > events.indexOf("pipe.close"))
        assertTrue(events.lastIndexOf("warp.recover") < events.indexOf("warp.clear"))
        assertFalse("routes.install" in events)
        assertTrue(WindowsWarpStartupStage.FAILURE_CLEANUP_INCOMPLETE in stages)
        client.startWarpSession("fresh", false, true).close()
        assertEquals(1, events.count { it == "warp.active" })
    }
}
