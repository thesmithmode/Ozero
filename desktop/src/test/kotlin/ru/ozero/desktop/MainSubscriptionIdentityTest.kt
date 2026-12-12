package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore

@OptIn(ExperimentalTestApi::class)
internal class MainSubscriptionIdentityTest : MainOrchestrationFixture() {
    @Test
    fun `matching JSON in another subscription never changes the identity of the selected server`() {
        val first = cachedSource("North")
        val second = cachedSource("South", order = 1)
        val selected = second.profiles.first()
        assertEquals(first.profiles.first().profileJson, selected.profileJson)
        assertNotEquals(first.profiles.first().id, selected.id)
        DesktopSubscriptionStore().save(listOf(first, second))
        val prefs = DesktopPreferencesStore()
        app(SettingsDestination.Singbox) {
            click(onAllNodesWithText("Выбрать")[2])
            assertEquals("sb-${selected.id}", prefs.load().selectedServerId)
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
            click(onAllNodesWithText("↑")[1])
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
            click(onAllNodesWithText("↓")[0])
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        }
        app(SettingsDestination.Singbox) {
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
            assertEquals("sb-${selected.id}", prefs.load().selectedServerId)
        }
    }

    @Test
    fun `invalid cached replacements leave the previous profile and selection intact`() {
        val source = cachedSource("Cached")
        val selected = source.profiles.first()
        val prefs = DesktopPreferencesStore()
        val store = DesktopSubscriptionStore()
        store.save(listOf(source))
        app(SettingsDestination.Singbox) {
            click(onAllNodesWithText("Выбрать")[0])
        }
        val path = DesktopPaths.current.subscriptions().toFile()
        val previous = path.readBytes()
        val oversized = selected.profileJson + " ".repeat(DesktopSubscriptionStore.MAX_PROFILE_BYTES)
        val invalid = listOf(
            selected.copy(id = DesktopSubscriptionStore.profileId("another", selected.profileJson)),
            selected.copy(name = "  "),
            selected.copy(name = "A".repeat(DesktopSubscriptionStore.MAX_PROFILE_NAME_LENGTH + 1)),
            selected.copy(id = DesktopSubscriptionStore.profileId(source.id, oversized), profileJson = oversized),
        )
        invalid.forEach { replacement ->
            val groups = listOf(source.copy(profiles = listOf(replacement, source.profiles.last())))
            assertThrows(IllegalArgumentException::class.java) { store.save(groups) }
            assertArrayEquals(previous, path.readBytes())
            assertEquals("sb-${selected.id}", prefs.load().selectedServerId)
        }
        app(SettingsDestination.Singbox) {
            onNodeWithText("Сервер из подписки").assertExists()
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        }
    }
}
