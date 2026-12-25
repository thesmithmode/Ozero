package ru.ozero.desktop.engines.opera

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore

class OperaBootstrapFailureTest {
    private val prefix = "MAIN    : 2026/12/24 12:00:00 main.go:1907: "
    private val stages = listOf(
        Triple("anonymous registration", 9, "REGISTER"),
        Triple("device registration", 10, "DEVICE_REGISTER"),
        Triple("discover", 12, "DISCOVER"),
    )
    private val errors = listOf(
        "context deadline exceeded" to "TIMEOUT",
        "Post \"https://fixture.invalid/private\": dial tcp: lookup fixture.invalid: no such host" to "DNS",
        "Post \"https://fixture.invalid/private\": x509: certificate signed by unknown authority" to "TLS",
        "bad http status: 503 Service Unavailable, headers: map[Authorization:[private-token]]" to "HTTP",
        "API responded with error message: code=801, msg=\"private-token no such host\"" to "API",
        "Post \"https://fixture.invalid/private\": dial tcp 192.0.2.7:443: connect: connection refused" to "CONNECTION",
        "empty endpoints list!" to "EMPTY",
    )

    @Test
    fun `upstream stage failures produce one fixed category after output and exit are known`() {
        for ((name, exit, stage) in stages) {
            for ((error, category) in errors) {
                if (category == "EMPTY" && stage != "DISCOVER") continue
                for (exitFirst in listOf(false, true)) {
                    val recorded = mutableListOf<Pair<DesktopLogStore.Level, String>>()
                    val diagnostics = OperaStartupDiagnostics({ level, value -> recorded += level to value }, { 0L })
                    val warning = prefix + "WARNING  Action \"$name\" failed: $error"
                    val critical = prefix +
                        "CRITICAL All attempts for action \"$name\" have failed. Last error: $error"
                    if (exitFirst) diagnostics.exited(exit)
                    repeat(3) { diagnostics.accept(warning) }
                    diagnostics.accept(critical)
                    diagnostics.finish()
                    if (!exitFirst) diagnostics.exited(exit)
                    val categoryEvents = recorded.filter { "category=" in it.second }
                    assertEquals(
                        listOf(DesktopLogStore.Level.WARN to "startup stage=$stage category=$category"),
                        categoryEvents,
                    )
                    val all = recorded.joinToString("\n") { it.second }
                    assertFalse(all.contains("fixture.invalid"))
                    assertFalse(all.contains("private-token"))
                    assertFalse(all.contains("192.0.2.7"))
                    assertFalse(all.contains("503"))
                    assertFalse(all.contains("801"))
                }
            }
        }
    }

    @Test
    fun `transient warning is not reported as a terminal failure after success or another stage exit`() {
        for (exit in listOf(0, 10)) {
            val events = mutableListOf<String>()
            val diagnostics = OperaStartupDiagnostics({ _, value -> events += value }, { 0L })
            diagnostics.accept(
                prefix + "WARNING  Action \"anonymous registration\" failed: context deadline exceeded",
            )
            diagnostics.finish()
            diagnostics.exited(exit)
            assertFalse(events.any { "category=" in it })
        }
    }

    @Test
    fun `other loggers unrelated stages wrong severity and unrecognized final errors are ignored`() {
        val warning = "WARNING  Action \"discover\" failed: context deadline exceeded"
        assertNull(OperaBootstrapFailure.parse("SOCKS   : 2026/12/24 12:00:00 main.go:1907: $warning"))
        assertNull(OperaBootstrapFailure.parse(prefix + warning.replace("discover", "other")))
        assertNull(OperaBootstrapFailure.parse(prefix + warning.replace("WARNING  ", "INFO     ")))
        assertNull(OperaBootstrapFailure.parse(prefix.replace("main.go", "foreign.go") + warning))
        val events = mutableListOf<String>()
        val diagnostics = OperaStartupDiagnostics({ _, value -> events += value }, { 0L })
        diagnostics.accept(prefix + warning)
        diagnostics.accept(prefix + "CRITICAL All attempts for action \"discover\" have failed. Last error: unknown")
        diagnostics.exited(12)
        diagnostics.finish()
        assertTrue(events.any { "DISCOVER_SELECT_FAILED" in it })
        assertFalse(events.any { "category=" in it })
    }
}
