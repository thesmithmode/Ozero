package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class LinuxStartupDiagnosticsTest {
    @Test
    fun `only the expected failure with confirmed cleanup can pass the negative smoke`() {
        val cause = IllegalStateException("synthetic")
        val expected = StartOutcome.Failed("error", true, cause)
        assertSame(expected, LinuxStartupDiagnostics.verifyOutcome(expected, cause))
        val invalid = listOf(
            StartOutcome.Started,
            StartOutcome.Cancelled,
            StartOutcome.Rejected,
            expected.copy(cleanupComplete = false),
            expected.copy(failure = null),
            expected.copy(failure = IllegalStateException("synthetic")),
        )
        for (result in invalid) {
            assertThrows(IllegalStateException::class.java) { LinuxStartupDiagnostics.verifyOutcome(result, cause) }
        }
    }

    @Test
    fun `failed startup must leave a settled stopped UI with a safe visible reason`() {
        val stopped = DesktopProxyConnection.Snapshot(State.STOPPED, false, false, null, "failed")
        LinuxStartupDiagnostics.verifySnapshot(stopped)
        val invalid = listOf(
            stopped.copy(state = State.STARTING),
            stopped.copy(operationPending = true),
            stopped.copy(errorMessage = null),
            stopped.copy(errorMessage = " "),
            stopped.copy(errorMessage = "token=package-smoke-secret"),
        )
        for (snapshot in invalid) {
            assertThrows(IllegalStateException::class.java) { LinuxStartupDiagnostics.verifySnapshot(snapshot) }
        }
    }

    @Test
    fun `journal must retain the reason type and origin without publishing the token`() {
        val entries = listOf(
            "Unhandled desktop runtime failure: startup",
            "failure: java.lang.IllegalStateException",
            "at ru.ozero.desktop.DesktopLinuxPackageSmoke.run",
        )
        LinuxStartupDiagnostics.verifyJournal(entries)
        for (invalid in entries.map { entries - it } + listOf(entries + "token=package-smoke-secret")) {
            assertThrows(IllegalStateException::class.java) { LinuxStartupDiagnostics.verifyJournal(invalid) }
        }
    }
}
