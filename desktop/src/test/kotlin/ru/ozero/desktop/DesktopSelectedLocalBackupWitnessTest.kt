package ru.ozero.desktop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopUserPreferences

@OptIn(ExperimentalTestApi::class)
internal class DesktopSelectedLocalBackupWitnessTest : MainOrchestrationFixture() {
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `CORE backup cannot silently replace a recoverable selected local profile`(selected: Boolean) {
        val profile = if (selected) savedProfile() else null
        val selectionId = profile?.desktopSelectionId()
        DesktopSingboxProfileStore().save(profile)
        DesktopPreferencesStore().save(
            DesktopUserPreferences(
                lastEngineId = if (selected) "singbox" else null,
                selectedServerId = selectionId,
            ),
        )
        val backup = home.resolve("core.ozbk")
        val observed = home.resolve("attempted-core.ozbk")
        val reference = home.resolve("reference-core.ozbk")
        val parked = home.resolve("local-profile.parked")
        val path = DesktopPaths.current.singboxProfile()
        lateinit var result: ExportObservation
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs(backup))) {
            exportCoreOnly()
            awaitMessage(saved)
            assertArchive(backup, profile)
            Files.copy(backup, reference)
            expireReceipt(saved)

            if (selected) Files.move(path, parked)
            try {
                assertNull(DesktopSingboxProfileStore().load())
                assertEquals(selectionId, DesktopPreferencesStore().load().singboxSelectionId)
                confirmBackupExport()
                val receipt = awaitTerminalReceipt()
                result = observeArchive(backup, reference, observed, receipt, profile)
                expireReceipt(receipt)
            } finally {
                if (selected && Files.exists(parked)) Files.move(parked, path)
            }

            confirmBackupExport()
            awaitMessage(saved)
            assertArchive(backup, profile)
            awaitState { !renderedState.desktopBackupBusy }
        }

        // Exercise the same durable local restore used by the app, but with onboarding enabled to
        // avoid changing OS login registration. The original settings here have auto-connect disabled.
        val restored = restoreArchive(observed)
        val repaired = restoreArchive(backup)
        assertTrue(
            repaired.failure == null &&
                repaired.selectionId == selectionId &&
                repaired.localJson == profile?.sourceJson,
            "retry archive must restore the complete original state",
        )
        val restoredOriginal = restored.failure == null &&
            restored.selectionId == selectionId &&
            restored.localJson == profile?.sourceJson
        val honestExport = if (selected) {
            result.receipt == unreadableSingbox && result.previousBytesPreserved
        } else {
            result.saved
        }
        assertTrue(
            honestExport && result.selectedIdInArchive && result.selectedPayloadInArchive && restoredOriginal,
            "receipt=${result.receipt}; previousBytesPreserved=${result.previousBytesPreserved}; " +
                "beforeSha256=${result.beforeSha256}; afterSha256=${result.afterSha256}; " +
                "archiveSelectionMatches=${result.selectedIdInArchive}; " +
                "archivePayloadMatches=${result.selectedPayloadInArchive}; " +
                "restoredOriginal=$restoredOriginal; restoreFailure=${restored.failure}",
        )
    }

    @Test
    fun `CORE backup rejects a readable local profile with the wrong selected identity`() {
        val original = savedProfile()
        val replacement = SingboxDesktopProfile.parse(
            original.sourceJson.replace("proxy.example", "replacement.example"),
        )
        assertNotEquals(original.desktopSelectionId(), replacement.desktopSelectionId())
        val selection = original.desktopSelectionId()
        DesktopSingboxProfileStore().save(original)
        DesktopPreferencesStore().save(DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = selection))
        val archive = home.resolve("core.ozbk")
        app(SettingsDestination.Backup, DesktopAppTestFixture(home, backupDialogLauncher = dialogs(archive))) {
            exportCoreOnly()
            awaitMessage(saved)
            assertArchive(archive, original)
            val before = Files.readAllBytes(archive)
            expireReceipt(saved)

            DesktopSingboxProfileStore().save(replacement)
            try {
                assertEquals(replacement.sourceJson, DesktopSingboxProfileStore().load()?.sourceJson)
                assertEquals(selection, DesktopPreferencesStore().load().singboxSelectionId)
                confirmBackupExport()
                val receipt = awaitTerminalReceipt()
                assertEquals(
                    unreadableSingbox,
                    receipt,
                    "beforeSha256=${digest(before)}; afterSha256=${digest(Files.readAllBytes(archive))}",
                )
                assertArrayEquals(before, Files.readAllBytes(archive))
                assertArchive(archive, original)
                assertEquals(replacement.sourceJson, DesktopSingboxProfileStore().load()?.sourceJson)
                assertEquals(selection, DesktopPreferencesStore().load().singboxSelectionId)
                expireReceipt(receipt)
            } finally {
                DesktopSingboxProfileStore().save(original)
            }
            confirmBackupExport()
            awaitMessage(saved)
            assertArchive(archive, original)
            awaitState { !renderedState.desktopBackupBusy }
        }
        val restored = restoreArchive(archive)
        assertNull(restored.failure)
        assertEquals(selection, restored.selectionId)
        assertEquals(original.sourceJson, restored.localJson)
    }

    private fun savedProfile() = SingboxDesktopProfile.parse(
        """
        {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
         "outbounds":[{"type":"shadowsocks","server":"proxy.example","server_port":443}]}
        """.trimIndent(),
    )

    private fun dialogs(path: Path) = object : DesktopBackupDialogLauncher {
        override fun chooseBackupFile(save: Boolean): File = path.toFile()
        override fun requestPassword(confirm: Boolean) = password()
    }

    private fun password() = "local-backup-test".toCharArray()

    private fun ComposeUiTest.exportCoreOnly() {
        click("Экспортировать настройки")
        awaitMessage("Что бэкапить?")
        click(onNodeWithTag("backup_category_MASQUE"))
        click(onNodeWithTag("backup_category_BYEDPI"))
        click("Продолжить")
    }

    private fun ComposeUiTest.awaitTerminalReceipt(): String {
        val options = listOf(
            saved,
            "Не удалось прочитать сохранённый профиль sing-box, поэтому резервная копия не создана.",
            "Не удалось прочитать сохранённый профиль sing-box.",
            "Не удалось создать резервную копию. Проверьте пароль и место сохранения.",
        )
        awaitState { options.any { onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() } }
        val visible = options.single { onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(visible).assertIsDisplayed()
        return visible
    }

    private fun ComposeUiTest.expireReceipt(receipt: String) {
        mainClock.advanceTimeByFrame()
        waitForIdle()
        mainClock.advanceTimeBy(4_000)
        waitForIdle()
        mainClock.advanceTimeBy(160)
        waitForIdle()
        onNodeWithText(receipt).assertDoesNotExist()
        awaitState { !renderedState.desktopBackupBusy }
    }

    private fun observeArchive(
        backup: Path,
        reference: Path,
        observed: Path,
        receipt: String,
        profile: SingboxDesktopProfile?,
    ): ExportObservation {
        val before = Files.readAllBytes(reference)
        val after = Files.readAllBytes(backup)
        Files.copy(backup, observed)
        val archive = DesktopBackupArchive.read(observed, password())
        assertEquals(setOf(BackupCategory.CORE), archive.categories)
        return ExportObservation(
            saved = receipt == saved,
            previousBytesPreserved = before.contentEquals(after),
            beforeSha256 = digest(before),
            afterSha256 = digest(after),
            selectedIdInArchive = archive.preferences.singboxSelectionId == profile?.desktopSelectionId(),
            selectedPayloadInArchive = archive.localSingboxProfileJson == profile?.sourceJson &&
                archive.singboxProfileJson == profile?.sourceJson,
            receipt = receipt,
        )
    }

    private fun assertArchive(path: Path, profile: SingboxDesktopProfile?) {
        val archive = DesktopBackupArchive.read(path, password())
        assertEquals(setOf(BackupCategory.CORE), archive.categories)
        assertEquals(profile?.desktopSelectionId(), archive.preferences.singboxSelectionId)
        assertEquals(profile?.sourceJson, archive.localSingboxProfileJson)
        assertEquals(profile?.sourceJson, archive.singboxProfileJson)
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private data class ExportObservation(
        val saved: Boolean,
        val previousBytesPreserved: Boolean,
        val beforeSha256: String,
        val afterSha256: String,
        val selectedIdInArchive: Boolean,
        val selectedPayloadInArchive: Boolean,
        val receipt: String,
    )

    private data class RestoreObservation(val selectionId: String?, val localJson: String?, val failure: String?)

    private fun restoreArchive(path: Path): RestoreObservation = DesktopAppTestFixture(home).use { fixture ->
        val state = fixture.contentState()
        val failure = try {
            val archive = DesktopBackupArchive.read(path, password())
            val prepared = state.restoreDesktopBackup(archive, setOf(BackupCategory.CORE), onboardingImport = true)
            state.applyDesktopRestore(prepared)
            null
        } catch (error: Exception) {
            error.javaClass.simpleName
        }
        RestoreObservation(
            DesktopPreferencesStore().load().singboxSelectionId,
            DesktopSingboxProfileStore().load()?.sourceJson,
            failure,
        )
    }

    private val saved = "Зашифрованная резервная копия сохранена."
    private val unreadableSingbox =
        "Не удалось прочитать сохранённый профиль sing-box, поэтому резервная копия не создана."
}
