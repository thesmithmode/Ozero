package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack

internal class DesktopManualImportCatalogIsolationTest : MainOrchestrationFixture() {
    @Test
    fun `manual link import preserves existing gfVPN catalog and settings`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val gfBefore = state.gfVpnSettings.copy(subscriptionUrls = listOf("https://example.invalid/CP-001"))
            val packsBefore = listOf(GfVpnCyberportalPack("CP-001", "Fixture", "https://example.invalid/CP-001"))
            state.gfVpnSettingsStore.save(gfBefore)
            state.gfVpnSettings = gfBefore
            state.gfVpnPublicPacks = packsBefore
            assertTrue(state.subscriptionGroups.isEmpty())
            val link = "vless://00000000-0000-4000-8000-000000000000@node.example.invalid:443?" +
                "encryption=none&security=tls&sni=node.example.invalid#Offline"
            try {
                SwingUtilities.invokeAndWait { state.importManualSingboxLinks("Offline", link) }
                runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
                val groups = state.subscriptionStore.load()
                assertEquals(1, groups.size)
                assertTrue(groups.single().local)
                assertEquals(1, groups.single().profiles.size)
                assertEquals(groups, state.subscriptionGroups)
                assertEquals(gfBefore, state.gfVpnSettings)
                assertEquals(gfBefore, state.gfVpnSettingsStore.load())
                assertEquals(packsBefore, state.gfVpnPublicPacks)
                assertFalse(state.gfVpnPublicPacksLoading)
                assertNull(state.manualImportErrorKey)
            } finally {
                state.coroutineScope.cancel()
            }
        }
    }
}
