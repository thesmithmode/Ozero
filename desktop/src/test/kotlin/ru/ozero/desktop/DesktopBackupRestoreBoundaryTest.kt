package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingPresets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class DesktopBackupRestoreBoundaryTest : MainOrchestrationFixture() {
    private val core = setOf(BackupCategory.CORE)
    private val archive = DesktopBackupData(DesktopUserPreferences(), emptyList())

    @Test
    fun `legacy core with FPTN but without subscriptions reports the actual restored fields`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val legacy = archive.copy(containsSubscriptionSection = false, containsFptnTokenSection = true)
            val restored = state.restoreDesktopBackup(legacy, core, onboardingImport = true)
            assertEquals(
                "Восстановлено: Настройки, WARP, FPTN и sing-box.",
                restored.summary(core).render("ru"),
            )
            assertEquals(
                "Восстановлено: Настройки, WARP, FPTN и sing-box. Нет в файле: " +
                    "Профиль и транспорт WARP (MASQUE), Параметры и списки ByeDPI.",
                restored.summary(BackupCategory.standard).render("ru"),
            )
            assertEquals(
                "Restored: Settings, WARP, FPTN and sing-box. Missing from the file: " +
                    "WARP (MASQUE) profile and transport, ByeDPI settings and lists.",
                restored.summary(BackupCategory.standard).render("en"),
            )
        }
    }

    @Test
    fun `invalid selected token fails before any preference writes and unselected token is ignored`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            val previous = DesktopUserPreferences(ipv6Enabled = true)
            state.preferencesStore.save(previous)
            for (token in listOf("fptn:%%%", "https://example.invalid")) {
                val bad = archive.copy(fptnToken = token)
                assertThrows(IllegalArgumentException::class.java) {
                    state.restoreDesktopBackup(bad, core, onboardingImport = true)
                }
                assertEquals(previous, state.preferencesStore.load())
                state.restoreDesktopBackup(bad, setOf(BackupCategory.BYEDPI), onboardingImport = true)
                assertEquals(previous, state.preferencesStore.load())
            }
        }
    }

    @Test
    fun `grouped routes round trip while legacy or partial restores preserve local policy`() {
        val rules = RoutingPresets.fullTunnel().copy(
            privateDirect = false,
            groups = listOf(
                RoutingGroup(
                    id = "blocked-ads",
                    name = "Ads",
                    enabled = true,
                    action = RoutingGroupAction.Block,
                    sources = RoutingGroupSources(domainSuffixes = listOf("ads.example")),
                ),
            ),
        )
        val file = home.resolve("routing.ozbk")
        val password = "exchange-passphrase".toCharArray()
        DesktopBackupArchive.write(file, archive.copy(routingConfig = rules), password)
        val fromDisk = DesktopBackupArchive.read(file, password)
        assertEquals(rules, fromDisk.routingConfig)
        val store = DesktopRoutingPolicyStore(home.resolve("recipient").resolve("policy.json"))
        DesktopAppTestFixture(home, routingPolicyStore = store).use { fixture ->
            val state = fixture.contentState()
            state.applyDesktopRestore(state.restoreDesktopBackup(fromDisk, core, onboardingImport = true))
            assertEquals(rules, state.routingPolicyStore.backupConfig())
            assertEquals(rules, state.routingEditor.config)
            state.restoreDesktopBackup(archive, core, onboardingImport = true)
            state.restoreDesktopBackup(fromDisk, setOf(BackupCategory.MASQUE), onboardingImport = true)
            assertEquals(rules, state.routingPolicyStore.backupConfig())
        }
        DesktopBackupArchive.write(
            file,
            archive.copy(routingConfig = rules, categories = setOf(BackupCategory.BYEDPI)),
            password,
        )
        assertNull(DesktopBackupArchive.read(file, password).routingConfig)
        password.fill('\u0000')
    }

    @Test
    fun `late write failures roll routing back to the original bytes or an absent file`() {
        val path = home.resolve("routing-payload.json")
        val store = DesktopRoutingPolicyStore(path)
        assertNull(store.backupConfig())
        for (prior in listOf(null, """{"legacy":"preserve these exact bytes"}""".toByteArray())) {
            if (prior != null) Files.write(path, prior)
            assertThrows(DesktopBackupStoreWriteException::class.java) {
                DesktopBackupStoreTransaction.run {
                    replace(store::snapshot, store::restoreSnapshot) { store.saveConfig(RoutingPresets.fullTunnel()) }
                    throw IOException("later store failed")
                }
            }
            if (prior == null) assertNull(store.snapshot()) else assertArrayEquals(prior, store.snapshot())
        }
    }

    @Test
    fun `restore errors distinguish incomplete rollback from a successfully reverted write`() {
        assertEquals(
            "Не удалось записать настройки. Предыдущие настройки сохранены.",
            DesktopStrings.get(desktopRestoreErrorKey(DesktopBackupStoreWriteException(IOException("write"))), "ru"),
        )
        assertEquals(
            "Импорт прерван, и откат настроек тоже не завершён. " +
                "Перезапустите приложение и проверьте сохранённые настройки.",
            DesktopStrings.get(
                desktopRestoreErrorKey(DesktopBackupRollbackException(IOException("rollback"), 1)), "ru",
            ),
        )
        DesktopAppTestFixture(home).use { fixture ->
            val failure = assertThrows(Exception::class.java) {
                fixture.contentState().restoreDesktopBackup(
                    archive.copy(categories = core),
                    setOf(BackupCategory.MASQUE),
                    onboardingImport = true,
                )
            }
            assertEquals(
                "В файле нет выбранных категорий. Текущие настройки не изменены.",
                DesktopStrings.get(desktopRestoreErrorKey(failure), "ru"),
            )
        }
    }
}
