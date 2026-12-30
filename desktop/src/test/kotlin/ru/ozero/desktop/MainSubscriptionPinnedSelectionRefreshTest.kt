package ru.ozero.desktop

import java.util.Base64
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths

internal class MainSubscriptionPinnedSelectionRefreshTest : MainSubscriptionRefreshFixture() {
    @Test
    fun `refresh never substitutes a same named server and restores the original pin when it returns`() {
        with(desktop) {
            fun refresh() {
                SwingUtilities.invokeAndWait { refreshSubscription(source.id, null) }
                awaitUi { refreshingSubscriptionId == null }
            }
            refresh()
            val originalResponse = responseBody
            val pinned = subscriptionGroups.first().profiles.single()
            val sameName = other.profiles.first().copy(name = pinned.name)
            subscriptionGroups = listOf(subscriptionGroups.first(), other.copy(profiles = listOf(sameName)))
            subscriptionStore.save(subscriptionGroups)
            SwingUtilities.invokeAndWait { pinSingboxProfile(pinned, true) }
            val link = Base64.getDecoder().decode(originalResponse).decodeToString()
            responseBody = Base64.getEncoder().encode(link.replace("00000000-", "11111111-").toByteArray())
            refresh()
            assertEquals(pinned.name, subscriptionGroups.first().profiles.single().name)
            assertTrue(subscriptionGroups.first().profiles.single().id != pinned.id)
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            assertEquals("sb-${pinned.id}", preferencesStore.load().singboxSelectionId)
            assertTrue(resolveConfiguredSingbox().isFailure)
            responseBody = originalResponse
            refresh()
            assertEquals(pinned.id, subscriptionGroups.first().profiles.single().id)
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            assertEquals("sb-${pinned.id}", preferencesStore.load().singboxSelectionId)
            assertEquals(pinned.profileJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
        }
    }

    @Test
    fun `an unsaved preview cannot override the pin even while the server is available`() {
        with(desktop) {
            val pinned = source.profiles.first()
            val draft = SingboxDesktopProfile.parse(pinned.profileJson.replace("node0.example", "draft.example"))
            SwingUtilities.invokeAndWait {
                pinSingboxProfile(pinned, true)
                profile = draft
            }
            assertTrue(singboxConfiguredForStart)
            assertEquals(pinned.profileJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
            assertSame(draft, profile)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a missing pin blocks an unsaved preview until the pin returns or the draft is saved`(batch: Boolean) {
        with(desktop) {
            val pinned = source.profiles.first()
            val draft = SingboxDesktopProfile.parse(pinned.profileJson.replace("node0.example", "draft.example"))
            SwingUtilities.invokeAndWait {
                pinSingboxProfile(pinned, true)
                if (batch) {
                    refreshSubscriptionBatch(listOf(source), "batch")
                } else {
                    refreshSubscription(source.id, null)
                }
                profile = draft
            }
            awaitUi { refreshingSubscriptionId == null }
            assertEquals("Replacement", subscriptionGroups.first().profiles.single().name)
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            assertEquals("sb-" + pinned.id, preferencesStore.load().singboxSelectionId)
            assertSame(draft, profile)
            assertFalse(singboxConfiguredForStart)
            assertTrue(resolveConfiguredSingbox().isFailure)
            assertTrue(resolveConfiguredSingbox(requireChainConfig = true).isFailure)
            if (batch) {
                subscriptionGroups = listOf(source, other)
                assertTrue(singboxConfiguredForStart)
                assertEquals(pinned.profileJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
                assertSame(draft, profile)
            } else {
                SwingUtilities.invokeAndWait { saveSingboxProfileSelection() }
                assertNull(preferencesStore.load().singboxPinnedProfileId)
                assertEquals(draft.sourceJson, resolveConfiguredSingbox().getOrThrow().sourceJson)
            }
        }
    }

    @Test
    fun `missing pinned server remains selected and cannot be replaced after refresh`() {
        with(desktop) {
            val pinned = source.profiles.first()
            SwingUtilities.invokeAndWait { pinSingboxProfile(pinned, true) }
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            refreshSubscription(source.id, null)
            awaitUi { refreshingSubscriptionId == null }
            assertEquals(pinned.id, preferencesStore.load().singboxPinnedProfileId)
            assertEquals("sb-" + pinned.id, preferencesStore.load().singboxSelectionId)
            assertNull(profile)
            assertTrue(resolveConfiguredSingbox().isFailure)
        }
    }

    @Test
    fun `refreshing the same server preserves the selected profile without rewriting preferences`() {
        with(desktop) {
            refreshSubscription(source.id, null)
            awaitUi { refreshingSubscriptionId == null }
            val server = subscriptionGroups.first().profiles.single()
            selectSubscriptionProfile(server)
            val selected = checkNotNull(profile)
            val saved = preferencesStore.load()
            blockWrites(DesktopPaths.current.preferences()) {
                refreshSubscription(source.id, null)
                awaitUi { refreshingSubscriptionId == null }
                assertNull(profileSaveError)
            }
            assertSame(selected, profile)
            assertEquals(server.id, selectedSubscriptionProfileId)
            assertEquals(saved, preferencesStore.load())
            assertEquals(listOf(source.url, source.url), requests.toList())
            assertEquals(listOf("", ""), requestCacheControls.toList())
        }
    }
}
