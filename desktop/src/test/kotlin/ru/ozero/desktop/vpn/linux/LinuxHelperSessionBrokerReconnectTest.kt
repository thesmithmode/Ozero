package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperSessionBrokerReconnectTest {
    @Test
    fun `reconnect triggered by lease exit sees every orphan before starting replacement`() {
        val process = FakeBrokerProcess()
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val underlay = UUID.randomUUID().toString()
        val tunnel = UUID.randomUUID().toString()
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            onBrokerFailure = registry::brokerFailed,
        ).use { client ->
            registry.track(underlay)
            client.start(underlay, JSONObject().put("mode", "warp"))
            registry.track(tunnel)
            val lease = client.start(tunnel, JSONObject().put("mode", "hev"))
            val observed = lease.exitSignal.handle { _, _ -> registry.orphanedInCleanupOrder() }

            process.destroy()

            assertEquals(listOf(tunnel, underlay), observed.get(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `unexpected tunnel exit retains its status through stop retry and isolates replacement`() {
        val process = FakeBrokerProcess(stopFailureCount = 1)
        LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L }).use { client ->
            val payload = JSONObject().put("mode", "hev")
            val first = client.start(UUID.randomUUID().toString(), payload)
            val exit = JSONObject().put("event", "exit").put("leaseId", first.leaseId).put("exitCode", 23)
            process.send(exit)
            assertEquals(23, first.exitSignal.get(3, TimeUnit.SECONDS))
            assertThrows(LinuxHelperBrokerException::class.java) { first.stop() }
            first.stop()
            assertEquals(23, first.exitSignal.getNow(null))

            val replacement = client.start(UUID.randomUUID().toString(), payload)
            process.send(exit)
            client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "warp")).stop()
            assertFalse(replacement.exitSignal.isDone)
            replacement.stop()
            assertEquals(0, replacement.exitSignal.getNow(null))
        }
    }
}
