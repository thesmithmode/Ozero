package ru.ozero.desktop.vpn.linux

import java.util.UUID
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperYieldBoundaryTest {
    @Test
    fun `yield survives failed cleanup and does not apply to later leases`() {
        val process = FakeBrokerProcess(stopFailureCount = 1)
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        ).use { client ->
            client.markYieldForActiveLeases()
            val first = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            client.markYieldForActiveLeases()
            assertThrows(LinuxHelperBrokerException::class.java) { first.stop() }
            assertFalse(first.exitSignal.isDone)
            first.stop()
            first.stop()
            val second = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "warp"))
            second.stop()

            val requests = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
                .lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
            assertEquals(listOf("start", "stop", "stop", "start", "stop"), requests.map { it.getString("operation") })
            assertEquals(first.leaseId, requests[1].getString("leaseId"))
            assertEquals(first.leaseId, requests[2].getString("leaseId"))
            assertTrue(requests[1].getJSONObject("payload").getBoolean("yieldToOtherVpn"))
            assertTrue(requests[2].getJSONObject("payload").getBoolean("yieldToOtherVpn"))
            assertEquals(second.leaseId, requests[4].getString("leaseId"))
            assertTrue(requests[4].isNull("payload"))
            assertEquals(0, first.exitSignal.getNow(-1))
            assertEquals(0, second.exitSignal.getNow(-1))
        }
    }
}
