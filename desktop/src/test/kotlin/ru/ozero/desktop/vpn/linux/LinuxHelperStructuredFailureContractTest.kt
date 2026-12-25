package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.util.UUID
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperStructuredFailureContractTest {
    @Test
    fun `wrapped authorization and resolver failures preserve only actionable installation hints`() {
        val expected = mapOf(
            "POLKIT_CANCELLED" to "отменён",
            "POLKIT_FAILED" to "pkexec",
            "RESOLVER_UNAVAILABLE" to "systemd-resolved",
            "RESOLVER_ACCESS_DENIED" to "D-Bus",
            "FPTN_TUN_ADDRESS_CONFLICT" to "локальной сетью",
        )
        expected.forEach { (code, guidance) ->
            val failure = LinuxHelperBrokerException("raw failure", errorCode = code)
            val hint = requireNotNull(linuxHelperInstallHint(IOException(failure)))
            assertTrue(hint.contains(guidance), code)
            assertFalse(hint.contains("raw failure"))
        }
        assertNull(linuxHelperInstallHint(LinuxHelperBrokerException("raw failure", errorCode = "PORT_IN_USE")))
    }

    @Test
    fun `supported dependency codes preserve guidance through wrappers and retry cleanup`() {
        val dependencies = mapOf(
            "network-manager" to LinuxHelperDependency.NETWORK_MANAGER,
            "nftables" to LinuxHelperDependency.NFTABLES,
            "systemd-resolved" to LinuxHelperDependency.DNS_RESOLVER,
            "iproute2" to LinuxHelperDependency.IPROUTE2,
        )
        for ((name, dependency) in dependencies) {
            val params = JSONObject().put("dependency", name)
            val failure = rejectedStart("DEPENDENCY_MISSING", params)
            assertEquals(dependency, failure.missingDependency)
            assertEquals(dependency.installHint, linuxHelperInstallHint(IOException(failure)))
            assertEquals(dependency.installHint, linuxHelperFailureText("DEPENDENCY_MISSING", params))
            assertEquals(dependency.installHint, failure.message)
        }
        val invalid = JSONObject().put("dependency", "unknown")
        assertNull(LinuxHelperDependency.fromCode("DEPENDENCY_MISSING", invalid))
        assertTrue(linuxHelperFailureText("DEPENDENCY_MISSING", invalid).contains("зависимость"))
        assertNull(LinuxHelperDependency.fromCode("DEPENDENCY_MISSING", invalid.put("extra", "ignored")))
    }

    @Test
    fun `conflicts carry only validated ownership metadata and keep the original cause`() {
        for (manager in listOf("network-manager", "systemd-openvpn", "systemd-wg-quick", "systemd-awg-quick")) {
            val params = JSONObject().put("interface", "tun0")
                .put("owner", "vpn.service").put("handoverManager", manager)
            val failure = rejectedStart("ROUTE_CONFLICT", params)
            assertEquals(
                LinuxHelperFailureDetails("ROUTE_CONFLICT", "tun0", "vpn.service", manager),
                linuxHelperFailureDetails(IOException(failure)),
            )
            assertTrue(failure.message.orEmpty().contains("vpn.service"))
            assertTrue(failure.message.orEmpty().contains("tun0"))
            assertFalse(failure.message.orEmpty().contains("private helper details"))
        }
        val conflict = rejectedStart("ROUTE_CONFLICT", JSONObject())
        assertEquals(LinuxHelperFailureDetails("ROUTE_CONFLICT", null), linuxHelperFailureDetails(conflict))
        assertFalse(conflict.message.orEmpty().contains("владелец"))
    }

    @Test
    fun `known errors map to safe explanations without raw helper text`() {
        val samples = listOf(
            Triple("PORT_IN_USE", JSONObject().put("engine", "byedpi"), "ByeDPI"),
            Triple("TOOL_UNSUPPORTED", JSONObject().put("tool", "iproute2"), "iproute2"),
            Triple("START_CANCELLED", JSONObject(), "отменено"),
            Triple("ROUTING_POLICY_UNVERIFIED", JSONObject(), "маршрутизации"),
            Triple("WORKER_START_FAILED", JSONObject(), "запустить"),
            Triple("RESOLVER_UNAVAILABLE", JSONObject(), "systemd-resolved"),
            Triple("RESOLVER_ACCESS_DENIED", JSONObject(), "D-Bus"),
            Triple("TUN_UNAVAILABLE", JSONObject(), "TUN"),
            Triple("FPTN_TUN_ADDRESS_CONFLICT", JSONObject(), "локальной сетью"),
            Triple("SYSTEM_DIRECTORY_UNAVAILABLE", JSONObject(), "права доступа"),
            Triple("SYSTEM_COMPONENT_UNAVAILABLE", JSONObject(), "права доступа"),
            Triple("SYSTEM_COMPONENT_UNTRUSTED", JSONObject(), "владельца"),
            Triple("ROUTE_TABLE_IN_USE", JSONObject(), "уже занята"),
            Triple("ROUTES_UNAVAILABLE", JSONObject(), "таблицу маршрутов"),
            Triple("STATE_UNAVAILABLE", JSONObject(), "состояние маршрутизации"),
            Triple("DNS_SETUP_FAILED", JSONObject(), "DNS через VPN"),
            Triple("DNS_REVERSE_MAPPING_INVALID", JSONObject(), "сопоставления DNS"),
        )
        for ((code, params, expected) in samples) {
            val failure = rejectedStart(code, params)
            assertEquals(code, failure.errorCode)
            assertTrue(failure.message.orEmpty().contains(expected), code)
            assertFalse(failure.message.orEmpty().contains("private helper details"))
        }
    }

    @Test
    fun `early routing refusal preserves safe family and priority through the UI sanitizer`() {
        for (family in listOf(4, 6)) {
            val failure = rejectedStart(
                "ROUTING_POLICY_UNVERIFIED",
                JSONObject().put("family", family).put("priority", 9000),
            )
            val wrapped = IOException("private outer error", failure)
            assertEquals(
                LinuxResidualRoutingRule(family, 9000),
                linuxHelperFailureDetails(wrapped)?.residualRule,
            )
            val expected = "IPv$family, приоритет 9000"
            assertTrue(failure.message.orEmpty().contains(expected))
            val displayed = ru.ozero.desktop.settings.DesktopConnectionDiagnostics.sanitizeFailure(wrapped, "fallback")
            assertTrue(displayed.contains(expected))
            assertFalse(displayed.contains("private"))
        }
    }

    @Test
    fun `wrong shape and unsupported values invalidate the broker without sending a cleanup frame`() {
        val invalid = listOf(
            "POLKIT_CANCELLED" to JSONObject(),
            "POLKIT_FAILED" to JSONObject(),
            "AUTH_AGENT_DISPLAY_UNAVAILABLE" to JSONObject(),
            "AUTH_AGENT_REGISTRATION_FAILED" to JSONObject(),
            "AUTH_AGENT_SECURITY_FAILED" to JSONObject(),
            "AUTH_AGENT_LAUNCH_FAILED" to JSONObject(),
            "ROUTE_CONFLICT" to JSONObject().put("owner", "vpn"),
            "ROUTE_CONFLICT" to JSONObject().put("interface", 7),
            "ROUTE_CONFLICT" to JSONObject().put("interface", false),
            "ROUTE_CONFLICT" to JSONObject().put("interface", "tun0").put("owner", 1234),
            "ROUTE_CONFLICT" to JSONObject().put("interface", "tun0").put("owner", true),
            "ROUTE_CONFLICT" to JSONObject().put("interface", "i".repeat(16)),
            "ROUTE_CONFLICT" to JSONObject().put("interface", "tun0").put("owner", "o".repeat(129)),
            "ROUTE_CONFLICT" to JSONObject().put("interface", "tun0").put("handoverManager", "unsupported"),
            "ROUTE_CONFLICT" to JSONObject().put("interface", "tun0").put("extra", true),
            "PORT_IN_USE" to JSONObject(),
            "PORT_IN_USE" to JSONObject().put("engine", "warp"),
            "DEPENDENCY_MISSING" to JSONObject(),
            "DEPENDENCY_MISSING" to JSONObject().put("dependency", "unknown"),
            "TOOL_UNSUPPORTED" to JSONObject(),
            "TOOL_UNSUPPORTED" to JSONObject().put("tool", "unknown"),
            "ROUTING_POLICY_UNVERIFIED" to JSONObject().put("family", 4),
            "ROUTING_POLICY_UNVERIFIED" to JSONObject().put("family", 5).put("priority", 9000),
            "ROUTING_POLICY_UNVERIFIED" to JSONObject().put("family", "4").put("priority", 9000),
            "ROUTING_POLICY_UNVERIFIED" to JSONObject().put("family", 4).put("priority", true),
            "ROUTING_POLICY_UNVERIFIED" to JSONObject().put("family", 4).put("priority", 1.5),
            "ROUTING_POLICY_UNVERIFIED" to JSONObject().put("family", 4).put("priority", -1),
            "ROUTING_POLICY_UNVERIFIED" to JSONObject().put("family", 4).put("priority", 0x100000000L),
            "ROUTING_POLICY_UNVERIFIED" to JSONObject().put("family", 4).put("priority", 9).put("path", "secret"),
            "HELPER_FAILED" to JSONObject().put("message", "untrusted"),
        )
        for ((code, params) in invalid) {
            val failure = rejectedStart(code, params, expectedRequests = 1)
            assertEquals("Linux helper returned an unsupported error code", failure.message)
            assertNull(linuxHelperFailureDetails(failure))
        }
    }

    @Test
    fun `cyclic failure chains terminate and absent session credentials are described explicitly`() {
        val first = IOException("first")
        val second = IOException("second", first)
        first.initCause(second)
        assertNull(linuxHelperInstallHint(first))
        assertNull(linuxHelperFailureDetails(second))
        assertTrue(LinuxHelperReady().toString().contains("token=null"))
    }

    private fun rejectedStart(
        code: String,
        params: JSONObject,
        expectedRequests: Int = 2,
    ): LinuxHelperBrokerException {
        val process = FakeBrokerProcess(
            startError = "private helper details",
            startErrorCode = code,
            startErrorParams = params,
        )
        return LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 2_000,
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 2_000,
        ).use { client ->
            val leaseId = UUID.randomUUID().toString()
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "warp"))
            }
            assertEquals(expectedRequests, process.requestCount.get(), "$code $params")
            failure
        }
    }
}
