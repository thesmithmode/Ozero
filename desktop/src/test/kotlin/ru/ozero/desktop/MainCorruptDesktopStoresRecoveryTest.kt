package ru.ozero.desktop

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class MainCorruptDesktopStoresRecoveryTest : MainDesktopActionFixture() {
    @Test
    fun `startup restores the selected subscription profile and permits replacing its catalogue`() {
        val source = cachedSource("Saved")
        val selected = source.profiles.first()
        DesktopSubscriptionStore().save(listOf(source))
        DesktopPreferencesStore().save(DesktopUserPreferences(singboxSelectionId = "sb-${selected.id}"))

        with(desktop) {
            assertEquals(listOf(source), subscriptionGroups)
            assertEquals(selected.profileJson, profile?.sourceJson)
            subscriptionGroups = emptyList()
            assertTrue(subscriptionGroups.isEmpty())
            profile = null
            assertNull(profile)
        }
    }

    @Test
    fun `corrupt selected local profile reports failure without overwriting the profile or selection`() {
        val candidate = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
        val preferences = DesktopUserPreferences(
            lastEngineId = "singbox",
            selectedServerId = candidate.desktopSelectionId(),
        )
        DesktopPreferencesStore().save(preferences)
        val path = DesktopPaths.current.singboxProfile()
        Files.createDirectories(path.parent)
        Files.writeString(path, "{broken")

        with(desktop) {
            assertNull(profile)
            assertEquals("Не удалось загрузить сохранённый профиль sing-box.", singboxImportError)
            assertEquals(preferences, userPreferences)
            assertEquals("{broken", Files.readString(path))
            assertEquals(preferences, preferencesStore.load())
        }
    }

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
            userPreferences = userPreferences.copy(languageTag = "ru")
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
            assertEquals("Не удалось сохранить транспорт MASQUE.", masqueError)
            files.forEach { assertEquals("{broken", Files.readString(it)) }

            // Changing transport alone never authorizes discarding an unreadable profile.
            clearMasqueProfile()
            awaitUi { !masqueBusy }
            assertNull(masqueError)
            saveMasqueTransport(MasqueTransport.H2)
            assertNull(masqueError)
            assertEquals(MasqueTransport.H2, masqueProfileStore.load().transport)
            files.filterNot { it == paths.masqueProfile() }
                .forEach { assertEquals("{broken", Files.readString(it)) }
        }
    }
}
