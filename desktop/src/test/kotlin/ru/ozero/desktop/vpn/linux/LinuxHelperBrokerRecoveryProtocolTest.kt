package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperBrokerRecoveryProtocolTest {
    @Test
    fun `invalid stop response retains both leases until replacement confirms each stop`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val underlay = uuid()
        val tunnel = uuid()
        val stopped = mutableListOf<String>()
        val attempts = mutableListOf<String>()
        val process = FakeBrokerProcess(responseOverride = { request ->
            val response = JSONObject().put("requestId", request.getString("requestId"))
            if (request.getString("operation") == "stop") {
                response.put("ok", "true").put("result", JSONObject())
            } else {
                response.put("ok", true).put("result", JSONObject().put("ready", "READY"))
            }
        })
        val replacementProcess = FakeBrokerProcess()
        val replacement = LinuxHelperSessionBrokerClient(
            launchBroker = { replacementProcess },
            expectedUid = { 1000L },
        )
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            onBrokerFailure = registry::brokerFailed,
            recoverOrphanedLease = { id, timeout ->
                attempts += id
                if (attempts.size == 1) throw IOException("Authorization unavailable")
                replacement.stopOrphanedLease(id, timeout)
            },
            onLeaseStopped = {
                stopped += it
                registry.stopped(it)
            },
        )
        try {
            val first = client.start(underlay, JSONObject().put("mode", "hev"))
            registry.track(underlay)
            val second = client.start(tunnel, JSONObject().put("mode", "warp"))
            registry.track(tunnel)

            val failure = assertThrows(LinuxHelperBrokerException::class.java) { second.stop(2_000) }
            assertEquals("Linux helper response has no status", failure.message)
            assertEquals("Authorization unavailable", failure.suppressed.single().message)
            assertThrows(ExecutionException::class.java) { first.exitSignal.get(2, TimeUnit.SECONDS) }
            assertEquals(listOf(tunnel, underlay), registry.orphanedInCleanupOrder())
            assertTrue(stopped.isEmpty())

            second.stop(2_000)
            first.stop(2_000)
            second.stop(2_000)
            first.stop(2_000)
            assertEquals(listOf(tunnel, tunnel, underlay), attempts)
            assertEquals(listOf(tunnel, underlay), stopped)
            assertTrue(registry.orphanedInCleanupOrder().isEmpty())
            val requests = replacementProcess.requests()
            assertEquals(listOf("stop", "stop"), requests.map { it.getString("operation") })
            assertEquals(listOf(tunnel, underlay), requests.map { it.getString("leaseId") })
        } finally {
            runCatching { client.close() }
            replacement.close()
        }
    }

    @Test
    fun `failed replacement authorization leaves orphan cleanup pending before next start`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val underlay = uuid()
        val tunnel = uuid()
        registry.track(underlay)
        registry.track(tunnel)
        registry.brokerFailed(helperMayHaveOwnedLeases = true)
        var launches = 0
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches++
                throw IOException("Authorization agent unavailable")
            },
        ).use { denied ->
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                registry.recoverOrphaned { denied.stopOrphanedLease(it, 2_000) }
            }
            assertTrue(failure.helperDidNotRun)
            assertEquals(listOf(tunnel, underlay), registry.orphanedInCleanupOrder())
            assertEquals(1, launches)
        }

        val process = FakeBrokerProcess()
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
        ).use { replacement ->
            registry.recoverOrphaned { replacement.stopOrphanedLease(it, 2_000) }
            assertTrue(registry.orphanedInCleanupOrder().isEmpty())
            val fresh = uuid()
            replacement.start(fresh, JSONObject().put("mode", "warp")).stop(2_000)
            val requests = process.requests()
            assertEquals(listOf("stop", "stop", "start", "stop"), requests.map { it.getString("operation") })
            assertEquals(listOf(tunnel, underlay, fresh, fresh), requests.map { it.getString("leaseId") })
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
