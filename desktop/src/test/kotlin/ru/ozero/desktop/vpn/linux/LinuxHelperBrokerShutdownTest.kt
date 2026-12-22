package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(15)
class LinuxHelperBrokerShutdownTest {
    @Test
    fun `close terminates an unready authorization agent without waiting for stdin`() {
        val process = FakeBrokerProcess(authorizationEvent = null, sendReady = false, stayAliveOnClose = true)
        val launched = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val wrapped = CloseControlledProcess(process) { input ->
            check(releaseClose.await(5, TimeUnit.SECONDS))
            input.close()
        }
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { wrapped.also { launched.countDown() } },
            expectedUid = { 1000L },
            shutdownTimeoutMillis = 2_000,
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val start = executor.submit<Result<LinuxHelperSessionLease>> {
                runCatching { client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev")) }
            }
            assertTrue(launched.await(2, TimeUnit.SECONDS))
            client.close()
            assertTrue(start.get(2, TimeUnit.SECONDS).isFailure)
            assertEquals(1, process.destroyCalls.get())
            assertEquals(0, process.requestCount.get())
        } finally {
            releaseClose.countDown()
            executor.shutdownNow()
            process.destroy()
        }
    }

    @Test
    fun `blocked stdin close does not kill the authorization agent or block shutdown`() {
        val process = FakeBrokerProcess()
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val wrapped = CloseControlledProcess(process) { input ->
            closeEntered.countDown()
            check(releaseClose.await(5, TimeUnit.SECONDS))
            input.close()
        }
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { wrapped },
            expectedUid = { 1000L },
            shutdownTimeoutMillis = 100,
        )
        try {
            val lease = client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            process.send(JSONObject().put("event", "invalid"))
            lease.exitSignal.handle { _, _ -> Unit }.get(3, TimeUnit.SECONDS)
            assertTrue(closeEntered.await(3, TimeUnit.SECONDS))
            assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
            assertEquals(0, process.destroyCalls.get())
            releaseClose.countDown()
            assertTrue(process.waitFor(3, TimeUnit.SECONDS))
            client.close()
            assertEquals(0, process.destroyCalls.get())
        } finally {
            releaseClose.countDown()
            process.destroy()
            runCatching { client.close() }
        }
    }

    @Test
    fun `failed stdin close can be retried without killing the agent`() {
        val process = FakeBrokerProcess()
        val attempts = AtomicInteger()
        val signalFailed = CountDownLatch(1)
        val wrapped = CloseControlledProcess(process) { input ->
            if (attempts.incrementAndGet() == 1) throw IOException("close failed")
            input.close()
        }
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { wrapped },
            expectedUid = { 1000L },
            shutdownTimeoutMillis = 100,
            diagnosticLogger = { message, _ ->
                if (message == "Linux helper could not be signaled") signalFailed.countDown()
            },
        )
        try {
            client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
            assertTrue(signalFailed.await(3, TimeUnit.SECONDS))
            assertEquals(1, attempts.get())
            client.close()
            assertEquals(2, attempts.get())
            assertTrue(process.waitFor(1, TimeUnit.SECONDS))
            assertEquals(0, process.destroyCalls.get())
        } finally {
            process.destroy()
            runCatching { client.close() }
        }
    }

    private class CloseControlledProcess(
        private val delegate: Process,
        private val closeInput: (OutputStream) -> Unit,
    ) : Process() {
        private val output = object : OutputStream() {
            override fun write(value: Int) = delegate.outputStream.write(value)

            override fun write(bytes: ByteArray, offset: Int, length: Int) =
                delegate.outputStream.write(bytes, offset, length)

            override fun flush() = delegate.outputStream.flush()

            override fun close() {
                closeInput(delegate.outputStream)
            }
        }

        override fun getOutputStream() = output
        override fun getInputStream() = delegate.inputStream
        override fun getErrorStream() = delegate.errorStream
        override fun waitFor() = delegate.waitFor()
        override fun waitFor(timeout: Long, unit: TimeUnit) = delegate.waitFor(timeout, unit)
        override fun exitValue() = delegate.exitValue()
        override fun destroy() = delegate.destroy()
    }
}
