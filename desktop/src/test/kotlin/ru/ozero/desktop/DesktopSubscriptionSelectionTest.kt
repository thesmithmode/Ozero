package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopUserPreferences

class DesktopSubscriptionSelectionTest {
    @Test
    fun `refresh resolves only the selected sing-box profile and strips one prefix`() {
        val preferences = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = "sb-sb-1")
        assertEquals("sb-1", preferences.selectedSingboxSubscriptionId())
        assertNull(preferences.copy(singboxSelectionId = null).selectedSingboxSubscriptionId())
        assertNull(preferences.copy(singboxSelectionId = "warp-profile-1").selectedSingboxSubscriptionId())
        assertEquals(
            "sb-1",
            preferences.copy(lastEngineId = "warp", selectedServerId = "warp-profile-1")
                .selectedSingboxSubscriptionId(),
        )
    }
}
