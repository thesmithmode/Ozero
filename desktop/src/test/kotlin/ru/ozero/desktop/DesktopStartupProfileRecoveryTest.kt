package ru.ozero.desktop

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopUserPreferences

internal class DesktopStartupProfileRecoveryTest : MainDesktopActionFixture() {
    private fun reloadState(): DesktopAppState = with(desktop) {
        DesktopAppState(
            connection = connection,
            warpConnection = warpConnection,
            byeDpiRuntime = byeDpiRuntime,
            fptnConnection = fptnConnection,
            desktopTrafficStatsStore = desktopTrafficStatsStore,
            autoConnectCoordinator = autoConnectCoordinator,
            urNetworkConnection = urNetworkConnection,
            policyRuntime = policyRuntime,
            routingPolicyStore = routingPolicyStore,
            desktopLogStore = desktopLogStore,
            navigationState = DesktopAppNavigationState(),
            initialOnboarding = true,
            byeDpiCapabilities = byeDpiCapabilities,
            telegramWssRuntime = telegramWssRuntime,
        )
    }

    @Test
    fun `damaged local profile does not hide a selected cached subscription`() {
        val group = cachedSource("Cached")
        val local = SingboxDesktopProfile.parse(group.profiles.first().profileJson)
        val localSelection =
            DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = local.desktopSelectionId())
        val subscriptionSelection = localSelection.copy(selectedServerId = "sb-${group.profiles.first().id}")
        val path = DesktopPaths.current.singboxProfile()
        Files.createDirectories(path.parent)
        Files.writeString(path, "{broken")
        with(desktop) {
            subscriptionStore.save(listOf(group))
            preferencesStore.save(subscriptionSelection)
        }

        val selected = reloadState()
        assertEquals(local.sourceJson, selected.profile?.sourceJson)
        assertNull(selected.singboxImportError)
        assertEquals(subscriptionSelection, selected.userPreferences)
        assertEquals("{broken", Files.readString(path))

        desktop.preferencesStore.save(localSelection)
        val damaged = reloadState()
        assertNull(damaged.profile)
        assertEquals("Не удалось загрузить сохранённый профиль sing-box.", damaged.singboxImportError)
        assertEquals(localSelection, damaged.userPreferences)
        assertEquals("{broken", Files.readString(path))

        desktop.preferencesStore.save(subscriptionSelection)
        val recovered = reloadState()
        assertEquals(local.sourceJson, recovered.profile?.sourceJson)
        assertNull(recovered.singboxImportError)
        assertEquals("{broken", Files.readString(path))
    }

    @Test
    fun `a different local fingerprint cannot select the stored profile`() {
        val local = SingboxDesktopProfile.parse(cachedSource("Local").profiles.first().profileJson)
        val selected = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = "sb-${"a".repeat(48)}")
        require(selected.selectedServerId != local.desktopSelectionId())
        desktop.singboxProfileStore.save(local)
        desktop.preferencesStore.save(selected)

        val restored = reloadState()
        assertNull(restored.profile)
        assertNull(restored.singboxImportError)
        assertEquals(selected, restored.userPreferences)
        assertEquals(local.sourceJson, desktop.singboxProfileStore.load()?.sourceJson)
    }
}
