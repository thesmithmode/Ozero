package ru.ozero.desktop.vpn.linux

import java.util.UUID
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(30)
class LinuxHelperErrorShapeMatrixTest {
    @Test
    fun `invalid error parameters invalidate the broker without authorizing cleanup`() {
        val invalid = listOf(
            "PORT_IN_USE" to JSONObject().put("engine", "byedpi").put("extra", true),
            "PORT_IN_USE" to JSONObject().put("engine", 1),
            "TOOL_UNSUPPORTED" to JSONObject().put("tool", "iproute2").put("extra", "value"),
            "DEPENDENCY_MISSING" to JSONObject().put("dependency", "iproute2").put("extra", true),
            "DEPENDENCY_MISSING" to JSONObject().put("dependency", 12),
            "ENGINE_START_FAILED" to JSONObject().put("engine", false),
            "ROUTE_CONFLICT" to JSONObject().put("interface", "tun0").put("handoverManager", 42),
            "ROUTE_CONFLICT" to JSONObject().put("interface", "tun0").put("owner", JSONObject.NULL),
            "RESOLVER_UNAVAILABLE" to JSONObject().put("extra", "value"),
        )
        for ((code, params) in invalid) {
            val process = FakeBrokerProcess(
                startError = "private error",
                startErrorCode = code,
                startErrorParams = params,
            )
            LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L }).use { client ->
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
                }
                assertEquals("Linux helper returned an unsupported error code", failure.message, "$code $params")
                assertNull(failure.errorCode)
                assertNull(failure.handoverManager)
                assertEquals(1, process.requestCount.get())
            }
        }
    }
}
