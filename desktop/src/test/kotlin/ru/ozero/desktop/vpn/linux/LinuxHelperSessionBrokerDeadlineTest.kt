package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerDeadlineTest {
    @Test
    fun `a start write consuming its entire deadline rolls back and permits reuse of the lease id`() {
        val process = FakeBrokerProcess()
        val leaseId = UUID.randomUUID().toString()
        val payload = JSONObject().put("mode", "hev")
        val failures = mutableListOf<Throwable>()
        val clock = RequestClock()
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            requestNanoTime = clock::read,
            diagnosticLogger = { _, failure -> failures.add(failure) },
        ).use { client ->
            clock.nextWriteMillis = 2_000
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, payload, 2_000)
            }
            assertEquals("Linux helper start timed out", failure.message)
            assertTrue(failure.cause is TimeoutException)
            assertFalse(failure.helperDidNotRun)
            assertSame(failure, failures.single())
            client.start(leaseId, payload, 2_000).use { lease ->
                assertFalse(lease.exitSignal.isDone)
            }
            assertRequests(process, leaseId, listOf("start", "stop", "start", "stop"))
        }
    }

    @Test
    fun `an overdue stop leaves the lease retryable and publishes cleanup once after confirmation`() {
        val process = FakeBrokerProcess()
        val leaseId = UUID.randomUUID().toString()
        val stopped = mutableListOf<String>()
        val clock = RequestClock()
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            requestNanoTime = clock::read,
            onLeaseStopped = stopped::add,
        ).use { client ->
            val lease = client.start(leaseId, JSONObject().put("mode", "hev"), 2_000)
            clock.nextWriteMillis = 2_001
            val failure = assertThrows(LinuxHelperBrokerException::class.java) { lease.stop(2_000) }
            assertEquals("Linux helper stop timed out", failure.message)
            assertTrue(failure.cause is TimeoutException)
            assertTrue(stopped.isEmpty())
            assertFalse(lease.exitSignal.isDone)
            lease.stop(2_000)
            lease.close()
            assertEquals(0, lease.exitSignal.get(2, TimeUnit.SECONDS))
            assertEquals(listOf(leaseId), stopped)
            assertRequests(process, leaseId, listOf("start", "stop", "stop"))
        }
    }

    private fun assertRequests(process: FakeBrokerProcess, leaseId: String, operations: List<String>) {
        val requests = process.requestBytes.toString(Charsets.UTF_8)
            .lineSequence()
            .filter(String::isNotEmpty)
            .map(::JSONObject)
            .toList()
        assertTrue(requests.all { it.getString("leaseId") == leaseId })
        assertEquals(operations, requests.map { it.getString("operation") })
    }

    private class RequestClock {
        var nextWriteMillis = 0L
        private var nowNanos = 0L

        fun read(): Long {
            val result = nowNanos
            nowNanos += TimeUnit.MILLISECONDS.toNanos(nextWriteMillis)
            nextWriteMillis = 0
            return result
        }
    }
}
