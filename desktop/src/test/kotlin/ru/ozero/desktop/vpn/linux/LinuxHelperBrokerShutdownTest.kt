package ru.ozero.desktop.vpn.linux

import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun `blocked stdin close does not kill the authorization agent or block shutdown`() {
        val process = FakeBrokerProcess()
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val wrapped = BlockingCloseProcess(process, closeEntered, releaseClose)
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

    private class BlockingCloseProcess(
        private val delegate: Process,
        closeEntered: CountDownLatch,
        releaseClose: CountDownLatch,
    ) : Process() {
        private val output = object : OutputStream() {
            override fun write(value: Int) = delegate.outputStream.write(value)

            override fun write(bytes: ByteArray, offset: Int, length: Int) =
                delegate.outputStream.write(bytes, offset, length)

            override fun flush() = delegate.outputStream.flush()

            override fun close() {
                closeEntered.countDown()
                check(releaseClose.await(5, TimeUnit.SECONDS))
                delegate.outputStream.close()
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
