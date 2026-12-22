package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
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
class LinuxHelperBrokerCleanupRecoveryTest {
    @Test
    fun `invalid stop deadlines cannot start recovery or forget an orphaned lease`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val id = nextId()
        registry.track(id)
        registry.brokerFailed(true)
        for (timeout in listOf(0L, -1L)) {
            assertThrows(IllegalArgumentException::class.java) {
                registry.stop(id, timeout, null) { error("unexpected replacement broker") }
            }
            assertEquals(listOf(id), registry.orphanedInCleanupOrder())
        }
        val process = FakeBrokerProcess()
        client(process).use { broker ->
            registry.stop(id, 2_000, null) { broker }
            assertEquals(1, process.requestCount.get())
            assertFalse(registry.contains(id))
        }
    }

    @Test
    fun `failed startup preserves the cleanup failure and allows a later explicit retry`() {
        val process = FakeBrokerProcess(startError = "rejected", stopFailureCount = 1)
        val stopped = mutableListOf<String>()
        val id = nextId()
        client(process, stopped = { stopped += it }).use { broker ->
            val failure = assertThrows(LinuxHelperBrokerException::class.java) { broker.start(id, payload()) }

            assertEquals("HELPER_FAILED", failure.errorCode)
            assertEquals("HELPER_FAILED", (failure.suppressed.single() as LinuxHelperBrokerException).errorCode)
            assertTrue(stopped.isEmpty())
            assertEquals(2, process.requestCount.get())
            assertThrows(IllegalArgumentException::class.java) { broker.start(id, payload()) }
            broker.stop(id)
            broker.stop(id)
            assertEquals(listOf(id), stopped)
            assertEquals(3, process.requestCount.get())
        }
    }

    @Test
    fun `failed cleanup notification preserves the startup failure and retryable lease`() {
        val process = FakeBrokerProcess(startError = "rejected", stopFailureCount = 1)
        val stopped = mutableListOf<String>()
        val observerFailure = IOException("cleanup observer unavailable")
        val id = nextId()
        client(process, stopped = { stopped += it }).use { broker ->
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                broker.start(id, payload(), onCleanupFailed = { lease ->
                    assertEquals(id, lease)
                    throw observerFailure
                })
            }
            assertEquals("HELPER_FAILED", failure.errorCode)
            assertEquals(2, failure.suppressed.size)
            assertEquals("HELPER_FAILED", (failure.suppressed[0] as LinuxHelperBrokerException).errorCode)
            assertSame(observerFailure, failure.suppressed[1])
            assertTrue(stopped.isEmpty())
            assertThrows(IllegalArgumentException::class.java) { broker.start(id, payload()) }

            broker.stop(id)
            assertEquals(listOf(id), stopped)
            assertEquals(3, process.requestCount.get())
        }
    }

    @Test
    fun `an unavailable writer recovers the lease once with its original timeout despite a failing observer`() {
        val process = FakeBrokerProcess()
        val recovered = mutableListOf<Pair<String, Long>>()
        val notifications = mutableListOf<String>()
        val id = nextId()
        client(
            process,
            recover = { lease, timeout -> recovered += lease to timeout },
            stopped = {
                notifications += it
                throw IOException("observer unavailable")
            },
        ).use { broker ->
            val lease = broker.start(id, payload())
            process.closeStdin()
            lease.stop(3_210)
            lease.close()
            assertEquals(listOf(id to 3_210L), recovered)
            assertEquals(listOf(id), notifications)
            assertTrue(lease.exitSignal.isCompletedExceptionally)
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
            assertEquals(0, process.destroyCalls.get())
            assertEquals(1, process.requestCount.get())
        }
    }

    @Test
    fun `failed orphan recovery remains attached to write failure and can be retried without another launch`() {
        val process = FakeBrokerProcess()
        val firstFailure = IOException("recovery unavailable")
        val attempts = mutableListOf<Long>()
        val id = nextId()
        client(process, recover = { lease, timeout ->
            check(lease == id)
            attempts += timeout
            if (attempts.size == 1) throw firstFailure
        }).use { broker ->
            val lease = broker.start(id, payload())
            process.closeStdin()

            val failure = assertThrows(LinuxHelperBrokerException::class.java) { lease.stop(2_000) }
            assertTrue(failure.message.orEmpty().contains("Could not write"))
            assertSame(firstFailure, failure.suppressed.single())
            lease.stop(3_000)
            lease.stop(4_000)
            assertEquals(listOf(2_000L, 3_000L), attempts)
            assertEquals(1, process.requestCount.get())
        }
    }

    @Test
    fun `unrelated responses are ignored and the active lease still stops normally`() {
        lateinit var process: FakeBrokerProcess
        process = FakeBrokerProcess(responseOverride = { request ->
            process.send(JSONObject().put("requestId", nextId()).put("ok", true).put("result", JSONObject()))
            JSONObject().put("requestId", request.getString("requestId")).put("ok", true)
                .put("result", JSONObject().put("pid", Long.MAX_VALUE))
        })
        client(process).use { broker ->
            val lease = broker.start(nextId(), payload())
            assertEquals(Long.MAX_VALUE, lease.ready.pid)
            assertFalse(broker.cancelPendingStarts(setOf("hev")))
            assertFalse(broker.cancelPendingStartsAsync(setOf("hev")))
            lease.close()
            assertEquals(0, lease.exitSignal.get(2, TimeUnit.SECONDS))
            assertEquals(2, process.requestCount.get())
        }
    }

    @Test
    fun `malformed frames before authorization terminate the process without writing a request`() {
        val frames = listOf(
            "not JSON" to "invalid protocol frame",
            """{"event":"authorized","version":1,"uid":1000}{}""" to "invalid protocol frame",
            ("""{"event":"authorized","version":1,"uid":1000}""" + "\u0000") to "invalid protocol frame",
            """{"event":"unexpected"}""" to "unknown protocol event",
            """{"requestId":"${nextId()}","ok":true,"result":{}}""" to "response before readiness",
        )
        for ((frame, expected) in frames) {
            val process = UnreadyProcess(frame)
            client(process).use { broker ->
                val failure = assertThrows(LinuxHelperBrokerException::class.java) { broker.start(nextId(), payload()) }
                assertTrue(failure.helperDidNotRun)
                assertTrue(failure.message.orEmpty().contains(expected), failure.message)
                assertEquals(0, process.output.size())
                assertEquals(1, process.forced.get())
                assertFalse(process.isAlive)
            }
        }
    }

    @Test
    fun `interruption during preauthorization shutdown forces termination and restores interrupt status`() {
        val process = UnreadyProcess("invalid", interruptWait = true)
        val result = CompletableFuture<Boolean>()
        val worker = Thread {
            try {
                client(process).use { broker ->
                    val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                        broker.start(nextId(), payload())
                    }
                    assertTrue(failure.helperDidNotRun)
                    result.complete(Thread.interrupted())
                }
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }
        worker.isDaemon = true
        worker.start()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertTrue(result.get(2, TimeUnit.SECONDS))
        assertEquals(1, process.forced.get())
        assertTrue(process.waitsAfterForce.get() >= 1)
    }

    @Test
    fun `unconfirmed authorization process exit is diagnosed after forced termination`() {
        val process = UnreadyProcess("invalid", forceExits = false)
        val messages = CopyOnWriteArrayList<String>()
        val broker = client(process, diagnostic = { message, _ -> messages += message })
        try {
            val failure = assertThrows(LinuxHelperBrokerException::class.java) { broker.start(nextId(), payload()) }
            assertTrue(failure.helperDidNotRun)
            assertTrue(process.isAlive)
            assertEquals(1, process.forced.get())
            assertTrue(process.waitsAfterForce.get() >= 1)
            assertTrue(messages.contains("Linux helper authorization process exit could not be confirmed"))
        } finally {
            process.finish()
            broker.close()
        }
    }

    @Test
    fun `denied and failed authorization exits do not trigger recovery or cleanup failure`() {
        for (status in listOf(126, 127)) {
            val process = UnreadyProcess("", status = status)
            val attempts = AtomicInteger()
            client(process, recover = { _, _ -> attempts.incrementAndGet() }).use { broker ->
                val id = nextId()
                val failure = assertThrows(LinuxHelperBrokerException::class.java) { broker.start(id, payload()) }
                assertTrue(failure.helperDidNotRun)
                assertTrue(failure.discardBroker)
                broker.stop(id)
                assertEquals(0, attempts.get())
                assertEquals(0, process.output.size())
            }
        }
    }

    private fun nextId() = UUID.randomUUID().toString()

    private fun payload() = JSONObject().put("mode", "hev")

    private fun client(
        process: Process,
        recover: ((String, Long) -> Unit)? = null,
        stopped: ((String) -> Unit)? = null,
        diagnostic: (String, Throwable) -> Unit = { _, _ -> },
    ) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        authorizationTimeoutMillis = 2_000,
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 2_000,
        recoverOrphanedLease = recover,
        onLeaseStopped = stopped,
        diagnosticLogger = diagnostic,
    )

    private class UnreadyProcess(
        frame: String,
        private val status: Int = 0,
        private val interruptWait: Boolean = false,
        private val forceExits: Boolean = true,
    ) : Process() {
        private val exited = CountDownLatch(if (status == 0) 1 else 0)
        private val input = (if (frame.isEmpty()) "" else "$frame\n").byteInputStream()
        val output = ByteArrayOutputStream()
        val forced = AtomicInteger()
        val waitsAfterForce = AtomicInteger()

        fun finish() = exited.countDown()

        override fun getInputStream() = input
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun getOutputStream() = output
        override fun destroy() = Unit

        override fun destroyForcibly(): Process {
            forced.incrementAndGet()
            if (forceExits) finish()
            return this
        }

        override fun exitValue(): Int = if (exited.count == 0L) status else throw IllegalThreadStateException()

        override fun waitFor(): Int {
            exited.await()
            return status
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (forced.get() > 0) waitsAfterForce.incrementAndGet()
            if (interruptWait && exited.count != 0L) throw InterruptedException()
            return exited.count == 0L
        }
    }
}
