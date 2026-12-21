package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperBrokerBrokenStopRetryTest {
    @Test
    fun `missing recovery keeps the failed lease retryable`() {
        val process = FakeBrokerProcess()
        val stopped = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            onLeaseStopped = { stopped.incrementAndGet() },
        )
        try {
            val lease = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "warp"))
            process.send(JSONObject().put("event", "invalid"))
            val failure = assertThrows(ExecutionException::class.java) {
                lease.exitSignal.get(3, TimeUnit.SECONDS)
            }.cause
            repeat(2) {
                val stopFailure = assertThrows(LinuxHelperBrokerException::class.java) { lease.stop(2_000) }
                assertSame(failure, stopFailure)
                assertTrue(stopFailure.suppressed.isEmpty())
            }
            assertEquals(0, stopped.get())
        } finally {
            process.destroy()
            runCatching { client.close() }
        }
    }

    @Test
    fun `rethrowing the broker failure during recovery leaves stop retryable`() {
        val process = FakeBrokerProcess()
        val recoveries = AtomicInteger()
        val stopped = AtomicInteger()
        lateinit var brokerFailure: Throwable
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            recoverOrphanedLease = { _, _ ->
                if (recoveries.incrementAndGet() == 1) throw brokerFailure
            },
            onLeaseStopped = { stopped.incrementAndGet() },
        )
        try {
            val lease = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            process.send(JSONObject().put("event", "invalid"))
            brokerFailure = requireNotNull(
                assertThrows(ExecutionException::class.java) {
                    lease.exitSignal.get(3, TimeUnit.SECONDS)
                }.cause,
            )
            val stopFailure = assertThrows(LinuxHelperBrokerException::class.java) { lease.stop(2_000) }
            assertSame(brokerFailure, stopFailure)
            assertTrue(stopFailure.suppressed.isEmpty())
            assertEquals(0, stopped.get())
            lease.stop(2_000)
            lease.stop(2_000)
            assertEquals(2, recoveries.get())
            assertEquals(1, stopped.get())
        } finally {
            process.destroy()
            runCatching { client.close() }
        }
    }
}
