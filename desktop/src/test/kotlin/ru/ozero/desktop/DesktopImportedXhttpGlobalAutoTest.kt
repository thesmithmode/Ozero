package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.singboxfmt.V2RayFmt

internal class DesktopImportedXhttpGlobalAutoTest : MainDesktopActionFixture() {
    @Test
    fun `global auto keeps manually selected xhttp in priority order`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp("group", "Node", bean)
        with(desktop) {
            subscriptionGroups = listOf(DesktopSubscriptionGroup("group", "Group", "", profiles = listOf(profile)))
            userPreferences = userPreferences.copy(
                manualEngineId = null, singboxSelectionId = "sb-${profile.id}", singboxAutoSelect = false,
                engineAutoPriority = listOf("FPTN", "SINGBOX", "WARP"),
            )
            assertTrue(desktopSelectionAvailable("SINGBOX"))
            assertNotNull(selectedImportedXhttp())
            assertNull(
                preflightDesktopAttempt(
                    "SINGBOX", false, null, DesktopSelection(autoPriority = userPreferences.engineAutoPriority),
                ),
            )
            assertEquals(
                "SINGBOX",
                DesktopAutoPass(userPreferences.engineAutoPriority).next("FPTN") {
                    it == "SINGBOX" || it == "WARP"
                },
            )
            assertEquals("WARP", DesktopAutoPass(userPreferences.engineAutoPriority).next("SINGBOX") { true })
            assertEquals(null, userPreferences.manualEngineId)

            userPreferences = userPreferences.copy(desktopProxyChainEnabled = true)
            assertThrows(IllegalArgumentException::class.java) { selectedImportedXhttp() }
            userPreferences = userPreferences.copy(desktopProxyChainEnabled = false, singboxAutoSelect = true)
            assertNull(selectedImportedXhttpRecord)
            assertFalse(desktopSelectionCurrent(-1, null, null, listOf("FPTN", "SINGBOX", "WARP")))
        }
    }
}
