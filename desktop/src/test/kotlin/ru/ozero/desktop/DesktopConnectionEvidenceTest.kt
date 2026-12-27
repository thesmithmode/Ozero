package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.KaringRestoreResult
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

internal class DesktopConnectionEvidenceTest {
    private val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))

    @Test
    fun `URnetwork provider readiness alone does not confirm HTTPS`() {
        val events = mutableListOf<String>()
        val evidence = DesktopConnectionEvidence("URNETWORK", 5, "run1") { events.add(it) }
        evidence.policyEngine("urnetwork")
        evidence.internetResult(true, "urnetwork", true, null)
        assertTrue(events.single().contains("subject=https status=probe_skipped"))
        evidence.internetResult(true, "urnetwork", true, verified)
        assertTrue(events.last().contains("subject=https status=confirmed"))
    }

    @Test
    fun `all eight selected engines require their own policy owner`() {
        val engines = mapOf(
            "BYEDPI" to "byedpi", "WARP" to "warp", "FPTN" to "fptn", "URNETWORK" to "urnetwork",
            "SINGBOX" to "singbox", "OPERA" to "opera", "MASQUE" to "masque", "GFVPN" to "gfvpn",
        )
        engines.forEach { (engine, policy) ->
            val events = mutableListOf<String>()
            val evidence = DesktopConnectionEvidence(engine, 42, "run1") { events.add(it) }
            evidence.policyEngine(policy)
            evidence.karingReleased(true)
            evidence.internetResult(true, policy, true, verified)
            evidence.karingRestore(KaringRestoreResult.SKIPPED)
            assertEquals(3, events.size)
            assertTrue(events.all { "run=run1 attempt=42" in it })
            assertTrue(events.all { "engineId=$engine policyEngine=$policy path=single" in it })
            assertTrue(events.any { "subject=karing status=confirmed" in it })
            assertTrue(events.any { "subject=https status=confirmed" in it })
            assertTrue(events.any { "subject=restore status=finish_skipped" in it })
            assertFalse(events.any { "192.0.2.1" in it })
        }
    }

    @Test
    fun `Windows restoration or a verified result cannot create Linux handover proof for any engine`() {
        val engines = listOf("BYEDPI", "WARP", "FPTN", "URNETWORK", "SINGBOX", "OPERA", "MASQUE", "GFVPN")
        for (engine in engines) {
            val events = mutableListOf<String>()
            val evidence = DesktopConnectionEvidence(engine, 11, "run1") { events.add(it) }
            val policy = engine.lowercase()
            evidence.policyEngine(policy)
            evidence.karingReleased(false)
            evidence.internetResult(false, policy, true, verified)
            evidence.karingRestore(KaringRestoreResult.RESTORED)
            evidence.finish()
            assertTrue(events.any { "subject=https status=not_linux" in it })
            assertTrue(events.any { "subject=karing status=unconfirmed" in it })
            assertTrue(events.none { "subject=https status=confirmed" in it })
            assertTrue(events.none { "subject=karing status=confirmed" in it })
        }
    }

    @Test
    fun `chain remains distinguishable from independent engine runs`() {
        for ((engine, status) in listOf("BYEDPI" to "engine_mismatch", "SINGBOX" to "confirmed")) {
            val events = mutableListOf<String>()
            val evidence = DesktopConnectionEvidence(engine, 1, "run1") { events.add(it) }
            evidence.policyEngine("byedpi-singbox")
            evidence.internetResult(true, "byedpi-singbox", true, verified)
            val expected = "policyEngine=byedpi-singbox path=chain subject=https status=$status"
            assertTrue(events.single().contains(expected))
        }
    }

    @Test
    fun `skipped failed mismatched local and stale checks never become proof`() {
        val events = mutableListOf<String>()
        val evidence = DesktopConnectionEvidence("WARP", 3, "run1") { events.add(it) }
        evidence.policyEngine("warp")
        evidence.internetResult(false, "warp", true, verified)
        evidence.internetResult(true, null, true, verified)
        evidence.internetResult(true, "singbox", true, verified)
        evidence.internetResult(true, "warp", false, verified)
        evidence.internetResult(true, "warp", true, null)
        evidence.internetResult(true, "warp", true, LinuxPolicyProbeResult.Failed("private"))
        for (kind in LinuxPolicyProbeResult.UnavailableKind.entries) {
            evidence.internetResult(true, "warp", true, LinuxPolicyProbeResult.Unavailable("private", kind))
        }
        evidence.karingReleased(false)
        evidence.karingRestoreFailed()
        evidence.karingRestore(KaringRestoreResult.SKIPPED)
        evidence.finish()
        assertTrue(events.any { "status=not_linux" in it })
        assertTrue(events.any { "status=no_policy_tunnel" in it })
        assertTrue(events.any { "status=engine_mismatch" in it })
        assertTrue(events.any { "status=owner_unverified" in it })
        assertTrue(events.any { "status=probe_skipped" in it })
        assertTrue(events.any { "status=probe_failed" in it })
        assertTrue(events.any { "status=dns_unverified" in it })
        assertTrue(events.any { "status=endpoints_unreachable" in it })
        assertTrue(events.any { "status=probe_unavailable" in it })
        assertTrue(events.any { "subject=karing status=unconfirmed" in it })
        assertTrue(events.any { "subject=restore status=failed" in it })
        assertFalse(events.any { "status=confirmed" in it || "private" in it })
        assertTrue(events.all { DesktopLogStore.sanitizeForDisplay(it) == it })
    }

    @Test
    fun `late restoration remains attributable after a cancelled observer finishes`() {
        val events = mutableListOf<String>()
        val evidence = DesktopConnectionEvidence("WARP", 7, "run1") { events.add(it) }
        evidence.policyEngine("warp")
        evidence.finish()
        evidence.karingReleased(true)
        evidence.karingRestore(KaringRestoreResult.RESTORED)
        assertTrue(events[0].contains("step=1"))
        assertTrue(events[3].contains("step=4") && events[3].contains("subject=karing status=confirmed"))
        assertTrue(events[4].contains("step=5") && events[4].contains("subject=restore status=confirmed"))
    }

    @Test
    fun `unknown engines never count even with a verified result`() {
        val events = mutableListOf<String>()
        val evidence = DesktopConnectionEvidence("private-engine", 4, "run1") { events.add(it) }
        evidence.policyEngine("warp")
        evidence.internetResult(true, "warp", true, verified)
        evidence.karingReleased(true)
        evidence.karingRestore(KaringRestoreResult.RESTORED)
        assertTrue(events.single().contains("engineId=OTHER"))
        assertTrue(events.single().contains("status=engine_mismatch"))
        assertFalse(events.single().contains("private"))
    }
}
