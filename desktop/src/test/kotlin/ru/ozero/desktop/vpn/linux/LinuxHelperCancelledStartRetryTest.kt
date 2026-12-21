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
class LinuxHelperCancelledStartRetryTest {
    @Test
    fun `a rejected cancellation stop can be retried while startup is pending`() {
        val process = FakeBrokerProcess(ignoreStarts = true, stopFailureCount = 1)
        val stopped = CopyOnWriteArrayList<String>()
        val leaseId = UUID.randomUUID().toString()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 5_000,
            shutdownTimeoutMillis = 2_000,
            onLeaseStopped = { stopped += it },
        )
        val failure = CompletableFuture<Throwable?>()
        Thread {
            val result = runCatching { client.start(leaseId, JSONObject().put("mode", "hev")) }
            failure.complete(result.exceptionOrNull())
        }.apply {
            isDaemon = true
            start()
        }
        try {
            assertTrue(process.requestSeen.await(3, TimeUnit.SECONDS))
            assertTrue(client.cancelPendingStarts(setOf("hev"), 2_000))
            assertFalse(failure.isDone)
            assertTrue(stopped.isEmpty())
            assertTrue(client.cancelPendingStarts(setOf("hev"), 2_000))

            assertTrue(failure.get(3, TimeUnit.SECONDS) is LinuxHelperBrokerException)
            assertFalse(client.cancelPendingStarts(setOf("hev"), 2_000))
            assertEquals(listOf(leaseId), stopped.toList())
            assertEquals(3, process.requestCount.get())
            assertTrue(process.isAlive)
        } finally {
            client.close()
        }
    }
}
