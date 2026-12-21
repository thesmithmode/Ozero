package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperYieldPendingStartTest {
    @Test
    fun `yield applies to active leases while a second start is pending`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val process = FakeBrokerProcess(responseOverride = { request ->
            val payload = request.optJSONObject("payload")
            if (request.getString("operation") == "start" && payload?.optString("mode") == "warp") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            JSONObject()
                .put("requestId", request.getString("requestId"))
                .put("ok", true)
                .put("result", JSONObject().put("ready", "READY"))
        })
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 5_000,
            shutdownTimeoutMillis = 100,
        )
        val secondStart = FutureTask {
            client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "warp"))
        }
        val thread = Thread(secondStart).apply { isDaemon = true }
        try {
            val first = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            thread.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            client.markYieldForActiveLeases()
            release.countDown()
            val second = secondStart.get(2, TimeUnit.SECONDS)
            first.stop()
            second.stop()
            val requests = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
                .lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
            assertEquals(listOf("start", "start", "stop", "stop"), requests.map { it.getString("operation") })
            assertEquals(first.leaseId, requests[2].getString("leaseId"))
            assertTrue(requests[2].getJSONObject("payload").getBoolean("yieldToOtherVpn"))
            assertEquals(second.leaseId, requests[3].getString("leaseId"))
            assertTrue(requests[3].isNull("payload"))
            assertFalse(first.exitSignal.isCompletedExceptionally)
            assertFalse(second.exitSignal.isCompletedExceptionally)
        } finally {
            release.countDown()
            client.close()
            thread.join(1_000)
        }
    }
}
