package ru.ozero.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import java.nio.file.Files
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopByeDpiHostsMode
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.legacyArchive
import ru.ozero.desktop.settings.versionSixDocument
import ru.ozero.enginefptn.FptnBypassMethod

@OptIn(ExperimentalTestApi::class)
internal class MainBackupTransactionTest : MainAppContentFixture() {
    @Test
    fun `restore preserves an imported xhttp selection without parsing it as singbox`() {
        val bean = ru.ozero.singboxfmt.V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val profile = ru.ozero.desktop.settings.DesktopSubscriptionProfile.importedXhttp("group", "Node", bean)
        val group = ru.ozero.desktop.settings.DesktopSubscriptionGroup(
            id = "group", name = "Group", url = "https://example.test/sub", profiles = listOf(profile),
        )
        val selection = "sb-${profile.id}"
        val target = home.resolve("xhttp-selection.ozbk")
        val dialogs = MainBackupTestDialogs(target)
        val preferences = DesktopUserPreferences(
            lastEngineId = "singbox", selectedServerId = selection, singboxSelectionId = selection,
        )
        DesktopBackupArchive.write(
            target,
            DesktopBackupData(
                preferences = preferences,
                warpProfiles = emptyList(),
                subscriptionGroups = listOf(group),
            ),
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitState { onAllNodesWithText(MAIN_BACKUP_RESTORED).fetchSemanticsNodes().isNotEmpty() }
            val restored = DesktopPreferencesStore().load()
            assertEquals(selection, restored.singboxSelectionId)
            assertEquals(selection, restored.selectedServerId)
        }
    }

    @Test
    fun `export cancellation and write failure release the UI before encrypted retry with cached settings`() {
        val target = home.resolve("export.ozbk")
        val dialogs = MainBackupTestDialogs(null)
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

        val restored = DesktopBackupArchive.read(target, MAIN_BACKUP_PASSWORD.toCharArray())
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
        val password = MAIN_BACKUP_PASSWORD.toCharArray()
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
        saveLocalFptnToken()
        val savedToken = checkNotNull(DesktopFptnTokenStore().load())
        val token = savedToken.rawToken
        assertTrue(token.isNotEmpty())
        val serverId = FptnDesktopServerSelection.serverId(savedToken.token.servers.single())
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                fptnSniDomain = "keep.example", fptnBypassMethod = FptnBypassMethod.OBFUSCATION,
                fptnReconnectOnNetworkChange = false, fptnReconnectOnIpChange = true,
                fptnMaxReconnectAttempts = 7, fptnReconnectPauseSeconds = 4, fptnResetServerOnDisconnect = false,
                fptnServerId = serverId,
            ),
        )
        val masque = saveLocalMasqueProfile()
        val filter = DesktopByeDpiSettings(hosts = listOf("keep.example"))
        DesktopByeDpiSettingsStore().save(filter)
        DesktopSubscriptionStore().save(listOf(group))

        val payload = versionSixDocument().put("version", 1).apply {
            val absent = listOf("masqueProfile", "masterDns", "fptnToken", "subscriptionGroups", "byeDpiSettings")
            absent.forEach { remove(it) }
        }
        val archive = DesktopBackupArchive.decrypt(
            legacyArchive(payload.toString(), 1, MAIN_BACKUP_PASSWORD.toCharArray()),
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )
        val requested = BackupCategory.entries.toSet()
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val restored = state.restoreDesktopBackup(archive, requested, onboardingImport = false)
            state.applyDesktopRestore(restored)
            val notice = "Восстановлено: Настройки, WARP и sing-box. Нет в файле:"
            assertTrue(restored.summary(requested).render("ru").startsWith(notice))
            assertEquals(listOf(group), state.subscriptionGroups)
            assertEquals(token, state.fptnRawToken)
            assertEquals("keep.example", state.userPreferences.fptnSniDomain)
            assertEquals(FptnBypassMethod.OBFUSCATION, state.userPreferences.fptnBypassMethod)
            assertEquals(false, state.userPreferences.fptnReconnectOnNetworkChange)
            assertEquals(true, state.userPreferences.fptnReconnectOnIpChange)
            assertEquals(7, state.userPreferences.fptnMaxReconnectAttempts)
            assertEquals(4, state.userPreferences.fptnReconnectPauseSeconds)
            assertEquals(false, state.userPreferences.fptnResetServerOnDisconnect)
            assertEquals(serverId, state.userPreferences.fptnServerId)
            assertEquals(serverId, DesktopPreferencesStore().load().fptnServerId)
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
            assertNull(state.userPreferences.fptnServerId)
            assertNull(DesktopPreferencesStore().load().fptnServerId)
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
        DesktopBackupArchive.write(target, backup, MAIN_BACKUP_PASSWORD.toCharArray())
        val dialogs = MainBackupTestDialogs(target)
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
            awaitMessage(MAIN_BACKUP_RESTORED)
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
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )
        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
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
        DesktopBackupArchive.write(target, backup, MAIN_BACKUP_PASSWORD.toCharArray())
        val dialogs = MainBackupTestDialogs(target)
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
        val dialogs = MainBackupTestDialogs(target)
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
                DesktopBackupArchive.write(target, data, MAIN_BACKUP_PASSWORD.toCharArray())
                confirmBackupImport()
                awaitState {
                    dialogs.passwords.last().all { it == '\u0000' } &&
                        onAllNodesWithText(MAIN_BACKUP_RESTORED).fetchSemanticsNodes().isNotEmpty()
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
        val dialogs = MainBackupTestDialogs(target)
        val slot = localWarpSlot("Saved")
        val preferences = DesktopUserPreferences(
            lastEngineId = "warp",
            selectedServerId = "warp-profile-${slot.id}",
            singboxSelectionId = "sb-missing",
            singboxPinnedProfileId = "missing",
        )
        val data = DesktopBackupData(preferences = preferences, warpProfiles = listOf(slot))
        DesktopBackupArchive.write(target, data, MAIN_BACKUP_PASSWORD.toCharArray())
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitState {
                dialogs.passwords.last().all { it == '\u0000' } &&
                    onAllNodesWithText(MAIN_BACKUP_RESTORED).fetchSemanticsNodes().isNotEmpty()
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
        val dialogs = MainBackupTestDialogs(target)
        val slot = localWarpSlot("Saved")
        val preferences = DesktopUserPreferences(
            lastEngineId = "warp",
            selectedServerId = "warp-profile-${slot.id}",
            singboxSelectionId = "sb-missing",
        )
        DesktopBackupArchive.write(
            target,
            DesktopBackupData(preferences = preferences, warpProfiles = listOf(slot)),
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs)) {
            confirmBackupImport()
            awaitState {
                dialogs.passwords.last().all { it == '\u0000' } &&
                    onAllNodesWithText(MAIN_BACKUP_RESTORED).fetchSemanticsNodes().isNotEmpty()
            }
            val restored = DesktopPreferencesStore().load()
            assertEquals(preferences.selectedServerId, restored.selectedServerId)
            assertNull(restored.singboxSelectionId)
        }
    }

    @Test
    fun `encrypted round trip restores MASQUE transport and resolves the FPTN server from the recovered token`() {
        val target = home.resolve("engines.ozbk")
        val dialogs = MainBackupTestDialogs(target)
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
            awaitMessage(MAIN_BACKUP_RESTORED)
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
            MAIN_BACKUP_PASSWORD.toCharArray(),
        )

        app(
            SettingsDestination.Backup,
            DesktopAppTestFixture(home, backupDialogLauncher = MainBackupTestDialogs(target)),
        ) {
            confirmBackupImport()
            awaitMessage(MAIN_BACKUP_RESTORED)
            assertEquals(secondId, DesktopPreferencesStore().load().fptnServerId)
            assertEquals(token, DesktopFptnTokenStore().load()?.rawToken)
        }
    }
}
