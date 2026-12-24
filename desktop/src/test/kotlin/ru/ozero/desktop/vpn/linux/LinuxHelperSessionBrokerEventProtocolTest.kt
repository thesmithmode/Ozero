package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
    fun `classifier restart has no replacement payload or implicit stop on failure`() {
        val requests = mutableListOf<JSONObject>()
        var attempts = 0
        val process = FakeBrokerProcess(responseOverride = { request ->
            requests += request
            val response = JSONObject().put("requestId", request.getString("requestId"))
            when (request.getString("operation")) {
                "restart-singbox" -> if (++attempts == 1) {
                    response.put("ok", false).put("error", "retry failed")
                        .put("error_code", "HELPER_FAILED").put("error_params", JSONObject())
                } else {
                    response.put("ok", true).put("result", JSONObject().put("ready", "READY").put("pid", 44))
                }
                "start" -> response.put("ok", true).put("result", JSONObject().put("ready", "READY").put("pid", 42))
                else -> response.put("ok", true).put("result", JSONObject())
            }
        })
        newClient(process).use { client ->
            val id = uuid()
            val lease = client.start(id, JSONObject().put("mode", "singbox-run"))
            assertThrows(IllegalArgumentException::class.java) { client.restartClassifier(id, 2_000) }
            process.send(exitEvent(id, 17))
            assertEquals(17, lease.exitSignal.get(2, TimeUnit.SECONDS))
            assertThrows(LinuxHelperBrokerException::class.java) { client.restartClassifier(id, 2_000) }
            assertEquals(listOf("start", "restart-singbox"), requests.map { it.getString("operation") })
            val replacement = client.restartClassifier(id, 2_000)
            assertEquals(44L, replacement.ready.pid)
            assertFalse(replacement.exitSignal.isDone)
            assertTrue(requests.drop(1).all { it.isNull("payload") })
            process.send(exitEvent(id, 18))
            assertEquals(18, replacement.exitSignal.get(2, TimeUnit.SECONDS))
            replacement.stop()
            assertEquals(
                listOf("start", "restart-singbox", "restart-singbox", "stop"),
                requests.map { it.getString("operation") }
            )
            assertTrue(requests.all { it.getString("leaseId") == id })
        }
    }

    @Test
    fun `quiescence verifies actual exit and forbids restart without implicit stop`() {
        val requests = mutableListOf<JSONObject>()
        var attempts = 0
        val process = FakeBrokerProcess(responseOverride = { request ->
            requests += request
            val response = JSONObject().put("requestId", request.getString("requestId"))
            val result = when (request.getString("operation")) {
                "start" -> JSONObject().put("ready", "READY").put("pid", 42)
                "quiesce-singbox" -> when (++attempts) {
                    1 -> JSONObject().put("exitCode", "0")
                    2 -> JSONObject().put("exitCode", 256)
                    else -> JSONObject().put("exitCode", -15)
                }
                else -> JSONObject()
            }
            response.put("ok", true).put("result", result)
        })
        newClient(process).use { client ->
            val id = uuid()
            val lease = client.start(id, JSONObject().put("mode", "singbox-run"))
            repeat(2) {
                assertThrows(IllegalArgumentException::class.java) { client.quiesceClassifier(id, 2_000) }
                assertFalse(lease.exitSignal.isDone)
                assertThrows(IllegalArgumentException::class.java) { client.restartClassifier(id, 2_000) }
            }
            client.quiesceClassifier(id, 2_000)
            assertEquals(-15, lease.exitSignal.get(2, TimeUnit.SECONDS))
            assertThrows(IllegalArgumentException::class.java) { client.restartClassifier(id, 2_000) }
            assertEquals(
                listOf("start", "quiesce-singbox", "quiesce-singbox", "quiesce-singbox"),
                requests.map { it.getString("operation") }
            )
            lease.stop()
            assertEquals("stop", requests.last().getString("operation"))
            assertTrue(requests.all { it.getString("leaseId") == id })
            assertTrue(requests.drop(1).all { it.isNull("payload") })
        }
    }

    @Test
    fun `quiescence confirms exact retained lease after a failed restart without a known exit status`() {
        val requests = mutableListOf<JSONObject>()
        val process = FakeBrokerProcess(responseOverride = { request ->
            requests += request
            val response = JSONObject().put("requestId", request.getString("requestId"))
            when (request.getString("operation")) {
                "start" -> response.put("ok", true).put("result", JSONObject().put("ready", "READY").put("pid", 42))
                "restart-singbox" -> response.put("ok", false).put("error", "retry failed")
                    .put("error_code", "HELPER_FAILED").put("error_params", JSONObject())
                "quiesce-singbox" -> response.put("ok", true).put("result", JSONObject().put("exitCode", -9))
                else -> response.put("ok", true).put("result", JSONObject())
            }
        })
        newClient(process).use { client ->
            val id = uuid()
            val lease = client.start(id, JSONObject().put("mode", "singbox-run"))
            process.send(exitEvent(id, 17))
            assertEquals(17, lease.exitSignal.get(2, TimeUnit.SECONDS))
            assertThrows(LinuxHelperBrokerException::class.java) { client.restartClassifier(id, 2_000) }
            client.quiesceClassifier(id, 2_000)
            assertThrows(IllegalArgumentException::class.java) { client.restartClassifier(id, 2_000) }
            lease.stop()
            assertEquals(
                listOf("start", "restart-singbox", "quiesce-singbox", "stop"),
                requests.map { it.getString("operation") },
            )
            assertTrue(requests.all { it.getString("leaseId") == id })
        }
    }

    @Test
    fun `malformed lease exit events fail the broker and active lease`() {
        val invalidEvents = listOf(
            JSONObject().put("event", "unknown"),
            exitEvent("invalid-lease", 1),
            exitEvent(uuid(), 1).put("extra", "field"),
            exitEvent(uuid(), 256),
            exitEvent(uuid(), -256),
            JSONObject().put("event", "exit").put("leaseId", uuid()).put("exitCode", "1"),
            JSONObject().put("event", "exit").put("leaseId", uuid()).put("exitCode", 1.5),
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

    @Test
    fun `lease exit event before readiness fails startup without sending a lease request`() {
        val verifiedAuthorization = CountDownLatch(1)
        val process = FakeBrokerProcess(sendReady = false)
        val failure = AtomicReference<Throwable?>()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = {
                verifiedAuthorization.countDown()
                1000L
            },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 100,
        )
        val start = Thread {
            runCatching { client.start(uuid(), JSONObject().put("mode", "hev")) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(verifiedAuthorization.await(2, TimeUnit.SECONDS))
            process.send(exitEvent(uuid(), 0))
            start.join(2_000)

            assertFalse(start.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
            assertTrue(failure.get()?.message.orEmpty().contains("exit event before readiness"))
            assertEquals(0, process.requestCount.get())
        } finally {
            process.destroy()
            client.close()
            start.join(1_000)
        }
    }

    @Test
    fun `child exit after readiness fails active lease with the process status`() {
        val process = FakeBrokerProcess(shutdownExitCode = 23)
        val client = newClient(process)
        try {
            val lease = client.start(uuid(), JSONObject().put("mode", "hev"))
            process.signalExitBeforeStdoutEof()

            val failure = assertThrows(ExecutionException::class.java) {
                lease.exitSignal.get(2, TimeUnit.SECONDS)
            }
            assertTrue(failure.cause is LinuxHelperBrokerException)
            assertTrue(failure.cause?.message.orEmpty().contains("exited with status 23"))
        } finally {
            process.destroy()
            runCatching(client::close)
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
