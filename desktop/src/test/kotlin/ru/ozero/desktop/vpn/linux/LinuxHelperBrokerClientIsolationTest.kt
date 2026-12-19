package ru.ozero.desktop.vpn.linux

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(10)
class LinuxHelperBrokerClientIsolationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `cancellation during request preparation avoids launch and releases the package scope`() {
        val cancelledId = nextId()
        val launches = AtomicInteger()
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                error("Unexpected helper launch")
            },
        ).use { client ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                val payload = object : JSONObject() {
                    override fun toString(): String {
                        assertTrue(LinuxHelperSessionBroker.cancelPendingStarts(setOf("hev")))
                        return super.toString()
                    }
                }.put("mode", "hev")
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    LinuxHelperSessionBroker.start(cancelledId, payload, 2_000)
                }
                assertTrue(failure.helperDidNotRun)
                assertTrue(failure.discardBroker)
                assertTrue(failure.cause is java.util.concurrent.CancellationException)
                LinuxHelperSessionBroker.stop(cancelledId)
                assertEquals(0, launches.get())
            }
        }
    }

    @Test
    fun `preparing a cancelled request keeps the active broker reusable for the same lease id`() {
        val process = FakeBrokerProcess()
        val firstId = nextId()
        val retryId = nextId()
        LinuxHelperSessionBrokerClient(
            launchBroker = { process },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
        ).use { client ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                val first = LinuxHelperSessionBroker.start(firstId, JSONObject().put("mode", "warp"), 2_000)
                val payload = object : JSONObject() {
                    override fun toString(): String {
                        assertTrue(LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("hev")))
                        assertFalse(LinuxHelperSessionBroker.cancelPendingStarts(setOf("hev")))
                        return super.toString()
                    }
                }.put("mode", "hev")
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    LinuxHelperSessionBroker.start(retryId, payload, 2_000)
                }
                assertTrue(failure.helperDidNotRun)
                assertFalse(failure.discardBroker)
                assertFalse(first.exitSignal.isDone)
                assertEquals(1, process.requestCount.get())

                val second = LinuxHelperSessionBroker.start(retryId, JSONObject().put("mode", "hev"), 2_000)
                LinuxHelperSessionBroker.stop(retryId, 2_000)
                assertEquals(0, second.exitSignal.getNow(-1))
                assertFalse(first.exitSignal.isDone)
                LinuxHelperSessionBroker.stop(firstId, 2_000)
                assertEquals(0, first.exitSignal.getNow(-1))
                assertEquals(4, process.requestCount.get())
            }
        }
    }

    @Test
    fun `missing executable directory symbolic link and untrusted regular file never reach launcher`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val regular = Files.createFile(directory.resolve("regular"))
        val link = Files.createSymbolicLink(directory.resolve("linked"), regular)
        val launches = AtomicInteger()
        for (invalid in listOf(directory.resolve("missing"), directory, link, regular)) {
            LinuxHelperSessionBroker.createClient(
                pkexecPath = invalid,
                helperPath = directory.resolve("helper"),
                processLauncher = {
                    launches.incrementAndGet()
                    error("Unexpected launch")
                },
                diagnosticLogger = { _, _ -> },
                engineLogLogger = { _, _, _ -> },
            ).use { client ->
                val id = nextId()
                val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                    client.start(id, JSONObject().put("mode", "warp"))
                }
                assertTrue(failure.helperDidNotRun)
                assertTrue(failure.discardBroker)
                assertTrue(failure.cause is IllegalArgumentException)
                client.stop(id)
            }
        }
        assertEquals(0, launches.get())
    }

    @Test
    fun `package scope shares a client for both cancellation APIs and releases it once`() {
        val launches = AtomicInteger()
        val process = FakeBrokerProcess()
        LinuxHelperSessionBrokerClient(
            launchBroker = {
                launches.incrementAndGet()
                process
            },
            expectedUid = { 1000L },
            startupTimeoutMillis = 2_000,
            defaultRequestTimeoutMillis = 2_000,
            shutdownTimeoutMillis = 2_000,
        ).use { client ->
            val scope = LinuxHelperSessionBroker.installClientForPackageSmoke(client)
            val id = nextId()
            try {
                val lease = LinuxHelperSessionBroker.start(id, JSONObject().put("mode", "warp"), 2_000)
                assertEquals("READY", lease.ready.ready)
                assertFalse(LinuxHelperSessionBroker.cancelPendingStarts(setOf("warp")))
                assertFalse(LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("warp")))
                LinuxHelperSessionBroker.stop(id, 2_000)
                assertEquals(0, lease.exitSignal.get(2, TimeUnit.SECONDS))
                LinuxHelperSessionBroker.stop(id, 2_000)
                assertEquals(1, launches.get())
                assertEquals(2, process.requestCount.get())
            } finally {
                scope.close()
                scope.close()
            }
        }
        assertFalse(process.isAlive)
    }

    @Test
    fun `authorization failure releases the package client so a fresh scope can acquire the broker`() {
        val launches = AtomicInteger()
        repeat(2) {
            LinuxHelperSessionBrokerClient(
                launchBroker = {
                    launches.incrementAndGet()
                    throw IllegalStateException("authorization unavailable")
                },
            ).use { client ->
                LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                    val id = nextId()
                    val failure = assertThrows(LinuxHelperBrokerException::class.java) {
                        LinuxHelperSessionBroker.start(id, JSONObject().put("mode", "warp"), 2_000)
                    }
                    assertTrue(failure.helperDidNotRun)
                    assertTrue(failure.discardBroker)
                    assertFalse(LinuxHelperSessionBroker.cancelPendingStarts(setOf("warp")))
                    assertFalse(LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("warp")))
                    LinuxHelperSessionBroker.stop(id, 2_000)
                }
            }
        }
        assertEquals(2, launches.get())
    }

    private fun nextId() = UUID.randomUUID().toString()
}
