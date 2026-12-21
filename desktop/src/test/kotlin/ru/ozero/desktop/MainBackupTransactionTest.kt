package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
import ru.ozero.desktop.settings.DesktopMasterDnsConfigStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore

@OptIn(ExperimentalTestApi::class)
internal class MainBackupTransactionTest : MainOrchestrationFixture() {
    private class Dialogs(var path: Path?, var providePassword: Boolean = true) : DesktopBackupDialogLauncher {
        val operations = mutableListOf<String>()
        val passwords = mutableListOf<CharArray>()

        override fun chooseBackupFile(save: Boolean): File? {
            operations += if (save) "save" else "open"
            return path?.toFile()
        }

        override fun requestPassword(confirm: Boolean): CharArray? {
            operations += if (confirm) "confirm" else "unlock"
            return if (providePassword) PASSWORD.toCharArray().also(passwords::add) else null
        }
    }

    @Test
    fun `export cancellation and write failure release the UI before encrypted retry with cached settings`() {
        val target = home.resolve("export.ozbk")
        val dialogs = Dialogs(null)
        val slot = localWarpSlot("Archive slot")
        val group = cachedSource("Archive source")
        val dns = DesktopMasterDnsConfig("[client]", listOf("192.0.2.1"))
        val filter = DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.BLACKLIST, hosts = listOf("test.example"))
        val preferences = DesktopUserPreferences(
            manualEngineId = "SINGBOX",
            lastEngineId = "singbox",
            selectedServerId = "sb-${group.profiles.first().id}",
            singboxChainProfileIds = listOf(group.profiles.last().id),
        )
        DesktopPreferencesStore().save(preferences)
        DesktopWarpProfileStore().save(listOf(slot))
        DesktopSubscriptionStore().save(listOf(group))
        DesktopMasterDnsConfigStore().save(dns)
        DesktopByeDpiSettingsStore().save(filter)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            click(EXPORT)
            assertEquals(listOf("save"), dialogs.operations)
            dialogs.path = target
            dialogs.providePassword = false
            click(EXPORT)
            assertFalse(Files.exists(target))
            assertTrue(dialogs.passwords.isEmpty())

            dialogs.providePassword = true
            dialogs.path = home
            click(EXPORT)
            awaitMessage("Не удалось создать резервную копию. Проверьте пароль и место сохранения.")
            assertTrue(dialogs.passwords.single().all { it == '\u0000' })
            dialogs.path = target
            click(EXPORT)
            awaitMessage("Зашифрованная резервная копия сохранена.")
            assertEquals(listOf("save", "save", "confirm", "save", "confirm", "save", "confirm"), dialogs.operations)
            assertEquals(2, dialogs.passwords.size)
            assertTrue(dialogs.passwords.all { password -> password.all { it == '\u0000' } })
        }

        val restored = DesktopBackupArchive.read(target, PASSWORD.toCharArray())
        assertEquals(preferences, restored.preferences)
        assertEquals(slot.id, restored.warpProfiles.single().id)
        assertEquals(group.profiles.first().profileJson, restored.singboxProfileJson)
        assertEquals(listOf(group), restored.subscriptionGroups)
        assertEquals(dns.configToml, restored.masterDnsConfigToml)
        assertEquals(dns.resolvers, restored.masterDnsResolvers)
        assertEquals(filter, restored.byeDpiSettings)
        val encrypted = Files.readAllBytes(target).toString(Charsets.ISO_8859_1)
        assertFalse(encrypted.contains(group.url))
        assertFalse(encrypted.contains(slot.name))
    }

    @Test
    fun `failure in the final store rolls earlier writes back and a retry installs the entire archive`() {
        val originalSlot = localWarpSlot("Original")
        val originalGroup = cachedSource("Before")
        val preferences = DesktopUserPreferences(manualEngineId = "FPTN")
        val dns = DesktopMasterDnsConfig("[old]", listOf("192.0.2.8"))
        DesktopPreferencesStore().save(preferences)
        DesktopWarpProfileStore().save(listOf(originalSlot))
        DesktopSubscriptionStore().save(listOf(originalGroup))
        DesktopMasterDnsConfigStore().save(dns)
        val imported = localWarpSlot("New")
        val backup = DesktopBackupData(
            preferences = DesktopUserPreferences(
                lastEngineId = "warp",
                selectedServerId = "warp-profile-${imported.id}",
                manualEngineId = "WARP",
            ),
            warpProfiles = listOf(imported),
            subscriptionGroups = listOf(cachedSource("After")),
            masterDnsConfigToml = "[new]",
            masterDnsResolvers = listOf("192.0.2.9"),
            byeDpiSettings = DesktopByeDpiSettings(hosts = listOf("new.example")),
        )
        val target = home.resolve("restore.ozbk")
        DesktopBackupArchive.write(target, backup, PASSWORD.toCharArray())
        val dialogs = Dialogs(target)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            blockWrites(DesktopPaths.current.byeDpi()) {
                confirmBackupImport()
                awaitMessage(
                    "Импорт прерван, и откат настроек тоже не завершён. " +
                        "Перезапустите приложение и проверьте сохранённые настройки.",
                )
                assertTrue(dialogs.passwords.single().all { it == '\u0000' })
                assertEquals(preferences, DesktopPreferencesStore().load())
                assertEquals(originalSlot.id, DesktopWarpProfileStore().load().single().id)
                assertEquals(listOf(originalGroup), DesktopSubscriptionStore().load())
                assertEquals(dns, DesktopMasterDnsConfigStore().load())
            }
            confirmBackupImport()
            awaitMessage(RESTORED)
            assertEquals(listOf("open", "unlock", "open", "unlock"), dialogs.operations)
            assertTrue(dialogs.passwords.last().all { it == '\u0000' })
        }
        assertEquals(backup.preferences, DesktopPreferencesStore().load())
        assertEquals(imported.id, DesktopWarpProfileStore().load().single().id)
        assertEquals(backup.subscriptionGroups, DesktopSubscriptionStore().load())
        assertEquals(backup.masterDnsResolvers, DesktopMasterDnsConfigStore().load().resolvers)
        assertEquals(backup.byeDpiSettings, DesktopByeDpiSettingsStore().load())
    }

    @Test
    fun `partial restore rolls back selected stores and preserves unrelated data`() {
        val masque = saveLocalMasqueProfile()
        saveLocalFptnToken()
        val originalToken = checkNotNull(DesktopFptnTokenStore().load()).rawToken
        val preferences = DesktopUserPreferences(manualEngineId = "FPTN")
        val slot = localWarpSlot("Original")
        val group = cachedSource("Original")
        val dns = DesktopMasterDnsConfig("[old]", listOf("192.0.2.8"))
        DesktopPreferencesStore().save(preferences)
        DesktopWarpProfileStore().save(listOf(slot))
        DesktopSubscriptionStore().save(listOf(group))
        DesktopMasterDnsConfigStore().save(dns)
        val backup = DesktopBackupData(
            preferences = DesktopUserPreferences(autoConnect = true),
            warpProfiles = emptyList(),
            masqueProfileJson = masque.exportJson(),
            masqueTransport = MasqueTransport.H3.name,
            masterDnsConfigToml = "[new]",
            masterDnsResolvers = listOf("192.0.2.9"),
            byeDpiSettings = DesktopByeDpiSettings(hosts = listOf("new.example")),
            categories = setOf(BackupCategory.MASQUE, BackupCategory.MASTER_DNS, BackupCategory.BYEDPI),
        )
        val target = home.resolve("partial-restore.ozbk")
        DesktopBackupArchive.write(target, backup, PASSWORD.toCharArray())
        val dialogs = Dialogs(target)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            blockWrites(DesktopPaths.current.byeDpi()) {
                confirmBackupImport()
                awaitMessage(
                    "Импорт прерван, и откат настроек тоже не завершён. " +
                        "Перезапустите приложение и проверьте сохранённые настройки.",
                )
                val restored = DesktopMasqueProfileStore().load()
                assertEquals(MasqueTransport.H2, restored.transport)
                assertEquals(masque.exportJson(), restored.profile?.exportJson())
                assertEquals(dns, DesktopMasterDnsConfigStore().load())
                assertEquals(preferences, DesktopPreferencesStore().load())
                assertEquals(slot.id, DesktopWarpProfileStore().load().single().id)
                assertEquals(listOf(group), DesktopSubscriptionStore().load())
                assertEquals(originalToken, DesktopFptnTokenStore().load()?.rawToken)
            }
            confirmBackupImport()
            awaitMessage(RESTORED)
        }
        assertEquals(MasqueTransport.H3, DesktopMasqueProfileStore().load().transport)
        assertEquals(backup.masterDnsResolvers, DesktopMasterDnsConfigStore().load().resolvers)
        assertEquals(backup.byeDpiSettings, DesktopByeDpiSettingsStore().load())
        assertEquals(preferences, DesktopPreferencesStore().load())
        assertEquals(slot.id, DesktopWarpProfileStore().load().single().id)
        assertEquals(listOf(group), DesktopSubscriptionStore().load())
        assertEquals(originalToken, DesktopFptnTokenStore().load()?.rawToken)
        assertTrue(dialogs.passwords.all { password -> password.all { it == '\u0000' } })
    }

    @Test
    fun `restore discards orphaned selections but preserves a cached subscription identity`() {
        val target = home.resolve("selection.ozbk")
        val dialogs = Dialogs(target)
        val group = cachedSource("Saved")
        val cached = "sb-${group.profiles.first().id}"
        val cases = listOf(
            "warp" to "warp-profile-missing",
            "gfvpn" to "unknown-region",
            "singbox" to "sb-missing",
            "singbox" to cached,
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            for ((engine, selected) in cases) {
                val data = DesktopBackupData(
                    preferences = DesktopUserPreferences(lastEngineId = engine, selectedServerId = selected),
                    warpProfiles = listOf(localWarpSlot("Offline")),
                    subscriptionGroups = listOf(group),
                )
                DesktopBackupArchive.write(target, data, PASSWORD.toCharArray())
                confirmBackupImport()
                awaitState {
                    dialogs.passwords.last().all { it == '\u0000' } &&
                        onAllNodesWithText(RESTORED).fetchSemanticsNodes().isNotEmpty()
                }
                val actual = DesktopPreferencesStore().load()
                assertEquals(engine, actual.lastEngineId)
                if (selected == cached) {
                    assertEquals(cached, actual.selectedServerId)
                } else {
                    assertNull(actual.selectedServerId)
                }
            }
        }
        assertEquals(cases.size, dialogs.passwords.size)
    }

    @Test
    fun `encrypted round trip restores MASQUE transport and resolves the FPTN server from the recovered token`() {
        val target = home.resolve("engines.ozbk")
        val dialogs = Dialogs(target)
        val masque = saveLocalMasqueProfile()
        saveLocalFptnToken()
        val tokens = DesktopFptnTokenStore()
        val saved = checkNotNull(tokens.load())
        val profiles = DesktopMasqueProfileStore()
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            click(EXPORT)
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        profiles.clear()
        tokens.clear()
        DesktopPreferencesStore().save(DesktopUserPreferences(fptnServerId = "fptn-" + "0".repeat(64)))
        assertNull(profiles.load().profile)
        assertNull(tokens.load())
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitMessage(RESTORED)
            val restored = profiles.load()
            assertEquals(MasqueTransport.H2, restored.transport)
            assertEquals(masque.exportJson(), restored.profile?.exportJson())
            assertEquals(saved.rawToken, tokens.load()?.rawToken)
            assertEquals(
                FptnDesktopServerSelection.serverId(saved.token.servers.single()),
                DesktopPreferencesStore().load().fptnServerId,
            )
        }
        assertEquals(listOf("save", "confirm", "open", "unlock"), dialogs.operations)
        assertTrue(dialogs.passwords.all { password -> password.all { it == '\u0000' } })
    }

    @Test
    fun `restore preserves the archived FPTN selection when the current selection differs`() {
        val payload = """
            {"version":1,"username":"user","password":"synthetic-secret","servers":[
              {"name":"First","host":"first.example","port":443},
              {"name":"Second","host":"second.example","port":8443}
            ]}
        """.trimIndent()
        val token = "fptn:${Base64.getEncoder().encodeToString(payload.toByteArray())}"
        val servers = DesktopFptnTokenStore().save(token).token.servers
        val firstId = FptnDesktopServerSelection.serverId(servers.first())
        val secondId = FptnDesktopServerSelection.serverId(servers.last())
        DesktopPreferencesStore().save(DesktopUserPreferences(fptnServerId = firstId))
        val target = home.resolve("selection.ozbk")
        DesktopBackupArchive.write(
            target,
            DesktopBackupData(
                preferences = DesktopUserPreferences(fptnServerId = secondId),
                warpProfiles = emptyList(),
                fptnToken = token,
            ),
            PASSWORD.toCharArray(),
        )

        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = Dialogs(target))) {
            confirmBackupImport()
            awaitMessage(RESTORED)
            assertEquals(secondId, DesktopPreferencesStore().load().fptnServerId)
            assertEquals(token, DesktopFptnTokenStore().load()?.rawToken)
        }
    }

    private companion object {
        const val EXPORT = "Экспортировать настройки в зашифрованную копию"
        const val RESTORED = "Резервная копия восстановлена."
        const val PASSWORD = "local-backup-password"
    }
}
