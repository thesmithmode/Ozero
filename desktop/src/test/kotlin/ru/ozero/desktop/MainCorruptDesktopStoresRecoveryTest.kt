package ru.ozero.desktop

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopPaths

internal class MainCorruptDesktopStoresRecoveryTest : MainDesktopActionFixture() {
    @Test
    fun `malformed stores report independent failures without replacing the originals`() {
        val paths = DesktopPaths.current
        val files = listOf(
            paths.subscriptions(), paths.warpProfiles(), paths.masqueProfile(), paths.fptnToken(),
            paths.byeDpi(), paths.trafficHistory(),
        )
        files.forEach {
            Files.createDirectories(it.parent)
            Files.writeString(it, "{broken")
        }

        with(desktop) {
            assertTrue(loadedSubscriptionGroups.isFailure)
            assertTrue(loadedWarpProfiles.isFailure)
            assertTrue(loadedMasqueSettings.isFailure)
            assertTrue(loadedFptnToken.isFailure)
            assertTrue(loadedByeDpiSettings.isFailure)
            assertTrue(initialTrafficHistory.isFailure)
            assertEquals("Не удалось загрузить подписки sing-box.", subscriptionError)
            assertEquals(
                "Не удалось загрузить сохранённые WARP-профили.",
                warpProfileError,
            )
            assertEquals("Не удалось загрузить MASQUE-профиль.", masqueError)
            assertEquals(
                "Не удалось загрузить сохранённый FPTN-токен.",
                fptnImportError,
            )
            assertEquals("Не удалось загрузить параметры ByeDPI.", byeDpiSettingsError)
            assertEquals(
                "Не удалось загрузить историю статистики.",
                desktopTrafficStatsError,
            )
            assertTrue(subscriptionGroups.isEmpty())
            assertTrue(warpProfiles.isEmpty())
            assertNull(masqueSettings.profile)
            assertNull(fptnRawToken)
            assertEquals(DesktopByeDpiSettings(), byeDpiSettings)
            assertTrue(desktopTrafficSessions.isEmpty())

            files.forEach { assertEquals("{broken", Files.readString(it)) }

            saveMasqueTransport(MasqueTransport.H2)
            assertNull(masqueError)
            assertEquals(MasqueTransport.H2, masqueProfileStore.load().transport)
            files.filterNot { it == paths.masqueProfile() }
                .forEach { assertEquals("{broken", Files.readString(it)) }
        }
    }
}
