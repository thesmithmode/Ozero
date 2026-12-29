package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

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
            expandGroup(second)
            click(profileAction(second, selected, "Выбрать"))
            assertEquals("sb-${selected.id}", prefs.load().singboxSelectionId)
            profileAction(second, selected, "Выбран").assertIsSelected()
            click(groupAction(second, "↑"))
            profileAction(second, selected, "Выбран").assertIsSelected()
            assertEquals("sb-${selected.id}", prefs.load().singboxSelectionId)
            click(groupAction(second, "↓"))
            profileAction(second, selected, "Выбран").assertIsSelected()
            assertEquals("sb-${selected.id}", prefs.load().singboxSelectionId)
        }
        app(SettingsDestination.Singbox) {
            expandGroup(second)
            profileAction(second, selected, "Выбран").assertIsSelected()
            assertEquals("sb-${selected.id}", prefs.load().singboxSelectionId)
        }
    }

    @Test
    fun `reimporting the same endpoint with a new server port can be saved and survives restart`() {
        val original = cachedSource("Original").profiles.first().profileJson
        val changed = original.replace("\"server_port\":443", "\"server_port\":8443")
        assertNotEquals(original, changed)
        val old = SingboxDesktopProfile.parse(original)
        val updated = SingboxDesktopProfile.parse(changed)
        assertEquals(old.desktopSelectionId(), updated.desktopSelectionId())
        val store = DesktopSingboxProfileStore()
        store.save(old)
        val preferences = DesktopPreferencesStore()
        preferences.save(
            DesktopUserPreferences(lastEngineId = SINGBOX_ENGINE_ID, selectedServerId = old.desktopSelectionId()),
        )
        val file = home.resolve("replacement.json").toFile().apply { writeText(changed) }

        app(SettingsDestination.Singbox) { fixture ->
            openSingboxMore("Локальный профиль")
            singboxText("Выбор сохранён").assertIsNotEnabled()
            closeSingboxDialog()
            fixture.singboxProfileFile = file
            openSingboxAdd("Загрузить из файла")
            awaitMessage("Сохранить выбранный профиль")
            assertEquals(original, store.load()?.sourceJson)
            blockWrites(DesktopPaths.current.preferences()) {
                click("Сохранить выбранный профиль")
                assertEquals(original, store.load()?.sourceJson)
            }
            click("Сохранить выбранный профиль")
            assertEquals(changed, store.load()?.sourceJson)
            singboxText("Выбор сохранён").assertIsNotEnabled()
        }
        app(SettingsDestination.Singbox) {
            openSingboxMore("Локальный профиль")
            singboxText("Выбор сохранён").assertIsNotEnabled()
            assertEquals(updated.desktopSelectionId(), preferences.load().singboxSelectionId)
            assertEquals(changed, store.load()?.sourceJson)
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
            expandGroup(source)
            click(profileAction(source, selected, "Выбрать"))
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
            assertEquals("sb-${selected.id}", prefs.load().singboxSelectionId)
        }
        app(SettingsDestination.Singbox) {
            assertEquals(listOf(source), store.load())
            assertEquals("sb-${selected.id}", prefs.load().singboxSelectionId)
            expandGroup(source)
            profileAction(source, selected, "Выбран").assertIsSelected()
            singboxText(selected.name).assertExists()
        }
    }
}
