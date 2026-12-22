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
class LinuxHelperBrokerUnreadyRecoveryTest {
    @Test
    fun `invalid readiness never triggers privileged orphan recovery`() {
        val ready = JSONObject().put("event", "ready").put("version", 1).put("uid", 1000)
        val processes = listOf<() -> FakeBrokerProcess>(
            { FakeBrokerProcess(authorizationEvent = null, readyEventOverride = ready) },
            { FakeBrokerProcess(readyEventOverride = JSONObject(ready.toString()).put("uid", 1001)) },
        )
        for (createProcess in processes) {
            val process = createProcess()
            val failures = mutableListOf<Boolean>()
            val recoveries = mutableListOf<String>()
            val id = UUID.randomUUID().toString()
            LinuxHelperSessionBrokerClient(
                launchBroker = { process },
                expectedUid = { 1000L },
                authorizationTimeoutMillis = 2_000,
                startupTimeoutMillis = 2_000,
                shutdownTimeoutMillis = 2_000,
                onBrokerFailure = { failures += it },
                recoverOrphanedLease = { leaseId, _ -> recoveries += leaseId },
            ).use { client ->
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(id, JSONObject().put("mode", "warp"))
                }
                assertTrue(failure.helperDidNotRun)
                client.stop(id)
                client.stop(UUID.randomUUID().toString())
                assertEquals(listOf(false), failures)
                assertTrue(recoveries.isEmpty())
                assertEquals(0, process.requestCount.get())
                assertFalse(process.isAlive)
            }
        }
    }
}
