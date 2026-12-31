package ru.ozero.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopSingboxPresets
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore

internal class MainSubscriptionCatalogUpgradeTest : MainDesktopActionFixture() {
    @Test
    fun `bundled startup retains refreshed group profiles and selection`() = runBlocking {
        withContext(Dispatchers.Main) {
            with(desktop) {
                onboarding = false
                assertTrue(seedBundledSingboxSubscriptions())
                val group = subscriptionGroups[1]
                val config = """
                    {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
                     "outbounds":[{"type":"socks","server":"node.example","server_port":443}]}
                """.trimIndent()
                val profile =
                    DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(group.id, config), "Node", config)
                val updated = group.copy(
                    lastUpdated = 123, lastAttemptAt = 124, serverCount = 1, profiles = listOf(profile),
                )
                val original = subscriptionGroups.first()
                val retained = original.copy(
                    url = "https://retired.example", lastUpdated = 125, serverCount = 1,
                    profiles = listOf(profile.copy(id = DesktopSubscriptionStore.profileId(original.id, config))),
                )
                assertFalse(DesktopSingboxPresets.groups.any { it.url == retained.url })
                val localId = DesktopSubscriptionStore.newGroupId()
                val local = DesktopSubscriptionGroup(
                    id = localId, name = "Local", url = "", autoUpdate = false,
                    userOrder = subscriptionGroups.size,
                    profiles = listOf(profile.copy(id = DesktopSubscriptionStore.profileId(localId, config))),
                )
                subscriptionGroups = listOf(retained, updated) + subscriptionGroups.drop(2) + local
                subscriptionStore.save(subscriptionGroups)
                userPreferences = userPreferences.copy(
                    singboxSelectionId = SINGBOX_PROFILE_ID_PREFIX + profile.id,
                    singboxPinnedProfileId = profile.id,
                )
                preferencesStore.save(userPreferences)
                val selection = SINGBOX_PROFILE_ID_PREFIX + profile.id
                val expectedGroups = DesktopSubscriptionStore().load()
                assertEquals(listOf(retained, updated), expectedGroups.take(2))
                assertEquals(local, expectedGroups.last())
                assertEquals(profile.id, userPreferences.singboxPinnedProfileId)
                assertEquals(selection, userPreferences.singboxSelectionId)
                assertEquals(profile.id, preferencesStore.load().singboxPinnedProfileId)
                assertEquals(selection, preferencesStore.load().singboxSelectionId)
                subscriptionGroups = DesktopSubscriptionStore().load()

                assertTrue(seedBundledSingboxSubscriptions())

                assertEquals(expectedGroups, subscriptionGroups)
                assertEquals(expectedGroups, subscriptionStore.load())
                assertEquals(profile.id, userPreferences.singboxPinnedProfileId)
                assertEquals(selection, userPreferences.singboxSelectionId)
                assertEquals(profile.id, preferencesStore.load().singboxPinnedProfileId)
                assertEquals(selection, preferencesStore.load().singboxSelectionId)
            }
        }
    }
}
