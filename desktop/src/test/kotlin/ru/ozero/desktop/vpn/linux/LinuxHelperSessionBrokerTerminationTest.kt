package ru.ozero.desktop.vpn.linux

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerTerminationTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `shutdown timeout leaves helper alive instead of killing before cleanup`() {
        val process = FakeBrokerProcess(stayAliveOnClose = true)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 10,
        )
        client.start(uuid(), JSONObject().put("mode", "hev"))

        assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
        assertEquals(0, process.destroyCalls.get())
        process.destroy()
    }

    @Test
    fun `unclean helper shutdown preserves active lease for replacement broker recovery`() {
        val leaseId = uuid()
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val process = FakeBrokerProcess(shutdownExitCode = 1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            onBrokerFailure = registry::brokerFailed,
        )
        val replacementProcess = FakeBrokerProcess(stopFailureCount = 1)
        val replacement = newClient(replacementProcess)

        try {
            client.start(leaseId, JSONObject().put("mode", "hev"))
            registry.track(leaseId)

            assertThrows(LinuxHelperBrokerException::class.java) { client.close() }

            assertEquals(listOf(leaseId), registry.orphanedInCleanupOrder())
            assertEquals(0, process.destroyCalls.get())

            assertThrows(LinuxHelperBrokerException::class.java) {
                registry.recoverOrphaned { replacement.stopOrphanedLease(it) }
            }
            assertEquals(listOf(leaseId), registry.orphanedInCleanupOrder())

            registry.recoverOrphaned { replacement.stopOrphanedLease(it) }

            val recoveryRequests = replacementProcess.requestBytes.toByteArray().toString(Charsets.UTF_8)
                .lineSequence()
                .filter { it.isNotBlank() }
                .map(::JSONObject)
                .toList()
            assertEquals(listOf("stop", "stop"), recoveryRequests.map { it.getString("operation") })
            assertEquals(listOf(leaseId, leaseId), recoveryRequests.map { it.getString("leaseId") })
            assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
        } finally {
            runCatching { client.close() }
            replacement.close()
        }
    }

    @Test
    fun `broker EOF fails a pending start instead of leaving it usable`() {
        val process = FakeBrokerProcess(ignoreStarts = true)
        val client = newClient(process)
        val failure = AtomicReference<Throwable?>()
        val start = Thread {
            runCatching { client.start(uuid(), JSONObject().put("mode", "hev"), 10_000) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(process.requestSeen.await(2, TimeUnit.SECONDS))
            process.closeStdout()
            start.join(2_000)
            assertFalse(start.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
        } finally {
            client.close()
        }
    }

    @Test
    fun `blocked broker write is bounded and does not hold the state lock`() {
        val process = FakeBrokerProcess().apply { blockRequestWritesWithFullPipe() }
        val failed = CountDownLatch(1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            defaultRequestTimeoutMillis = 200,
            shutdownTimeoutMillis = 100,
            onBrokerFailure = { failed.countDown() },
        )
        val failure = AtomicReference<Throwable?>()
        val start = Thread {
            runCatching { client.start(uuid(), JSONObject().put("mode", "hev"), 200) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }
        val cancelled = AtomicReference<Boolean>()
        val cancellationFinished = CountDownLatch(1)
        var cancellation: Thread? = null

        try {
            assertTrue(process.writeEntered.await(2, TimeUnit.SECONDS))
            cancellation = Thread {
                cancelled.set(client.cancelPendingStartsAsync(setOf("hev"), 200))
                cancellationFinished.countDown()
            }.apply {
                isDaemon = true
                start()
            }
            assertTrue(cancellationFinished.await(1, TimeUnit.SECONDS))
            assertEquals(true, cancelled.get())
            assertTrue(failed.await(2, TimeUnit.SECONDS))
            start.join(2_000)
            assertFalse(start.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
            val startFailure = failure.get() as LinuxHelperBrokerException
            assertTrue(startFailure.message.orEmpty().contains("request write timed out"))
            assertTrue(process.waitFor(1, TimeUnit.SECONDS))
            assertEquals(0, process.destroyCalls.get())
        } finally {
            process.destroy()
            start.join(1_000)
            cancellation?.join(1_000)
            runCatching { client.close() }
        }
    }

    @Test
    fun `closed helper stdin fails request and terminates broker`() {
        val process = FakeBrokerProcess()
        val failed = CountDownLatch(1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            defaultRequestTimeoutMillis = 1_000,
            shutdownTimeoutMillis = 100,
            onBrokerFailure = { failed.countDown() },
        )
        process.closeStdin()

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "hev"), 1_000)
            }
            assertTrue(failure.message.orEmpty().contains("Could not write"))
            assertTrue(failed.await(1, TimeUnit.SECONDS))
            assertTrue(process.waitFor(1, TimeUnit.SECONDS))
            assertEquals(0, process.destroyCalls.get())
        } finally {
            process.destroy()
            runCatching { client.close() }
        }
    }

    @Test
    fun `stop during pending start sends a concurrent lease cancellation`() {
        val process = FakeBrokerProcess(ignoreStarts = true)
        val client = newClient(process)
        val leaseId = uuid()
        val failure = AtomicReference<Throwable?>()
        val startFailure = Thread {
            runCatching { client.start(leaseId, JSONObject().put("mode", "hev"), 10_000) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(process.requestSeen.await(2, TimeUnit.SECONDS))
            val cancellationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var cancelled = false
            while (!cancelled && System.nanoTime() < cancellationDeadline) {
                cancelled = client.cancelPendingStarts(setOf("hev"), 2_000)
                if (!cancelled) Thread.yield()
            }
            assertTrue(cancelled)
            startFailure.join(2_000)
            assertFalse(startFailure.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `synchronous cancellation terminates a broker still waiting for readiness`() {
        assertPendingReadinessStartCanBeCancelled { client, mode ->
            client.cancelPendingStarts(setOf(mode), 2_000)
        }
    }

    @Test
    fun `asynchronous cancellation terminates a broker still waiting for readiness`() {
        assertPendingReadinessStartCanBeCancelled { client, mode ->
            client.cancelPendingStartsAsync(setOf(mode), 2_000)
        }
    }

    private fun assertPendingReadinessStartCanBeCancelled(cancel: (LinuxHelperSessionBrokerClient, String) -> Boolean) {
        val launches = AtomicInteger()
        val process = PendingReadinessProcess()
        val launched = CountDownLatch(1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                launched.countDown()
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 5_000,
            defaultRequestTimeoutMillis = 5_000,
            shutdownTimeoutMillis = 100,
        )
        val leaseId = uuid()
        val mode = "warp"
        val failure = AtomicReference<Throwable?>()
        val start = Thread {
            runCatching { client.start(leaseId, JSONObject().put("mode", mode), 5_000) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(launched.await(2, TimeUnit.SECONDS))
            assertTrue(cancel(client, mode))
            start.join(1_000)

            assertFalse(start.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
            val brokerFailure = failure.get() as LinuxHelperBrokerException
            assertTrue(brokerFailure.helperDidNotRun)
            assertTrue(brokerFailure.discardBroker)
            assertEquals(1, process.destroyCalls.get())
            assertEquals(0, process.exitValue())
            assertTrue(process.requestBytes.toByteArray().isEmpty())

            client.stop(leaseId)
            client.stop(leaseId)
            assertEquals(1, launches.get())
            assertTrue(process.requestBytes.toByteArray().isEmpty())
        } finally {
            process.destroy()
            start.join(1_000)
            runCatching { client.close() }
        }
    }

}
