package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperConcurrentLeaseOwnershipTest {
    @Test
    fun `owner cancellation stops only its sent warp lease`() {
        val firstId = UUID.randomUUID().toString()
        val secondId = UUID.randomUUID().toString()
        val firstToken = AtomicBoolean()
        val secondToken = AtomicBoolean()
        val firstRequest = CompletableFuture<String>()
        val firstStopped = CountDownLatch(1)
        val process = FakeBrokerProcess(responseOverride = { request ->
            val id = request.getString("requestId")
            if (request.getString("operation") == "start" && request.getString("leaseId") == firstId) {
                firstRequest.complete(id)
                JSONObject().put("requestId", UUID.randomUUID().toString()).put("ok", true)
                    .put("result", JSONObject())
            } else {
                JSONObject().put("requestId", id).put("ok", true)
                    .put("result", JSONObject().put("ready", "READY"))
            }
        })
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process }, expectedUid = { 1000L },
            onLeaseStopped = { if (it == firstId) firstStopped.countDown() },
        )
        val first = FutureTask {
            client.startCancellable(firstId, JSONObject().put("mode", "warp"), 5_000, firstToken) {}
        }
        val thread = Thread(first).apply {
            isDaemon = true
            start()
        }
        try {
            val requestId = firstRequest.get(2, TimeUnit.SECONDS)
            val retained = client.startCancellable(
                secondId, JSONObject().put("mode", "warp"), 2_000, secondToken,
            ) {}
            firstToken.set(true)
            assertTrue(client.cancelPendingStartAsync(firstToken, 2_000))
            assertTrue(firstStopped.await(2, TimeUnit.SECONDS))
            process.send(
                JSONObject().put("requestId", requestId).put("ok", false)
                    .put("error", "Start cancelled"),
            )
            assertThrows(ExecutionException::class.java) { first.get(2, TimeUnit.SECONDS) }
            assertFalse(retained.exitSignal.isDone)
            assertFalse(client.cancelPendingStartAsync(firstToken, 2_000))
            retained.close()
            assertEquals(
                listOf("start" to firstId, "start" to secondId, "stop" to firstId, "stop" to secondId),
                requests(process).map { it.getString("operation") to it.getString("leaseId") },
            )
        } finally {
            thread.join(2_000)
            client.close()
        }
    }

    @Test
    fun `owner cancellation isolates two preparing warp leases and cannot affect a later owner`() {
        val preparing = CountDownLatch(2)
        val release = CountDownLatch(1)
        val firstToken = AtomicBoolean()
        val secondToken = AtomicBoolean()
        val firstId = UUID.randomUUID().toString()
        val secondId = UUID.randomUUID().toString()
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L })
        fun payload() = object : JSONObject() {
            init {
                put("mode", "warp")
            }
            override fun toString(): String {
                preparing.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return super.toString()
            }
        }
        val first = FutureTask { client.startCancellable(firstId, payload(), 2_000, firstToken) {} }
        val second = FutureTask { client.startCancellable(secondId, payload(), 2_000, secondToken) {} }
        val threads = listOf(first, second).map { task ->
            Thread(task).apply {
                isDaemon = true
                start()
            }
        }
        try {
            assertTrue(preparing.await(2, TimeUnit.SECONDS))
            firstToken.set(true)
            assertTrue(client.cancelPendingStartAsync(firstToken, 2_000))
            assertFalse(client.cancelPendingStartAsync(firstToken, 2_000))
            release.countDown()
            val failure = assertThrows(ExecutionException::class.java) { first.get(2, TimeUnit.SECONDS) }
            assertTrue((failure.cause as LinuxHelperBrokerException).helperDidNotRun)
            val retained = second.get(2, TimeUnit.SECONDS)
            assertFalse(retained.exitSignal.isDone)
            assertFalse(client.cancelPendingStartAsync(firstToken, 2_000))
            retained.close()
            assertEquals(listOf(secondId, secondId), requests(process).map { it.getString("leaseId") })
        } finally {
            release.countDown()
            threads.forEach { it.join(2_000) }
            client.close()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `cancelled start cannot prompt for authorization on behalf of another unsubmitted start`(
        cancelRemaining: Boolean,
    ) {
        val preparing = CountDownLatch(2)
        val releaseCancelled = CountDownLatch(1)
        val releaseKept = CountDownLatch(1)
        val launches = AtomicInteger()
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 2_000,
        )
        fun payload(mode: String, release: CountDownLatch) = object : JSONObject() {
            init {
                put("mode", mode)
            }
            override fun toString(): String {
                preparing.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return super.toString()
            }
        }
        val cancelledId = UUID.randomUUID().toString()
        val keptId = UUID.randomUUID().toString()
        val cancelled = FutureTask { client.start(cancelledId, payload("hev", releaseCancelled)) }
        val kept = FutureTask { client.start(keptId, payload("warp", releaseKept)) }
        val threads = listOf(cancelled, kept).map { task ->
            Thread(task).apply {
                isDaemon = true
                start()
            }
        }
        try {
            assertTrue(preparing.await(2, TimeUnit.SECONDS))
            assertTrue(client.cancelPendingStarts(setOf("hev")))
            assertFalse(client.cancelPendingStartsAsync(setOf("hev")))
            assertEquals(0, launches.get())
            releaseCancelled.countDown()
            val failure = assertThrows(ExecutionException::class.java) { cancelled.get(2, TimeUnit.SECONDS) }
            val firstFailure = failure.cause as LinuxHelperBrokerException
            assertTrue(firstFailure.helperDidNotRun)
            assertFalse(firstFailure.discardBroker)
            assertEquals(0, launches.get())
            if (cancelRemaining) assertTrue(client.cancelPendingStarts(setOf("warp")))
            releaseKept.countDown()
            if (cancelRemaining) {
                val second = assertThrows(ExecutionException::class.java) { kept.get(2, TimeUnit.SECONDS) }
                val lastFailure = second.cause as LinuxHelperBrokerException
                assertTrue(lastFailure.helperDidNotRun)
                assertTrue(lastFailure.discardBroker)
                assertEquals(0, launches.get())
                assertEquals(0, process.requestCount.get())
            } else {
                val lease = kept.get(2, TimeUnit.SECONDS)
                assertEquals(keptId, lease.leaseId)
                lease.close()
                assertEquals(1, launches.get())
                assertEquals(2, process.requestCount.get())
                assertTrue(requests(process).all { it.getString("leaseId") == keptId })
            }
        } finally {
            releaseCancelled.countDown()
            releaseKept.countDown()
            threads.forEach { it.join(2_000) }
            client.close()
            if (process.isAlive) process.destroy()
        }
    }

    @Test
    fun `yield applies to active leases while a second start is awaiting its response`() {
        val secondId = UUID.randomUUID().toString()
        val secondRequest = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val process = FakeBrokerProcess(responseOverride = { request ->
            if (request.getString("operation") == "start" && request.getString("leaseId") == secondId) {
                secondRequest.countDown()
                check(releaseResponse.await(5, TimeUnit.SECONDS))
            }
            JSONObject().put("requestId", request.getString("requestId"))
                .put("ok", true).put("result", JSONObject().put("ready", "READY"))
        })
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 5_000,
            shutdownTimeoutMillis = 2_000,
        )
        val firstId = UUID.randomUUID().toString()
        val second = FutureTask { client.start(secondId, JSONObject().put("mode", "warp")) }
        var thread: Thread? = null
        try {
            val first = client.start(firstId, JSONObject().put("mode", "hev"))
            thread = Thread(second).apply {
                isDaemon = true
                start()
            }
            assertTrue(secondRequest.await(2, TimeUnit.SECONDS))
            client.markYieldForActiveLeases()
            releaseResponse.countDown()
            val next = second.get(2, TimeUnit.SECONDS)
            first.close()
            next.close()
            val stops = requests(process).filter { it.getString("operation") == "stop" }
            assertEquals(listOf(firstId, secondId), stops.map { it.getString("leaseId") })
            assertTrue(stops[0].getJSONObject("payload").getBoolean("yieldToOtherVpn"))
            assertTrue(stops[1].isNull("payload"))
        } finally {
            releaseResponse.countDown()
            thread?.join(2_000)
            client.close()
        }
    }

    private fun requests(process: FakeBrokerProcess): List<JSONObject> =
        process.requestBytes.toByteArray().toString(Charsets.UTF_8)
            .lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
}
