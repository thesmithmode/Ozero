package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.singboxfmt.V2RayFmt

@OptIn(ExperimentalTestApi::class)
internal class MainXhttpStartupRecoveryTest : MainOrchestrationFixture() {
    @Test
    fun `startup restores selected xhttp without reporting an unsupported profile`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp("group", "Node", bean)
        val selection = "sb-${profile.id}"
        DesktopSubscriptionStore().save(
            listOf(DesktopSubscriptionGroup("group", "Group", "https://example.test/sub", profiles = listOf(profile))),
        )
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                manualEngineId = "SINGBOX", lastEngineId = "singbox", selectedServerId = selection,
                singboxSelectionId = selection, singboxAutoSelect = false,
            ),
        )
        app(SettingsDestination.Singbox) {
            assertEquals(profile.id, renderedState.selectedSubscriptionProfileId)
            assertNull(renderedState.profile)
            assertNull(renderedState.subscriptionError)
            assertTrue(renderedState.singboxConfiguredForStart)
        }
    }
}
