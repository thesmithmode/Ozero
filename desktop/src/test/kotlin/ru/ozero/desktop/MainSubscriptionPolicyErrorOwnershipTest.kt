package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopStrings

internal class MainSubscriptionPolicyErrorOwnershipTest : MainDesktopActionFixture() {
    @Test
    fun `successful country save and unpin preserve a selection error with the same text`() {
        val group = cachedSource("Office")
        val selected = group.profiles.first()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            pinSingboxProfile(selected, true)
            profileSaveErrorMessage.setResource("desktop_action_profile_selection_save")
            val error = DesktopStrings.get("desktop_action_profile_selection_save", "ru")

            setSingboxExcludedCountries(group.id, setOf("DE"))
            assertEquals(error, profileSaveError)
            unpinSingboxProfile(selected.id)
            assertEquals(error, profileSaveError)
        }
    }

    @Test
    fun `failed policy writes preserve a foreign selection error and persisted preferences`() {
        val group = cachedSource("Office")
        val selected = group.profiles.first()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            pinSingboxProfile(selected, true)
            val before = userPreferences
            profileSaveErrorMessage.setResource("desktop_action_profile_selection_save")
            val error = DesktopStrings.get("desktop_action_profile_selection_save", "ru")
            blockWrites(DesktopPaths.current.preferences()) {
                assertEquals(false, setSingboxExcludedCountries(group.id, setOf("DE")))
                assertEquals(error, profileSaveError)
                unpinSingboxProfile(selected.id)
                assertEquals(error, profileSaveError)
                assertEquals(before, userPreferences)
            }
            assertEquals(before, preferencesStore.load())
            assertEquals(true, setSingboxExcludedCountries(group.id, setOf("DE")))
            unpinSingboxProfile(selected.id)
            assertEquals(error, profileSaveError)
            assertEquals(userPreferences, preferencesStore.load())
        }
    }
}
