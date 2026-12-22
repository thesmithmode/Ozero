package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class DesktopHomeQueuedSelectionRollbackTest : MainDesktopActionFixture() {
    @Test
    fun `changing a queued selection preserves its original owner until the target is removed`() {
        with(desktop) {
            val slot = localWarpSlot("Selected")
            warpProfiles = listOf(slot)
            preferredWarpProfileId = slot.id
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            profile = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
            userPreferences = userPreferences.copy(
                manualEngineId = "OPERA",
                engineAutoPriority = listOf("SINGBOX", "WARP"),
            )
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "singbox")
            autoConnectPending = true
            homeSwitchQueued = true
            homeSwitchSelection = DesktopHomeSwitchSelection("OPERA", "SINGBOX")
            assertTrue(selectManualEngine("WARP") { error("Cleanup must finish first") })
            assertTrue(homeSwitchQueued)
            assertEquals(DesktopHomeSwitchSelection("WARP", "SINGBOX"), homeSwitchSelection)
            assertTrue(selectManualEngine(null) { error("Removed target must not start") })
            assertFalse(homeSwitchQueued)
            assertNull(homeSwitchSelection)
            assertNull(userPreferences.manualEngineId)
        }
    }

    @Test
    fun `auto mode retains the queued target when it has first priority`() {
        with(desktop) {
            val slot = localWarpSlot("Selected")
            warpProfiles = listOf(slot)
            preferredWarpProfileId = slot.id
            warpRuntimeSupport = windowsWarpSupport(serviceAvailable = true)
            userPreferences = userPreferences.copy(
                manualEngineId = "WARP",
                engineAutoPriority = listOf("WARP", "SINGBOX"),
            )
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.VERIFIED, engineId = "singbox")
            autoConnectPending = true
            homeSwitchQueued = true
            homeSwitchSelection = DesktopHomeSwitchSelection("WARP", "SINGBOX")
            assertTrue(selectManualEngine(null) { error("Cleanup must finish first") })
            assertTrue(homeSwitchQueued)
            assertEquals(DesktopHomeSwitchSelection(null, "SINGBOX"), homeSwitchSelection)
            assertNull(userPreferences.manualEngineId)
        }
    }

    @Test
    fun `pending auto connection takes precedence over stale engine snapshots`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "WARP")
            fptnSnapshot = fptnSnapshot.copy(state = State.VERIFIED)
            proxyConnectionSnapshot = proxyConnectionSnapshot.copy(state = State.STOPPING, operationPending = true)
            autoConnectPending = true
            val pending = homeOtherSession()
            assertEquals(State.STARTING, pending.state)
            assertTrue(pending.operationPending)
            autoConnectPending = false
            val remaining = homeOtherSession()
            assertEquals("FPTN", remaining.label)
            assertEquals(State.VERIFIED, remaining.state)
            assertTrue(remaining.operationPending)
        }
    }
}
