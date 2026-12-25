package ru.ozero.desktop

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.urnetwork.ManagedUrnetworkTunnel
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkTunnelFactory
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

@EnabledOnOs(OS.LINUX)
internal class LinuxUrnetworkPolicyOwnershipRegressionTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `grouped URnetwork prepares a deferred target without SDK start and preserves rejected owner`(ipv6: Boolean) {
        withBroker { connection, process, events ->
            DesktopAppTestFixture(home, urNetworkConnection = connection).use { fixture ->
                val state = fixture.contentState()
                val group = UUID.randomUUID().toString()
                val factory = state.configuredLinuxNativeFactories(
                    setOf("urnetwork"), ipv6, false, null, group,
                ).single()
                assertTrue(events.isEmpty())
                val target = factory.create()
                target.use {
                    assertEquals(group, target.policyGroupId)
                    assertEquals("ozero-urnet", target.interfaceName)
                    // The SDK TUN is dual-stack; only control-plane endpoints are filtered for v4 mode.
                    assertTrue(target.supportsIpv6)
                    assertTrue(target.startsAfterProtectedRoutes)
                    assertFalse(target.isExited())
                    assertEquals(listOf("198.51.100.9"), target.upstreamHosts.filterNot { ':' in it })
                    assertEquals(ipv6, target.upstreamHosts.any { ':' in it })
                    val replacement = state.configuredLinuxNativeFactories(
                        setOf("urnetwork"), ipv6, false, null,
                    ).single()
                    assertThrows(IllegalStateException::class.java) { replacement.create() }
                    checkNotNull(replacement.cleanupAfterFailedStart).close()
                    assertEquals(listOf("open"), events)
                    assertEquals(listOf("start"), requests(process).map { it.getString("operation") })
                }
                checkNotNull(factory.cleanupAfterFailedStart).close()
                assertEquals(listOf("open", "close", "cleanup"), events)
                val records = requests(process)
                assertEquals(listOf("start", "stop"), records.map { it.getString("operation") })
                assertEquals(records.first().getString("leaseId"), records.last().getString("leaseId"))
                assertEquals(group, records.first().getJSONObject("payload").getString("policyGroupId"))
                assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
                assertFalse(connection.snapshot().cleanupPending)
            }
        }
    }

    @Test
    fun `grouped URnetwork resolver failure cleans its admitted lease and allows later admission`() {
        withBroker(failResolver = true) { connection, process, events ->
            DesktopAppTestFixture(home, urNetworkConnection = connection).use { fixture ->
                val state = fixture.contentState()
                repeat(2) {
                    val factory = state.configuredLinuxNativeFactories(
                        setOf("urnetwork"), true, false, null,
                    ).single()
                    val failure = assertThrows(RouteConfigurationException::class.java) { factory.create() }
                    assertEquals("Could not resolve an explicit upstream hostname", failure.message)
                    assertTrue(failure.cause is IOException)
                    assertEquals("synthetic DNS failure", failure.cause?.message)
                    checkNotNull(factory.cleanupAfterFailedStart).close()
                    assertFalse(connection.snapshot().cleanupPending)
                    assertEquals(UrnetworkDesktopConnection.State.STOPPED, connection.snapshot().state)
                }
                assertEquals(List(2) { listOf("open", "close", "cleanup") }.flatten(), events)
                val records = requests(process)
                assertEquals(listOf("start", "stop", "start", "stop"), records.map { it.getString("operation") })
                assertEquals(records[0].getString("leaseId"), records[1].getString("leaseId"))
                assertEquals(records[2].getString("leaseId"), records[3].getString("leaseId"))
                assertTrue(records[0].getString("leaseId") != records[2].getString("leaseId"))
            }
        }
    }

    private fun withBroker(
        failResolver: Boolean = false,
        scenario: (UrnetworkDesktopConnection, FakeBrokerProcess, List<String>) -> Unit,
    ) {
        assumeTrue(UrnetworkDesktopHostAdapter.isSupportedPlatform())
        val events = CopyOnWriteArrayList<String>()
        val process = FakeBrokerProcess()
        val broker = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        val host = UrnetworkDesktopHostAdapter(
            home, "test",
            routeConfigurator = LinuxRouteConfigurator(),
            tunnelFactory = UrnetworkTunnelFactory {
                events += "open"
                val device = object : PacketTunnelDevice {
                    override val name = "ozero-urnet"
                    override fun readPacket(): ByteArray? = null
                    override fun writePacket(packet: ByteArray) = Unit
                    override fun close() {
                        events += "close"
                    }
                }
                ManagedUrnetworkTunnel(device) { events += "cleanup" }
            },
            endpointResolver = {
                if (failResolver) throw IOException("synthetic DNS failure")
                listOf("198.51.100.9", "2001:db8::9")
            },
        )
        LinuxHelperSessionBroker.installClientForPackageSmoke(broker).use {
            broker.use { scenario(UrnetworkDesktopConnection(host), process, events) }
        }
    }

    private fun requests(process: FakeBrokerProcess): List<JSONObject> =
        process.requestBytes.toByteArray().toString(Charsets.UTF_8)
            .lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
}
