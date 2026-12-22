package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore

@OptIn(ExperimentalTestApi::class)
internal class MainProfileFileImportTest : MainOrchestrationFixture() {
    @Test
    fun `manual JSON survives cancellation and retries saving the private profile`() {
        val json = cachedSource("Manual").profiles.first().profileJson
        val file = home.resolve("manual.json").toFile().apply { writeText(json) }
        val prefs = DesktopPreferencesStore()
        app(SettingsDestination.Singbox) { fixture ->
            fixture.singboxProfileFile = file
            click("Импортировать JSON-профиль")
            onNodeWithText("Импортированный профиль").assertExists()
            fixture.singboxProfileFile = null
            click("Выбрать другой JSON-профиль")
            onNodeWithText("node0.example").assertExists()
            blockWrites(DesktopPaths.current.preferences()) {
                click("Сохранить выбранный профиль")
                onNodeWithText("Не удалось сохранить выбор профиля в настройках ПК.").assertExists()
            }
            click("Сохранить выбранный профиль")
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
            val saved = prefs.load()
            assertEquals("singbox", saved.lastEngineId)
            assertTrue(saved.selectedServerId.orEmpty().matches(Regex("sb-[a-f0-9]{48}")))
            assertFalse(DesktopPaths.current.preferences().toFile().readText().contains("node0.example"))
            assertTrue(DesktopSubscriptionStore().load().isEmpty())
        }
        app(SettingsDestination.Singbox) {
            onNodeWithText("Импортированный профиль").assertExists()
            onNodeWithText("node0.example").assertExists()
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        }
    }

    @Test
    fun `failed JSON replacement keeps the restored subscription available for retry`() {
        val source = cachedSource("Local")
        val selected = source.profiles.first()
        DesktopSubscriptionStore().save(listOf(source))
        val prefs = DesktopPreferencesStore()
        val initial = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = "sb-${selected.id}")
        prefs.save(initial)
        app(SettingsDestination.Singbox) { fixture ->
            val invalid = home.resolve("invalid.json").toFile()
            fixture.singboxProfileFile = invalid
            click("Выбрать другой JSON-профиль")
            onNodeWithText("Не удалось прочитать JSON-файл профиля.").assertExists()
            onNodeWithText("Сервер из подписки").assertExists()
            invalid.writeText("")
            click("Выбрать другой JSON-профиль")
            onNodeWithText("The sing-box JSON profile is empty.").assertExists()
            onNodeWithText("Выбор сохранён").assertIsNotEnabled()
            assertEquals(initial, prefs.load())
            invalid.writeText(selected.profileJson.replace("node0.example", "manual.example"))
            click("Выбрать другой JSON-профиль")
            onNodeWithText("manual.example").assertExists()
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
            onNodeWithText("Не удалось прочитать WARP .conf.").assertExists()
            file.writeBytes(byteArrayOf(-1))
            click(importLabel)
            onNodeWithText("WARP .conf должен быть в кодировке UTF-8.").assertExists()
            file.writeBytes(ByteArray(65_537))
            click(importLabel)
            onNodeWithText("Файл WARP .conf превышает допустимый размер.").assertExists()
            file.writeText("[Interface]")
            click(importLabel)
            onNodeWithText("Не удалось разобрать WARP .conf.", substring = true).assertExists()
            file.writeText(original.profile.render())
            blockWrites(DesktopPaths.current.warpProfiles()) {
                click(importLabel)
                onNodeWithText("Не удалось сохранить профиль WARP на устройстве.").assertExists()
            }
            assertEquals(original.id, profiles.load().single().id)
            assertEquals(selected, prefs.load().selectedServerId)
            click(importLabel)
            onNodeWithText("Не удалось сохранить профиль WARP на устройстве.").assertDoesNotExist()
            val saved = profiles.load()
            assertEquals(listOf("Original", "Travel"), saved.map { it.name })
            assertEquals("warp-profile-${saved.last().id}", prefs.load().selectedServerId)
        }
    }
}
