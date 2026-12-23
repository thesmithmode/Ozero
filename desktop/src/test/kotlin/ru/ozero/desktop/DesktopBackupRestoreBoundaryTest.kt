package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopBackupRollbackException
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
                restored.message(core),
            )
            assertEquals(
                "Восстановлено: Настройки, WARP, FPTN и sing-box. Нет в файле: " +
                    "Профиль и транспорт WARP 2, Параметры и списки ByeDPI.",
                restored.message(BackupCategory.entries.toSet()),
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
    fun `restore errors distinguish incomplete rollback from a successfully reverted write`() {
        assertEquals(
            "Не удалось записать настройки. Предыдущие настройки сохранены.",
            desktopRestoreError(DesktopBackupStoreWriteException(IOException("write"))),
        )
        assertEquals(
            "Импорт прерван, и откат настроек тоже не завершён. " +
                "Перезапустите приложение и проверьте сохранённые настройки.",
            desktopRestoreError(DesktopBackupRollbackException(IOException("rollback"), 1)),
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
                desktopRestoreError(failure),
            )
        }
    }
}
