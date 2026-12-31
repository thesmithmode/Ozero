package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX
import ru.ozero.desktop.settings.DesktopPaths

@OptIn(ExperimentalTestApi::class)
internal class MainSubscriptionPolicyFeedbackTest : MainAppContentFixture() {
    @Test
    fun `country filter failed save preserves draft without a new message and can retry`() {
        val initial = cachedSource("Office").copy(autoUpdate = false)
        val group = initial.copy(profiles = listOf(initial.profiles.first().copy(name = "🇩🇪 Berlin")))
        content(SettingsDestination.Singbox, configure = {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
            setSingboxExcludedCountries(group.id, setOf("DE"))
        }) { state ->
            val before = state.userPreferences
            blockWrites(DesktopPaths.current.preferences()) {
                click(groupAction(group, "Исключить страны"))
                onNodeWithTag("singbox-country-DE").assertIsOn()
                click(onNodeWithTag("singbox-country-DE"))
                click("Сохранить")
                assertNull(state.profileSaveError)
                assertEquals(
                    0,
                    onAllNodesWithText("Не удалось сохранить настройку. Попробуйте ещё раз.")
                        .fetchSemanticsNodes().size,
                )
                assertEquals(before, state.userPreferences)
            }
            assertEquals(before, state.preferencesStore.load())
            onNodeWithTag("singbox-country-DE").assertIsOff()
            click("Сохранить")
            awaitState { state.userPreferences.singboxExcludedCountriesByGroup.isEmpty() }
            assertEquals(state.userPreferences, state.preferencesStore.load())
            assertNull(state.profileSaveError)
        }
    }

    @Test
    fun `failed unpin preserves selection without a new message and can retry`() {
        val group = cachedSource("Office").copy(autoUpdate = false)
        val profile = group.profiles.first()
        content(SettingsDestination.Singbox, configure = {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
            pinSingboxProfile(profile, true)
        }) { state ->
            val before = state.userPreferences
            expandGroup(group)
            val key = "profile:${group.id}:${profile.id}"
            scrollLazy(key)
            blockWrites(DesktopPaths.current.preferences()) {
                click(onNodeWithTag("singbox-profile-menu-${profile.id}"))
                click(onNodeWithText("Открепить"))
                assertNull(state.profileSaveError)
                assertEquals(
                    0,
                    onAllNodesWithText("Не удалось сохранить настройку. Попробуйте ещё раз.")
                        .fetchSemanticsNodes().size,
                )
                assertEquals(before, state.userPreferences)
            }
            assertEquals(before, state.preferencesStore.load())
            scrollLazy(key)
            click(onNodeWithTag("singbox-profile-menu-${profile.id}"))
            click(onNodeWithText("Открепить"))
            awaitState { state.userPreferences.singboxPinnedProfileId == null }
            assertNull(state.profileSaveError)
            assertEquals(before.copy(singboxPinnedProfileId = null), state.preferencesStore.load())
            onNodeWithTag(DESKTOP_SUBSCRIPTION_PROFILE_TEST_TAG_PREFIX + "${group.id}:${profile.id}").assertIsSelected()
        }
    }
}
