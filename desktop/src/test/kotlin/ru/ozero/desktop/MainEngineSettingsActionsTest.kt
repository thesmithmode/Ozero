package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.gfvpn.GfVpnCachedLink
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainEngineSettingsActionsTest : MainDesktopActionFixture() {
    @Test
    fun `manual node selection survives reload and failed saves preserve the previous selection`() {
        with(desktop) {
            val settings = GfVpnV2Settings(manualLinks = "trojan://pw@node.example:443#Manual")
            gfVpnLatencies = mapOf("old" to 12L)
            saveGfVpnSettings(settings)
            assertEquals(settings, gfVpnController.load().getOrThrow())
            assertTrue(gfVpnLatencies.isEmpty())
            assertTrue(desktopEngineReadiness.gfVpnConfigured)
            assertEquals("Настройки gfVPN сохранены.", gfVpnMessage)
            val key = gfVpnNodes.single().key
            selectGfVpnNode(key)
            val selected = settings.copy(selection = key)
            assertEquals(selected, gfVpnController.load().getOrThrow())
            blockWrites(DesktopPaths.current.gfVpn()) {
                saveGfVpnSettings(settings)
                assertEquals("Не удалось сохранить настройки gfVPN.", gfVpnError)
                assertEquals(selected, gfVpnSettings)
            }
            assertEquals(selected, gfVpnController.load().getOrThrow())
        }
    }

    @Test
    fun `valid gfVPN subscription is configured before the first refresh without network requests`() {
        with(desktop) {
            gfVpnSettings = GfVpnV2Settings(subscriptionUrls = listOf("https://fixture.example.invalid/sub"))
            assertTrue(gfVpnNodes.isEmpty())
            assertTrue(desktopEngineReadiness.gfVpnConfigured)
            assertEquals(desktopEngineReadiness.gfVpnSupported, desktopEngineAvailable("GFVPN"))

            gfVpnSettings = GfVpnV2Settings(subscriptionUrls = listOf("not-a-url"))
            assertFalse(desktopEngineReadiness.gfVpnConfigured)
            gfVpnSettings = GfVpnV2Settings(backendSpec = "https://fixture.example.invalid/backend")
            assertTrue(desktopEngineReadiness.gfVpnConfigured)
            gfVpnSettings = GfVpnV2Settings(backendSpec = "http://fixture.example.invalid/backend")
            assertFalse(desktopEngineReadiness.gfVpnConfigured)
        }
    }

    @Test
    fun `initial start refresh preserves cache for next start and never replaces newer settings`() {
        with(desktop) {
            val original = GfVpnV2Settings(subscriptionUrls = listOf("https://fixture.example.invalid/sub"))
            val fresh = original.copy(
                cachedLinks = listOf(
                    GfVpnCachedLink(
                        "trojan://fixture@node.example:443#Fixture",
                        GfVpnV2Catalog.SUBSCRIPTION + original.subscriptionUrls.single()
                    ),
                ),
                lastRefreshMs = 10L,
            )
            val result = GfVpnRefreshResult(fresh, emptyList())
            gfVpnSettings = original
            val ipv6 = userPreferences.ipv6Enabled
            assertTrue(cacheInitialGfVpnRefresh(original, result, ipv6))
            assertEquals(fresh, gfVpnController.load().getOrThrow())
            assertEquals(fresh, gfVpnSettings)
            assertEquals("node.example", gfVpnNodes.single().host)

            val newer = fresh.copy(manualLinks = "trojan://fixture@new.example:443#New")
            saveGfVpnSettings(newer)
            assertFalse(cacheInitialGfVpnRefresh(original, result, ipv6))
            assertEquals(newer, gfVpnSettings)
            assertEquals(newer, gfVpnController.load().getOrThrow())
        }
    }

    @Test
    fun `refresh distinguishes invalid sources from storage failures without making network requests`() {
        with(desktop) {
            gfVpnLatencies = mapOf("old" to 12L)
            refreshGfVpn()
            awaitUi { !gfVpnBusy }
            assertEquals("Подписки обновлены: серверов — 0.", gfVpnMessage)
            assertNull(gfVpnError)
            assertTrue(gfVpnLatencies.isEmpty())
            assertTrue(gfVpnSettings.lastRefreshMs > 0)

            gfVpnSettings = gfVpnSettings.copy(subscriptionUrls = listOf("invalid"))
            refreshGfVpn()
            awaitUi { !gfVpnBusy }
            assertTrue(checkNotNull(gfVpnError).contains("Некорректный адрес источника"))
            assertEquals(gfVpnSettings, gfVpnController.load().getOrThrow())

            val saved = gfVpnSettings
            blockWrites(DesktopPaths.current.gfVpn()) {
                refreshGfVpn()
                awaitUi { !gfVpnBusy }
                assertNotNull(gfVpnError)
                assertNull(gfVpnMessage)
                assertEquals(saved, gfVpnSettings)
            }
            gfVpnLatencies = mapOf("old" to 12L)
            measureGfVpn()
            awaitUi { !gfVpnBusy }
            assertTrue(gfVpnLatencies.isEmpty())
            assertNull(gfVpnMessage)
        }
    }

    @Test
    fun `gfVPN priority changes are idempotent and preserve the last valid order on failure`() {
        with(desktop) {
            userPreferences = userPreferences.copy(engineAutoPriority = listOf("FPTN"))
            setGfVpnAutoEnabled(true)
            setGfVpnAutoEnabled(true)
            assertEquals(listOf("FPTN", "GFVPN"), preferencesStore.load().engineAutoPriority)
            blockWrites(DesktopPaths.current.preferences()) {
                setGfVpnAutoEnabled(false)
                assertEquals("Не удалось сохранить Auto-приоритет gfVPN.", gfVpnError)
                assertEquals(listOf("FPTN", "GFVPN"), userPreferences.engineAutoPriority)
            }
            setGfVpnAutoEnabled(false)
            assertNull(gfVpnError)
            assertEquals(listOf("FPTN"), preferencesStore.load().engineAutoPriority)
            userPreferences = userPreferences.copy(engineAutoPriority = listOf("GFVPN"))
            setGfVpnAutoEnabled(false)
            assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, preferencesStore.load().engineAutoPriority)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["gfvpn", "fptn"])
    fun `only the owning engine exposes the proxy transition`(id: String) {
        with(desktop) {
            val idle = proxyConnectionSnapshot.copy(engineId = id)
            fun verify(expected: State, pending: Boolean) {
                val gfVpn = id == "gfvpn"
                assertEquals(if (gfVpn) expected else State.STOPPED, gfVpnConnectionState)
                assertEquals(gfVpn && pending, gfVpnOperationPending)
            }
            proxyConnectionSnapshot = idle.copy(operationPending = true)
            verify(State.STARTING, true)
            proxyConnectionSnapshot = idle.copy(state = State.ACTIVE_UNVERIFIED, operationPending = true)
            verify(State.ACTIVE_UNVERIFIED, true)
            proxyConnectionSnapshot = idle.copy(state = State.VERIFIED)
            verify(State.VERIFIED, false)
            proxyConnectionSnapshot = idle.copy(state = State.VERIFIED, disconnecting = true)
            verify(State.STOPPING, false)
        }
    }

    @Test
    fun `MASQUE refuses profile changes during registration and session transitions`() {
        with(desktop) {
            val initial = masqueSettings
            val idle = proxyConnectionSnapshot
            val blocked = "Отключите VPN перед изменением MASQUE-профиля."
            for (snapshot in listOf(idle.copy(state = State.VERIFIED), idle.copy(operationPending = true))) {
                proxyConnectionSnapshot = snapshot
                masqueError = null
                clearMasqueProfile()
                assertEquals(blocked, masqueError)
                assertFalse(masqueBusy)
            }
            proxyConnectionSnapshot = idle
            masqueBusy = true
            masqueError = null
            registerMasqueProfile()
            clearMasqueProfile()
            saveMasqueTransport(initial.transport)
            assertEquals(blocked, masqueError)
            assertEquals(initial, masqueSettings)
            assertTrue(masqueBusy)
        }
    }

    @Test
    fun `readiness waits for WARP support`() {
        with(desktop) {
            userPreferences = userPreferences.copy(manualEngineId = "WARP")
            warpRuntimeSupport = warpRuntimeSupport.copy(state = DesktopWarpRuntimeState.CHECKING)
            assertTrue(awaitingWarp)
            assertNull(engineUnavailableReason)
        }
    }
}
