package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.DesktopVpnHandoverManager

internal class DesktopHandoverCancellationProgressTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["current", "different-owner", "stale-prompt", "stale-control"])
    fun `handover cancellation records only the matching accepted progress`(scenario: String) {
        with(desktop) {
            val entries = mutableListOf<String>()
            val progress = DesktopConnectProgress("OPERA", { _, _, message -> entries.add(message) }, { _, _, _ -> })
            val owner = checkNotNull(engineSwitch.registerCancellation("OPERA"))
            val prompt = DesktopRouteConflictPrompt("OPERA", "tun0", "karing", DesktopVpnHandoverManager.KARING)
            val control = DesktopHandoverRetryControl()
            connectProgress = progress
            progressOwner.set(
                (if (scenario == "different-owner") DesktopEngineSwitch.Cancellation("FPTN") else owner) to progress,
            )
            handoverPrompt = if (scenario == "stale-prompt") prompt.copy(interfaceName = "tun1") else prompt
            handoverActiveControl = if (scenario == "stale-control") DesktopHandoverRetryControl() else control
            try {
                val accepted = cancelHandoverOwnedAttempt(owner, prompt, control)
                if (scenario == "stale-prompt" || scenario == "stale-control") {
                    assertFalse(accepted)
                    assertFalse(owner.isCancelled)
                } else {
                    assertTrue(accepted)
                    assertTrue(owner.isCancelled)
                }
                assertEquals(if (scenario == "current") 1 else 0, entries.count { "outcome=cancel_requested" in it })
                assertFalse(cancelHandoverOwnedAttempt(owner, prompt, control))
                assertEquals(if (scenario == "current") 1 else 0, entries.count { "outcome=cancel_requested" in it })
            } finally {
                progressOwner.set(null)
                connectProgress = null
                handoverActiveControl = null
                handoverPrompt = null
                engineSwitch.releaseCancellation(owner)
            }
        }
    }
}
