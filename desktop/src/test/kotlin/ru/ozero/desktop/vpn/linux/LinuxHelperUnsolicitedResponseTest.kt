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

class LinuxHelperUnsolicitedResponseTest {
    @Test
    fun `late responses cannot complete or invalidate an unrelated lease`() {
        val process = FakeBrokerProcess()
        client(process).use { broker ->
            val id = uuid()
            val lease = broker.start(id, JSONObject().put("mode", "hev"))
            process.send(JSONObject().put("requestId", uuid()).put("ok", "invalid"))
            // The exit event follows the unsolicited response on the same output stream.
            process.send(JSONObject().put("event", "exit").put("leaseId", id).put("exitCode", 7))
            assertEquals(7, lease.exitSignal.get(2, TimeUnit.SECONDS))

            val nextId = uuid()
            val next = broker.start(nextId, JSONObject().put("mode", "hev"))
            assertFalse(next.exitSignal.isDone)
            broker.stop(nextId)
            assertEquals(0, next.exitSignal.get(2, TimeUnit.SECONDS))
            assertEquals(3, process.requestCount.get())
        }
    }

    @Test
    fun `invalid response identity fails active lease even without pending requests`() {
        val process = FakeBrokerProcess()
        client(process).use { broker ->
            val lease = broker.start(uuid(), JSONObject().put("mode", "hev"))
            process.send(JSONObject().put("requestId", "invalid").put("ok", true).put("result", JSONObject()))
            val failure = assertThrows(ExecutionException::class.java) {
                lease.exitSignal.get(2, TimeUnit.SECONDS)
            }
            assertTrue(failure.cause is LinuxHelperBrokerException)
            assertTrue(failure.cause?.message.orEmpty().contains("invalid request identity"))
            assertEquals(1, process.requestCount.get())
        }
    }

    private fun client(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 2_000,
    )

    private fun uuid() = UUID.randomUUID().toString()
}
