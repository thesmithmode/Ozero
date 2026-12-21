package ru.ozero.desktop.vpn.linux

import java.util.UUID
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperRecoveryAuthorizationRetryTest {
    @Test
    fun `denied replacement authorization preserves orphan until a later authorized stop`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val leaseId = UUID.randomUUID().toString()
        registry.track(leaseId)
        registry.brokerFailed(helperMayHaveOwnedLeases = true)
        val denied = LinuxHelperSessionBrokerClient(
            launchBroker = {
                throw LinuxHelperBrokerException(
                    "authorization denied",
                    helperDidNotRun = true,
                )
            },
            expectedUid = { 1000L },
        )

        try {
            assertThrows(LinuxHelperBrokerException::class.java) {
                registry.stop(leaseId, 2_000, denied) { error("Unexpected replacement") }
            }
            assertTrue(registry.contains(leaseId))
            assertEquals(listOf(leaseId), registry.orphanedInCleanupOrder())

            val process = FakeBrokerProcess()
            LinuxHelperSessionBrokerClient(
                launchBroker = { process },
                expectedUid = { 1000L },
                startupTimeoutMillis = 2_000,
                defaultRequestTimeoutMillis = 2_000,
            ).use { replacement ->
                registry.stop(leaseId, 2_000, replacement) { error("Unexpected replacement") }
                val requests = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
                    .lineSequence().filter { it.isNotBlank() }.map(::JSONObject).toList()
                assertEquals(listOf("stop"), requests.map { it.getString("operation") })
                assertEquals(leaseId, requests.single().getString("leaseId"))
            }
            assertFalse(registry.contains(leaseId))
            assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
        } finally {
            runCatching { denied.close() }
        }
    }
}
