package ru.ozero.desktop.vpn.linux

import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

class LinuxHelperSessionBrokerCancellationBoundaryMatrixTest {
    @Test
    fun `both cancellation APIs reject empty mode sets before starting a broker`() {
        val client = LinuxHelperSessionBrokerClient(launchBroker = { error("Broker must not be launched") })
        try {
            assertThrows(IllegalArgumentException::class.java) { client.cancelPendingStarts(emptySet()) }
            assertThrows(IllegalArgumentException::class.java) { client.cancelPendingStartsAsync(emptySet()) }
        } finally {
            client.close()
        }
    }

    @Test
    fun `synchronous cancellation ignores unmatched modes and accepts matching pending mode`() {
        assertCancellationSelection(asynchronous = false)
    }

    @Test
    fun `asynchronous cancellation ignores unmatched modes and accepts matching pending mode`() {
        assertCancellationSelection(asynchronous = true)
    }

    private fun assertCancellationSelection(asynchronous: Boolean) {
        val process = FakeBrokerProcess(ignoreStarts = true)
        val client = newClient(process)
        val failure = AtomicReference<Throwable?>()
        val start = Thread {
            runCatching { client.start(uuid(), JSONObject().put("mode", "hev"), 5_000) }
                .onFailure(failure::set)
        }.apply {
            isDaemon = true
            start()
        }

        try {
            assertTrue(process.requestSeen.await(2, TimeUnit.SECONDS))
            val cancel = { modes: Set<String> ->
                if (asynchronous) {
                    client.cancelPendingStartsAsync(modes, 2_000)
                } else {
                    client.cancelPendingStarts(modes, 2_000)
                }
            }

            for (timeout in listOf(0L, -1L)) {
                assertThrows(IllegalArgumentException::class.java) {
                    if (asynchronous) {
                        client.cancelPendingStartsAsync(setOf("hev"), timeout)
                    } else {
                        client.cancelPendingStarts(setOf("hev"), timeout)
                    }
                }
            }
            assertFalse(cancel(setOf("warp")))
            assertEquals(1, process.requestCount.get())
            assertTrue(start.isAlive)

            assertTrue(cancel(setOf("hev")))
            start.join(2_000)
            assertFalse(start.isAlive)
            assertTrue(failure.get() is LinuxHelperBrokerException)
            assertTrue(process.awaitRequestCount(2, 2_000))
            val operations = process.requestBytes.toByteArray().toString(Charsets.UTF_8)
                .lineSequence()
                .filter(String::isNotBlank)
                .map { JSONObject(it).getString("operation") }
                .toList()
            assertEquals(listOf("start", "stop"), operations)
        } finally {
            client.close()
            start.join(1_000)
        }
    }

    private fun newClient(process: FakeBrokerProcess) = LinuxHelperSessionBrokerClient(
        launchBroker = { process },
        expectedUid = { 1000L },
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 100,
    )

    private fun uuid(): String = UUID.randomUUID().toString()
}
