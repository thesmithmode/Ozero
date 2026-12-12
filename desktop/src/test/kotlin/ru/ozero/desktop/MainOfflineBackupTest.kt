package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import java.io.File
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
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

    @Test
    fun `standalone subscription profile survives restore and encrypted export without a cached group`() {
        val profile = cachedSource("Imported").profiles.first().profileJson
        val metadata = "127.0.0.1:10818\nnode0.example\n"
        val id = "sb-" + MessageDigest.getInstance("SHA-256").digest(metadata.toByteArray())
            .take(24).joinToString("") { "%02x".format(it) }
        val preferences = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = id)
        DesktopBackupArchive.write(source, DesktopBackupData(preferences, emptyList(), profile), password())
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            click("Импортировать настройки из зашифрованной копии")
            awaitMessage("Резервная копия восстановлена.")
            assertEquals(preferences, DesktopPreferencesStore().load())
            click("Экспортировать настройки в зашифрованную копию")
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        val restored = DesktopBackupArchive.read(exported, password())
        assertEquals(preferences, restored.preferences)
        assertEquals(profile, restored.singboxProfileJson)
        assertTrue(restored.subscriptionGroups.isEmpty())
        assertEquals(2, passwords.size)
        assertTrue(passwords.all { chars -> chars.all { it == '\u0000' } })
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
                click("Импортировать настройки из зашифрованной копии")
                awaitMessage(
                    "Импорт прерван, и откат настроек тоже не завершён. " +
                        "Перезапустите приложение и проверьте сохранённые настройки.",
                )
                assertTrue(token.rawToken == tokenStore.load()?.rawToken)
                assertEquals(original, DesktopPreferencesStore().load())
                assertTrue(passwords.single().all { it == '\u0000' })
            }
            click("Импортировать настройки из зашифрованной копии")
            awaitMessage("Резервная копия восстановлена.")
        }
        assertNull(tokenStore.load())
        assertEquals(saved, DesktopPreferencesStore().load())
        assertEquals(2, passwords.size)
        assertTrue(passwords.last().all { it == '\u0000' })
    }
}
