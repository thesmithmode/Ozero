package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class MainBackupSingboxSelectionTest : MainAppContentFixture() {
    @Test
    fun `restored local sing-box profile is available after reopening the app state`() {
        val json = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
             "outbounds":[{"type":"shadowsocks","server":"proxy.example","server_port":443}]}
        """.trimIndent()
        val profile = SingboxDesktopProfile.parse(json)
        val preferences = DesktopUserPreferences(
            lastEngineId = "singbox",
            selectedServerId = profile.desktopSelectionId(),
        )
        val target = home.resolve("local-profile.ozbk")
        DesktopBackupArchive.write(
            target,
            DesktopBackupData(preferences, emptyList(), singboxProfileJson = json),
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )
        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
            confirmBackupImport()
            awaitMessage(MAIN_BACKUP_RESTORED)
        }
        assertEquals(json, DesktopSingboxProfileStore().load()?.sourceJson)
        DesktopAppTestFixture(home).use { fixture ->
            assertEquals(json, fixture.contentState().profile?.sourceJson)
        }
    }

    @Test
    fun `local profile is persisted only on selection and rolled back if preferences cannot be saved`() {
        val firstJson = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
             "outbounds":[{"type":"shadowsocks","server":"first.example","server_port":443}]}
        """.trimIndent()
        val secondJson = firstJson.replace("first.example", "second.example")
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.profile = SingboxDesktopProfile.parse(firstJson)
            assertNull(DesktopSingboxProfileStore().load())
            state.saveSingboxProfileSelection()
            assertNull(state.profileSaveError)
            assertEquals(firstJson, DesktopSingboxProfileStore().load()?.sourceJson)
            val savedPreferences = state.userPreferences

            state.profile = SingboxDesktopProfile.parse(secondJson)
            blockWrites(DesktopPaths.current.preferences()) {
                state.saveSingboxProfileSelection()
                assertTrue(state.profileSaveError != null)
                assertEquals(savedPreferences, state.userPreferences)
                assertEquals(firstJson, DesktopSingboxProfileStore().load()?.sourceJson)
            }
        }
        DesktopAppTestFixture(home).use { fixture ->
            assertEquals(firstJson, fixture.contentState().profile?.sourceJson)
        }
    }

    @Test
    fun `selecting a subscription clears the old local profile and survives switching engines`() {
        val localJson = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
             "outbounds":[{"type":"shadowsocks","server":"local.example","server_port":443}]}
        """.trimIndent()
        val group = cachedSource("Selected")
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.profile = SingboxDesktopProfile.parse(localJson)
            state.saveSingboxProfileSelection()
            assertNull(state.profileSaveError)
            state.subscriptionGroups = listOf(group)
            DesktopSubscriptionStore().save(listOf(group))
            state.selectSubscriptionProfile(group.profiles.first())
            assertNull(state.profileSaveError)
            assertEquals(group.profiles.first().profileJson, state.profile?.sourceJson)
            assertNull(DesktopSingboxProfileStore().load())
            DesktopPreferencesStore().save(
                state.userPreferences.copy(lastEngineId = "warp", selectedServerId = "warp-profile-selected"),
            )
        }
        DesktopAppTestFixture(home).use { fixture ->
            assertEquals(group.profiles.first().profileJson, fixture.contentState().profile?.sourceJson)
            assertNull(DesktopSingboxProfileStore().load())
        }
    }

    @Test
    fun `restoring an archive does not persist an unselected local sing-box profile`() {
        val json = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
             "outbounds":[{"type":"shadowsocks","server":"unused.example","server_port":443}]}
        """.trimIndent()
        val target = home.resolve("unselected.ozbk")
        DesktopBackupArchive.write(
            target,
            DesktopBackupData(DesktopUserPreferences(lastEngineId = "warp"), emptyList(), singboxProfileJson = json),
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )
        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
            confirmBackupImport()
            awaitMessage(MAIN_BACKUP_RESTORED)
        }
        assertNull(DesktopSingboxProfileStore().load())
        DesktopAppTestFixture(home).use { fixture -> assertNull(fixture.contentState().profile) }
    }

    @Test
    fun `explicit local profile survives backup while WARP remains selected and damaged storage is replaced`() {
        val json = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
             "outbounds":[{"type":"shadowsocks","server":"saved.example","server_port":443}]}
        """.trimIndent()
        val store = DesktopSingboxProfileStore()
        store.save(SingboxDesktopProfile.parse(json))
        val preferences = DesktopUserPreferences(lastEngineId = "warp")
        DesktopPreferencesStore().save(preferences)
        val target = home.resolve("saved-local.ozbk")
        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
            confirmBackupExport()
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        val archive = DesktopBackupArchive.read(target, MAIN_BACKUP_PASSWORD.toCharArray())
        assertEquals(json, archive.localSingboxProfileJson)
        Files.write(DesktopPaths.current.singboxProfile(), byteArrayOf(0xc3.toByte(), 0x28))
        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
            confirmBackupImport()
            awaitMessage(MAIN_BACKUP_RESTORED)
        }
        assertEquals(json, store.load()?.sourceJson)
        assertEquals(preferences, DesktopPreferencesStore().load())
        DesktopAppTestFixture(home).use { fixture -> assertNull(fixture.contentState().profile) }
    }

    @Test
    fun `selected subscription does not restore an unrelated local profile from an archive`() {
        val json = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
             "outbounds":[{"type":"shadowsocks","server":"unused.example","server_port":443}]}
        """.trimIndent()
        val group = cachedSource("Selected")
        val selected = "sb-${group.profiles.first().id}"
        val target = home.resolve("subscription.ozbk")
        DesktopBackupArchive.write(
            target,
            DesktopBackupData(
                preferences = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = selected),
                warpProfiles = emptyList(),
                subscriptionGroups = listOf(group),
                localSingboxProfileJson = json,
            ),
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )
        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
            confirmBackupImport()
            awaitMessage(MAIN_BACKUP_RESTORED)
        }
        assertNull(DesktopSingboxProfileStore().load())
        assertEquals(selected, DesktopPreferencesStore().load().singboxSelectionId)
        assertEquals(selected, DesktopPreferencesStore().load().selectedServerId)
        DesktopAppTestFixture(home).use { fixture ->
            assertEquals(group.profiles.first().profileJson, fixture.contentState().profile?.sourceJson)
        }
    }

    @Test
    fun `saved local preview requires an explicit selection after switching engines`() {
        val json = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
             "outbounds":[{"type":"shadowsocks","server":"saved.example","server_port":443}]}
        """.trimIndent()
        val saved = SingboxDesktopProfile.parse(json)
        DesktopSingboxProfileStore().save(saved)
        val warp = DesktopUserPreferences(lastEngineId = "warp", selectedServerId = "warp-profile-selected")
        DesktopPreferencesStore().save(warp)
        content(SettingsDestination.Singbox) { state ->
            openSingboxMore("Локальный профиль")
            awaitMessage("Сохранить выбранный профиль")
            singboxText("Сохранить выбранный профиль").assertIsEnabled()
            assertNull(state.profile)
            assertEquals(warp, state.userPreferences)
            blockWrites(DesktopPaths.current.preferences()) {
                click(singboxText("Сохранить выбранный профиль"))
                singboxText("Не удалось сохранить выбор профиля в настройках ПК.").assertIsDisplayed()
                assertNull(state.profile)
                assertEquals(warp, state.userPreferences)
            }
            assertEquals(json, DesktopSingboxProfileStore().load()?.sourceJson)
            click(singboxText("Сохранить выбранный профиль"))
            assertEquals(json, state.profile?.sourceJson)
            assertEquals(saved.desktopSelectionId(), state.userPreferences.singboxSelectionId)
            assertEquals(warp.selectedServerId, state.userPreferences.selectedServerId)
            assertEquals(warp.lastEngineId, state.userPreferences.lastEngineId)
            singboxText("Выбор сохранён").assertIsNotEnabled()
        }
        DesktopAppTestFixture(home).use { fixture -> assertEquals(json, fixture.contentState().profile?.sourceJson) }
    }

    @Test
    fun `stale local preview cannot replace a newer saved profile`() {
        fun profile(host: String) = SingboxDesktopProfile.parse(
            """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
                "outbounds":[{"type":"shadowsocks","server":"$host","server_port":443}]}""",
        )
        val old = profile("old.example")
        val newer = profile("new.example")
        DesktopSingboxProfileStore().save(newer)
        val warp = DesktopUserPreferences(lastEngineId = "warp")
        DesktopPreferencesStore().save(warp)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.saveSavedSingboxPreview(old)
            assertNull(state.profile)
            assertEquals(warp, state.userPreferences)
            assertTrue(state.profileSaveError != null)
        }
        assertEquals(newer.sourceJson, DesktopSingboxProfileStore().load()?.sourceJson)
    }

    @Test
    fun `explicit subscription selection prevents restoring an unrelated local preview`() {
        val group = cachedSource("Selected")
        val selected = "sb-${group.profiles.first().id}"
        val local = SingboxDesktopProfile.parse(
            group.profiles.first().profileJson.replace("node0.example", "local.example"),
        )
        DesktopSubscriptionStore().save(listOf(group))
        DesktopSingboxProfileStore().save(local)
        val preferences = DesktopUserPreferences(lastEngineId = "warp", singboxSelectionId = selected)
        DesktopPreferencesStore().save(preferences)
        app(SettingsDestination.Singbox) { fixture ->
            val state = fixture.contentState()
            scrollLazy("subscription:${group.id}")
            singboxText(group.name).assertIsDisplayed()
            assertEquals(preferences, state.userPreferences)
            assertEquals(group.profiles.first().profileJson, state.profile?.sourceJson)
            state.saveSavedSingboxPreview(local)
            assertEquals(group.profiles.first().profileJson, state.profile?.sourceJson)
            assertEquals(preferences, state.userPreferences)
            assertTrue(state.profileSaveError != null)
        }
        assertEquals(local.sourceJson, DesktopSingboxProfileStore().load()?.sourceJson)
    }

    @Test
    fun `local fingerprint must match before a preview can be selected`() {
        val source = cachedSource("Local").profiles.first().profileJson
        val original = SingboxDesktopProfile.parse(source)
        val replacement = SingboxDesktopProfile.parse(source.replace("node0.example", "replacement.example"))
        DesktopSingboxProfileStore().save(replacement)
        val preferences = DesktopUserPreferences(
            lastEngineId = "warp",
            singboxSelectionId = original.desktopSelectionId(),
        )
        DesktopPreferencesStore().save(preferences)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            assertTrue(state.canPreviewSavedSingbox(original))
            assertFalse(state.canPreviewSavedSingbox(replacement))
            state.saveSavedSingboxPreview(replacement)
            assertNull(state.profile)
            assertEquals(preferences, state.userPreferences)
        }
        assertEquals(replacement.sourceJson, DesktopSingboxProfileStore().load()?.sourceJson)
    }
}
