package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

class ByeDpiProfileLifecycleCombinationsTest {
    @ParameterizedTest(name = "{0}, {1}, shutdown retries={2}")
    @MethodSource("launchCases")
    fun `profile filters survive startup and failed shutdown retains only the original process`(
        mode: String,
        readiness: String,
        failures: Int,
    ) {
        val error = if (readiness == "interrupt") InterruptedException() else IOException()
        val process = FakeProcess(failures)
        var launches = 0
        lateinit var engineUnderTest: ByeDpiDesktopEngine
        val engine = engine(
            readinessProbe = { port ->
                assertEquals(ByeDpiDesktopEngine.State.Starting(port), engineUnderTest.state())
                when (readiness) {
                    "interrupt", "probe" -> throw error
                    "exit" -> process.exitSignal.complete(8)
                }
                true
            },
            processLauncher = ByeDpiProcessLauncher { _, port, arguments ->
                launches++
                assertEquals(24001, port)
                val filter = "-H:A-b2.example 0-9.example"
                val expected = when (mode) {
                    "WHITELIST" -> listOf(filter)
                    "BLACKLIST" -> listOf(filter, "-An")
                    else -> emptyList()
                }
                assertEquals(listOf("-Kt,h", "-o1", "-e97", "-An") + expected, arguments)
                process
            },
        )
        engineUnderTest = engine
        val profile = JSONObject()
            .put("args", "-Kt,h -o1 -e97 -An")
            .put("socksPort", 0)
            .put("hostsMode", mode)
            .put("hosts", JSONArray(listOf(" A-b2.example ", "0-9.example", "A-b2.example")))
            .toString()

        if (readiness == "ready") {
            val session = engine.start(profile)
            assertEquals(ByeDpiDesktopEngine.State.Running(process.pid, 24001), engine.state())
            assertThrows(IllegalStateException::class.java) { engine.start(profile) }
            repeat(failures) {
                assertThrows(IllegalStateException::class.java) { session.close() }
                assertTrue(engine.state() is ByeDpiDesktopEngine.State.Failed)
                assertTrue(session.isAlive())
            }
            session.close()
            session.close()
            assertFalse(session.isAlive())
        } else {
            try {
                val failure = assertThrows(IllegalStateException::class.java) { engine.start(profile) }
                if (readiness != "exit") assertSame(error, failure.cause)
                assertEquals(readiness == "interrupt", Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
            val reason = if (failures == 0) "failed during startup" else "did not stop after startup failure"
            assertEquals(ByeDpiDesktopEngine.State.Failed("ByeDPI $reason"), engine.state())
            repeat((failures - 1).coerceAtLeast(0)) {
                assertThrows(IllegalStateException::class.java) { engine.stop() }
            }
        }

        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
        engine.close()
        assertEquals(1, launches)
        assertEquals(1, process.drains)
        assertEquals(List(failures + 1) { 47L }, process.timeouts)
    }

    @ParameterizedTest(name = "{0} rejects malformed entry {index}")
    @MethodSource("invalidHosts")
    fun `invalid host labels are rejected before port allocation even in disabled mode`(mode: String, host: String) {
        val engine = engine()
        val profile = JSONObject()
            .put("hostsMode", mode)
            .put("hosts", JSONArray(listOf("ok.example", host)))
            .put("socksPort", 0)
        val failure = assertThrows(IllegalArgumentException::class.java) { engine.start(profile.toString()) }
        assertEquals("Invalid ByeDPI host entry", failure.message)
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
    }

    @ParameterizedTest
    @ValueSource(strings = ["2147483648", "-2147483649", "4294967296", "0.5", "true", "null", "[]", "{}"])
    fun `fractional overflowing and nonnumeric ports cannot select automatic allocation`(number: String) {
        val engine = engine()
        val failure = assertThrows(IllegalArgumentException::class.java) {
            engine.start("""{"socksPort":$number}""")
        }
        assertEquals("ByeDPI socksPort must be an integer", failure.message)
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
    }

    private fun engine(
        processLauncher: ByeDpiProcessLauncher = ByeDpiProcessLauncher { _, _, _ -> error("Unexpected launch") },
        readinessProbe: (Int) -> Boolean = { error("Unexpected probe") },
    ): ByeDpiDesktopEngine {
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val executable = Path.of(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java")
        return ByeDpiDesktopEngine.forTesting(
            executable,
            shutdownTimeoutMillis = 47,
            processLauncher = processLauncher,
            availabilityProvider = { ByeDpiDesktopCapabilities(true, true, true, "ready") },
            portAllocator = { 24001 },
            readinessProbe = readinessProbe,
        )
    }

    private class FakeProcess(private val failures: Int) : ByeDpiManagedProcess {
        override val pid = 22L
        override val exitSignal = CompletableFuture<Int>()
        val timeouts = mutableListOf<Long>()
        var drains = 0

        override fun isAlive() = !exitSignal.isDone

        override fun drainOutputWithoutLogging() {
            drains++
        }

        override fun terminate(timeoutMillis: Long): Boolean {
            timeouts += timeoutMillis
            if (timeouts.size <= failures) return false
            exitSignal.complete(0)
            return true
        }
    }

    companion object {
        private val modes = listOf("DISABLED", "WHITELIST", "BLACKLIST")

        @JvmStatic
        fun launchCases() = modes.flatMap { mode ->
            listOf("ready", "interrupt", "probe", "exit").flatMap { readiness ->
                (0..2).map { retries -> Arguments.of(mode, readiness, retries) }
            }
        }

        @JvmStatic
        fun invalidHosts() = modes.flatMap { mode ->
            listOf(
                "", "  ", ".example", "example.", "a..b", "-a.example", "a-.example", "a_.example",
                "a b", "a/b", "a:b", "a@b", "aΩb", "a\u0000b", "x".repeat(64), "x.".repeat(127) + "x",
            ).map { host -> Arguments.of(mode, host) }
        }
    }
}
