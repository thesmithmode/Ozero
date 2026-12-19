package ru.ozero.desktop.vpn.linux

import java.io.FilterOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperBrokerTransportBoundaryTest {
    @Test
    fun `cancelling a queued write leaves the active broker and other leases intact`() {
        val process = PausedWriteProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            defaultRequestTimeoutMillis = 5_000,
        )
        val first = CompletableFuture.supplyAsync { client.start(uuid(), payload("warp")) }
        val queuedResult = CompletableFuture<Result<LinuxHelperSessionLease>>()
        try {
            assertTrue(process.entered.await(3, TimeUnit.SECONDS))
            val queued = thread(isDaemon = true) {
                queuedResult.complete(runCatching { client.start(uuid(), payload("hev")) })
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (queued.isAlive && queued.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(Thread.State.TIMED_WAITING, queued.state)
            assertTrue(client.cancelPendingStartsAsync(setOf("hev")))
            assertFalse(client.cancelPendingStarts(setOf("hev")))
            process.resume.countDown()
            val active = first.get(3, TimeUnit.SECONDS)
            val failure = queuedResult.get(3, TimeUnit.SECONDS).exceptionOrNull() as LinuxHelperBrokerException
            assertTrue(failure.helperDidNotRun)
            assertFalse(failure.discardBroker)
            assertFalse(active.exitSignal.isDone)
            active.stop()
            client.start(uuid(), payload("hev")).stop()
            assertEquals(4, process.broker.requestCount.get())
        } finally {
            process.resume.countDown()
            client.close()
        }
    }

    @Test
    fun `malformed stop reply recovers the lease despite failed notification and diagnostic sinks`() {
        val id = uuid()
        val recovered = mutableListOf<Pair<String, Long>>()
        val stopped = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()
        val process = FakeBrokerProcess(responseOverride = { request ->
            val response = JSONObject().put("requestId", request.getString("requestId"))
            if (request.getString("operation") == "stop") {
                response.put("ok", "secret-value")
            } else {
                response.put("ok", true).put("result", JSONObject())
            }
        })
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            recoverOrphanedLease = { lease, timeout -> recovered += lease to timeout },
            onLeaseStopped = {
                stopped += it
                throw IOException("notification unavailable")
            },
            diagnosticLogger = { message, error ->
                diagnostics += "$message: ${error.message}"
                throw IOException("log unavailable")
            },
        ).use { client ->
            val lease = client.start(id, payload("hev"))
            lease.stop(3_000)
            lease.stop(3_000)
            assertEquals(listOf(id to 3_000L), recovered)
            assertEquals(listOf(id), stopped)
            assertTrue(diagnostics.single().contains("response has no status"))
            assertFalse(diagnostics.single().contains("secret-value"))
            assertEquals(2, process.requestCount.get())
        }
    }

    @Test
    fun `payload serialization failure preserves the cause and releases registration for retry`() {
        val id = uuid()
        val problem = IllegalStateException("request could not be serialized")
        val invalid = object : JSONObject() {
            override fun toString(): String = throw problem
        }.put("mode", "hev")
        var launches = 0
        val process by lazy { FakeBrokerProcess() }
        val released = mutableListOf<String>()
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches++
                process
            },
            expectedUid = { 1000L },
            onLeaseStopped = released::add,
        ).use { client ->
            assertSame(problem, assertThrows(IllegalStateException::class.java) { client.start(id, invalid) })
            assertEquals(0, launches)
            assertEquals(listOf(id), released)
            client.start(id, payload("hev")).stop()
            assertEquals(1, launches)
            assertEquals(listOf(id, id), released)
            val frames = process.requestBytes.toString(Charsets.UTF_8).lineSequence()
                .filter(String::isNotBlank).map(::JSONObject).toList()
            assertEquals(listOf("start", "stop"), frames.map { it.getString("operation") })
            assertTrue(frames.all { it.getString("leaseId") == id })
        }
    }

    @Test
    fun `shutdown during a paused request write keeps the terminal failure and blocks new starts`() {
        val process = PausedWriteProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            defaultRequestTimeoutMillis = 5_000,
        )
        val attempt = CompletableFuture.supplyAsync { runCatching { client.start(uuid(), payload("hev")) } }
        try {
            assertTrue(process.entered.await(3, TimeUnit.SECONDS))
            client.close()
            process.resume.countDown()
            val failure = attempt.get(3, TimeUnit.SECONDS).exceptionOrNull() as LinuxHelperBrokerException
            assertEquals("Linux helper session broker closed", failure.message)
            assertSame(
                failure,
                assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(uuid(), payload("warp"))
                }
            )
            assertEquals(0, process.broker.requestCount.get())
            assertFalse(process.broker.isAlive)
        } finally {
            process.resume.countDown()
            client.close()
        }
    }

    private fun uuid(): String = UUID.randomUUID().toString()

    private fun payload(mode: String) = JSONObject().put("mode", mode)

    private class PausedWriteProcess : Process() {
        val broker = FakeBrokerProcess()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        private val firstWrite = AtomicBoolean(true)
        private val sink = object : FilterOutputStream(broker.outputStream) {
            override fun write(value: Int) {
                if (firstWrite.compareAndSet(true, false)) {
                    entered.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
                super.write(value)
            }
        }

        override fun getOutputStream() = sink
        override fun getInputStream() = broker.inputStream
        override fun getErrorStream() = broker.errorStream
        override fun waitFor(): Int = broker.waitFor()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = broker.waitFor(timeout, unit)
        override fun exitValue(): Int = broker.exitValue()
        override fun destroy() = broker.destroy()
        override fun onExit(): CompletableFuture<Process> = broker.onExit().thenApply { this }
    }
}
