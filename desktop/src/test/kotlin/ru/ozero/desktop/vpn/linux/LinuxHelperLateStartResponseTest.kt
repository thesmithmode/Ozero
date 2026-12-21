package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperLateStartResponseTest {
    @Test
    fun `a late ready response cannot resurrect a cancelled and stopped lease`() {
        val startRequestId = CompletableFuture<String>()
        val operations = CopyOnWriteArrayList<String>()
        val stopped = CopyOnWriteArrayList<String>()
        val process = FakeBrokerProcess(responseOverride = { request ->
            val operation = request.getString("operation")
            operations += operation
            if (operation == "start") {
                startRequestId.complete(request.getString("requestId"))
                // Hold the real response until after the stop acknowledgement.
                JSONObject().put("requestId", UUID.randomUUID().toString())
                    .put("ok", true).put("result", JSONObject())
            } else {
                JSONObject().put("requestId", request.getString("requestId"))
                    .put("ok", true).put("result", JSONObject())
            }
        })
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 5_000,
            shutdownTimeoutMillis = 2_000,
            onLeaseStopped = { stopped += it },
        )
        val leaseId = UUID.randomUUID().toString()
        val failure = CompletableFuture<Throwable?>()
        Thread {
            val result = runCatching { client.start(leaseId, JSONObject().put("mode", "hev")) }
            failure.complete(result.exceptionOrNull())
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val requestId = startRequestId.get(3, TimeUnit.SECONDS)
            assertTrue(client.cancelPendingStarts(setOf("hev"), 2_000))
            process.send(
                JSONObject().put("requestId", requestId).put("ok", true)
                    .put("result", JSONObject().put("ready", "READY")),
            )

            val startFailure = failure.get(3, TimeUnit.SECONDS)
            assertTrue(startFailure is LinuxHelperBrokerException)
            assertEquals("Linux helper lease exited during startup", startFailure?.message)
            assertFalse(client.cancelPendingStarts(setOf("hev"), 2_000))
            assertEquals(listOf("start", "stop"), operations.toList())
            assertEquals(listOf(leaseId), stopped.toList())
        } finally {
            client.close()
        }
    }
}
