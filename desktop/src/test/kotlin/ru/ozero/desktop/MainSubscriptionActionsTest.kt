package ru.ozero.desktop

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainSubscriptionActionsTest : MainDesktopActionFixture() {
    private val first = cachedSource("Primary")
    private val second = cachedSource("Secondary", 1)
    private val groups = listOf(first, second)

    @Test
    fun `unknown and busy sources cannot start a second request or change storage`() {
        with(desktop) {
            subscriptionGroups = groups
            saveSingboxProfileSelection()
            refreshSubscription("missing", null)
            editSubscription("missing", "new", second.url)
            removeSubscription("missing")
            allowInsecureTlsRetry("missing")
            assertNull(refreshingSubscriptionId)
            refreshingSubscriptionId = first.id
            refreshSubscription(second.id, null)
            refreshAllSubscriptions()
            addSubscription("Duplicate", first.url)
            editSubscription(second.id, "Changed", first.url)
            removeSubscription(second.id)
            assertEquals(first.id, refreshingSubscriptionId)
            assertEquals(groups, subscriptionGroups)
            assertNull(subscriptionError)
            assertFalse(Files.exists(DesktopPaths.current.subscriptions()))
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
        }
    }

    @Test
    fun `moves respect boundaries and leave order unchanged after a failed write`() {
        with(desktop) {
            subscriptionGroups = groups
            moveSubscription("missing", 1)
            moveSubscription(first.id, -1)
            moveSubscription(second.id, 1)
            assertFalse(Files.exists(DesktopPaths.current.subscriptions()))
            moveSubscription(first.id, 1)
            val reordered = listOf(second.copy(userOrder = 0), first.copy(userOrder = 1))
            assertEquals(reordered, subscriptionGroups)
            assertEquals(reordered, subscriptionStore.load())
            blockWrites(DesktopPaths.current.subscriptions()) {
                moveSubscription(first.id, -1)
                assertEquals("Не удалось изменить порядок подписок.", subscriptionError)
                assertEquals(reordered, subscriptionGroups)
            }
            assertEquals(reordered, subscriptionStore.load())
        }
    }

    @Test
    fun `TLS and automatic refresh preferences only affect the specified source`() {
        with(desktop) {
            subscriptionGroups = groups
            refreshingSubscriptionId = first.id
            allowInsecureTlsRetry(second.id)
            assertEquals(listOf(first, second.copy(allowInsecureTls = true)), subscriptionStore.load())
            assertEquals(first.id, refreshingSubscriptionId)
            refreshingSubscriptionId = null
            disableInsecureTls(second.id)
            assertEquals(groups, subscriptionStore.load())
            toggleSubscriptionAutoUpdate(first.id, true)
            assertEquals(listOf(first.copy(autoUpdate = true), second), subscriptionStore.load())
        }
    }

    @Test
    fun `changing a profile requires a completely idle connection and a parseable profile`() {
        with(desktop) {
            val idle = connectionSnapshot
            val selected = first.profiles.first()
            val transitions = listOf(
                idle.copy(state = State.VERIFIED),
                idle.copy(operationPending = true),
                idle.copy(disconnecting = true),
            )
            for (busy in transitions) {
                subscriptionError = null
                connectionSnapshot = busy
                selectSubscriptionProfile(selected)
                assertEquals("Отключите sing-box перед сменой сервера подписки.", subscriptionError)
                assertNull(profile)
            }
            connectionSnapshot = idle
            selectSubscriptionProfile(selected.copy(profileJson = "{}"))
            assertEquals("Этот сервер подписки не поддерживается desktop.", subscriptionError)
            assertNull(profile)
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
        }
    }

    @Test
    fun `removing another source only drops the wrappers owned by it`() {
        with(desktop) {
            subscriptionGroups = groups
            val primary = first.profiles.first()
            val retained = first.profiles.last().id
            val wrappers = listOf(retained, second.profiles.first().id)
            userPreferences = userPreferences.copy(singboxChainProfileIds = wrappers)
            selectSubscriptionProfile(primary)
            val current = checkNotNull(profile)
            removeSubscription(second.id)
            assertSame(current, profile)
            assertEquals(primary.id, selectedSubscriptionProfileId)
            assertEquals(listOf(retained), preferencesStore.load().singboxChainProfileIds)
            assertEquals(listOf(first), subscriptionStore.load())
        }
    }

    @Test
    fun `removing a source without a selection does not write new preferences`() {
        with(desktop) {
            subscriptionGroups = groups
            removeSubscription(second.id)
            assertEquals(listOf(first), subscriptionStore.load())
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
        }
    }

    @Test
    fun `saved preview is rejected when another profile is already active or the saved file disappears`() {
        val candidate = SingboxDesktopProfile.parse(first.profiles.first().profileJson)
        with(desktop) {
            singboxProfileStore.save(candidate)
            val initialPreferences = userPreferences
            profile = candidate
            saveSavedSingboxPreview(candidate)
            assertEquals("Выбор профиля изменился. Выберите профиль заново.", profileSaveError)
            assertSame(candidate, profile)
            assertEquals(initialPreferences, userPreferences)

            profile = null
            singboxProfileStore.save(null)
            saveSavedSingboxPreview(candidate)
            assertEquals("Сохранённый локальный профиль изменился или недоступен.", profileSaveError)
            assertNull(profile)
            assertEquals(initialPreferences, userPreferences)
            assertFalse(Files.exists(DesktopPaths.current.preferences()))
        }
    }
}
