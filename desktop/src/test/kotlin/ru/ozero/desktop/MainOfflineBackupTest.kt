package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopProtectedStoreCodec
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.desktopGfVpnServerOptions

@OptIn(ExperimentalTestApi::class)
internal class MainOfflineBackupTest : MainOrchestrationFixture() {
    private val source get() = home.resolve("source.ozbk")
    private val exported get() = home.resolve("exported.ozbk")
    private val passwords = mutableListOf<CharArray>()
    private val dialogs = object : DesktopBackupDialogLauncher {
        override fun chooseBackupFile(save: Boolean): File = (if (save) exported else source).toFile()
        override fun requestPassword(confirm: Boolean) = password().also(passwords::add)
    }

    private fun password() = "offline-archive-test".toCharArray()

    @ParameterizedTest
    @ValueSource(strings = ["preferences", "warp", "fptn", "masque", "byedpi"])
    fun `failed source is never exported as an empty configuration and can be excluded explicitly`(sourceType: String) {
        val (path, category, section) = when (sourceType) {
            "preferences" -> Triple(DesktopPaths.current.preferences(), BackupCategory.CORE, "настройки приложения")
            "warp" -> Triple(DesktopPaths.current.warpProfiles(), BackupCategory.CORE, "WARP-профили")
            "fptn" -> Triple(DesktopPaths.current.fptnToken(), BackupCategory.CORE, "токен FPTN")
            "masque" -> Triple(DesktopPaths.current.masqueProfile(), BackupCategory.MASQUE, "настройки MASQUE")
            else -> Triple(DesktopPaths.current.byeDpi(), BackupCategory.BYEDPI, "настройки ByeDPI")
        }
        val damaged = if (sourceType == "preferences") "languageTag=\\uZZZZ" else "{incomplete"
        Files.createDirectories(path.parent)
        Files.writeString(path, damaged)
        Files.writeString(exported, "previous archive contents")
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupExport()
            awaitMessage("Не удалось прочитать $section, поэтому резервная копия не создана.")
            assertEquals("previous archive contents", Files.readString(exported))
            assertEquals(damaged, Files.readString(path))
            mainClock.advanceTimeBy(6000)
            click("Экспортировать настройки")
            click(onNodeWithTag("backup_category_${category.name}"))
            click("Продолжить")
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        val exportedCategories = DesktopBackupArchive.read(exported, password()).categories
        assertEquals(BackupCategory.standard - category, exportedCategories)
        assertEquals(damaged, Files.readString(path))
    }

    @Test
    fun `private gfVPN export reads the persisted file at export and leaves previous archive intact on damage`() {
        val path = DesktopPaths.current.gfVpn()
        val store = ru.ozero.desktop.settings.DesktopGfVpnSettingsStore(path)
        val atOpen = ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings(backendApiKey = "old-test-key")
        val latest = atOpen.copy(backendApiKey = "new-test-key")
        store.save(atOpen)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            store.save(latest)
            confirmBackupExport()
            awaitMessage("Зашифрованная резервная копия сохранена.")
            assertNull(DesktopBackupArchive.read(exported, password()).gfVpnSettings)
            mainClock.advanceTimeBy(6000)
            click("Экспортировать настройки")
            click(onNodeWithTag("backup_category_GFVPN"))
            click("Продолжить")
            awaitMessage("Зашифрованная резервная копия сохранена.")
            assertEquals(latest, DesktopBackupArchive.read(exported, password()).gfVpnSettings)
            Files.writeString(path, "{broken")
            val prior = Files.readAllBytes(exported)
            confirmBackupExport()
            awaitMessage("Не удалось прочитать настройки gfVPN, поэтому резервная копия не создана.")
            org.junit.jupiter.api.Assertions.assertArrayEquals(prior, Files.readAllBytes(exported))
        }
    }

    @Test
    fun `core export uses saved preferences and never attaches a profile from a previous selection`() {
        val group = cachedSource("Original")
        val selection = DesktopUserPreferences(
            lastEngineId = "singbox",
            selectedServerId = "sb-" + group.profiles.first().id,
        )
        val store = DesktopPreferencesStore()
        store.save(selection)
        DesktopSubscriptionStore().save(listOf(group))
        val latest = selection.copy(lastEngineId = "warp", selectedServerId = null, singboxSelectionId = null)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            store.save(latest)
            confirmBackupExport()
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        val archive = DesktopBackupArchive.read(exported, password())
        assertEquals(latest, archive.preferences)
        assertNull(archive.singboxProfileJson)
        assertEquals(listOf(group), archive.subscriptionGroups)
    }

    @Test
    fun `export rereads subscription storage after the screen opened and never saves a removed endpoint`() {
        val original = cachedSource("Removed")
        val replacement = cachedSource("New source")
        val store = DesktopSubscriptionStore()
        store.save(listOf(original))
        val originalCatalog = Files.readAllBytes(DesktopPaths.current.subscriptions())
        DesktopPreferencesStore().save(
            DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = "sb-" + original.profiles.first().id),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            Files.writeString(exported, "existing backup")
            Files.writeString(DesktopPaths.current.subscriptions(), "{damaged")
            confirmBackupExport()
            awaitMessage("Не удалось прочитать подписки, поэтому резервная копия не создана.")
            assertEquals("existing backup", Files.readString(exported))
            Files.write(DesktopPaths.current.subscriptions(), originalCatalog)
            store.save(listOf(replacement))
            confirmBackupExport()
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        val archived = DesktopBackupArchive.read(exported, password())
        assertEquals(listOf(replacement), archived.subscriptionGroups)
        assertNull(archived.singboxProfileJson)
    }

    @Test
    fun `restore uses the selected intersection without changing settings outside it`() {
        val original = DesktopUserPreferences(manualEngineId = "FPTN")
        DesktopPreferencesStore().save(original)
        val catalog = DesktopPaths.current.subscriptions()
        Files.createDirectories(catalog.parent)
        Files.writeString(catalog, "{left untouched")
        val partial = DesktopBackupData(
            DesktopUserPreferences(), emptyList(),
            categories = setOf(BackupCategory.CORE, BackupCategory.MASQUE),
            masqueTransport = "H2",
        )
        DesktopBackupArchive.write(source, partial, password())
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            click("Импортировать настройки")
            awaitMessage("Что восстановить?")
            assertTrue(passwords.single().all { it.code == 0 })
            onNodeWithTag("backup_category_BYEDPI").assertIsNotEnabled()
            DesktopBackupArchive.write(source, partial.copy(masqueTransport = "H3"), password())
            click(onNodeWithTag("backup_category_CORE"))
            click("Продолжить")
            awaitMessage("Восстановлено: Профиль и транспорт WARP (MASQUE).")
            assertEquals(original, DesktopPreferencesStore().load())
            assertEquals("{left untouched", Files.readString(catalog))
            assertEquals("H2", ru.ozero.desktop.settings.DesktopMasqueProfileStore().load().transport.name)
            mainClock.advanceTimeBy(6000)
            click("Импортировать настройки")
            awaitMessage("Что восстановить?")
            click(onNodeWithTag("backup_category_CORE"))
            click(onNodeWithTag("backup_category_MASQUE"))
            onNodeWithTag("backup_category_confirm").assertIsNotEnabled()
            click("Отмена")
            assertEquals("H2", ru.ozero.desktop.settings.DesktopMasqueProfileStore().load().transport.name)
            assertTrue(Files.notExists(DesktopPaths.current.byeDpi()))
            assertEquals(original, DesktopPreferencesStore().load())
            assertEquals("{left untouched", Files.readString(catalog))
        }
        assertTrue(passwords.all { chars -> chars.all { it == '\u0000' } })
    }

    @Test
    fun `standalone subscription profile survives restore and encrypted export without a cached group`() {
        val profile = cachedSource("Imported").profiles.first().profileJson
        val metadata = "127.0.0.1:10818\nnode0.example\n"
        val id = "sb-" + MessageDigest.getInstance("SHA-256").digest(metadata.toByteArray())
            .take(24).joinToString("") { "%02x".format(it) }
        val preferences = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = id)
        DesktopBackupArchive.write(source, DesktopBackupData(preferences, emptyList(), profile), password())
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitMessage("Резервная копия восстановлена.")
            assertEquals(preferences, DesktopPreferencesStore().load())
            confirmBackupExport()
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        val restored = DesktopBackupArchive.read(exported, password())
        assertEquals(preferences, restored.preferences)
        assertEquals(profile, restored.singboxProfileJson)
        assertTrue(restored.subscriptionGroups.isEmpty())
        assertEquals(2, passwords.size)
        assertTrue(passwords.all { chars -> chars.all { it == '\u0000' } })
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `rollback preserves damaged or absent files and retry unblocks export`(damagedWarp: Boolean) {
        val warpPath = DesktopPaths.current.warpProfiles()
        Files.createDirectories(warpPath.parent)
        val fptnPath = DesktopPaths.current.fptnToken()
        val masquePath = DesktopPaths.current.masqueProfile()
        val unreadable = byteArrayOf(0, -1, 23, -128)
        if (damagedWarp) {
            Files.writeString(warpPath, "{incomplete WARP profile store")
            Files.write(masquePath, unreadable)
        }
        Files.write(fptnPath, unreadable)
        val subscriptionPath = DesktopPaths.current.subscriptions()
        Files.createDirectories(subscriptionPath.parent)
        val damaged = "{incomplete subscriptions"
        Files.writeString(subscriptionPath, damaged)
        val recovered = cachedSource("Recovered").copy(autoUpdate = false)
        DesktopBackupArchive.write(
            source,
            DesktopBackupData(DesktopUserPreferences(), emptyList(), subscriptionGroups = listOf(recovered)),
            password(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) { fixture ->
            val preferencesPath = DesktopPaths.current.preferences()
            val priorPreferences = "# future settings writer\nfutureSetting=preserve-me\n".toByteArray()
            if (damagedWarp) Files.write(preferencesPath, priorPreferences) else Files.deleteIfExists(preferencesPath)
            blockWrites(DesktopPaths.current.byeDpi()) {
                confirmBackupImport()
                awaitMessage("Не удалось записать настройки. Предыдущие настройки сохранены.")
                val subscriptionBytes = DesktopProtectedStoreCodec.current()
                    .decode(Files.readAllBytes(subscriptionPath))
                assertTrue(damaged.toByteArray().contentEquals(subscriptionBytes))
                assertTrue(unreadable.contentEquals(Files.readAllBytes(fptnPath)))
                if (damagedWarp) {
                    assertTrue(priorPreferences.contentEquals(Files.readAllBytes(preferencesPath)))
                    assertEquals("{incomplete WARP profile store", Files.readString(warpPath))
                    assertTrue(unreadable.contentEquals(Files.readAllBytes(masquePath)))
                } else {
                    assertTrue(Files.notExists(preferencesPath))
                    assertTrue(Files.notExists(warpPath))
                    assertTrue(Files.notExists(masquePath))
                }
            }
            confirmBackupImport()
            awaitMessage("Резервная копия восстановлена.")
            assertEquals(listOf(recovered), DesktopSubscriptionStore().load())
            confirmBackupExport()
            awaitMessage("Зашифрованная резервная копия сохранена.")
            runOnIdle {
                fixture.warpProfileFile = home.resolve("recovered.conf").toFile().apply {
                    writeText(localWarpSlot("After restore").profile.runtimeConfig())
                }
                fixture.navigationState.openHomeDestination(SettingsDestination.Warp)
            }
            settle()
            click("Импорт из файла .conf")
            awaitState { DesktopWarpProfileStore().load().isNotEmpty() }
            assertEquals(listOf("recovered"), DesktopWarpProfileStore().load().map { it.name })
        }
        assertEquals(listOf(recovered), DesktopBackupArchive.read(exported, password()).subscriptionGroups)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `earlier write failure never replaces unvisited filter settings with the UI cache`(existed: Boolean) {
        val path = DesktopPaths.current.byeDpi()
        val damaged = byteArrayOf(-1, 0, 42)
        DesktopBackupArchive.write(source, DesktopBackupData(DesktopUserPreferences(), emptyList()), password())
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            if (existed) {
                Files.createDirectories(path.parent)
                Files.write(path, damaged)
            } else {
                Files.deleteIfExists(path)
            }
            blockWrites(DesktopPaths.current.preferences()) {
                confirmBackupImport()
                awaitMessage("Не удалось записать настройки. Предыдущие настройки сохранены.")
                if (existed) {
                    assertTrue(damaged.contentEquals(Files.readAllBytes(path)))
                } else {
                    assertTrue(Files.notExists(path))
                }
            }
        }
    }

    @Test
    fun `restoring an unrelated category does not mark unreadable subscriptions as recovered`() {
        val path = DesktopPaths.current.subscriptions()
        Files.createDirectories(path.parent)
        Files.writeString(path, "{broken")
        DesktopBackupArchive.write(
            source,
            DesktopBackupData(DesktopUserPreferences(), emptyList(), categories = setOf(BackupCategory.MASQUE)),
            password(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitMessage(
                "Восстановлено: Профиль и транспорт WARP (MASQUE).",
            )
            assertEquals("{broken", Files.readString(path))
            confirmBackupExport()
            awaitMessage("Не удалось прочитать подписки, поэтому резервная копия не создана.")
        }
        assertEquals("{broken", Files.readString(path))
        assertTrue(Files.notExists(exported))
    }

    @Test
    fun `failed restore recovers the existing token before retry installs a valid catalog selection`() {
        saveLocalFptnToken()
        val tokenStore = DesktopFptnTokenStore()
        val token = checkNotNull(tokenStore.load())
        val original = DesktopUserPreferences(manualEngineId = "FPTN")
        DesktopPreferencesStore().save(original)
        val saved = DesktopUserPreferences(
            lastEngineId = "gfvpn",
            selectedServerId = desktopGfVpnServerOptions().first().id,
        )
        DesktopBackupArchive.write(source, DesktopBackupData(saved, emptyList()), password())
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            blockWrites(DesktopPaths.current.byeDpi()) {
                confirmBackupImport()
                awaitMessage("Не удалось записать настройки. Предыдущие настройки сохранены.")
                assertTrue(Files.notExists(DesktopPaths.current.subscriptions()))
                assertTrue(token.rawToken == tokenStore.load()?.rawToken)
                assertEquals(original, DesktopPreferencesStore().load())
                assertTrue(passwords.single().all { it == '\u0000' })
            }
            confirmBackupImport()
            awaitMessage("Резервная копия восстановлена.")
        }
        assertNull(tokenStore.load())
        assertEquals(saved, DesktopPreferencesStore().load())
        assertEquals(2, passwords.size)
        assertTrue(passwords.last().all { it == '\u0000' })
    }
}
