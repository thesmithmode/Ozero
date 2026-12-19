package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@Timeout(10)
class DesktopLinuxPackageSmokeCancellationContractTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `an authorized helper cannot pass the authorization denial check even if its shutdown fails`() {
        val process = FakeBrokerProcess(startError = "request rejected", shutdownExitCode = 1)
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                DesktopLinuxPackageSmoke.verifyAuthorizationDeniedStopDoesNotRelaunchHelper(1000L) { process }
            }
            assertEquals("Authorization denial was not recognized as a helper that never ran", failure.message)
            assertEquals(
                "Linux helper reported failed lease cleanup during shutdown",
                failure.suppressed.single().message,
            )
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
            assertTrue(process.requestCount.get() >= 1)
        } finally {
            process.destroy()
        }
    }

    @Test
    fun `factory failure after handing off the child still terminates the child`() {
        val process = FakeBrokerProcess(authorizationEvent = null, sendReady = false)
        val expected = IOException("factory failed after launch")
        try {
            val thrown = assertThrows(IOException::class.java) {
                DesktopLinuxPackageSmoke.verifyPkexecCommandCancellationWithClientFactory(
                    directory.resolve("pkexec"),
                    directory.resolve("helper"),
                    1000,
                ) { _, _, _, reference, _ ->
                    reference.set(process)
                    throw expected
                }
            }
            assertSame(expected, thrown)
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
            assertEquals(0, process.requestCount.get())
        } finally {
            process.destroy()
        }
    }

    @Test
    fun `factory failure before a process exists leaves the original failure intact`() {
        val failure = IOException("factory unavailable")
        val thrown = assertThrows(IOException::class.java) {
            DesktopLinuxPackageSmoke.verifyPkexecCommandCancellationWithClientFactory(
                directory.resolve("pkexec"),
                directory.resolve("helper"),
                1000,
            ) { _, _, _, _, _ -> throw failure }
        }
        assertSame(failure, thrown)
    }

    @Test
    fun `mismatched and duplicated commands are rejected and the pending process is destroyed`() {
        for (duplicate in listOf(false, true)) {
            val process = FakeBrokerProcess(authorizationEvent = null, sendReady = false)
            try {
                val failure = assertThrows(IllegalStateException::class.java) {
                    DesktopLinuxPackageSmoke.verifyPkexecCommandCancellationWithClientFactory(
                        directory.resolve("pkexec"),
                        directory.resolve("helper"),
                        1000,
                    ) { pkexec, helper, commands, reference, launched ->
                        client {
                            val command = listOf(pkexec.toString(), helper.toString(), "session")
                            if (duplicate) {
                                commands += command
                                commands += command
                            } else {
                                commands += command.dropLast(1)
                            }
                            reference.set(process)
                            launched.countDown()
                            process
                        }
                    }
                }
                assertTrue(failure.message.orEmpty().contains("installed helper session command"))
                assertTrue(process.waitFor(2, TimeUnit.SECONDS))
                assertTrue(process.destroyCalls.get() >= 1)
                assertEquals(0, process.requestCount.get())
            } finally {
                process.destroy()
            }
        }
    }

    @Test
    fun `an unreported process launch times out and releases the pending broker`() {
        val process = FakeBrokerProcess(authorizationEvent = null, sendReady = false)
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                DesktopLinuxPackageSmoke.verifyPkexecCommandCancellationWithClientFactory(
                    directory.resolve("pkexec"),
                    directory.resolve("helper"),
                    1000,
                ) { _, _, _, reference, _ ->
                    client {
                        reference.set(process)
                        process
                    }
                }
            }
            assertTrue(failure.message.orEmpty().contains("command was not launched"))
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
            assertEquals(0, process.requestCount.get())
        } finally {
            process.destroy()
        }
    }

    @Test
    fun `canceling a pending broker does not retry the launch for repeated stops`() {
        val process = FakeBrokerProcess(authorizationEvent = null, sendReady = false)
        val launches = AtomicInteger()
        try {
            DesktopLinuxPackageSmoke.verifyPkexecCommandCancellationWithClientFactory(
                directory.resolve("pkexec"),
                directory.resolve("helper"),
                1000,
            ) { pkexec, helper, commands, reference, launched ->
                client {
                    launches.incrementAndGet()
                    commands += listOf(pkexec.toString(), helper.toString(), "session")
                    reference.set(process)
                    launched.countDown()
                    process
                }
            }
            assertEquals(1, launches.get())
            assertEquals(0, process.requestCount.get())
            assertFalse(process.isAlive)
        } finally {
            process.destroy()
        }
    }

    private fun client(launch: () -> Process) = LinuxHelperSessionBrokerClient(
        launchBroker = launch,
        expectedUid = { 1000L },
        authorizationTimeoutMillis = 5_000,
        startupTimeoutMillis = 2_000,
        defaultRequestTimeoutMillis = 2_000,
        shutdownTimeoutMillis = 2_000,
    )

    @Test
    fun `concurrent cancellation leaves no outstanding starts when authorization never arrives`() {
        val process = FakeBrokerProcess(authorizationEvent = null, sendReady = false)
        val launches = AtomicInteger()
        try {
            client {
                launches.incrementAndGet()
                process
            }.use { broker ->
                assertTrue(DesktopLinuxPackageSmoke.cancelPendingSmokeStart(broker, 1000L))
                assertFalse(broker.cancelPendingStarts(setOf("tgwss-underlay")))
                assertTrue(launches.get() <= 1)
                assertEquals(0, process.requestCount.get())
            }
        } finally {
            process.destroy()
        }
    }

    @Test
    fun `a successful lease is never classified as denied authorization`() {
        val process = FakeBrokerProcess()
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                DesktopLinuxPackageSmoke.verifyAuthorizationDeniedStopDoesNotRelaunchHelper(1000L) { process }
            }
            assertEquals("Authorization denial was not recognized as a helper that never ran", failure.message)
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
            assertTrue(process.requestCount.get() >= 1)
        } finally {
            process.destroy()
        }
    }

    @Test
    fun `closed client cannot report a successful concurrent cancellation or reopen the broker`() {
        val launches = AtomicInteger()
        val closed = client {
            launches.incrementAndGet()
            error("A closed client must not launch a process")
        }
        closed.close()

        assertFalse(DesktopLinuxPackageSmoke.cancelPendingSmokeStart(closed, 1000L))
        assertEquals(0, launches.get())
        assertFalse(closed.cancelPendingStarts(setOf("tgwss-underlay")))
    }
}
