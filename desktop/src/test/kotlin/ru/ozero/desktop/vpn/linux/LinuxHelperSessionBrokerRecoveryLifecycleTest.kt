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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerRecoveryLifecycleTest {
    @Test
    fun `partial orphan cleanup retains only unfinished leases and their yield decisions`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val first = uuid()
        val second = uuid()
        val third = uuid()
        val unknown = uuid()
        listOf(first, second, third).forEach { registry.track(it) }
        registry.yielded(second)
        registry.yielded(third)
        registry.yielded(unknown)
        assertFalse(registry.isYielding(unknown))
        registry.brokerFailed(helperMayHaveOwnedLeases = false)
        assertTrue(registry.orphanedInCleanupOrder().isEmpty())
        registry.brokerFailed(helperMayHaveOwnedLeases = true)
        val attempts = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            registry.recoverOrphaned {
                attempts += it
                if (it == second) error("cleanup failed")
            }
        }
        assertEquals(listOf(third, second), attempts)
        assertEquals(listOf(second, first), registry.orphanedInCleanupOrder())
        assertFalse(registry.contains(third))
        assertFalse(registry.isYielding(third))
        assertTrue(registry.isYielding(second))
        registry.recoverOrphaned { attempts += it }
        assertEquals(listOf(third, second, second, first), attempts)
        assertTrue(registry.orphanedInCleanupOrder().isEmpty())
        assertFalse(registry.isYielding(second))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `orphan recovery retains the yield decision across a failed stop`(yielded: Boolean) {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val leaseId = uuid()
        val originalProcess = FakeBrokerProcess()
        val replacementProcess = FakeBrokerProcess(stopFailureCount = 1)
        val original = LinuxHelperSessionBrokerClient(
            launchBroker = { originalProcess },
            expectedUid = { 1000L },
            onLeaseYielded = { registry.yielded(it) },
            onBrokerFailure = { registry.brokerFailed(it) },
        )
        val replacement = LinuxHelperSessionBrokerClient(
            launchBroker = { replacementProcess },
            expectedUid = { 1000L },
        )
        try {
            registry.track(leaseId)
            val lease = original.start(leaseId, JSONObject().put("mode", "routes"))
            if (yielded) original.markYieldForActiveLeases()
            originalProcess.send(JSONObject().put("event", "invalid"))
            assertThrows(ExecutionException::class.java) { lease.exitSignal.get(2, TimeUnit.SECONDS) }
            assertThrows(LinuxHelperBrokerException::class.java) {
                registry.stop(leaseId, 2_000, replacement) { replacement }
            }
            assertEquals(yielded, registry.isYielding(leaseId))
            registry.stop(leaseId, 2_000, replacement) { replacement }
            val requests = replacementProcess.requests()
            assertEquals(listOf(leaseId, leaseId), requests.map { it.getString("leaseId") })
            assertTrue(
                requests.all {
                    if (yielded) it.getJSONObject("payload").getBoolean("yieldToOtherVpn") else it.isNull("payload")
                },
            )
            assertEquals(false, registry.isYielding(leaseId))
        } finally {
            originalProcess.destroy()
            runCatching { original.close() }
            replacement.close()
        }
    }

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
            registry.stop(second, 2_000, replacement) { replacement }
            assertEquals(listOf(first), registry.orphanedInCleanupOrder())
            registry.stop(first, 2_000, replacement) { replacement }
            registry.stop(second, 2_000, replacement) { error("Lease already stopped") }
            registry.stop(first, 2_000, null) { error("Lease already stopped") }
            assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
            val requests = process.requests()
            assertEquals(listOf(second, second, first), requests.map { it.getString("leaseId") })
            assertTrue(requests.all { it.getString("operation") == "stop" })
            assertEquals(1, launches)
        }
    }

    @Test
    fun `orphan stop resolves the current client instead of using a stale captured client`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val id = uuid()
        val staleProcess = FakeBrokerProcess()
        val replacementProcess = FakeBrokerProcess()
        val stale = LinuxHelperSessionBrokerClient(launchBroker = { staleProcess }, expectedUid = { 1000L })
        val replacement = LinuxHelperSessionBrokerClient(launchBroker = { replacementProcess }, expectedUid = { 1000L })
        try {
            registry.track(id)
            registry.brokerFailed(helperMayHaveOwnedLeases = true)
            registry.stop(id, 2_000, stale) { replacement }
            assertEquals(0, staleProcess.requestCount.get())
            assertEquals(1, replacementProcess.requestCount.get())
            assertFalse(registry.contains(id))
        } finally {
            staleProcess.destroy()
            runCatching { stale.close() }
            replacement.close()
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
