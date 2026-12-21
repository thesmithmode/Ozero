package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperSessionBrokerRecoveryConcurrencyTest {
    @Test
    fun `concurrent stop waits for the existing orphan recovery`() {
        val process = FakeBrokerProcess()
        val recoveryEntered = CountDownLatch(1)
        val releaseRecovery = CountDownLatch(1)
        val recoveries = AtomicInteger()
        val stopped = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            recoverOrphanedLease = { _, _ ->
                recoveries.incrementAndGet()
                recoveryEntered.countDown()
                check(releaseRecovery.await(5, TimeUnit.SECONDS))
            },
            onLeaseStopped = { stopped.incrementAndGet() },
        )
        try {
            val lease = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            process.send(JSONObject().put("event", "invalid"))
            lease.exitSignal.handle { _, _ -> Unit }.get(3, TimeUnit.SECONDS)
            val first = CompletableFuture.runAsync { lease.stop(3_000) }
            assertTrue(recoveryEntered.await(3, TimeUnit.SECONDS))

            assertThrows(LinuxHelperBrokerException::class.java) { lease.stop(100) }
            assertEquals(1, recoveries.get())
            releaseRecovery.countDown()
            first.get(3, TimeUnit.SECONDS)
            lease.stop(100)
            client.stop(lease.leaseId, 100)
            assertEquals(1, recoveries.get())
            assertEquals(1, stopped.get())
        } finally {
            releaseRecovery.countDown()
            process.destroy()
            runCatching { client.close() }
        }
    }

    @Test
    fun `failed orphan recovery remains retryable`() {
        val process = FakeBrokerProcess()
        val recoveries = AtomicInteger()
        val stopped = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            recoverOrphanedLease = { _, _ ->
                if (recoveries.incrementAndGet() == 1) error("Recovery failed")
            },
            onLeaseStopped = { stopped.incrementAndGet() },
        )
        try {
            val lease = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "warp"))
            process.send(JSONObject().put("event", "invalid"))
            lease.exitSignal.handle { _, _ -> Unit }.get(3, TimeUnit.SECONDS)
            assertThrows(LinuxHelperBrokerException::class.java) { lease.stop(2_000) }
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
