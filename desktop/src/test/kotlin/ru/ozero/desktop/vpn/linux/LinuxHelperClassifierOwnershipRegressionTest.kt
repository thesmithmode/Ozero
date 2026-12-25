package ru.ozero.desktop.vpn.linux

import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperClassifierOwnershipRegressionTest {
    @Test
    fun `quiescence accepts only the previously observed classifier exit status`() {
        listOf(17, 18).forEach { reported ->
            val requests = Collections.synchronizedList(mutableListOf<JSONObject>())
            val process = FakeBrokerProcess(responseOverride = { request ->
                requests += request
                val result = when (request.getString("operation")) {
                    "start" -> JSONObject().put("ready", "READY").put("pid", 42)
                    "quiesce-singbox" -> JSONObject().put("exitCode", reported)
                    else -> JSONObject()
                }
                JSONObject().put("requestId", request.getString("requestId")).put("ok", true).put("result", result)
            })
            client(process).use { client ->
                val id = uuid()
                val lease = client.start(id, JSONObject().put("mode", "singbox-run"))
                process.send(exitEvent(id, 17))
                assertEquals(17, lease.exitSignal.get(2, TimeUnit.SECONDS))

                if (reported == 17) {
                    client.quiesceClassifier(id, 2_000)
                } else {
                    val failure = assertThrows(IllegalArgumentException::class.java) {
                        client.quiesceClassifier(id, 2_000)
                    }
                    assertTrue(failure.message.orEmpty().contains("exit identity changed"))
                }
                assertEquals(17, lease.exitSignal.get(2, TimeUnit.SECONDS))
                assertThrows(IllegalArgumentException::class.java) { client.restartClassifier(id, 2_000) }
                assertEquals(listOf("start", "quiesce-singbox"), requests.map { it.getString("operation") })

                lease.stop(2_000)
                assertEquals(listOf("start", "quiesce-singbox", "stop"), requests.map { it.getString("operation") })
                assertTrue(requests.all { it.getString("leaseId") == id })
            }
        }
    }

    @Test
    fun `another broker cannot quiesce or restart an unowned classifier`() {
        val ownerProcess = FakeBrokerProcess(responseOverride = { request ->
            val result = if (request.getString("operation") == "start") {
                JSONObject().put("ready", "READY").put("pid", 42)
            } else {
                JSONObject()
            }
            JSONObject().put("requestId", request.getString("requestId")).put("ok", true).put("result", result)
        })
        val otherProcess = FakeBrokerProcess()
        client(ownerProcess).use { owner ->
            client(otherProcess).use { other ->
                val id = uuid()
                val lease = owner.start(id, JSONObject().put("mode", "singbox-run"))
                val otherLease = other.start(uuid(), JSONObject().put("mode", "hev"))
                val requestsBefore = otherProcess.requestCount.get()

                assertThrows(IllegalStateException::class.java) { other.quiesceClassifier(id, 2_000) }
                assertThrows(IllegalStateException::class.java) { other.restartClassifier(id, 2_000) }
                assertEquals(requestsBefore, otherProcess.requestCount.get())
                assertFalse(lease.exitSignal.isDone)
                assertFalse(otherLease.exitSignal.isDone)

                otherLease.stop(2_000)
                lease.stop(2_000)
                assertEquals(2, otherProcess.requestCount.get())
                assertEquals(2, ownerProcess.requestCount.get())
            }
        }
    }

    @Test
    fun `non classifier lease cannot be quiesced or restarted after an exit`() {
        val process = FakeBrokerProcess()
        client(process).use { client ->
            val id = uuid()
            val lease = client.start(id, JSONObject().put("mode", "hev"))
            process.send(exitEvent(id, 0))
            assertEquals(0, lease.exitSignal.get(2, TimeUnit.SECONDS))

            assertThrows(IllegalArgumentException::class.java) { client.quiesceClassifier(id, 2_000) }
            assertThrows(IllegalArgumentException::class.java) { client.restartClassifier(id, 2_000) }
            assertEquals(1, process.requestCount.get())
            lease.stop(2_000)
            assertEquals(2, process.requestCount.get())
        }
    }

    private fun client(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 100,
    )

    private fun exitEvent(leaseId: String, code: Int) =
        JSONObject().put("event", "exit").put("leaseId", leaseId).put("exitCode", code)

    private fun uuid() = UUID.randomUUID().toString()
}
