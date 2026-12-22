package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperBrokerShutdownDeadlineTest {
    @Test
    fun `shutdown can retry after launch deadline and interrupted wait`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val process = FakeBrokerProcess()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                process
            },
            expectedUid = { 1000L },
            shutdownTimeoutMillis = 30,
        )
        val start = CompletableFuture.supplyAsync {
            runCatching { client.start(uuid(), payload()) }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val timeout = assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
            assertTrue(timeout.message.orEmpty().contains("launch is still in progress"))

            Thread.currentThread().interrupt()
            try {
                val interrupted = assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
                assertTrue(interrupted.message.orEmpty().contains("interrupted during launch"))
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }

            release.countDown()
            val failure = start.get(3, TimeUnit.SECONDS).exceptionOrNull() as LinuxHelperBrokerException
            assertTrue(failure.helperDidNotRun)
            assertEquals(0, process.requestCount.get())
            client.close()
            assertFalse(process.isAlive)
            client.close()
        } finally {
            release.countDown()
            process.destroy()
            client.close()
        }
    }

    @Test
    fun `expired start deadline retains ownership when cleanup fails`() {
        val process = FakeBrokerProcess(stopFailureCount = 1)
        val id = uuid()
        val cleanupOwners = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        var clockCalls = 0
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            requestNanoTime = {
                if (clockCalls++ == 0) 0L else TimeUnit.MILLISECONDS.toNanos(2_001)
            },
            onLeaseStopped = stopped::add,
        ).use { client ->
            val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                client.start(id, payload(), 2_000, cleanupOwners::add)
            }
            assertTrue(failure.cause is TimeoutException)
            assertEquals("Linux helper start timed out", failure.message)
            assertTrue(failure.suppressed.single() is LinuxHelperBrokerException)
            assertEquals(listOf(id), cleanupOwners)
            assertTrue(stopped.isEmpty())
            assertThrows(IllegalArgumentException::class.java) { client.start(id, payload()) }

            client.stop(id, 2_000)
            client.stop(id, 2_000)
            assertEquals(listOf(id), stopped)
            assertEquals(3, process.requestCount.get())
        }
    }

    @Test
    fun `interrupted shutdown can finish without forcibly killing the helper`() {
        val broker = FakeBrokerProcess()
        val process = InterruptedShutdownProcess(broker, Thread.currentThread())
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
        )
        try {
            client.start(uuid(), payload())
            val failure = assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
            assertTrue(failure.message.orEmpty().contains("cleanup was interrupted"))
            assertTrue(Thread.currentThread().isInterrupted)
            Thread.interrupted()

            assertTrue(broker.waitFor(2, TimeUnit.SECONDS))
            client.close()
            assertEquals(0, broker.destroyCalls.get())
        } finally {
            Thread.interrupted()
            broker.destroy()
            client.close()
        }
    }

    private class InterruptedShutdownProcess(
        private val broker: FakeBrokerProcess,
        private val owner: Thread,
    ) : Process() {
        private val interrupted = AtomicBoolean(false)

        override fun getInputStream() = broker.inputStream
        override fun getErrorStream() = broker.errorStream
        override fun getOutputStream() = broker.outputStream
        override fun waitFor() = broker.waitFor()
        override fun exitValue() = broker.exitValue()
        override fun destroy() = broker.destroy()
        override fun destroyForcibly(): Process = apply { broker.destroyForcibly() }
        override fun onExit(): CompletableFuture<Process> = broker.onExit().thenApply { this }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (Thread.currentThread() === owner && interrupted.compareAndSet(false, true)) {
                throw InterruptedException()
            }
            return broker.waitFor(timeout, unit)
        }
    }

    private fun uuid() = UUID.randomUUID().toString()

    private fun payload() = JSONObject().put("mode", "hev")
}
