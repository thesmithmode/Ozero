package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.updateDesktopSubscriptionSource

internal class DesktopSubscriptionRecoveryMatrixTest : MainDesktopActionFixture() {
    @Test
    fun `renaming a source keeps trust and selection while failed saves leave both intact`() {
        val group = cachedSource("Original").copy(allowInsecureTls = true)
        with(desktop) {
            subscriptionGroups = listOf(group)
            subscriptionStore.save(subscriptionGroups)
            selectSubscriptionProfile(group.profiles.first())
            val selected = userPreferences
            blockWrites(DesktopPaths.current.subscriptions()) {
                assertFalse(editSubscription(group.id, "Renamed", group.url))
                assertEquals(listOf(group), subscriptionGroups)
                assertEquals(selected, userPreferences)
            }
            assertTrue(editSubscription(group.id, "  Renamed  ", " ${group.url} "))
            val renamed = group.copy(name = "Renamed")
            assertEquals(listOf(renamed), subscriptionStore.load())
            assertEquals(selected, userPreferences)
            assertNull(refreshingSubscriptionId)
            assertNull(subscriptionError)
        }
    }

    @Test
    fun `changing a source never transfers its TLS exception or cached endpoints`() {
        val group = cachedSource("Original").copy(
            allowInsecureTls = true,
            lastAttemptAt = 42,
            lastRefreshErrorCode = "tls",
            bytesUsed = 12,
            bytesRemaining = 34,
            expiryDate = 56,
        )
        val changed = checkNotNull(updateDesktopSubscriptionSource(listOf(group), group.id, "New", "https://new.test"))
        assertFalse(changed.allowInsecureTls)
        assertTrue(changed.profiles.isEmpty())
        assertEquals(0, changed.serverCount)
        assertEquals(0L, changed.lastUpdated)
        assertEquals(0L, changed.lastAttemptAt)
        assertNull(changed.lastRefreshErrorCode)
        assertEquals(0L, changed.bytesUsed)
        assertEquals(0L, changed.bytesRemaining)
        assertEquals(0L, changed.expiryDate)
        assertEquals(group.autoUpdate, changed.autoUpdate)
    }

    @Test
    fun `refreshing one source permits a different cached selection but rejects stale rows`() {
        val first = cachedSource("First")
        val second = cachedSource("Second", 1)
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(first, second)
            refreshingSubscriptionId = first.id
            selectSubscriptionProfile(first.profiles.first())
            assertNull(profile)
            val target = second.profiles.first()
            selectSubscriptionProfile(target)
            val selected = userPreferences
            assertEquals(target.id, selectedSubscriptionProfileId)
            selectSubscriptionProfile(target.copy(profileJson = "{}"))
            assertEquals("Сервер подписки изменился или удалён. Выберите его заново.", subscriptionError)
            assertEquals(selected, preferencesStore.load())
            assertEquals(first.id, refreshingSubscriptionId)
        }
    }
}
