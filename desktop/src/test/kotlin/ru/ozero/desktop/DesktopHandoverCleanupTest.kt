package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

class DesktopHandoverCleanupTest {
    @Test
    fun `only confirmed cleanup permits restoring the previous VPN`() {
        val outcomes = listOf(
            DesktopEngineStartOutcome.Started,
            DesktopEngineStartOutcome.Rejected,
            DesktopEngineStartOutcome.Cancelled,
            DesktopEngineStartOutcome.Failed(false, "Unconfirmed"),
            DesktopEngineStartOutcome.Failed(true, "Cleaned"),
        )
        for (outcome in outcomes) {
            for (ownedCleanup in listOf(false, true)) {
                val expected = when (outcome) {
                    DesktopEngineStartOutcome.Cancelled -> ownedCleanup
                    is DesktopEngineStartOutcome.Failed -> outcome.cleanupComplete
                    else -> false
                }
                assertEquals(expected, desktopHandoverCleanupComplete(outcome, ownedCleanup))
            }
        }
    }
}
