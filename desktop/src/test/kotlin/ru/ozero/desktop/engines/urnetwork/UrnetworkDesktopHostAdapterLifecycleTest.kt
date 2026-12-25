package ru.ozero.desktop.engines.urnetwork

import java.net.UnknownHostException
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class UrnetworkDesktopHostAdapterLifecycleTest {
    @Test
    fun `startup failure after TUN creation closes tunnel and helper lease`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        val broker = InstalledBroker(process)
        val events = mutableListOf<String>()
        val failure = IllegalStateException("synthetic route plan failure")
        val adapter = adapter(events, routePlanFactory = { _, _ -> throw failure })

        try {
            assertSame(failure, assertThrows(IllegalStateException::class.java) { adapter.start(true) })

            assertEquals(listOf("tunnel.close", "tunnel.cleanup"), events)
            val requests = requests(process)
            assertEquals(listOf("start", "stop"), requests.map { it.getString("operation") })
            assertEquals("urnetwork-tun", requests.first().getJSONObject("payload").getString("mode"))
            assertEquals(requests.first().getString("leaseId"), requests.last().getString("leaseId"))
        } finally {
            broker.close()
        }
    }

    @Test
    fun `egress TUN activation failure retries the exact pending helper lease`() {
        assumeLinux()
        val process = FakeBrokerProcess(startError = "synthetic TUN activation failure", stopFailureCount = 2)
        val events = mutableListOf<String>()
        InstalledBroker(process).use {
            val adapter = adapter(events, endpointResolver = { error("Must not resolve endpoints") })
            assertThrows(RouteConfigurationException::class.java) {
                adapter.prepareEgressTarget(termsAccepted = true)
            }
            assertTrue(events.isEmpty())
            val calls = requests(process)
            assertEquals(listOf("start", "stop", "stop", "stop"), calls.map { it.getString("operation") })
            assertEquals(1, calls.map { it.getString("leaseId") }.distinct().size)
        }
    }

    @Test
    fun `egress TUN activation cleanup failure remains owned until explicit disconnect`() {
        assumeLinux()
        val process = FakeBrokerProcess(startError = "synthetic TUN activation failure", stopFailureCount = 3)
        val events = mutableListOf<String>()
        InstalledBroker(process).use {
            val connection = UrnetworkDesktopConnection(
                adapter(events, endpointResolver = { error("Must not resolve endpoints") }),
            )
            val failure = assertThrows(UrnetworkStartupCleanupException::class.java) {
                connection.prepareEgressTarget(termsAccepted = true)
            }
            assertTrue(failure.cause is RouteConfigurationException)
            assertTrue(connection.snapshot().cleanupPending)
            assertEquals(UrnetworkDesktopConnection.State.FAILED, connection.snapshot().state)
            assertTrue(events.isEmpty())
            assertThrows(IllegalStateException::class.java) {
                connection.prepareEgressTarget(termsAccepted = true)
            }
            assertEquals(
                listOf("start", "stop", "stop", "stop"),
                requests(process).map { it.getString("operation") },
            )
            assertTrue(connection.stopAndClose())
            assertFalse(connection.snapshot().cleanupPending)
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            val calls = requests(process)
            assertEquals(listOf("start", "stop", "stop", "stop", "stop"), calls.map { it.getString("operation") })
            assertEquals(1, calls.map { it.getString("leaseId") }.distinct().size)
        }
    }

    @Test
    fun `egress preparation owns the helper TUN lease until target close`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        val broker = InstalledBroker(process)
        val events = mutableListOf<String>()
        val target = try {
            adapter(
                events = events,
                endpointResolver = { host ->
                    when (host) {
                        "api.bringyour.com" -> listOf("198.51.100.9", "198.51.100.9")
                        "connect.bringyour.com" -> listOf("2001:db8::9")
                        else -> throw UnknownHostException(host)
                    }
                },
            ).prepareEgressTarget(termsAccepted = true)
        } catch (failure: Throwable) {
            broker.close()
            throw failure
        }

        try {
            val requests = requests(process)
            assertEquals(listOf("start"), requests.map { it.getString("operation") })
            assertEquals("urnetwork-tun", requests.single().getJSONObject("payload").getString("mode"))
            assertEquals(requests.single().getString("leaseId"), target.metadata.parentHelperLeaseId)
            assertEquals(
                listOf("198.51.100.9/32", "2001:db8::9/128"),
                target.metadata.bypassRoutes,
            )

            target.close()

            assertEquals(listOf("tunnel.close", "tunnel.cleanup"), events)
            assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
        } finally {
            try {
                target.close()
            } finally {
                broker.close()
            }
        }
    }

    @Test
    fun `required endpoint failure releases tunnel and helper TUN lease`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        val broker = InstalledBroker(process)
        val events = mutableListOf<String>()
        val failure = UnknownHostException("required control-plane endpoint unavailable")
        val adapter = adapter(events, endpointResolver = { throw failure })

        try {
            val wrapped = assertThrows(RouteConfigurationException::class.java) {
                adapter.prepareEgressTarget(termsAccepted = true)
            }
            assertEquals("Could not resolve an explicit upstream hostname", wrapped.message)
            assertSame(failure, wrapped.cause)
            assertEquals(listOf("tunnel.close", "tunnel.cleanup"), events)
            val records = requests(process)
            assertEquals(listOf("start", "stop"), records.map { it.getString("operation") })
            assertEquals(records.first().getString("leaseId"), records.last().getString("leaseId"))
        } finally {
            broker.close()
        }
    }

    @Test
    fun `missing required IPv4 releases tunnel and helper TUN lease`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        val broker = InstalledBroker(process)
        val events = mutableListOf<String>()
        val adapter = adapter(events, endpointResolver = { host ->
            when (host) {
                "api.bringyour.com" -> listOf("198.51.100.9")
                "connect.bringyour.com" -> listOf("2001:db8::1")
                else -> emptyList()
            }
        })

        try {
            assertThrows(IllegalStateException::class.java) {
                adapter.prepareEgressTarget(termsAccepted = true, ipv6Enabled = false)
            }
            assertEquals(listOf("tunnel.close", "tunnel.cleanup"), events)
            assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
        } finally {
            broker.close()
        }
    }

    @Test
    fun `connection passes IPv6 preference to prepared metadata`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        val events = mutableListOf<String>()
        InstalledBroker(process).use {
            val adapter = adapter(events, endpointResolver = { host ->
                when (host) {
                    "api.bringyour.com", "connect.bringyour.com" -> listOf("198.51.100.9", "2001:db8::1")
                    else -> emptyList()
                }
            })
            val connection = UrnetworkDesktopConnection(adapter)
            try {
                val target = connection.prepareEgressTarget(termsAccepted = true, ipv6Enabled = false)
                assertEquals(listOf("198.51.100.9/32"), target.metadata.bypassRoutes)
            } finally {
                connection.disconnect()
            }
            assertEquals(listOf("tunnel.close", "tunnel.cleanup"), events)
            assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
        }
    }

    @Test
    fun `prepared egress owns the connection until disconnect releases the helper lease`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        InstalledBroker(process).use {
            val events = mutableListOf<String>()
            val connection = UrnetworkDesktopConnection(adapter(events))
            try {
                val target = connection.prepareEgressTarget(true)
                assertEquals(UrnetworkDesktopConnection.State.STARTING, connection.snapshot().state)
                assertTrue(connection.snapshot().cleanupPending)
                assertSame(target.exitSignal(), connection.exitSignal())
                assertFalse(connection.markVerified())
                assertThrows(IllegalStateException::class.java) { connection.connect(true) }
                assertThrows(IllegalStateException::class.java) { connection.prepareEgressTarget(true) }
                assertEquals(listOf("start"), requests(process).map { it.getString("operation") })

                connection.disconnect()
                assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, target.currentState)
                assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
                assertFalse(connection.snapshot().cleanupPending)
                assertNull(connection.exitSignal())
                assertEquals(listOf("tunnel.close", "tunnel.cleanup"), events)
                assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
            } finally {
                connection.disconnect()
            }
        }
    }

    @Test
    fun `partial tunnel allocation retries cleanup and reports the original failure in both modes`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        InstalledBroker(process).use {
            val failure = IllegalStateException()
            var retries = 0
            val adapter = UrnetworkDesktopHostAdapter(
                storageDirectory = Path.of("."),
                appVersion = "test",
                tunnelFactory = UrnetworkTunnelFactory {
                    throw UrnetworkStartupCleanupException(failure, AutoCloseable { retries++ })
                },
            )
            val connection = UrnetworkDesktopConnection(adapter)

            assertSame(failure, assertThrows(IllegalStateException::class.java) { connection.connect(true) })
            assertEquals("URnetwork could not connect", connection.snapshot().failure)
            assertEquals(1, retries)
            assertSame(
                failure,
                assertThrows(IllegalStateException::class.java) {
                    connection.prepareEgressTarget(true)
                }
            )
            assertEquals("URnetwork egress preparation failed", connection.snapshot().failure)
            assertEquals(2, retries)
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().cleanupPending)
            assertEquals(listOf("start", "stop", "start", "stop"), requests(process).map { it.getString("operation") })
        }
    }

    @Test
    fun `failed TUN stop retries only the helper after route rollback succeeds`() {
        assumeLinux()
        val process = FakeBrokerProcess(stopFailureCount = 1)
        InstalledBroker(process).use {
            val events = mutableListOf<String>()
            val activation = RouteConfigurationException(
                "partial activation",
                pendingCleanup = AutoCloseable { events += "route.rollback" },
            )
            val host = adapter(events, routePlanFactory = { _, _ -> throw activation })
            val error = assertThrows(UrnetworkStartupCleanupException::class.java) { host.start(true) }
            assertSame(activation, error.cause)
            assertEquals("URnetwork route cleanup failed", activation.suppressed.single().cause?.message)
            assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })

            error.pendingCleanup.close()
            error.pendingCleanup.close()
            assertEquals(listOf("tunnel.close", "tunnel.cleanup", "route.rollback"), events)
            val sent = requests(process)
            assertEquals(listOf("start", "stop", "stop"), sent.map { it.getString("operation") })
            assertEquals(1, sent.map { it.getString("leaseId") }.distinct().size)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `unsupported hosts fail before resolution and supported hosts require x64`() {
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        try {
            System.setProperty("os.name", "Plan9")
            System.setProperty("os.arch", "amd64")
            assertFalse(UrnetworkDesktopHostAdapter.isSupportedPlatform())
            val adapter = UrnetworkDesktopHostAdapter(
                Path.of("."), "test",
                endpointResolver = { error("Unexpected DNS") },
                routePlanFactory = { _, _ -> error("Unexpected route planning") },
            )
            assertThrows(UnsupportedOperationException::class.java) { adapter.start(true) }
            assertThrows(UnsupportedOperationException::class.java) { adapter.prepareEgressTarget(true) }

            System.setProperty("os.name", "Windows 11")
            System.setProperty("os.arch", "X64")
            assertTrue(UrnetworkDesktopHostAdapter.isSupportedPlatform())
            System.setProperty("os.arch", "arm64")
            assertFalse(UrnetworkDesktopHostAdapter.isSupportedPlatform())
            System.setProperty("os.name", "Linux")
            assertFalse(UrnetworkDesktopHostAdapter.isSupportedPlatform())
            System.setProperty("os.arch", "X86_64")
            assertTrue(UrnetworkDesktopHostAdapter.isSupportedPlatform())
        } finally {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", arch)
        }
    }

    @Test
    fun `Windows egress metadata without Linux lease deduplicates shared control plane routes`() {
        val endpoints = UrnetworkDesktopHostAdapter.resolveControlPlaneEndpoints { listOf("192.0.2.1") }
        val metadata = UrnetworkDesktopHostAdapter.createEgressMetadata("OzeroUrnet", endpoints)

        assertNull(metadata.parentHelperLeaseId)
        assertEquals(listOf("192.0.2.1/32"), metadata.bypassRoutes)
        assertEquals(listOf("10.88.0.2/32", "fd88::2/128"), metadata.addresses)
        assertEquals(1500, metadata.mtu)
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopHostAdapter.createEgressMetadata("OzeroUrnet", endpoints, "")
        }
    }

    private fun adapter(
        events: MutableList<String>,
        routePlanFactory: (String, Boolean) -> RoutePlan = { _, _ -> routePlan() },
        endpointResolver: (String) -> List<String> = { listOf("198.51.100.9") },
    ) = UrnetworkDesktopHostAdapter(
        storageDirectory = Path.of("."),
        appVersion = "test",
        routeConfigurator = LinuxRouteConfigurator(),
        tunnelFactory = UrnetworkTunnelFactory {
            ManagedUrnetworkTunnel(RecordingTunnel(events)) { events += "tunnel.cleanup" }
        },
        routePlanFactory = routePlanFactory,
        endpointResolver = endpointResolver,
    )

    private fun routePlan() = RoutePlan(
        interfaceName = "ozero-urnet",
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
        bypassRoutes = listOf("198.51.100.9/32"),
    )

    private class InstalledBroker(process: FakeBrokerProcess) : AutoCloseable {
        private val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        private val registration = try {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client)
        } catch (failure: Throwable) {
            runCatching { client.close() }.onFailure(failure::addSuppressed)
            throw failure
        }

        override fun close() {
            try {
                client.close()
            } finally {
                registration.close()
            }
        }
    }

    private class RecordingTunnel(
        private val events: MutableList<String>,
    ) : PacketTunnelDevice {
        override val name = "ozero-urnet"

        override fun readPacket(): ByteArray? = null

        override fun writePacket(packet: ByteArray) = Unit

        override fun close() {
            events += "tunnel.close"
        }
    }

    @Test
    fun `terms and missing Linux lease helper fail before touching tunnel or endpoints`() {
        val unsupported = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = error("Unexpected route activation")
        }
        val host = UrnetworkDesktopHostAdapter(
            Path.of("."), "test", unsupported,
            UrnetworkTunnelFactory { error("Unexpected tunnel") },
            endpointResolver = { error("Unexpected DNS") },
        )
        assertThrows(IllegalArgumentException::class.java) { host.start(false) }
        assertThrows(IllegalArgumentException::class.java) { host.prepareEgressTarget(false) }
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            assertThrows(RouteConfigurationException::class.java) { host.start(true) }
            assertThrows(RouteConfigurationException::class.java) { host.prepareEgressTarget(true) }
        }
    }

    @Test
    fun `unfinished route rollback defers helper stop until cleanup succeeds`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        InstalledBroker(process).use {
            val events = mutableListOf<String>()
            val rollback = AutoCloseable {
                events += "route.rollback"
                if (events.count { it == "route.rollback" } == 1) error("busy")
            }
            val activation = RouteConfigurationException("partial activation", pendingCleanup = rollback)
            val host = adapter(events, routePlanFactory = { _, _ -> throw activation })
            val error = assertThrows(UrnetworkStartupCleanupException::class.java) { host.start(true) }
            assertSame(activation, error.cause)
            assertEquals("busy", activation.suppressed.single().cause?.cause?.message)
            assertEquals(listOf("start"), requests(process).map { it.getString("operation") })
            error.pendingCleanup.close()
            error.pendingCleanup.close()
            assertEquals(listOf("tunnel.close", "tunnel.cleanup", "route.rollback", "route.rollback"), events)
            assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
        }
    }

    @Test
    fun `nested tunnel startup cleanup preserves the cause and retries only unfinished resources`() {
        assumeLinux()
        for (egress in listOf(false, true)) {
            val process = FakeBrokerProcess()
            InstalledBroker(process).use {
                val cause = IllegalStateException("opening tunnel")
                val busy = IllegalStateException("still busy")
                var closes = 0
                val host = UrnetworkDesktopHostAdapter(
                    Path.of("."), "test",
                    tunnelFactory = UrnetworkTunnelFactory {
                        throw UrnetworkStartupCleanupException(cause) {
                            if (++closes == 1) throw busy
                        }
                    },
                    endpointResolver = { error("Unexpected DNS") },
                )
                val error = assertThrows(UrnetworkStartupCleanupException::class.java) {
                    if (egress) host.prepareEgressTarget(true) else host.start(true)
                }
                assertSame(cause, error.cause?.cause)
                val cleanupFailure = error.cause?.suppressed?.single()
                if (egress) {
                    assertEquals("URnetwork startup cleanup is still pending", cleanupFailure?.message)
                    assertSame(busy, cleanupFailure?.cause)
                } else {
                    assertSame(busy, cleanupFailure)
                }
                assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
                error.pendingCleanup.close()
                error.pendingCleanup.close()
                assertEquals(2, closes)
                assertEquals(2, requests(process).size)
            }
        }
    }

    @Test
    fun `classifier startup must retain unfinished tunnel cleanup and block another attempt`() {
        assumeLinux()
        val process = FakeBrokerProcess()
        InstalledBroker(process).use {
            var closes = 0
            val host = UrnetworkDesktopHostAdapter(
                Path.of("."),
                "test",
                tunnelFactory = UrnetworkTunnelFactory {
                    throw UrnetworkStartupCleanupException(IllegalStateException("opening tunnel")) {
                        if (++closes == 1) error("still busy")
                    }
                },
                endpointResolver = { error("Unexpected DNS") },
            )
            val connection = UrnetworkDesktopConnection(host)
            val denied = assertThrows(IllegalArgumentException::class.java) { connection.prepareEgressTarget(false) }
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertSame(denied, connection.snapshot().diagnosticFailure)
            assertEquals(false, connection.snapshot().cleanupPending)
            assertEquals(0, requests(process).size)
            val failure = assertThrows(UrnetworkStartupCleanupException::class.java) {
                connection.prepareEgressTarget(true)
            }
            val snapshot = connection.snapshot()
            assertEquals(UrnetworkDesktopConnection.State.FAILED, snapshot.state)
            assertSame(failure, snapshot.diagnosticFailure)
            assertEquals(true, snapshot.cleanupPending)
            assertEquals(false, connection.startupCleanupComplete())
            assertThrows(IllegalStateException::class.java) { connection.prepareEgressTarget(true) }
            assertEquals(1, closes)
            connection.disconnect()
            assertEquals(2, closes)
            assertEquals(true, connection.startupCleanupComplete())
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
        }
    }
}

private fun requests(process: FakeBrokerProcess): List<JSONObject> =
    process.requestBytes.toByteArray().toString(Charsets.UTF_8)
        .lineSequence()
        .filter(String::isNotBlank)
        .map(::JSONObject)
        .toList()

private fun assumeLinux() = assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
