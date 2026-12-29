package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore

@OptIn(ExperimentalTestApi::class)
internal class MainProfileFileImportTest : MainOrchestrationFixture() {
    @Test
    fun `subscription is not a local profile but importing its JSON remains accessible`() {
        val source = cachedSource("Selected")
        val selected = source.profiles.first()
        DesktopSubscriptionStore().save(listOf(source))
        val file = home.resolve("same.json").toFile().apply { writeText(selected.profileJson) }
        app(SettingsDestination.Singbox) {
            expandGroup(source)
            click(profileAction(source, selected, "Выбрать"))
            click(onNodeWithTag("singbox_advanced_settings_button"))
            onNodeWithTag("singbox_advanced_more_button").assertDoesNotExist()
        }
        app(SettingsDestination.Singbox) { fixture ->
            click(onNodeWithTag("singbox_advanced_settings_button"))
            onNodeWithTag("singbox_advanced_more_button").assertDoesNotExist()
            click(onNodeWithTag("singbox_advanced_back"))
            fixture.singboxProfileFile = file
            openSingboxAdd("Загрузить из файла")
            awaitMessage("Сохранить выбранный профиль")
            closeSingboxDialog()
            openSingboxMore("Локальный профиль")
            click("Сохранить выбранный профиль")
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
            assertEquals(selected.profileJson, DesktopSingboxProfileStore().load()?.sourceJson)
            assertEquals(
                SingboxDesktopProfile.parse(selected.profileJson).desktopSelectionId(),
                DesktopPreferencesStore().load().singboxSelectionId,
            )
        }
        app(SettingsDestination.Singbox) {
            openSingboxMore("Локальный профиль")
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        }
    }

    @Test
    fun `manual JSON survives cancellation and retries saving the private profile`() {
        val json = cachedSource("Manual").profiles.first().profileJson
        val file = home.resolve("manual.json").toFile().apply { writeText(json) }
        val prefs = DesktopPreferencesStore()
        val initial = prefs.load()
        app(SettingsDestination.Singbox) { fixture ->
            fixture.singboxProfileFile = file
            openSingboxAdd("Загрузить из файла")
            awaitMessage("Сохранить выбранный профиль")
            fixture.singboxProfileFile = null
            closeSingboxDialog()
            openSingboxAdd("Загрузить из файла")
            onNodeWithText("Сохранить выбранный профиль").assertDoesNotExist()
            openSingboxMore("Локальный профиль")
            onNodeWithText("Сохранить выбранный профиль").assertExists()
            blockWrites(DesktopPaths.current.preferences()) {
                click("Сохранить выбранный профиль")
                onNodeWithText("Не удалось сохранить выбор профиля в настройках ПК.").assertExists()
            }
            click("Сохранить выбранный профиль")
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
            val saved = prefs.load()
            assertEquals(initial.lastEngineId, saved.lastEngineId)
            assertEquals(initial.selectedServerId, saved.selectedServerId)
            assertTrue(saved.singboxSelectionId.orEmpty().matches(Regex("sb-[a-f0-9]{48}")))
            assertFalse(DesktopPaths.current.preferences().toFile().readText().contains("node0.example"))
            assertTrue(DesktopSubscriptionStore().load().isEmpty())
        }
        app(SettingsDestination.Singbox) {
            assertEquals(json, DesktopSingboxProfileStore().load()?.sourceJson)
            openSingboxMore("Локальный профиль")
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        }
    }

    @Test
    fun `failed JSON replacement keeps the restored subscription available for retry`() {
        val source = cachedSource("Local")
        val selected = source.profiles.first()
        val store = DesktopSubscriptionStore()
        store.save(listOf(source))
        val prefs = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = "sb-${selected.id}")
        prefs.save(initial)
        app(SettingsDestination.Singbox) { fixture ->
            val invalid = home.resolve("invalid.json").toFile()
            fixture.singboxProfileFile = invalid
            openSingboxAdd("Загрузить из файла")
            awaitMessage("Не удалось прочитать JSON-файл профиля.")
            assertEquals(listOf(source), store.load())
            assertEquals(initial, prefs.load())
            closeSingboxDialog()
            openSingboxMore("Локальный профиль")
            onNodeWithText("Не удалось прочитать JSON-файл профиля.").assertExists()
            closeSingboxDialog()
            expandGroup(source)
            profileAction(source, selected, "Выбран").assertIsSelected().assertIsEnabled()
            singboxText(selected.name).assertExists()
            invalid.writeText("")
            openSingboxAdd("Загрузить из файла")
            awaitMessage("The sing-box JSON profile is empty.")
            closeSingboxDialog()
            profileAction(source, selected, "Выбран").assertIsSelected().assertIsEnabled()
            assertEquals(initial, prefs.load())
            invalid.writeText(selected.profileJson.replace("node0.example", "manual.example"))
            openSingboxAdd("Загрузить из файла")
            awaitMessage("Сохранить выбранный профиль")
            onNodeWithText("The sing-box JSON profile is empty.").assertDoesNotExist()
            assertEquals(initial, prefs.load())
        }
    }

    @Test
    fun `warp rejects unreadable corrupt and oversized files then retries a blocked write`() {
        val profiles = DesktopWarpProfileStore()
        val prefs = DesktopPreferencesStore()
        val original = localWarpSlot("Original")
        profiles.save(listOf(original))
        val selected = "warp-profile-${original.id}"
        prefs.save(DesktopUserPreferences(lastEngineId = "warp", selectedServerId = selected))
        app(SettingsDestination.Warp) { fixture ->
            val file = home.resolve("  Travel  .CONF").toFile()
            val importLabel = "Импорт из файла .conf"
            click(importLabel)
            fixture.warpProfileFile = home.resolve("wrong.txt").toFile()
            click(importLabel)
            onNodeWithText("Выберите файл WARP с расширением .conf.").assertExists()
            fixture.warpProfileFile = file
            click(importLabel)
            awaitMessage("Не удалось прочитать WARP .conf.")
            file.writeBytes(byteArrayOf(-1))
            click(importLabel)
            awaitMessage("WARP .conf должен быть в кодировке UTF-8.")
            file.writeBytes(ByteArray(65_537))
            click(importLabel)
            awaitMessage("Файл WARP .conf превышает допустимый размер.")
            file.writeText("[Interface]")
            click(importLabel)
            awaitMessage("Не удалось разобрать WARP .conf. Проверьте файл и попробуйте снова.")
            file.writeText(original.profile.render())
            blockWrites(DesktopPaths.current.warpProfiles()) {
                click(importLabel)
                awaitMessage("Не удалось сохранить профиль WARP на устройстве.")
            }
            assertEquals(original.id, profiles.load().single().id)
            assertEquals(selected, prefs.load().selectedServerId)
            click(importLabel)
            awaitState { profiles.load().size == 2 }
            onNodeWithText("Не удалось сохранить профиль WARP на устройстве.").assertDoesNotExist()
            val saved = profiles.load()
            assertEquals(listOf("Original", "Travel"), saved.map { it.name })
            assertEquals("warp-profile-${saved.last().id}", prefs.load().selectedServerId)
        }
    }
}
