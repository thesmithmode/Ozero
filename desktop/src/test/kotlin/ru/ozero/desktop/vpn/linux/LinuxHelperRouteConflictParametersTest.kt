package ru.ozero.desktop.vpn.linux

import java.util.UUID
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperRouteConflictParametersTest {
    private fun client(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 100,
    )

    @Test
    fun `supported handover managers preserve validated ownership`() {
        val managers = listOf("network-manager", "systemd-openvpn", "systemd-wg-quick", "systemd-awg-quick")
        for (manager in managers) {
            val params = JSONObject()
                .put("interface", "tun-0.1")
                .put("owner", "vpn.service")
                .put("handoverManager", manager)
            val process = FakeBrokerProcess(
                startError = "route conflict",
                startErrorCode = "ROUTE_CONFLICT",
                startErrorParams = params,
            )
            client(process).use { client ->
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "routes"))
                }
                assertEquals("ROUTE_CONFLICT", failure.errorCode)
                assertEquals("tun-0.1", failure.conflictInterface)
                assertEquals("vpn.service", failure.conflictOwner)
                assertEquals(manager, failure.handoverManager)
            }
        }
    }

    @Test
    fun `malformed handover metadata cannot authorize a conflicting VPN stop`() {
        val invalid = listOf(
            JSONObject().put("owner", "vpn"),
            JSONObject().put("interface", "a".repeat(16)),
            JSONObject().put("interface", 123),
            JSONObject().put("interface", "tun0").put("owner", "vpn/path"),
            JSONObject().put("interface", "tun0").put("handoverManager", "untrusted"),
            JSONObject().put("interface", "tun0").put("handoverManager", "systemd-openvpn").put("extra", "value"),
        )
        for (params in invalid) {
            val process = FakeBrokerProcess(
                startError = "route conflict",
                startErrorCode = "ROUTE_CONFLICT",
                startErrorParams = params,
            )
            client(process).use { client ->
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "routes"))
                }
                assertTrue(failure.message.orEmpty().contains("unsupported error code"))
                assertFalse(failure.helperDidNotRun)
                assertEquals(null, failure.handoverManager)
                assertEquals(1, process.requestCount.get())
            }
        }
    }
}
