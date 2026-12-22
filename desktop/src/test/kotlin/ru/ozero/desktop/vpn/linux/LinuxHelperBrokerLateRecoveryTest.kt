package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperBrokerLateRecoveryTest {
    @Test
    fun `unknown stop after broker loss preserves the failure or invokes the supplied recovery`() {
        for (withRecovery in listOf(false, true)) {
            val process = FakeBrokerProcess()
            val unknown = uuid()
            val attempts = mutableListOf<Pair<String, Long>>()
            val stopped = mutableListOf<String>()
            val recoveryFailure = IOException("replacement unavailable")
            val recovery: ((String, Long) -> Unit)? = if (withRecovery) {
                { id, timeout ->
                    attempts += id to timeout
                    if (attempts.size == 1) throw recoveryFailure
                }
            } else {
                null
            }
            LinuxHelperSessionBrokerClient(
                launchBroker = { process },
                expectedUid = { 1000L },
                recoverOrphanedLease = recovery,
                onLeaseStopped = stopped::add,
            ).use { client ->
                val lease = client.start(uuid(), payload())
                client.stop(unknown, 2_000)
                process.send(JSONObject().put("event", "invalid"))
                val terminal = requireNotNull(
                    assertThrows(ExecutionException::class.java) {
                        lease.exitSignal.get(3, TimeUnit.SECONDS)
                    }.cause,
                )

                if (withRecovery) {
                    val failure = assertThrows(IOException::class.java) { client.stop(unknown, 2_100) }
                    assertSame(recoveryFailure, failure)
                    client.stop(unknown, 2_200)
                    assertEquals(listOf(unknown to 2_100L, unknown to 2_200L), attempts)
                } else {
                    assertSame(
                        terminal,
                        assertThrows(LinuxHelperBrokerException::class.java) { client.stop(unknown, 2_100) },
                    )
                    assertTrue(attempts.isEmpty())
                }
                assertTrue(stopped.isEmpty())
                assertEquals(1, process.requestCount.get())
            }
        }
    }

    @Test
    fun `failed recovery retains each active lease until its own cleanup succeeds`() {
        val process = FakeBrokerProcess()
        val firstId = uuid()
        val secondId = uuid()
        val attempts = mutableListOf<Pair<String, Long>>()
        val stopped = mutableListOf<String>()
        val recoveryFailure = IOException("replacement unavailable")
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            recoverOrphanedLease = { id, timeout ->
                attempts += id to timeout
                if (attempts.size == 1) throw recoveryFailure
            },
            onLeaseStopped = stopped::add,
        ).use { client ->
            val first = client.start(firstId, payload())
            val second = client.start(secondId, payload())
            process.send(JSONObject().put("event", "invalid"))
            val terminal = requireNotNull(
                assertThrows(ExecutionException::class.java) { first.exitSignal.get(3, TimeUnit.SECONDS) }.cause,
            )
            assertSame(
                terminal,
                assertThrows(ExecutionException::class.java) { second.exitSignal.get(3, TimeUnit.SECONDS) }.cause,
            )
            assertSame(terminal, assertThrows(LinuxHelperBrokerException::class.java) { first.stop(2_000) })
            assertEquals(listOf(recoveryFailure), terminal.suppressed.toList())
            assertTrue(stopped.isEmpty())

            second.stop(2_100)
            first.stop(2_200)
            client.stop(firstId, 2_300)
            client.stop(secondId, 2_300)
            assertEquals(listOf(firstId to 2_000L, secondId to 2_100L, firstId to 2_200L), attempts)
            assertEquals(listOf(secondId, firstId), stopped)
            assertEquals(2, process.requestCount.get())
        }
    }

    @Test
    fun `late stop response cannot complete a lease after its deadline`() {
        val process = FakeBrokerProcess(stopTimeoutCount = 1)
        val stopped = mutableListOf<String>()
        var elapsedMillis = 0L
        var now = 0L
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            requestNanoTime = {
                val result = now
                now += TimeUnit.MILLISECONDS.toNanos(elapsedMillis)
                elapsedMillis = 0
                result
            },
            onLeaseStopped = stopped::add,
        ).use { client ->
            val lease = client.start(uuid(), payload(), 2_000)
            elapsedMillis = 2_000
            val failure = assertThrows(LinuxHelperBrokerException::class.java) { lease.stop(2_000) }
            assertEquals("Linux helper stop timed out", failure.message)
            assertTrue(process.awaitRequestCount(2, 2_000))
            val requests = process.requestBytes.toByteArray().toString(Charsets.UTF_8).lineSequence()
                .filter(String::isNotBlank).map(::JSONObject).toList()
            val lateRequest = requests.last()
            assertEquals("stop", lateRequest.getString("operation"))
            process.send(
                JSONObject().put("requestId", lateRequest.getString("requestId"))
                    .put("ok", true).put("result", JSONObject()),
            )

            assertFalse(lease.exitSignal.isDone)
            assertTrue(stopped.isEmpty())
            lease.stop(2_000)
            assertEquals(0, lease.exitSignal.get(2, TimeUnit.SECONDS))
            assertEquals(listOf(lease.leaseId), stopped)
            assertEquals(3, process.requestCount.get())
        }
    }

    @Test
    fun `cancelling multiple preparations aborts startup without launching a helper`() {
        val prepared = CountDownLatch(2)
        val release = CountDownLatch(1)
        val launches = AtomicInteger()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                error("Cancelled startup must not launch a helper")
            },
        )
        fun startPreparing(): CompletableFuture<LinuxHelperSessionLease> {
            val result = CompletableFuture<LinuxHelperSessionLease>()
            val payload = object : JSONObject() {
                override fun toString(): String {
                    prepared.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return super.toString()
                }
            }.put("mode", "hev")
            Thread {
                try {
                    result.complete(client.start(uuid(), payload))
                } catch (failure: Throwable) {
                    result.completeExceptionally(failure)
                }
            }.apply {
                isDaemon = true
                start()
            }
            return result
        }
        try {
            val starts = listOf(startPreparing(), startPreparing())
            assertTrue(prepared.await(2, TimeUnit.SECONDS))
            assertTrue(client.cancelPendingStarts(setOf("hev"), 2_000))
            assertFalse(client.cancelPendingStartsAsync(setOf("hev"), 2_000))
            release.countDown()
            val failures = starts.map { start ->
                val failure = assertThrows(ExecutionException::class.java) { start.get(3, TimeUnit.SECONDS) }
                requireNotNull(failure.cause)
            }
            assertSame(failures.first(), failures.last())
            val failure = failures.first() as LinuxHelperBrokerException
            assertTrue(failure.helperDidNotRun)
            assertTrue(failure.discardBroker)
            val repeatedFailure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(uuid(), payload())
            }
            assertSame(failure, repeatedFailure)
            assertEquals(0, launches.get())
        } finally {
            release.countDown()
            client.close()
        }
    }

    private fun uuid(): String = UUID.randomUUID().toString()

    private fun payload(): JSONObject = JSONObject().put("mode", "hev")
}
