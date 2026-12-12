package ru.ozero.desktop

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient

@EnabledOnOs(OS.LINUX)
class DesktopLinuxPackageSmokeReadinessDiagnosticsTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `readiness smoke fails on incomplete diagnostics and always reaps the local timeout fixture`() {
        val timeout = "Linux helper session broker readiness timed out"
        val stack = "java.util.concurrent.TimeoutException"
        val cases = listOf(
            "" to "The precise broker timeout was not written to the diagnostics journal",
            timeout to "The broker timeout cause and stack trace were not written to the diagnostics journal",
            "$timeout $stack" to "The broker timeout cause and stack trace were not written to the diagnostics journal",
            "$timeout $stack LinuxHelperSessionBrokerClient.ensureReady Request dismissed" to
                "A redundant authorization request was logged after the broker timeout",
        )
        cases.forEachIndexed { index, (diagnostic, expected) ->
            val store = DesktopLogStore(temp.resolve("diagnostic-$index.log"))
            val processes = mutableListOf<Process>()
            try {
                val failure = assertThrows(IllegalStateException::class.java) {
                    DesktopLinuxPackageSmoke.verifyWarpBrokerReadinessTimeoutFinishesConnect(
                        store,
                    ) { path, fixture, _ ->
                        LinuxHelperSessionBrokerClient(
                            // The smoke harness records these arguments and only starts its own sleep fixture.
                            launchBroker = {
                                fixture(listOf("/usr/bin/pkexec", path.toString(), "session")).also(processes::add)
                            },
                            startupTimeoutMillis = 100,
                            defaultRequestTimeoutMillis = 1000,
                            shutdownTimeoutMillis = 1000,
                            diagnosticLogger = { _, _ ->
                                if (diagnostic.isNotEmpty()) {
                                    store.append(DesktopLogStore.Level.ERROR, "Linux helper broker", diagnostic)
                                }
                            },
                        )
                    }
                }
                assertEquals(expected, failure.message)
                assertTrue(processes.single().waitFor(2, TimeUnit.SECONDS))
            } finally {
                processes.forEach { it.destroyForcibly() }
            }
        }
    }
}
