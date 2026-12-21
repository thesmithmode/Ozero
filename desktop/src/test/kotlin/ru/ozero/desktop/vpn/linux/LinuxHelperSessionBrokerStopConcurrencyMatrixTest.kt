package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerStopConcurrencyMatrixTest {
    @Test
    fun `exit callback can synchronously stop another lease`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        try {
            val first = client.start(uuid(), JSONObject().put("mode", "hev"))
            val second = client.start(uuid(), JSONObject().put("mode", "byedpi"))
            val callback = first.exitSignal.thenApply {
                second.stop(2_000)
                true
            }

            first.stop(2_000)

            assertTrue(callback.get(2, TimeUnit.SECONDS))
            assertEquals(0, second.exitSignal.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("start", "start", "stop", "stop"), operations(process))
        } finally {
            client.close()
        }
    }

    @Test
    fun `exit event callback can stop another lease without blocking responses`() {
        val process = FakeBrokerProcess()
        val client = newClient(process)
        try {
            val first = client.start(uuid(), JSONObject().put("mode", "hev"))
            val second = client.start(uuid(), JSONObject().put("mode", "byedpi"))
            val callback = first.exitSignal.thenApply {
                second.stop(2_000)
                it
            }

            process.send(
                JSONObject().put("event", "exit").put("leaseId", first.leaseId).put("exitCode", 7),
            )

            assertEquals(7, callback.get(3, TimeUnit.SECONDS))
            assertEquals(0, second.exitSignal.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("start", "start", "stop"), operations(process))
        } finally {
            client.close()
        }
    }

    @ParameterizedTest(name = "concurrent stop waiter timeout={0}ms")
    @MethodSource("stopWaiterTimeouts")
    fun `concurrent stop callers share cleanup and leave lease retryable after waiter timeout`(
        waiterTimeoutMillis: Long,
        waiterTimesOut: Boolean,
    ) {
        val stopResponseEntered = CountDownLatch(1)
        val releaseStopResponse = CountDownLatch(1)
        val process = FakeBrokerProcess(responseOverride = { request ->
            if (request.getString("operation") == "stop") {
                stopResponseEntered.countDown()
                check(releaseStopResponse.await(2, TimeUnit.SECONDS))
            }
            JSONObject()
                .put("requestId", request.getString("requestId"))
                .put("ok", true)
                .put("result", JSONObject())
        })
        val client = newClient(process)
        val leaseId = uuid()
        val lease = client.start(leaseId, JSONObject().put("mode", "hev"))
        val firstStopFailure = AtomicReference<Throwable?>()
        val firstStopFinished = CountDownLatch(1)
        val firstStop = Thread({
            runCatching { client.stop(leaseId, 2_000) }.onFailure(firstStopFailure::set)
            firstStopFinished.countDown()
        }, "first-linux-helper-stop-test").apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(stopResponseEntered.await(2, TimeUnit.SECONDS))

            if (waiterTimesOut) {
                assertThrows(LinuxHelperBrokerException::class.java) {
                    client.stop(leaseId, waiterTimeoutMillis)
                }
                assertFalse(lease.exitSignal.isDone)
                assertEquals(2, process.requestCount.get())
            } else {
                val secondStopFailure = AtomicReference<Throwable?>()
                val secondStopFinished = CountDownLatch(1)
                val secondStop = Thread({
                    runCatching { client.stop(leaseId, waiterTimeoutMillis) }
                        .onFailure(secondStopFailure::set)
                    secondStopFinished.countDown()
                }, "second-linux-helper-stop-test").apply {
                    isDaemon = true
                    start()
                }

                releaseStopResponse.countDown()
                assertTrue(secondStopFinished.await(2, TimeUnit.SECONDS))
                secondStop.join(100)
                assertEquals(null, secondStopFailure.get())
                assertEquals(2, process.requestCount.get())
            }

            releaseStopResponse.countDown()
            assertTrue(firstStopFinished.await(2, TimeUnit.SECONDS))
            assertEquals(null, firstStopFailure.get())
            assertEquals(0, lease.exitSignal.get(2, TimeUnit.SECONDS))
            client.stop(leaseId)
            assertEquals(2, process.requestCount.get())
            assertEquals(listOf("start", "stop"), operations(process))
        } finally {
            releaseStopResponse.countDown()
            firstStop.join(2_000)
            client.close()
        }
    }

    @ParameterizedTest(name = "exit code {0}")
    @MethodSource("startupExitCodes")
    fun `exit arriving before start response rejects lease and sends one cleanup request`(exitCode: Int) {
        lateinit var process: FakeBrokerProcess
        process = FakeBrokerProcess(responseOverride = { request ->
            if (request.getString("operation") == "start") {
                process.send(
                    JSONObject()
                        .put("event", "exit")
                        .put("leaseId", request.getString("leaseId"))
                        .put("exitCode", exitCode),
                )
            }
            JSONObject()
                .put("requestId", request.getString("requestId"))
                .put("ok", true)
                .put("result", JSONObject().put("ready", "READY"))
        })
        val client = newClient(process)
        val leaseId = uuid()

        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(leaseId, JSONObject().put("mode", "hev"))
            }

            assertTrue(failure.message.orEmpty().contains("exited during startup"))
            assertEquals(listOf("start", "stop"), operations(process))
            assertEquals(2, process.requestCount.get())
            client.stop(leaseId)
            assertEquals(2, process.requestCount.get())
        } finally {
            client.close()
        }
    }

    private fun operations(process: FakeBrokerProcess): List<String> =
        process.requestBytes.toByteArray().toString(Charsets.UTF_8)
            .lineSequence()
            .filter(String::isNotBlank)
            .map { JSONObject(it).getString("operation") }
            .toList()

    private fun newClient(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 100,
    )

    private fun uuid() = UUID.randomUUID().toString()

    private companion object {
        @JvmStatic
        fun stopWaiterTimeouts(): Stream<Arguments> = Stream.of(
            Arguments.of(2_000L, false),
            Arguments.of(25L, true),
        )

        @JvmStatic
        fun startupExitCodes(): Stream<Int> = Stream.of(-255, 0, 255)
    }
}
