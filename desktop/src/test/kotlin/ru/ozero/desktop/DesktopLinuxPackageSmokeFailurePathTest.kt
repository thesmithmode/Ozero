package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient

class DesktopLinuxPackageSmokeFailurePathTest {
    @Test
    fun `readiness smoke reports broken broker startup and still closes it`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val directory = Files.createTempDirectory("ozero-warp-broken-broker-smoke-")
        var process: Process? = null
        try {
            val uid = (Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Number).toLong()
            val failure = runCatching {
                DesktopLinuxPackageSmoke.verifyWarpBrokerReadinessTimeoutFinishesConnect(
                    DesktopLogStore(directory.resolve("desktop.log")),
                    brokerClientFactory = { _, _, diagnosticLogger ->
                        LinuxHelperSessionBrokerClient(
                            launchBroker = {
                                ProcessBuilder("/bin/sh", "-c", "exit 0").start().also { process = it }
                            },
                            expectedUid = { uid },
                            startupTimeoutMillis = 250,
                            defaultRequestTimeoutMillis = 1_000,
                            shutdownTimeoutMillis = 1_000,
                            diagnosticLogger = diagnosticLogger,
                        )
                    },
                )
            }.exceptionOrNull()

            assertTrue(
                failure is IllegalStateException,
                "Expected the smoke failure assertion, got ${failure?.javaClass?.name}: ${failure?.message}",
            )
            assertTrue(
                failure?.message.orEmpty().contains("did not retain the broker readiness failure"),
                "The smoke should report that a broker exit is different from the expected readiness timeout",
            )
            assertTrue(process?.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) == true)
        } finally {
            process?.destroyForcibly()
            directory.toFile().deleteRecursively()
        }
    }
}
