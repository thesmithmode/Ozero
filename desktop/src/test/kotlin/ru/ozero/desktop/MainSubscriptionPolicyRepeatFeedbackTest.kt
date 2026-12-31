package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOn
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths

@OptIn(ExperimentalTestApi::class)
internal class MainSubscriptionPolicyRepeatFeedbackTest : MainAppContentFixture() {
    @Test
    fun `repeated failed country saves preserve draft without a message`() {
        val initial = cachedSource("Office").copy(autoUpdate = false)
        val group = initial.copy(profiles = listOf(initial.profiles.first().copy(name = "🇩🇪 Berlin")))
        content(SettingsDestination.Singbox, configure = {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
        }) { state ->
            blockWrites(DesktopPaths.current.preferences()) {
                click(groupAction(group, "Исключить страны"))
                click(onNodeWithTag("singbox-country-DE"))
                click("Сохранить")
                assertNull(state.profileSaveError)
                onNodeWithTag("singbox-country-DE").assertIsOn()
                click("Сохранить")
                assertNull(state.profileSaveError)
                assertEquals(emptyMap<String, Set<String>>(), state.userPreferences.singboxExcludedCountriesByGroup)
            }
        }
    }

    @Test
    fun `repeated failed unpin preserves selection without a message`() {
        val group = cachedSource("Office").copy(autoUpdate = false)
        val profile = group.profiles.first()
        content(SettingsDestination.Singbox, configure = {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
            pinSingboxProfile(profile, true)
        }) { state ->
            expandGroup(group)
            val key = "profile:${group.id}:${profile.id}"
            blockWrites(DesktopPaths.current.preferences()) {
                scrollLazy(key)
                click(onNodeWithTag("singbox-profile-menu-${profile.id}"))
                click(onNodeWithText("Открепить"))
                assertNull(state.profileSaveError)
                assertEquals(profile.id, state.userPreferences.singboxPinnedProfileId)
                scrollLazy(key)
                click(onNodeWithTag("singbox-profile-menu-${profile.id}"))
                click(onNodeWithText("Открепить"))
                assertNull(state.profileSaveError)
                assertEquals(profile.id, state.userPreferences.singboxPinnedProfileId)
            }
        }
    }
}
