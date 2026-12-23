package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.ExecutionException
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
class LinuxHelperBrokerCallbackFailureTest {
    @Test
    fun `notification failures cannot strand a stopped or recovered lease`() {
        for (brokerFails in listOf(false, true)) {
            val process = FakeBrokerProcess()
            val recoveries = AtomicInteger()
            val stopped = AtomicInteger()
            val brokerNotifications = AtomicInteger()
            val diagnostics = AtomicInteger()
            val client = LinuxHelperSessionBrokerClient(
                launchBroker = { process },
                expectedUid = { 1000L },
                recoverOrphanedLease = { _, _ -> recoveries.incrementAndGet() },
                onLeaseStopped = {
                    stopped.incrementAndGet()
                    error("stop notification failed")
                },
                onBrokerFailure = {
                    brokerNotifications.incrementAndGet()
                    error("broker notification failed")
                },
                diagnosticLogger = { _, _ ->
                    diagnostics.incrementAndGet()
                    error("diagnostic failed")
                },
            )
            try {
                val lease = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
                if (brokerFails) {
                    process.send(JSONObject().put("event", "invalid"))
                    assertThrows(ExecutionException::class.java) { lease.exitSignal.get(3, TimeUnit.SECONDS) }
                    assertEquals(1, brokerNotifications.get())
                    assertEquals(1, diagnostics.get())
                }
                lease.stop(2_000)
                lease.stop(2_000)
                assertEquals(if (brokerFails) 1 else 0, recoveries.get())
                assertEquals(1, stopped.get())
                if (brokerFails) {
                    assertTrue(lease.exitSignal.isCompletedExceptionally)
                } else {
                    assertEquals(0, lease.exitSignal.get(3, TimeUnit.SECONDS))
                }
            } finally {
                process.destroy()
                runCatching { client.close() }
            }
        }
    }
}
