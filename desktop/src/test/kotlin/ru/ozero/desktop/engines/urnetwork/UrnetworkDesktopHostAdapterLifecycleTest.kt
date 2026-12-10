package ru.ozero.desktop.engines.urnetwork

import java.net.UnknownHostException
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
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
            assertSame(
                failure,
                assertThrows(UnknownHostException::class.java) {
                    adapter.prepareEgressTarget(termsAccepted = true)
                }
            )
            assertEquals(listOf("tunnel.close", "tunnel.cleanup"), events)
            assertEquals(listOf("start", "stop"), requests(process).map { it.getString("operation") })
        } finally {
            broker.close()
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

    private fun requests(process: FakeBrokerProcess): List<JSONObject> =
        process.requestBytes.toByteArray().toString(Charsets.UTF_8)
            .lineSequence()
            .filter(String::isNotBlank)
            .map(::JSONObject)
            .toList()

    private fun assumeLinux() = assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))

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
}
