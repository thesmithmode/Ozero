package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.enginescore.EngineAttemptHistory

class DesktopAutoHistoryTest {
    @Test
    fun `failed engine is skipped on same network without reordering and restored after expiry`() {
        var now = 0L
        val history = DesktopAutoHistory(EngineAttemptHistory { now })
        val first = history.selection(listOf("link-a"), listOf("WARP", "SINGBOX"))
        first.record("WARP", DesktopEngineStartOutcome.Failed(true, "offline", "EGRESS_UNREACHABLE"))
        assertEquals(listOf("SINGBOX"), history.selection(listOf("link-a"), listOf("WARP", "SINGBOX")).candidates)
        assertEquals(
            listOf("WARP", "SINGBOX"), history.selection(listOf("link-b"), listOf("WARP", "SINGBOX")).candidates,
        )
        now += 600_000_000_000L
        assertEquals(
            listOf("WARP", "SINGBOX"), history.selection(listOf("link-a"), listOf("WARP", "SINGBOX")).candidates,
        )
    }

    @Test
    fun `only confirmed egress failure is cached and manual success clears it`() {
        val history = DesktopAutoHistory()
        val first = history.selection(listOf("link-a"), listOf("WARP"))
        first.record("WARP", DesktopEngineStartOutcome.Failed(true, "denied", "RESOLVER_ACCESS_DENIED"))
        first.record("WARP", DesktopEngineStartOutcome.Failed(false, "offline", "EGRESS_UNREACHABLE"))
        first.record("WARP", DesktopEngineStartOutcome.Failed(true, "unknown"))
        assertEquals(listOf("WARP"), history.selection(listOf("link-a"), listOf("WARP")).candidates)
        first.record("WARP", DesktopEngineStartOutcome.Failed(true, "offline", "EGRESS_UNREACHABLE"))
        assertEquals(emptyList<String>(), history.selection(listOf("link-a"), listOf("WARP")).candidates)
        first.record("WARP", DesktopEngineStartOutcome.Started)
        assertEquals(emptyList<String>(), history.selection(listOf("link-a"), listOf("WARP")).candidates)
        first.record("WARP", DesktopEngineStartOutcome.Started, verified = true)
        assertEquals(listOf("WARP"), history.selection(listOf("link-a"), listOf("WARP")).candidates)
    }

    @Test
    fun `mode and priority changes do not clear configuration history`() {
        val original = DesktopUserPreferences()
        assertFalse(desktopAutoConfigurationChanged(original, original.copy(manualEngineId = "WARP")))
        assertFalse(desktopAutoConfigurationChanged(original, original.copy(engineAutoPriority = listOf("WARP"))))
        assertFalse(
            desktopAutoConfigurationChanged(original, original.copy(lastTabId = "settings", languageTag = "en")),
        )
        assertTrue(desktopAutoConfigurationChanged(original, original.copy(ipv6Enabled = !original.ipv6Enabled)))
    }

    @Test
    fun `configuration change clears failures and rejects stale outcomes`() {
        val history = DesktopAutoHistory()
        val old = history.selection(listOf("link-a"), listOf("WARP"))
        old.record("WARP", DesktopEngineStartOutcome.Failed(true, "offline", "EGRESS_UNREACHABLE"))
        history.configurationChanged()
        assertFalse(old.isCurrent())
        old.record("WARP", DesktopEngineStartOutcome.Failed(true, "offline", "EGRESS_UNREACHABLE"))
        assertEquals(listOf("WARP"), history.selection(listOf("link-a"), listOf("WARP")).candidates)
    }

    @Test
    fun `configuration revision invalidates a delayed handover without reading the network`() {
        val history = DesktopAutoHistory()
        val revision = history.revision()
        assertTrue(history.isCurrent(revision))
        history.configurationChanged()
        assertFalse(history.isCurrent(revision))
    }

    @Test
    fun `unknown and changed network do not retain or apply outcomes`() {
        val history = DesktopAutoHistory()
        val unknown = history.selection(null, listOf("WARP"))
        unknown.record("WARP", DesktopEngineStartOutcome.Failed(true, "offline", "EGRESS_UNREACHABLE"))
        assertEquals(listOf("WARP"), history.selection(null, listOf("WARP")).candidates)
        val first = history.selection(listOf("link-a"), listOf("WARP"))
        assertTrue(first.sameNetwork(listOf("link-a")))
        assertFalse(first.sameNetwork(listOf("link-b")))
        assertFalse(first.sameNetwork(null))
    }
}
