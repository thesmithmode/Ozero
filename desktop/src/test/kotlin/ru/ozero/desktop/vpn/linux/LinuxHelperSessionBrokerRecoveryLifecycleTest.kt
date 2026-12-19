package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerRecoveryLifecycleTest {
    @Test
    fun `explicit orphan recovery clears stale leases before a new lease`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val brokerFailureHandled = CountDownLatch(1)
        val firstLeaseId = uuid()
        val secondLeaseId = uuid()
        val crashedProcess = FakeBrokerProcess()
        val crashedClient = LinuxHelperSessionBrokerClient(
            launchBroker = { crashedProcess },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            onBrokerFailure = { helperMayHaveOwnedLeases ->
                registry.brokerFailed(helperMayHaveOwnedLeases)
                brokerFailureHandled.countDown()
            },
        )
        val replacementProcess = FakeBrokerProcess(stopFailureCount = 1)
        val replacementClient = LinuxHelperSessionBrokerClient(
            launchBroker = { replacementProcess },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )

        try {
            val firstLease = crashedClient.start(firstLeaseId, JSONObject().put("mode", "hev"))
            registry.track(firstLeaseId)
            val secondLease = crashedClient.start(secondLeaseId, JSONObject().put("mode", "warp"))
            registry.track(secondLeaseId)
            crashedProcess.destroy()

            assertThrows(ExecutionException::class.java) { firstLease.exitSignal.get(2, TimeUnit.SECONDS) }
            assertThrows(ExecutionException::class.java) { secondLease.exitSignal.get(2, TimeUnit.SECONDS) }
            assertTrue(brokerFailureHandled.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(secondLeaseId, firstLeaseId), registry.orphanedInCleanupOrder())

            assertThrows(LinuxHelperBrokerException::class.java) {
                registry.recoverOrphaned { replacementClient.stopOrphanedLease(it) }
            }
            assertEquals(listOf(secondLeaseId, firstLeaseId), registry.orphanedInCleanupOrder())

            registry.recoverOrphaned { replacementClient.stopOrphanedLease(it) }
            assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())

            val requestsBeforeNewStart = replacementProcess.requests()
            assertEquals(listOf("stop", "stop", "stop"), requestsBeforeNewStart.map { it.getString("operation") })

            replacementClient.start(uuid(), JSONObject().put("mode", "hev")).stop()

            val allRequests = replacementProcess.requests()
            assertEquals(
                listOf("stop", "stop", "stop", "start", "stop"),
                allRequests.map { it.getString("operation") },
            )
            assertEquals(
                listOf(secondLeaseId, secondLeaseId, firstLeaseId),
                allRequests.take(3).map { it.getString("leaseId") },
            )
        } finally {
            runCatching { crashedClient.close() }
            replacementClient.close()
        }
    }

    @Test
    fun `orphan retry on an existing replacement still sends stop before retiring the lease`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val first = uuid()
        val second = uuid()
        registry.track(first)
        registry.track(second)
        registry.brokerFailed(helperMayHaveOwnedLeases = true)
        val process = FakeBrokerProcess(stopFailureCount = 1)
        var launches = 0
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches++
                process
            },
            expectedUid = { 1000L },
        ).use { replacement ->
            registry.stop(uuid(), 2_000, null) { error("Unknown leases must not launch a broker") }
            assertThrows(LinuxHelperBrokerException::class.java) {
                registry.stop(second, 2_000, null) { replacement }
            }
            assertEquals(listOf(second, first), registry.orphanedInCleanupOrder())
            registry.stop(second, 2_000, replacement) { error("Broker already running") }
            assertEquals(listOf(first), registry.orphanedInCleanupOrder())
            registry.stop(first, 2_000, replacement) { error("Broker already running") }
            registry.stop(second, 2_000, replacement) { error("Lease already stopped") }
            registry.stop(first, 2_000, null) { error("Lease already stopped") }
            assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
            val requests = process.requests()
            assertEquals(listOf(second, second, first), requests.map { it.getString("leaseId") })
            assertTrue(requests.all { it.getString("operation") == "stop" })
            assertEquals(1, launches)
        }
    }

    private fun uuid(): String = UUID.randomUUID().toString()

    private fun FakeBrokerProcess.requests(): List<JSONObject> = requestBytes.toByteArray()
        .toString(Charsets.UTF_8)
        .lineSequence()
        .filter(String::isNotBlank)
        .map(::JSONObject)
        .toList()
}
