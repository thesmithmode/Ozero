package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerCloseRetryTest {
    @Test
    fun `failed cleanup remains observable on subsequent close`() {
        val process = FakeBrokerProcess(shutdownExitCode = 1)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        )
        client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
        assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
        assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
    }

    @Test
    fun `retry does not signal a helper still cleaning up`() {
        val process = FakeBrokerProcess(stayAliveOnClose = true)
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 10,
        )
        try {
            client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
            assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
            assertEquals(0, process.destroyCalls.get())
        } finally {
            process.destroy()
        }
    }

    @Test
    fun `late launch after close timeout terminates once without submitting a lease`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val process = FakeBrokerProcess(stayAliveOnClose = true)
        val failure = AtomicReference<Throwable?>()
        val client = LinuxHelperSessionBrokerClient(
            launchBroker = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                process
            },
            expectedUid = { 1000L },
            shutdownTimeoutMillis = 10,
        )
        val start = Thread {
            try {
                client.start(UUID.randomUUID().toString(), JSONObject().put("mode", "hev"))
            } catch (caught: Throwable) {
                failure.set(caught)
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertThrows(LinuxHelperBrokerException::class.java) { client.close() }
            release.countDown()
            start.join(2_000)
            assertFalse(start.isAlive)
            assertTrue((failure.get() as? LinuxHelperBrokerException)?.helperDidNotRun == true)
            assertFalse(process.isAlive)
            client.close()
            client.close()
            assertEquals(1, process.destroyCalls.get())
            assertEquals(0, process.requestCount.get())
        } finally {
            release.countDown()
            process.destroy()
        }
    }
}
