package ru.ozero.desktop

import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal class MainBackupModalRevalidationTest : MainDesktopActionFixture() {
    @Test
    fun `pending rollback blocks current workspace while allowing normal shutdown and restart`() {
        val pending = DesktopPaths.current.backupRollbackJournal()
        val target = home.resolve("restore.ozbk")
        val password = "synthetic-backup-password".toCharArray()
        DesktopBackupArchive.write(target, DesktopBackupData(DesktopUserPreferences(), emptyList()), password.copyOf())
        with(desktop) {
            ui = DesktopAppUiOverrides()
            DesktopBackupRecoveryJournal().record(
                listOf(DesktopBackupRecoveryJournal.Snapshot(DesktopBackupStoreKey.PREFERENCES, null)),
            )
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File = target.toFile()
                override fun requestPassword(confirm: Boolean): CharArray = password
            }
            SwingUtilities.invokeAndWait { importDesktopBackup() }
            awaitUi { desktopBackupRecoveryRequired && !desktopBackupBusy }
            assertTrue(desktopBackupRestoring)
            assertTrue(backupImportBlocked)
            assertTrue(settingsChangeBlocked)
            assertFalse(ui.backupRestoration.get())
            assertTrue(Files.isRegularFile(pending))
            assertArrayEquals(CharArray(password.size), password)
            val outcome = startDesktopEngineAttempt("WARP", false).get(2, TimeUnit.SECONDS)
            assertEquals(DesktopEngineStartOutcome.Rejected, outcome)
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? = error("Blocked workspace opened a dialog")
                override fun requestPassword(confirm: Boolean): CharArray? = error("Blocked workspace opened a dialog")
            }
            importDesktopBackup()
            exportDesktopBackup(setOf(BackupCategory.CORE))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["file", "password"])
    fun `restore rechecks operations started while a dialog is open`(during: String) {
        val password = "temporary".toCharArray()
        val target = home.resolve("missing.ozbk")
        val calls = mutableListOf<String>()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    calls += "file"
                    if (during == "file") refreshingSubscriptionId = "refresh"
                    return target.toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    calls += "password"
                    if (during == "password") refreshingSubscriptionId = "refresh"
                    return password
                }
            }
            importDesktopBackup()
            assertEquals(listOf("file", "password"), calls)
            assertEquals("Перед восстановлением завершите все операции VPN и подписок.", desktopBackupMessage)
            assertFalse(desktopBackupBusy)
            assertFalse(desktopBackupRestoring)
            assertEquals("refresh", refreshingSubscriptionId)
            assertArrayEquals(CharArray(password.size), password)
            assertFalse(Files.exists(target))
            refreshingSubscriptionId = null
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    calls += "retry"
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password")
            }
            importDesktopBackup()
            assertEquals("retry", calls.last())
        }
    }

    @Test
    fun `export cannot take ownership from an operation begun during password entry`() {
        val password = "temporary".toCharArray()
        val target = home.resolve("missing.ozbk")
        with(desktop) {
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File {
                    assertTrue(save)
                    return target.toFile()
                }

                override fun requestPassword(confirm: Boolean): CharArray {
                    assertTrue(confirm)
                    desktopBackupBusy = true
                    return password
                }
            }
            exportDesktopBackup(setOf(BackupCategory.BYEDPI))
            assertTrue(desktopBackupBusy)
            assertFalse(desktopBackupRestoring)
            assertArrayEquals(CharArray(password.size), password)
            assertFalse(Files.exists(target))
            desktopBackupBusy = false
        }
    }

    @Test
    fun `Core export waits for subscription generation but unrelated export remains available`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            var dialogs = 0
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    assertTrue(save)
                    dialogs++
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password")
            }
            SwingUtilities.invokeAndWait {
                refreshingSubscriptionId = "fixture-refresh"
                try {
                    exportDesktopBackup(setOf(BackupCategory.CORE))
                    assertEquals(0, dialogs)
                    assertTrue(desktopBackupMessage.orEmpty().contains("подписок"))
                    exportDesktopBackup(setOf(BackupCategory.BYEDPI))
                    assertEquals(1, dialogs)
                } finally {
                    refreshingSubscriptionId = null
                }
                subscriptionCatalogCommitting = true
                try {
                    exportDesktopBackup(setOf(BackupCategory.CORE))
                    assertEquals(1, dialogs)
                } finally {
                    subscriptionCatalogCommitting = false
                }
                exportDesktopBackup(setOf(BackupCategory.CORE))
                assertEquals(2, dialogs)
            }
        }
    }

    @Test
    fun `Core export rechecks subscription generation after modal and retains the previous archive`() {
        val password = "synthetic-backup-password".toCharArray()
        val target = home.resolve("generation.ozbk")
        DesktopBackupArchive.write(target, DesktopBackupData(DesktopUserPreferences(), emptyList()), password.copyOf())
        val previous = Files.readAllBytes(target)
        val original = cachedSource("Original fixture")
        val replacement = original.copy(
            profiles = cachedSource("Refreshed fixture", 1).profiles.map {
                val changed = it.profileJson.replace("node", "fresh-node")
                it.copy(id = DesktopSubscriptionStore.profileId(original.id, changed), profileJson = changed)
            },
        )
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            subscriptionGroups = listOf(original)
            subscriptionStore.save(subscriptionGroups)
            val originalSelection = userPreferences.copy(
                lastEngineId = SINGBOX_ENGINE_ID,
                selectedServerId = "sb-${original.profiles.first().id}",
                singboxAutoSelect = false,
            )
            preferencesStore.save(originalSelection)
            userPreferences = originalSelection
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File = target.toFile()

                override fun requestPassword(confirm: Boolean): CharArray {
                    // The catalogue is durable, while the selected endpoint still belongs to the old generation.
                    subscriptionCatalogCommitting = true
                    subscriptionStore.save(listOf(replacement))
                    subscriptionGroups = listOf(replacement)
                    return password
                }
            }
            try {
                SwingUtilities.invokeAndWait { exportDesktopBackup(setOf(BackupCategory.CORE)) }
                awaitUi { !desktopBackupBusy }
                assertTrue(desktopBackupMessage.orEmpty().contains("подписок"))
                assertArrayEquals(previous, Files.readAllBytes(target))
                assertArrayEquals(CharArray(password.size), password)
                assertTrue(subscriptionCatalogCommitting)
            } finally {
                subscriptionCatalogCommitting = false
            }
            val stable = originalSelection.copy(singboxSelectionId = "sb-${replacement.profiles.first().id}")
            preferencesStore.save(stable)
            userPreferences = stable
            val retryPassword = "synthetic-backup-password".toCharArray()
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File = target.toFile()
                override fun requestPassword(confirm: Boolean): CharArray = retryPassword
            }
            SwingUtilities.invokeAndWait { exportDesktopBackup(setOf(BackupCategory.CORE)) }
            awaitUi { !desktopBackupBusy }
            val restored = DesktopBackupArchive.read(target, "synthetic-backup-password".toCharArray())
            assertEquals(stable.singboxSelectionId, restored.preferences.singboxSelectionId)
            assertEquals(listOf(replacement), restored.subscriptionGroups)
            assertArrayEquals(CharArray(retryPassword.size), retryPassword)
        }
    }

    @Test
    fun `catalog write cannot begin during backup export and resumes after completion`() {
        val group = cachedSource("Fixture catalog")
        with(desktop) {
            SwingUtilities.invokeAndWait {
                subscriptionGroups = listOf(group)
                subscriptionStore.save(subscriptionGroups)
                val original = checkNotNull(subscriptionStore.snapshot())
                val queued = toggleSubscriptionAutoUpdate
                desktopBackupBusy = true
                try {
                    queued(group.id, !group.autoUpdate)
                    assertEquals(listOf(group), subscriptionGroups)
                    assertArrayEquals(original, subscriptionStore.snapshot())
                } finally {
                    desktopBackupBusy = false
                }
                queued(group.id, !group.autoUpdate)
                assertEquals(listOf(group.copy(autoUpdate = !group.autoUpdate)), subscriptionStore.load())
                assertEquals(subscriptionGroups, subscriptionStore.load())
            }
        }
    }

    @Test
    fun `Core export waits for a pending profile operation without starting it`() {
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            var dialogs = 0
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    dialogs++
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password")
            }
            SwingUtilities.invokeAndWait {
                val pendingOwners = listOf<(Job?) -> Unit>(
                    { warpProfileImportJob = it },
                    { fptnTokenImportJob = it },
                    { singboxProfileImportJob = it },
                    { warpRegistrationJob = it },
                )
                for (owner in pendingOwners) {
                    val job = Job()
                    owner(job)
                    try {
                        exportDesktopBackup(setOf(BackupCategory.CORE))
                        assertEquals(0, dialogs)
                        assertTrue(desktopBackupMessage.orEmpty().contains("профилей"))
                        assertTrue(job.isActive)
                    } finally {
                        owner(null)
                        job.cancel()
                    }
                }
                warpRegistrationInProgress = true
                try {
                    exportDesktopBackup(setOf(BackupCategory.CORE))
                    assertEquals(0, dialogs)
                    exportDesktopBackup(setOf(BackupCategory.BYEDPI))
                    assertEquals(1, dialogs)
                } finally {
                    warpRegistrationInProgress = false
                }
                exportDesktopBackup(setOf(BackupCategory.CORE))
                assertEquals(2, dialogs)
            }
        }
    }

    @Test
    fun `queued profile deletion cannot invalidate the saved Core selection during export`() {
        val selected = localWarpSlot("Selected fixture")
        val remaining = localWarpSlot("Remaining fixture")
        with(desktop) {
            SwingUtilities.invokeAndWait {
                warpProfiles = listOf(selected, remaining)
                warpProfileStore.save(warpProfiles)
                preferredWarpProfileId = selected.id
                userPreferences = userPreferences.copy(
                    lastEngineId = WARP_ENGINE_ID,
                    selectedServerId = WARP_PROFILE_ID_PREFIX + selected.id,
                )
                preferencesStore.save(userPreferences)
                val profiles = checkNotNull(warpProfileStore.snapshot())
                val preferences = checkNotNull(preferencesStore.snapshot())
                val queued = deleteWarpProfile
                desktopBackupBusy = true
                try {
                    queued(selected.id)
                    assertArrayEquals(profiles, warpProfileStore.snapshot())
                    assertArrayEquals(preferences, preferencesStore.snapshot())
                    assertEquals(selected.id, preferredWarpProfileId)
                } finally {
                    desktopBackupBusy = false
                }
                queued(selected.id)
                assertEquals(listOf(remaining.id), warpProfileStore.load().map { it.id })
                assertEquals(WARP_PROFILE_ID_PREFIX + remaining.id, preferencesStore.load().selectedServerId)
            }
        }
    }

    @Test
    fun `queued FPTN form changes cannot replace stored backup source during export`() {
        fun fixtureToken(host: String): String {
            val json = """
                {"version":1,"username":"fixture","password":"synthetic-password","servers":[
                  {"name":"Fixture","host":"$host","port":443}
                ]}
            """.trimIndent()
            return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray())
        }
        val original = fixtureToken("original.example")
        val replacement = fixtureToken("replacement.example")
        with(desktop) {
            SwingUtilities.invokeAndWait {
                assertTrue(saveFptnTokenText(original))
                userPreferences = userPreferences.copy(fptnSniDomain = "saved.example")
                preferencesStore.save(userPreferences)
                fptnSni = "saved.example"
                fptnSniDraft = "draft.example"
                val tokenBytes = checkNotNull(fptnTokenStore.snapshot())
                val preferenceBytes = checkNotNull(preferencesStore.snapshot())
                val queuedSni = saveFptnSni
                desktopBackupBusy = true
                try {
                    assertFalse(saveFptnTokenText(replacement))
                    queuedSni()
                    assertArrayEquals(tokenBytes, fptnTokenStore.snapshot())
                    assertArrayEquals(preferenceBytes, preferencesStore.snapshot())
                    assertEquals(original, fptnRawToken)
                    assertEquals("saved.example", fptnSni)
                    assertEquals("draft.example", fptnSniDraft)
                } finally {
                    desktopBackupBusy = false
                }
                assertTrue(saveFptnTokenText(replacement))
                queuedSni()
                assertEquals(replacement, fptnTokenStore.load()?.rawToken)
                assertEquals("draft.example", preferencesStore.load().fptnSniDomain)
            }
        }
    }
}
