package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class DesktopProfileSelectionBoundaryTest : MainDesktopActionFixture() {
    @Test
    fun `local fingerprints and subscription ids have distinct selection behavior`() {
        val group = cachedSource("Source")
        val local = SingboxDesktopProfile.parse(group.profiles.first().profileJson)
        with(desktop) {
            userPreferences = DesktopUserPreferences(lastEngineId = "singbox")
            assertFalse(hasSelectedSingboxSubscription)
            assertTrue(canPreviewSavedSingbox(local))

            userPreferences = userPreferences.copy(singboxSelectionId = local.desktopSelectionId())
            assertFalse(hasSelectedSingboxSubscription)
            assertTrue(canPreviewSavedSingbox(local))

            userPreferences = userPreferences.copy(singboxSelectionId = "sb-${group.profiles.first().id}")
            assertTrue(hasSelectedSingboxSubscription)
            assertFalse(canPreviewSavedSingbox(local))

            userPreferences = userPreferences.copy(lastEngineId = "warp", selectedServerId = "warp-profile-other")
            assertTrue(hasSelectedSingboxSubscription)
            assertFalse(canPreviewSavedSingbox(local))
        }
    }

    @Test
    fun `sort preference persists independently of selection and survives failed writes`() {
        with(desktop) {
            val original = DesktopUserPreferences(
                lastEngineId = "singbox", selectedServerId = "sb-cached", languageTag = "ru",
            )
            preferencesStore.save(original)
            userPreferences = original
            setSubscriptionProfileSortByName(true)
            val sorted = original.copy(singboxSortByName = true)
            assertEquals(sorted, preferencesStore.load())
            blockWrites(DesktopPaths.current.preferences()) {
                setSubscriptionProfileSortByName(false)
                assertEquals(sorted, userPreferences)
                assertEquals("Не удалось сохранить порядок серверов sing-box.", profileSaveError)
            }
            setSubscriptionProfileSortByName(false)
            assertEquals(original, preferencesStore.load())
            assertNull(profileSaveError)
        }
    }

    @Test
    fun `clearing server selection preserves it when preferences cannot be written`() {
        with(desktop) {
            val original = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = "sb-cached")
            preferencesStore.save(original)
            userPreferences = original
            selectedDesktopServerId = "server-1"
            blockWrites(DesktopPaths.current.preferences()) {
                clearDesktopServerSelection()
                assertEquals(original, userPreferences)
                assertEquals("server-1", selectedDesktopServerId)
                assertEquals("Не удалось очистить выбор сервера в настройках ПК.", desktopServerSelectionError)
            }
            clearDesktopServerSelection()
            val cleared = original.copy(lastEngineId = GFVPN_ENGINE_ID, selectedServerId = null)
            assertEquals(cleared, preferencesStore.load())
            assertEquals(cleared, userPreferences)
            assertNull(selectedDesktopServerId)
            assertNull(desktopServerSelectionError)
        }
    }
}
