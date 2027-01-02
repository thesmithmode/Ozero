package ru.ozero.desktop

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.enginefptn.FptnBypassMethod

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
            setup = DesktopAppSetup(byeDpiCapabilities = byeDpiCapabilities),
        )
    }

    private fun recoverAfterInitialReadFailure(original: DesktopUserPreferences): DesktopAppState {
        desktop.preferencesStore.save(original)
        val path = DesktopPaths.current.preferences()
        val held = path.resolveSibling("held-preferences.properties")
        Files.move(path, held)
        Files.createDirectory(path)
        val failed = reloadState()
        assertEquals(DesktopUserPreferences(), failed.userPreferences)
        Files.delete(path)
        Files.move(held, path)
        return failed
    }

    @Test
    fun `enabling another engine preserves the restored custom order`() {
        val original = DesktopUserPreferences(engineAutoPriority = listOf("FPTN", "WARP"))
        val state = recoverAfterInitialReadFailure(original)

        state.setGfVpnAutoEnabled(true)

        val expected = original.copy(engineAutoPriority = listOf("FPTN", "WARP", "GFVPN"))
        assertEquals(expected, state.userPreferences)
        assertEquals(expected, reloadState().userPreferences)
    }

    @Test
    fun `explicit default probe timeout supersedes a different value on disk`() {
        val original = DesktopUserPreferences(languageTag = "fr", singboxProbeTimeoutSeconds = 10)
        val state = recoverAfterInitialReadFailure(original)

        state.saveSingboxProbeTimeout(3)

        val expected = original.copy(singboxProbeTimeoutSeconds = 3)
        assertEquals(expected, state.userPreferences)
        assertEquals(expected, reloadState().userPreferences)
    }

    @Test
    fun `first FPTN method change after temporary read failure preserves the selected profile`() {
        val group = cachedSource("Cached")
        val original = DesktopUserPreferences(
            languageTag = "fr",
            lastEngineId = "singbox",
            selectedServerId = "sb-${group.profiles.first().id}",
            autoConnect = true,
            fptnBypassMethod = FptnBypassMethod.SNI,
            fptnSniDomain = "recovered.example.org",
        )
        desktop.subscriptionStore.save(listOf(group))
        val state = recoverAfterInitialReadFailure(original)

        state.updateFptnBypassMethod(FptnBypassMethod.OBFUSCATION)

        val expected = original.copy(fptnBypassMethod = FptnBypassMethod.OBFUSCATION)
        assertEquals(expected, state.userPreferences)
        assertNull(state.fptnServerPreferenceError)
        assertEquals(original.fptnSniDomain, state.fptnSni)
        assertEquals(original.fptnSniDomain, state.fptnSniDraft)
        assertTrue(state.singboxConfiguredForStart)
        assertEquals(expected, reloadState().userPreferences)
    }

    @Test
    fun `explicit SNI reset after a failed read takes priority over the restored domain`() {
        val original = DesktopUserPreferences(fptnSniDomain = "recovered.example.org", languageTag = "fr")
        val state = recoverAfterInitialReadFailure(original)

        state.resetFptnSni()

        val expected = original.copy(fptnSniDomain = DesktopUserPreferences().fptnSniDomain)
        assertNull(state.fptnSniError)
        assertEquals(expected, state.userPreferences)
        assertEquals(expected.fptnSniDomain, state.fptnSni)
        assertEquals(expected, reloadState().userPreferences)
    }

    @Test
    fun `recovering the saved SNI leaves a different unsaved draft alone`() {
        val original = DesktopUserPreferences(fptnSniDomain = "recovered.example.org")
        val state = recoverAfterInitialReadFailure(original)
        state.fptnSniDraft = "draft.example.org"

        state.saveIpv6Preference(true)

        assertEquals(original.fptnSniDomain, state.fptnSni)
        assertEquals("draft.example.org", state.fptnSniDraft)
        assertEquals(original.copy(ipv6Enabled = true), reloadState().userPreferences)
    }

    @Test
    fun `first login change after a temporary read failure preserves unrelated settings`() {
        val original = DesktopUserPreferences(languageTag = "fr", operaRegion = "AS", operaSelection = "FIRST")
        val state = recoverAfterInitialReadFailure(original)
        state.installTestRegistry(DesktopTestRunRegistry(), home)
        assertFalse(state.autoStartManager.isEnabled())

        state.updateAutoStartPreference(true)

        val expected = original.copy(autoConnect = true)
        assertEquals(expected, state.userPreferences)
        assertEquals(expected, reloadState().userPreferences)
        assertTrue(state.autoStartManager.isRegisteredForCurrentLauncher())
        assertNull(state.autoStartError)
    }

    @Test
    fun `failed login registration does not release the protection on stale startup defaults`() {
        val original = DesktopUserPreferences(languageTag = "fr", operaRegion = "AS", operaSelection = "FIRST")
        val state = recoverAfterInitialReadFailure(original)
        state.installTestRegistry(DesktopTestRunRegistry().apply { unavailable = true }, home)

        state.updateAutoStartPreference(true)

        assertFalse(state.autoStartManager.isEnabled())
        assertEquals(original, state.preferencesStore.load())
        assertTrue(state.savePreferenceChange({ it.copy(languageTag = "en") }, "save failed"))
        assertEquals(original.copy(languageTag = "en"), reloadState().userPreferences)
    }

    @Test
    fun `settings change after temporary read failure preserves the restored profile`() {
        val group = cachedSource("Cached")
        val original = DesktopUserPreferences(
            languageTag = "fr",
            lastEngineId = "singbox",
            selectedServerId = "sb-${group.profiles.first().id}",
            autoConnect = true,
            operaRegion = "AS",
            operaSelection = "FIRST",
        )
        val policy = desktop.routingPolicyStore.load().copy(defaultAction = DesktopRoutingAction.BLOCK)
        desktop.routingPolicyStore.save(policy)
        desktop.subscriptionStore.save(listOf(group))
        val failed = recoverAfterInitialReadFailure(original)

        assertTrue(failed.savePreferenceChange({ it.copy(languageTag = "en") }, "save failed"))

        assertEquals(original.copy(languageTag = "en"), failed.userPreferences)
        assertTrue(failed.singboxConfiguredForStart)
        val expectedProfile = SingboxDesktopProfile.parse(group.profiles.first().profileJson)
        assertEquals(expectedProfile.sourceJson, failed.manualSingboxProfileForStart?.sourceJson)
        val restarted = reloadState()
        assertEquals(original.copy(languageTag = "en"), restarted.userPreferences)
        assertEquals(policy, restarted.routingPolicyStore.load())
        assertEquals(listOf(group), restarted.subscriptionStore.load())
    }

    @Test
    fun `damaged local profile does not hide a selected cached subscription`() {
        val group = cachedSource("Cached")
        val local = SingboxDesktopProfile.parse(group.profiles.first().profileJson)
        val localSelection =
            DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = local.desktopSelectionId())
        val subscriptionSelection = localSelection.copy(singboxSelectionId = "sb-${group.profiles.first().id}")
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
