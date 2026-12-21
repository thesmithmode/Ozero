package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.shared.routingui.RoutingGroupAction

internal class MainProfileIdentityPreflightTest : MainDesktopActionFixture() {
    @Test
    fun `selected subscription owns identical JSON across sources and manual profiles use a fingerprint`() {
        val north = cachedSource("North")
        val south = cachedSource("South", order = 1)
        val first = north.profiles.first()
        val second = south.profiles.first()
        assertEquals(first.profileJson, second.profileJson)
        with(desktop) {
            subscriptionGroups = listOf(north, south)
            profile = SingboxDesktopProfile.parse(second.profileJson)
            userPreferences = userPreferences.copy(lastEngineId = "singbox", selectedServerId = "sb-${second.id}")
            assertEquals("sb-${second.id}", savedProfileId)
            assertEquals(second.id, selectedSubscriptionProfileId)
            assertEquals("sb-${second.id}", profileId)

            userPreferences = userPreferences.copy(selectedServerId = "sb-stale")
            assertEquals("sb-${first.id}", profileId)
            userPreferences = userPreferences.copy(lastEngineId = "warp", selectedServerId = "sb-${second.id}")
            assertNull(savedProfileId)
            assertNull(selectedSubscriptionProfileId)
            assertEquals("sb-${first.id}", profileId)

            subscriptionGroups = emptyList()
            val manualId = checkNotNull(profile).desktopSelectionId()
            assertTrue(manualId.startsWith("sb-"))
            assertEquals(manualId, profileId)
            profile = null
            assertNull(profileId)
        }
    }

    @Test
    fun `saved WARP identity is scoped to its engine and a stale preference selects the first slot`() {
        val first = localWarpSlot("First")
        val second = localWarpSlot("Second")
        with(desktop) {
            warpProfiles = listOf(first, second)
            preferredWarpProfileId = second.id
            userPreferences = userPreferences.copy(
                lastEngineId = "warp",
                selectedServerId = "warp-profile-${second.id}",
            )
            assertEquals(second.id, savedWarpProfileId)
            assertEquals(second.id, selectedWarpProfileId)
            userPreferences = userPreferences.copy(lastEngineId = "singbox")
            assertNull(savedWarpProfileId)
            userPreferences = userPreferences.copy(lastEngineId = "warp", selectedServerId = "DE7")
            assertNull(savedWarpProfileId)
            preferredWarpProfileId = "stale"
            assertEquals(first.id, selectedWarpProfileId)
            warpProfiles = emptyList()
            assertNull(selectedWarpProfileId)
        }
    }

    @Test
    fun `handover preflight rejects missing secondary targets and accepts configured targets without starting`() {
        with(desktop) {
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("opera")))
            val missing = checkNotNull(karingPolicySetupFailure("singbox"))
            assertTrue(missing.contains("unavailable live targets: opera"))
            userPreferences = userPreferences.copy(operaServerAddress = "node.example,192.0.2.1:443")
            assertNull(karingPolicySetupFailure("singbox"))
            assertNull(policyRuntime.currentPolicySession)
            assertTrue(routingEditor.setFinal(RoutingGroupAction.engine("warp")))
            assertTrue(checkNotNull(karingPolicySetupFailure("singbox")).contains("unavailable live targets: warp"))
            assertNull(karingPolicySetupFailure("warp"))
            assertNull(policyRuntime.currentPolicySession)
        }
    }
}
