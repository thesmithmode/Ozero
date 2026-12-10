package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerEventProtocolTest {
    @Test
    fun `unknown lease exit events are ignored and valid boundary exit codes complete the lease`() {
        listOf(-255, 255).forEach { exitCode ->
            val process = FakeBrokerProcess()
            val client = newClient(process)
            val leaseId = uuid()
            val lease = client.start(leaseId, JSONObject().put("mode", "hev"))

            try {
                process.send(exitEvent(uuid(), exitCode))
                assertFalse(lease.exitSignal.isDone)

                process.send(exitEvent(leaseId, exitCode))

                assertEquals(exitCode, lease.exitSignal.get(2, TimeUnit.SECONDS))
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `malformed lease exit events fail the broker and active lease`() {
        val invalidEvents = listOf(
            JSONObject().put("event", "unknown"),
            exitEvent("invalid-lease", 1),
            exitEvent(uuid(), 1).put("extra", "field"),
            exitEvent(uuid(), 256),
            JSONObject().put("event", "exit").put("leaseId", uuid()).put("exitCode", "1"),
        )

        invalidEvents.forEach { invalidEvent ->
            val process = FakeBrokerProcess()
            val client = newClient(process)
            val lease = client.start(uuid(), JSONObject().put("mode", "hev"))

            try {
                process.send(invalidEvent)

                val failure = assertThrows(ExecutionException::class.java) {
                    lease.exitSignal.get(2, TimeUnit.SECONDS)
                }
                assertTrue(failure.cause is LinuxHelperBrokerException)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `duplicate startup events invalidate the broker and active lease`() {
        val duplicateEvents = listOf(
            JSONObject().put("event", "authorized").put("version", 1).put("uid", 1000),
            JSONObject().put("event", "ready").put("version", 1).put("uid", 1000),
        )

        duplicateEvents.forEach { duplicateEvent ->
            val process = FakeBrokerProcess()
            val client = newClient(process)
            val lease = client.start(uuid(), JSONObject().put("mode", "hev"))

            try {
                process.send(duplicateEvent)

                val failure = assertThrows(ExecutionException::class.java) {
                    lease.exitSignal.get(2, TimeUnit.SECONDS)
                }
                assertTrue(failure.cause is LinuxHelperBrokerException)
            } finally {
                client.close()
            }
        }
    }

    private fun newClient(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 100,
    )

    private fun exitEvent(leaseId: String, exitCode: Int) =
        JSONObject().put("event", "exit").put("leaseId", leaseId).put("exitCode", exitCode)

    private fun uuid() = UUID.randomUUID().toString()
}
