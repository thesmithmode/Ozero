package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperBrokerConcurrentLifecycleTest {
    @Test
    fun `WARP cancellation after client lookup releases the unsent start and preserves other leases`() {
        val process = FakeBrokerProcess()
        val cancelRequested = AtomicBoolean()
        val otherId = uuid()
        val warpId = uuid()
        val payload = object : JSONObject() {
            override fun optString(key: String): String {
                // The facade has selected a broker, but the client has yet to register this lease.
                cancelRequested.set(true)
                assertFalse(LinuxHelperSessionBroker.cancelPendingStartAsync(cancelRequested))
                return super.optString(key)
            }
        }.put("mode", "warp")
        LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L }).use { client ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                val active = client.start(otherId, JSONObject().put("mode", "hev"))
                val pendingCleanup = mutableListOf<String>()
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    LinuxHelperSessionBroker.startCancellable(warpId, payload, 2_000, cancelRequested) {
                        pendingCleanup += it
                    }
                }
                assertTrue(failure.cause is CancellationException)
                assertTrue(failure.helperDidNotRun)
                assertFalse(failure.discardBroker)
                assertTrue(pendingCleanup.isEmpty())
                assertFalse(active.exitSignal.isDone)
                assertFalse(client.cancelPendingStarts(setOf("warp")))
                assertEquals(listOf("start" to otherId), frames(process))

                cancelRequested.set(false)
                LinuxHelperSessionBroker.startCancellable(
                    warpId, JSONObject().put("mode", "warp"), 2_000, cancelRequested,
                ) { pendingCleanup += it }
                LinuxHelperSessionBroker.stop(warpId, 2_000)
                active.stop()
                assertEquals(
                    listOf("start" to otherId, "start" to warpId, "stop" to warpId, "stop" to otherId),
                    frames(process),
                )
            }
        }
    }

    @Test
    fun `failed preparation releases only its registration even when notification fails`() {
        val process = FakeBrokerProcess()
        val released = mutableListOf<String>()
        val activeId = uuid()
        val retryId = uuid()
        val problem = IllegalStateException("Cannot prepare request")
        val invalid = object : JSONObject() {
            override fun toString(): String = throw problem
        }.put("mode", "hev")
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            onLeaseStopped = {
                released += it
                throw IllegalStateException("Notification unavailable")
            },
        ).use { client ->
            val active = client.start(activeId, JSONObject().put("mode", "warp"))
            assertSame(problem, assertThrows(IllegalStateException::class.java) { client.start(retryId, invalid) })
            assertEquals(listOf(retryId), released)
            assertFalse(active.exitSignal.isDone)
            assertEquals(1, process.requestCount.get())
            client.start(retryId, JSONObject().put("mode", "hev")).stop()
            active.stop()
            assertEquals(listOf(retryId, retryId, activeId), released)
            assertEquals(4, process.requestCount.get())
        }
    }

    @Test
    fun `broker facade yields only leases active when yield was requested`() {
        val process = FakeBrokerProcess()
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
        ).use { client ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                val first = uuid()
                val second = uuid()
                LinuxHelperSessionBroker.markYieldForActiveLeases()
                LinuxHelperSessionBroker.start(first, JSONObject().put("mode", "warp"), 2_000)
                LinuxHelperSessionBroker.markYieldForActiveLeases()
                LinuxHelperSessionBroker.start(second, JSONObject().put("mode", "hev"), 2_000)
                LinuxHelperSessionBroker.stop(first, 2_000)
                LinuxHelperSessionBroker.stop(second, 2_000)

                val stops = process.requestBytes.toByteArray().toString(Charsets.UTF_8).lineSequence()
                    .filter(String::isNotBlank).map(::JSONObject)
                    .filter { it.getString("operation") == "stop" }.toList()
                assertEquals(listOf(first, second), stops.map { it.getString("leaseId") })
                assertTrue(stops[0].getJSONObject("payload").getBoolean("yieldToOtherVpn"))
                assertTrue(stops[1].isNull("payload"))
            }
        }
        LinuxHelperSessionBroker.markYieldForActiveLeases()
    }

    @Test
    fun `failed yield stop retains intent for retry without affecting later leases`() {
        val process = FakeBrokerProcess(stopFailureCount = 1)
        LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L }).use { client ->
            val first = client.start(uuid(), JSONObject().put("mode", "warp"))
            client.markYieldForActiveLeases()
            val second = client.start(uuid(), JSONObject().put("mode", "hev"))

            assertThrows(LinuxHelperBrokerException::class.java) { first.stop() }
            first.stop()
            second.stop()
            first.stop()

            val stops = process.requestBytes.toByteArray().toString(Charsets.UTF_8).lineSequence()
                .filter(String::isNotBlank).map(::JSONObject)
                .filter { it.getString("operation") == "stop" }.toList()
            assertEquals(
                listOf(first.leaseId, first.leaseId, second.leaseId),
                stops.map { it.getString("leaseId") },
            )
            assertTrue(stops.take(2).all { it.getJSONObject("payload").getBoolean("yieldToOtherVpn") })
            assertTrue(stops.last().isNull("payload"))
        }
    }

    @Test
    fun `cancelling one mode during launch preserves another pending mode`() {
        val process = FakeBrokerProcess()
        val launchEntered = CountDownLatch(1)
        val releaseLaunch = CountDownLatch(1)
        val otherPrepared = CountDownLatch(1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launchEntered.countDown()
                check(releaseLaunch.await(5, TimeUnit.SECONDS))
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 3_000,
            defaultRequestTimeoutMillis = 3_000,
        )
        val cancelledId = uuid()
        val otherId = uuid()
        val cancelled = startAsync(client, cancelledId, JSONObject().put("mode", "hev"))
        try {
            assertTrue(launchEntered.await(2, TimeUnit.SECONDS))
            val other = startAsync(client, otherId, preparedPayload("warp", otherPrepared))
            assertTrue(otherPrepared.await(2, TimeUnit.SECONDS))
            assertTrue(client.cancelPendingStarts(setOf("hev")))
            assertFalse(client.cancelPendingStarts(setOf("hev")))
            releaseLaunch.countDown()

            val failure = assertThrows(ExecutionException::class.java) { cancelled.get(3, TimeUnit.SECONDS) }
            val cause = requireNotNull(failure.cause as? LinuxHelperBrokerException)
            assertTrue(cause.helperDidNotRun)
            assertFalse(cause.discardBroker)
            other.get(3, TimeUnit.SECONDS).stop()
            assertTrue(process.isAlive)
            assertEquals(
                listOf("start" to otherId, "stop" to otherId),
                frames(process),
            )
        } finally {
            releaseLaunch.countDown()
            client.close()
        }
    }

    @Test
    fun `cancelling sent and preparing starts stops only the sent lease`() {
        val process = FakeBrokerProcess(ignoreStarts = true)
        val preparing = CountDownLatch(1)
        val releasePreparation = CountDownLatch(1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 3_000,
            defaultRequestTimeoutMillis = 3_000,
        )
        val sentId = uuid()
        val preparingId = uuid()
        val sent = startAsync(client, sentId, JSONObject().put("mode", "hev"))
        try {
            assertTrue(process.requestSeen.await(2, TimeUnit.SECONDS))
            val payload = object : JSONObject() {
                override fun toString(): String {
                    preparing.countDown()
                    check(releasePreparation.await(5, TimeUnit.SECONDS))
                    return super.toString()
                }
            }.put("mode", "hev")
            val prepared = startAsync(client, preparingId, payload)
            assertTrue(preparing.await(2, TimeUnit.SECONDS))
            assertTrue(client.cancelPendingStarts(setOf("hev")))
            releasePreparation.countDown()

            val sentFailure = assertThrows(ExecutionException::class.java) { sent.get(3, TimeUnit.SECONDS) }
            assertTrue(sentFailure.cause is LinuxHelperBrokerException)
            val preparedFailure = assertThrows(ExecutionException::class.java) { prepared.get(3, TimeUnit.SECONDS) }
            val cause = requireNotNull(preparedFailure.cause as? LinuxHelperBrokerException)
            assertTrue(cause.helperDidNotRun)
            assertEquals(listOf("start" to sentId, "stop" to sentId), frames(process))
            assertTrue(process.isAlive)
        } finally {
            releasePreparation.countDown()
            client.close()
        }
    }

    private fun preparedPayload(mode: String, prepared: CountDownLatch): JSONObject =
        object : JSONObject() {
            override fun toString(): String {
                prepared.countDown()
                return super.toString()
            }
        }.put("mode", mode)

    private fun startAsync(
        client: LinuxHelperSessionBrokerClient,
        id: String,
        payload: JSONObject,
    ): CompletableFuture<LinuxHelperSessionLease> {
        val result = CompletableFuture<LinuxHelperSessionLease>()
        Thread {
            try {
                result.complete(client.start(id, payload))
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }.apply {
            isDaemon = true
            start()
        }
        return result
    }

    private fun frames(process: FakeBrokerProcess): List<Pair<String, String>> =
        process.requestBytes.toByteArray().toString(Charsets.UTF_8).lineSequence()
            .filter(String::isNotBlank)
            .map(::JSONObject)
            .map { it.getString("operation") to it.getString("leaseId") }
            .toList()

    private fun uuid(): String = UUID.randomUUID().toString()
}
