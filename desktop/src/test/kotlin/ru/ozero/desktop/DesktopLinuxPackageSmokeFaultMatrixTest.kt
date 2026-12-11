package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.currentLinuxUid

class DesktopLinuxPackageSmokeFaultMatrixTest {
    @Test
    fun `readiness smoke reports launcher and post authorization broker failures and cleans up`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))

        listOf(
            BrokerFault.LAUNCH_REJECTED,
            BrokerFault.EXITED_AFTER_AUTHORIZATION,
        ).forEach { fault ->
            val directory = Files.createTempDirectory("ozero-warp-smoke-${fault.name.lowercase()}-")
            val store = DesktopLogStore(directory.resolve("desktop.log"))
            val process = AtomicReference<Process?>()
            try {
                val failure = runCatching {
                    DesktopLinuxPackageSmoke.verifyWarpBrokerReadinessTimeoutFinishesConnect(
                        store = store,
                        brokerClientFactory = { _, _, diagnosticLogger ->
                            LinuxHelperSessionBrokerClient(
                                launchBroker = {
                                    when (fault) {
                                        BrokerFault.LAUNCH_REJECTED ->
                                            throw IOException("simulated local pkexec launch rejection")

                                        BrokerFault.EXITED_AFTER_AUTHORIZATION -> {
                                            val uid = currentLinuxUid()
                                            val script = """
                                                printf '{"event":"authorized","version":1,"uid":%s}\n' "${'$'}1"
                                                exit 17
                                            """.trimIndent()
                                            ProcessBuilder("/bin/sh", "-c", script, "ozero-smoke", uid.toString())
                                                .start()
                                                .also(process::set)
                                        }
                                    }
                                },
                                startupTimeoutMillis = 1_000,
                                authorizationTimeoutMillis = 1_000,
                                defaultRequestTimeoutMillis = 1_000,
                                shutdownTimeoutMillis = 1_000,
                                diagnosticLogger = diagnosticLogger,
                            )
                        },
                    )
                }.exceptionOrNull()

                assertTrue(failure is IllegalStateException, "Expected the harness to report $fault")
                assertTrue(
                    failure?.message.orEmpty().contains("did not retain the broker readiness failure"),
                    "The diagnostic must distinguish $fault from a readiness timeout: ${failure?.message}",
                )
                val log = store.readRecent().joinToString("\n")
                assertTrue(
                    log.contains("Linux helper session broker failed"),
                    "The broker failure was not journaled for $fault",
                )
                assertFalse(log.contains("Request dismissed", ignoreCase = true))
                process.get()?.let {
                    assertTrue(it.waitFor(2, TimeUnit.SECONDS), "Broker process remained alive for $fault")
                }
            } finally {
                process.get()?.destroyForcibly()
                directory.toFile().deleteRecursively()
            }
        }
    }

    private enum class BrokerFault {
        LAUNCH_REJECTED,
        EXITED_AFTER_AUTHORIZATION,
    }
}
