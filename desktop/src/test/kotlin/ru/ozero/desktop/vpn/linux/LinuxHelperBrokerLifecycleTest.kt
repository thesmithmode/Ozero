package ru.ozero.desktop.vpn.linux

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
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
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperBrokerLifecycleTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `replacement broker clears orphaned leases before a reconnect`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val routeLeaseId = uuid()
        val tunnelLeaseId = uuid()
        val reconnectLeaseId = uuid()
        val process = FakeBrokerProcess()
        val client = newClient(process)
        registry.track(routeLeaseId)
        registry.track(tunnelLeaseId)

        registry.brokerFailed(helperMayHaveOwnedLeases = true)
        registry.recoverOrphaned { client.stopOrphanedLease(it) }
        val reconnect = client.start(reconnectLeaseId, JSONObject().put("mode", "hev"))

        val requests = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
            .lineSequence()
            .filter { it.isNotBlank() }
            .map { JSONObject(it) }
            .toList()
        assertEquals(listOf("stop", "stop", "start"), requests.map { it.getString("operation") })
        assertEquals(listOf(tunnelLeaseId, routeLeaseId), requests.take(2).map { it.getString("leaseId") })
        assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
        assertFalse(registry.contains(routeLeaseId))
        assertFalse(registry.contains(tunnelLeaseId))

        reconnect.stop()
        client.close()
    }

    @Test
    fun `starts and stops multiple leases through one broker process`() {
        val launches = AtomicInteger()
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )

        try {
            val routeLease = client.start(uuid(), JSONObject().put("mode", "routes"))
            val hevLease = client.start(uuid(), JSONObject().put("mode", "hev"))
            assertEquals("READY", hevLease.ready.ready)
            routeLease.stop()
            hevLease.stop()

            assertEquals(1, launches.get())
            assertEquals(4, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `fake broker drains large requests instead of blocking the caller`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        val leaseId = uuid()
        val failure = AtomicReference<Throwable?>()
        val lease = AtomicReference<LinuxHelperSessionLease?>()
        val finished = CountDownLatch(1)
        val sender = Thread({
            runCatching {
                client.start(
                    leaseId,
                    JSONObject().put("mode", "hev").put("padding", "x".repeat(8_192)),
                )
            }.onSuccess(lease::set)
                .onFailure(failure::set)
            finished.countDown()
        }, "large-linux-helper-request-test").apply {
            isDaemon = true
            start()
        }

        assertTrue(finished.await(2, TimeUnit.SECONDS), "Large request write blocked the test thread")
        sender.join(100)
        failure.get()?.let { throw AssertionError("Large helper request failed", it) }
        assertTrue(process.requestBytes.size() > 8_192)

        lease.get()?.stop()
        client.close()
    }

    @Test
    fun `duplicate active lease ID is rejected without sending a second start request`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        val leaseId = uuid()

        try {
            val lease = client.start(leaseId, JSONObject().put("mode", "hev"))

            assertThrows(IllegalArgumentException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "warp"))
            }
            assertEquals(1, process.requestCount.get())
            lease.stop()
            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `stopping an unknown or already stopped lease does not launch or message the broker`() {
        val launches = AtomicInteger()
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )

        try {
            client.stop(uuid())
            assertEquals(0, launches.get())

            val leaseId = uuid()
            client.start(leaseId, JSONObject().put("mode", "hev"))
            client.stop(leaseId)
            client.stop(leaseId)

            assertEquals(1, launches.get())
            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `fake broker publishes exit synchronously even when another observer cancels`() {
        val process = FakeBrokerProcess(shutdownExitCode = 23)
        try {
            val cancelled = process.onExit()
            val observer = process.onExit()
            assertTrue(cancelled.cancel(false))
            assertTrue(process.isAlive)
            assertFalse(observer.isDone)

            process.signalExitBeforeStdoutEof()

            assertEquals(process, observer.getNow(null))
            assertEquals(23, process.onExit().getNow(null).exitValue())
            assertTrue(cancelled.isCancelled)
        } finally {
            process.destroy()
        }
    }

    @Test
    fun `lease stop uses a fresh broker after the privileged broker exits`() {
        val leaseId = uuid()
        val crashedBroker = FakeBrokerProcess()
        val replacementBroker = FakeBrokerProcess()
        lateinit var replacementClient: LinuxHelperSessionBrokerClient
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { crashedBroker },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            recoverOrphanedLease = { orphanedLeaseId, timeoutMillis ->
                replacementClient = LinuxHelperSessionBrokerClient(
                    launchBroker = { replacementBroker },
                    expectedUid = { 1000L },
                    startupTimeoutMillis = 2_000,
                    defaultRequestTimeoutMillis = 2_000,
                )
                replacementClient.stopOrphanedLease(orphanedLeaseId, timeoutMillis)
            },
        )

        val lease = client.start(leaseId, JSONObject().put("mode", "hev"))
        crashedBroker.destroy()
        assertThrows(ExecutionException::class.java) { lease.exitSignal.get(2, TimeUnit.SECONDS) }

        lease.stop()

        assertEquals(1, replacementBroker.requestCount.get())
        val sent = replacementBroker.requestBytes.toByteArray().toString(Charsets.UTF_8)
        val stopRequest = JSONObject(sent.trim())
        assertEquals("stop", stopRequest.getString("operation"))
        assertEquals(leaseId, stopRequest.getString("leaseId"))
        replacementClient.close()
        client.close()
    }

    @Test
    fun `authorization denial before helper readiness does not retry privileged stop`() {
        val launches = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                ClosedBeforeReadyProcess(exitCode = 126)
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        val leaseId = uuid()

        val failure = assertThrows(LinuxHelperBrokerException::class.java) {
            client.start(leaseId, JSONObject().put("mode", "warp"))
        }

        assertTrue(failure.helperDidNotRun)
        client.stop(leaseId)

        assertEquals(1, launches.get())
    }

    @Test
    fun `stop after a denied start does not invoke orphan recovery`() {
        val recoveries = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { ClosedBeforeReadyProcess(exitCode = 126) },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 250,
            startupTimeoutMillis = 250,
            defaultRequestTimeoutMillis = 250,
            recoverOrphanedLease = { _, _ -> recoveries.incrementAndGet() },
        )
        val leaseId = uuid()

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "warp"))
            }

            assertTrue(failure.helperDidNotRun)
            client.stop(leaseId)
            assertEquals(0, recoveries.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `authorization readiness timeout terminates broker before stopping an uncreated lease`() {
        val launches = AtomicInteger()
        val process = PendingReadinessProcess()
        val store = DesktopLogStore(tempDir.resolve("authorization-timeout.log"))
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                process
            },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 25,
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 100,
            shutdownTimeoutMillis = 100,
            diagnosticLogger = { message, failure ->
                DesktopConnectionDiagnostics.recordFailure(store, "Linux helper broker", message, failure)
            },
        )
        val leaseId = uuid()

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "warp"), timeoutMillis = 100)
            }

            assertTrue(failure.helperDidNotRun)
            client.stop(leaseId)
            assertEquals(1, launches.get())
            assertEquals(1, process.destroyCalls.get())
            val logEntries = store.readRecent()
            assertTrue(logEntries.any { it.contains("TimeoutException") })
            assertTrue(logEntries.any { it.contains("LinuxHelperSessionBrokerClient.ensureReady") })
            assertTrue(logEntries.any { it.contains("Linux helper authorization timed out") })
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun `authorization time does not consume the readiness timeout`() {
        val process = FakeBrokerProcess(authorizationDelayMillis = 60)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 250,
            startupTimeoutMillis = 25,
            defaultRequestTimeoutMillis = 2_000,
        )

        try {
            val lease = client.start(uuid(), JSONObject().put("mode", "warp"))

            assertEquals("READY", lease.ready.ready)
            lease.stop()
        } finally {
            client.close()
        }
    }

    @Test
    fun `readiness timeout begins after authorization and still terminates an unready helper`() {
        val process = FakeBrokerProcess(sendReady = false)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 250,
            startupTimeoutMillis = 25,
            defaultRequestTimeoutMillis = 100,
            shutdownTimeoutMillis = 100,
        )

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "warp"), timeoutMillis = 100)
            }

            assertTrue(failure.helperDidNotRun)
            assertEquals(1, process.destroyCalls.get())
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun `helper cannot report readiness before authorization`() {
        val process = FakeBrokerProcess(authorizationEvent = null)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            authorizationTimeoutMillis = 250,
            startupTimeoutMillis = 250,
            defaultRequestTimeoutMillis = 100,
        )

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), JSONObject().put("mode", "warp"), timeoutMillis = 100)
            }

            assertTrue(failure.message.orEmpty().contains("invalid readiness metadata"))
        } finally {
            runCatching { client.close() }
        }
    }

}
