package ru.ozero.desktop.vpn.linux

import java.util.UUID
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperBrokerForeignPolicyFailureTest {
    @Test
    fun `a rejected route or DNS setup cleans only its own lease`() {
        val failures = listOf(
            "ROUTE_CONFLICT" to JSONObject()
                .put("interface", "tun0")
                .put("owner", "karing")
                .put("handoverManager", "network-manager"),
            "RESOLVER_ACCESS_DENIED" to JSONObject(),
            "RESOLVER_UNAVAILABLE" to JSONObject(),
        )
        for ((code, params) in failures) {
            val existing = UUID.randomUUID().toString()
            val rejected = UUID.randomUUID().toString()
            val process = FakeBrokerProcess(responseOverride = { request ->
                val response = JSONObject().put("requestId", request.getString("requestId"))
                if (request.getString("operation") == "start" && request.getString("leaseId") == rejected) {
                    response.put("ok", false).put("error", "Policy setup failed")
                        .put("error_code", code).put("error_params", params)
                } else {
                    val result = JSONObject()
                    if (request.getString("operation") == "start") result.put("ready", "READY")
                    response.put("ok", true).put("result", result)
                }
            })
            LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L }).use { client ->
                val active = client.start(existing, JSONObject().put("mode", "warp"))
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(rejected, JSONObject().put("mode", "singbox-tun"))
                }
                assertEquals(code, failure.errorCode)
                if (code == "ROUTE_CONFLICT") {
                    assertEquals("tun0", failure.conflictInterface)
                    assertEquals("karing", failure.conflictOwner)
                    assertEquals("network-manager", failure.handoverManager)
                }
                assertFalse(active.exitSignal.isDone)
                active.stop()
                val requests = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
                    .lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
                assertEquals(listOf("start", "start", "stop", "stop"), requests.map { it.getString("operation") })
                assertEquals(listOf(existing, rejected, rejected, existing), requests.map { it.getString("leaseId") })
            }
        }
    }
}
