package ru.ozero.desktop

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopTrafficSessionObservation
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.settings.DesktopTrafficSessionRecorder
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopVpnController

class DesktopRoutedTrafficHistoryTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `uses routed policy engine names for one measurable history row`() {
        assertEquals("FPTN", policyTrafficHistoryEngineId("fptn"))
        assertEquals("URNETWORK", policyTrafficHistoryEngineId("urnetwork"))
        assertEquals("BYEDPI-SINGBOX", policyTrafficHistoryEngineId("byedpi-singbox"))
    }

    @Test
    fun `starts policy history only after session verification`() {
        assertEquals(
            DesktopTrafficSessionPhase.STARTING,
            DesktopVpnController.State.ACTIVE_UNVERIFIED.verifiedTrafficHistoryPhase(),
        )
        assertEquals(
            DesktopTrafficSessionPhase.ACTIVE,
            DesktopVpnController.State.VERIFIED.verifiedTrafficHistoryPhase(),
        )
        assertEquals(
            true,
            routedPolicyEngineIsVerified(
                engineId = "singbox",
                fptnVerified = false,
                urNetworkVerified = false,
            ),
        )
    }

    @Test
    fun `waits for FPTN and URnetwork verification then keeps session active across transient snapshots`() {
        listOf("fptn", "urnetwork").forEach { engineId ->
            val gate = PolicyTrafficHistoryGate()
            val outerEngineVerified = routedPolicyEngineIsVerified(
                engineId = engineId,
                fptnVerified = false,
                urNetworkVerified = false,
            )
            assertEquals(
                DesktopTrafficSessionPhase.STARTING,
                gate.observe(
                    engineId = engineId,
                    state = DesktopVpnController.State.VERIFIED,
                    routedEngineVerified = outerEngineVerified,
                ).phase,
            )

            val verified = routedPolicyEngineIsVerified(
                engineId = engineId,
                fptnVerified = engineId == "fptn",
                urNetworkVerified = engineId == "urnetwork",
            )
            assertEquals(
                DesktopTrafficSessionPhase.ACTIVE,
                gate.observe(
                    engineId = engineId,
                    state = DesktopVpnController.State.VERIFIED,
                    routedEngineVerified = verified,
                ).phase,
            )
            assertEquals(
                DesktopTrafficSessionPhase.ACTIVE,
                gate.observe(
                    engineId = engineId,
                    state = DesktopVpnController.State.VERIFIED,
                    routedEngineVerified = false,
                ).phase,
            )
            assertEquals(
                DesktopTrafficSessionPhase.STOPPING,
                gate.observe(
                    engineId = engineId,
                    state = DesktopVpnController.State.STOPPING,
                    routedEngineVerified = false,
                ).phase,
            )
            assertEquals(
                DesktopTrafficSessionPhase.STARTING,
                gate.observe(
                    engineId = engineId,
                    state = DesktopVpnController.State.VERIFIED,
                    routedEngineVerified = false,
                ).phase,
            )
        }
    }

    @Test
    fun `ByeDPI policy chain records policy counters once`() {
        val store = DesktopTrafficStatsStore(temporaryDirectory.resolve("traffic.json"))
        val recorder = DesktopTrafficSessionRecorder(store)
        val policyEngineId = "byedpi-singbox"
        val policyObservation = DesktopTrafficSessionObservation(
            sourceId = "proxy",
            engineId = policyTrafficHistoryEngineId(policyEngineId),
            phase = DesktopTrafficSessionPhase.ACTIVE,
            receivedBytes = 120L,
            sentBytes = 45L,
        )
        val standaloneObservation = DesktopTrafficSessionObservation(
            sourceId = "byedpi",
            engineId = "BYEDPI",
            phase = standaloneByeDpiTrafficHistoryPhase(
                activePolicyEngineId = policyEngineId,
                standalonePhase = DesktopTrafficSessionPhase.ACTIVE,
            ),
        )

        recorder.observe(listOf(policyObservation, standaloneObservation), now = 2_000L)
        recorder.observe(
            listOf(
                policyObservation.copy(phase = DesktopTrafficSessionPhase.STOPPED),
                standaloneObservation.copy(phase = DesktopTrafficSessionPhase.STOPPED),
            ),
            now = 5_000L,
        )

        val session = store.load().single()
        assertEquals("BYEDPI-SINGBOX", session.engineId)
        assertEquals(120L, session.rxBytes)
        assertEquals(45L, session.txBytes)
    }
}
