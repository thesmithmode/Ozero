package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.legacyArchive
import ru.ozero.desktop.settings.versionSixDocument

@OptIn(ExperimentalTestApi::class)
internal class MainBackupTransactionTest : MainAppContentFixture() {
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
        DesktopByeDpiSettingsStore().save(filter)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupExport()
            assertEquals(listOf("save"), dialogs.operations)
            dialogs.path = target
            dialogs.providePassword = false
            confirmBackupExport()
            assertFalse(Files.exists(target))
            assertTrue(dialogs.passwords.isEmpty())

            dialogs.providePassword = true
            dialogs.path = home
            confirmBackupExport()
            awaitMessage("Не удалось создать резервную копию. Проверьте пароль и место сохранения.")
            assertTrue(dialogs.passwords.single().all { it == '\u0000' })
            dialogs.path = target
            confirmBackupExport()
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
        assertEquals(filter, restored.byeDpiSettings)
        val encrypted = Files.readAllBytes(target).toString(Charsets.ISO_8859_1)
        assertFalse(encrypted.contains(group.url))
        assertFalse(encrypted.contains(slot.name))
    }

    @Test
    fun `encrypted FPTN settings restore to the production preference store`() {
        val settings = DesktopUserPreferences(
            fptnBypassMethod = FptnBypassMethod.OBFUSCATION,
            fptnReconnectOnNetworkChange = false,
            fptnReconnectOnIpChange = true,
            fptnMaxReconnectAttempts = 10,
            fptnReconnectPauseSeconds = 1,
            fptnResetServerOnDisconnect = false,
        )
        val password = PASSWORD.toCharArray()
        val encrypted = DesktopBackupArchive.encrypt(DesktopBackupData(settings, emptyList()), password)
        val backup = DesktopBackupArchive.decrypt(encrypted, password)
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val prepared = state.restoreDesktopBackup(backup, BackupCategory.entries.toSet(), onboardingImport = false)
            state.applyDesktopRestore(prepared)
            assertEquals(settings, state.userPreferences)
            assertEquals(settings, DesktopPreferencesStore().load())
        }
    }

    @Test
    fun `legacy import preserves absent stores but an explicitly empty current backup clears them`() {
        val group = cachedSource("Keep subscription")
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                fptnSniDomain = "keep.example", fptnBypassMethod = FptnBypassMethod.OBFUSCATION,
                fptnReconnectOnNetworkChange = false, fptnReconnectOnIpChange = true,
                fptnMaxReconnectAttempts = 7, fptnReconnectPauseSeconds = 4, fptnResetServerOnDisconnect = false,
            ),
        )
        val masque = saveLocalMasqueProfile()
        saveLocalFptnToken()
        val token = DesktopFptnTokenStore().load()?.rawToken
        assertTrue(!token.isNullOrEmpty())
        val filter = DesktopByeDpiSettings(hosts = listOf("keep.example"))
        DesktopByeDpiSettingsStore().save(filter)
        DesktopSubscriptionStore().save(listOf(group))

        val payload = versionSixDocument().put("version", 1).apply {
            val absent = listOf("masqueProfile", "masterDns", "fptnToken", "subscriptionGroups", "byeDpiSettings")
            absent.forEach { remove(it) }
        }
        val archive = DesktopBackupArchive.decrypt(
            legacyArchive(payload.toString(), 1, PASSWORD.toCharArray()),
            PASSWORD.toCharArray(),
        )
        val requested = BackupCategory.entries.toSet()
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val restored = state.restoreDesktopBackup(archive, requested, onboardingImport = false)
            state.applyDesktopRestore(restored)
            val notice = "Восстановлено: Настройки, WARP и sing-box. Нет в файле:"
            assertTrue(restored.message(requested).startsWith(notice))
            assertEquals(listOf(group), state.subscriptionGroups)
            assertEquals(token, state.fptnRawToken)
            assertEquals("keep.example", state.userPreferences.fptnSniDomain)
            assertEquals(FptnBypassMethod.OBFUSCATION, state.userPreferences.fptnBypassMethod)
            assertEquals(false, state.userPreferences.fptnReconnectOnNetworkChange)
            assertEquals(true, state.userPreferences.fptnReconnectOnIpChange)
            assertEquals(7, state.userPreferences.fptnMaxReconnectAttempts)
            assertEquals(4, state.userPreferences.fptnReconnectPauseSeconds)
            assertEquals(false, state.userPreferences.fptnResetServerOnDisconnect)
            assertEquals(listOf(group), DesktopSubscriptionStore().load())
            assertEquals(token, DesktopFptnTokenStore().load()?.rawToken)
            assertEquals(masque.exportJson(), DesktopMasqueProfileStore().load().profile?.exportJson())
            assertEquals(filter, DesktopByeDpiSettingsStore().load())

            val empty = DesktopBackupData(DesktopUserPreferences(), emptyList())
            state.applyDesktopRestore(state.restoreDesktopBackup(empty, requested, onboardingImport = false))
            assertTrue(DesktopSubscriptionStore().load().isEmpty())
            assertNull(DesktopFptnTokenStore().load())
            assertNull(DesktopMasqueProfileStore().load().profile)
            assertEquals(DesktopByeDpiSettings(), DesktopByeDpiSettingsStore().load())
            assertTrue(state.subscriptionGroups.isEmpty())
            assertNull(state.fptnRawToken)
        }
    }

    @Test
    fun `failure in the final store rolls earlier writes back and a retry installs the entire archive`() {
        val originalSlot = localWarpSlot("Original")
        val originalGroup = cachedSource("Before")
        val preferences = DesktopUserPreferences(manualEngineId = "FPTN")
        DesktopPreferencesStore().save(preferences)
        DesktopWarpProfileStore().save(listOf(originalSlot))
        DesktopSubscriptionStore().save(listOf(originalGroup))
        val imported = localWarpSlot("New")
        val backup = DesktopBackupData(
            preferences = DesktopUserPreferences(
                lastEngineId = "warp",
                selectedServerId = "warp-profile-${imported.id}",
                manualEngineId = "WARP",
            ),
            warpProfiles = listOf(imported),
            subscriptionGroups = listOf(cachedSource("After")),
            byeDpiSettings = DesktopByeDpiSettings(hosts = listOf("new.example")),
        )
        val target = home.resolve("restore.ozbk")
        DesktopBackupArchive.write(target, backup, PASSWORD.toCharArray())
        val dialogs = Dialogs(target)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            blockWrites(DesktopPaths.current.byeDpi()) {
                confirmBackupImport()
                awaitMessage("Не удалось записать настройки. Предыдущие настройки сохранены.")
                assertTrue(dialogs.passwords.single().all { it == '\u0000' })
                assertEquals(preferences, DesktopPreferencesStore().load())
                assertEquals(originalSlot.id, DesktopWarpProfileStore().load().single().id)
                assertEquals(listOf(originalGroup), DesktopSubscriptionStore().load())
            }
            confirmBackupImport()
            awaitMessage(RESTORED)
            assertEquals(listOf("open", "unlock", "open", "unlock"), dialogs.operations)
            assertTrue(dialogs.passwords.last().all { it == '\u0000' })
        }
        assertEquals(backup.preferences, DesktopPreferencesStore().load())
        assertEquals(imported.id, DesktopWarpProfileStore().load().single().id)
        assertEquals(backup.subscriptionGroups, DesktopSubscriptionStore().load())
        assertEquals(backup.byeDpiSettings, DesktopByeDpiSettingsStore().load())
    }

    @Test
    fun `interrupted restore replaces the entire interactive workspace with recovery notice`() {
        val target = home.resolve("restore.ozbk")
        val original = DesktopUserPreferences(manualEngineId = "FPTN")
        DesktopPreferencesStore().save(original)
        DesktopBackupArchive.write(
            target, DesktopBackupData(DesktopUserPreferences(manualEngineId = "WARP"), emptyList()),
            PASSWORD.toCharArray(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = Dialogs(target))) {
            DesktopBackupRecoveryJournal().record(
                listOf(DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.PREFERENCES, null)),
            )
            confirmBackupImport()
            awaitMessage("Требуется восстановление настроек")
            onNodeWithTag("backup_recovery_required").assertIsDisplayed()
            assertTrue(onAllNodesWithText("Импортировать настройки").fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText("Экспортировать настройки").fetchSemanticsNodes().isEmpty())
            assertEquals(original, DesktopPreferencesStore().load())
            assertTrue(Files.isRegularFile(DesktopPaths.current.backupRollbackJournal()))
        }
    }

    @Test
    fun `partial restore rolls back selected stores and preserves unrelated data`() {
        val masque = saveLocalMasqueProfile()
        saveLocalFptnToken()
        val originalToken = checkNotNull(DesktopFptnTokenStore().load()).rawToken
        val preferences = DesktopUserPreferences(manualEngineId = "FPTN")
        val slot = localWarpSlot("Original")
        val group = cachedSource("Original")
        DesktopPreferencesStore().save(preferences)
        DesktopWarpProfileStore().save(listOf(slot))
        DesktopSubscriptionStore().save(listOf(group))
        val backup = DesktopBackupData(
            preferences = DesktopUserPreferences(autoConnect = true),
            warpProfiles = emptyList(),
            masqueProfileJson = masque.exportJson(),
            masqueTransport = MasqueTransport.H3.name,
            byeDpiSettings = DesktopByeDpiSettings(hosts = listOf("new.example")),
            categories = setOf(BackupCategory.MASQUE, BackupCategory.BYEDPI),
        )
        val target = home.resolve("partial-restore.ozbk")
        DesktopBackupArchive.write(target, backup, PASSWORD.toCharArray())
        val dialogs = Dialogs(target)
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            blockWrites(DesktopPaths.current.byeDpi()) {
                confirmBackupImport()
                awaitMessage("Не удалось записать настройки. Предыдущие настройки сохранены.")
                val restored = DesktopMasqueProfileStore().load()
                assertEquals(MasqueTransport.H2, restored.transport)
                assertEquals(masque.exportJson(), restored.profile?.exportJson())
                assertEquals(preferences, DesktopPreferencesStore().load())
                assertEquals(slot.id, DesktopWarpProfileStore().load().single().id)
                assertEquals(listOf(group), DesktopSubscriptionStore().load())
                assertEquals(originalToken, DesktopFptnTokenStore().load()?.rawToken)
            }
            confirmBackupImport()
            awaitMessage(
                "Восстановлено: Профиль и транспорт WARP (MASQUE), Параметры и списки ByeDPI.",
            )
        }
        assertEquals(MasqueTransport.H3, DesktopMasqueProfileStore().load().transport)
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
                if (engine == "singbox") {
                    assertEquals(cached.takeIf { selected == cached }, actual.singboxSelectionId)
                    assertEquals(cached.takeIf { selected == cached }, actual.selectedServerId)
                } else {
                    assertNull(actual.selectedServerId)
                }
            }
        }
        assertEquals(cases.size, dialogs.passwords.size)
    }

    @Test
    fun `restore retains a missing pinned singbox selection independently of a valid WARP slot`() {
        val target = home.resolve("pinned-selection.ozbk")
        val dialogs = Dialogs(target)
        val slot = localWarpSlot("Saved")
        val preferences = DesktopUserPreferences(
            lastEngineId = "warp",
            selectedServerId = "warp-profile-${slot.id}",
            singboxSelectionId = "sb-missing",
            singboxPinnedProfileId = "missing",
        )
        val data = DesktopBackupData(preferences = preferences, warpProfiles = listOf(slot))
        DesktopBackupArchive.write(target, data, PASSWORD.toCharArray())
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitState {
                dialogs.passwords.last().all { it == '\u0000' } &&
                    onAllNodesWithText(RESTORED).fetchSemanticsNodes().isNotEmpty()
            }
            val restored = DesktopPreferencesStore().load()
            assertEquals(preferences.selectedServerId, restored.selectedServerId)
            assertEquals(preferences.singboxSelectionId, restored.singboxSelectionId)
            assertEquals(preferences.singboxPinnedProfileId, restored.singboxPinnedProfileId)
        }
    }

    @Test
    fun `restore clears an unpinned missing singbox selection while retaining a valid WARP slot`() {
        val target = home.resolve("missing-selection.ozbk")
        val dialogs = Dialogs(target)
        val slot = localWarpSlot("Saved")
        val preferences = DesktopUserPreferences(
            lastEngineId = "warp",
            selectedServerId = "warp-profile-${slot.id}",
            singboxSelectionId = "sb-missing",
        )
        DesktopBackupArchive.write(
            target, DesktopBackupData(preferences = preferences, warpProfiles = listOf(slot)), PASSWORD.toCharArray(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitState {
                dialogs.passwords.last().all { it == '\u0000' } &&
                    onAllNodesWithText(RESTORED).fetchSemanticsNodes().isNotEmpty()
            }
            val restored = DesktopPreferencesStore().load()
            assertEquals(preferences.selectedServerId, restored.selectedServerId)
            assertNull(restored.singboxSelectionId)
        }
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
            confirmBackupExport()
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
            assertNull(DesktopPreferencesStore().load().fptnServerId)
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
            PASSWORD.toCharArray(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = Dialogs(target))) {
            confirmBackupImport()
            awaitMessage(RESTORED)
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
    fun `selecting a subscription clears the old local profile and switching engines cannot revive it`() {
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
            assertNull(fixture.contentState().profile)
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
            PASSWORD.toCharArray(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = Dialogs(target))) {
            confirmBackupImport()
            awaitMessage(RESTORED)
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
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = Dialogs(target))) {
            confirmBackupExport()
            awaitMessage("Зашифрованная резервная копия сохранена.")
        }
        assertEquals(json, DesktopBackupArchive.read(target, PASSWORD.toCharArray()).localSingboxProfileJson)
        Files.write(DesktopPaths.current.singboxProfile(), byteArrayOf(0xc3.toByte(), 0x28))
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = Dialogs(target))) {
            confirmBackupImport()
            awaitMessage(RESTORED)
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
            PASSWORD.toCharArray(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = Dialogs(target))) {
            confirmBackupImport()
            awaitMessage(RESTORED)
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
            scrollLazy("profile")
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
        val preferences = DesktopUserPreferences(lastEngineId = "warp", selectedServerId = selected)
        DesktopPreferencesStore().save(preferences)
        app(SettingsDestination.Singbox) { fixture ->
            val state = fixture.contentState()
            scrollLazy("subscription:${group.id}")
            singboxText(group.name).assertIsDisplayed()
            assertEquals(preferences, state.userPreferences)
            assertNull(state.profile)
            state.saveSavedSingboxPreview(local)
            assertNull(state.profile)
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
            selectedServerId = original.desktopSelectionId(),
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

    private companion object {
        const val RESTORED = "Резервная копия восстановлена."
        const val PASSWORD = "local-backup-password"
    }
}
