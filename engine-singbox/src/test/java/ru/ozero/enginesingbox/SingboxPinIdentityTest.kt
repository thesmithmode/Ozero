package ru.ozero.enginesingbox

import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingboxPinIdentityTest : SingboxEngineSelectionFixture() {
    @Test
    fun `legacy pins require an existing row with the pinned id`() {
        val profile = makeProfile(42L, 1L, "server.example", 443)
        val prefs = mutablePreferencesOf()
        assertFalse(prefs.matchesSingboxPin(profile))
        prefs[SINGBOX_PINNED_PROFILE_KEY] = profile.id
        assertFalse(prefs.matchesSingboxPin(null))
        assertFalse(prefs.matchesSingboxPin(profile.copy(id = 43L)))
        assertTrue(prefs.matchesSingboxPin(profile))
    }

    @Test
    fun `pin survives a display rename and host case change but rejects moved or unreadable endpoints`() {
        val original = makeProfile(42L, 1L, "server.example", 443)
        val prefs = mutablePreferencesOf(
            SINGBOX_PINNED_PROFILE_KEY to original.id,
            SINGBOX_PIN_IDENTITY_KEY to assertNotNull(original.singboxPinIdentity()),
        )
        val refreshed = makeProfile(42L, 1L, "SERVER.example", 443).copy(name = "Renamed")
        assertTrue(prefs.matchesSingboxPin(refreshed))
        assertFalse(prefs.matchesSingboxPin(refreshed.copy(groupId = 2L)))
        assertFalse(prefs.matchesSingboxPin(makeProfile(42L, 1L, "server.example", 8443)))
        val corrupted = original.copy(beanBlob = byteArrayOf())
        assertNull(corrupted.singboxPinIdentity())
        assertFalse(prefs.matchesSingboxPin(corrupted))
    }
}
