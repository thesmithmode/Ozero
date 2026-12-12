package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperBrokerReadFailureRecoveryTest {
    private val payload = JSONObject().put("mode", "hev")

    private fun client(process: FakeBrokerProcess, failed: (Boolean) -> Unit = {}) =
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 2_000,
            onBrokerFailure = failed,
        )

    @Test
    fun `invalid event after readiness terminates the discarded helper before explicit close`() {
        val process = FakeBrokerProcess()
        val discarded = CountDownLatch(1)
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val previousId = UUID.randomUUID().toString()
        registry.track(previousId)
        val broken = client(process) { mayOwnLeases ->
            registry.brokerFailed(mayOwnLeases)
            discarded.countDown()
        }
        try {
            val lease = broken.start(previousId, payload)
            process.send(JSONObject().put("event", "invalid"))
            val failure = assertThrows(ExecutionException::class.java) {
                lease.exitSignal.get(2, TimeUnit.SECONDS)
            }
            assertTrue(failure.cause is LinuxHelperBrokerException)
            assertTrue(discarded.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(previousId), registry.orphanedInCleanupOrder())
            // The singleton drops its reference on failure. No caller remains to close this client.
            assertTrue(process.waitFor(2, TimeUnit.SECONDS), "discarded helper still owns its open input pipe")
            assertEquals(1, process.requestCount.get())

            val replacement = FakeBrokerProcess()
            client(replacement).use { next ->
                registry.recoverOrphaned { next.stopOrphanedLease(it, 2_000) }
                assertFalse(registry.contains(previousId))
                next.start(UUID.randomUUID().toString(), payload).close()
                assertEquals(3, replacement.requestCount.get())
                val requests = replacement.requestBytes.toString(Charsets.UTF_8).lineSequence()
                    .filter(String::isNotBlank).map { JSONObject(it) }.toList()
                assertEquals(listOf("stop", "start", "stop"), requests.map { it.getString("operation") })
                assertEquals(previousId, requests.first().getString("leaseId"))
            }
        } finally {
            broken.close()
        }
        assertEquals(1, process.destroyCalls.get())
    }

    @Test
    fun `output EOF without process exit shuts down the old session once`() {
        val process = FakeBrokerProcess()
        client(process).use { broker ->
            val lease = broker.start(UUID.randomUUID().toString(), payload)
            process.closeStdout()
            val failure = assertThrows(ExecutionException::class.java) {
                lease.exitSignal.get(2, TimeUnit.SECONDS)
            }
            assertTrue(failure.cause is java.io.EOFException)
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
            assertEquals(1, process.requestCount.get())
        }
        assertEquals(1, process.destroyCalls.get())
    }

    @Test
    fun `invalid response while a request is pending cannot strand a live authorized process`() {
        val process = FakeBrokerProcess(responseOverride = { request ->
            JSONObject().put("requestId", request.getString("requestId")).put("ok", "invalid")
        })
        val broken = client(process)
        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                broken.start(UUID.randomUUID().toString(), payload)
            }
            assertTrue(failure.message.orEmpty().contains("no status"))
            assertTrue(process.waitFor(2, TimeUnit.SECONDS), "helper still alive after unusable response")
            assertEquals(1, process.requestCount.get())
        } finally {
            broken.close()
        }
        assertEquals(1, process.destroyCalls.get())
    }
}
