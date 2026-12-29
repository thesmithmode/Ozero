package ru.ozero.desktop

import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

internal class MainDesktopStateBoundaryTest : MainDesktopActionFixture() {
    @Test
    fun `malformed IPv4 profile closes the unused engine even when close fails`() {
        var closed = 0
        val engine = object : DesktopProxyEngine, AutoCloseable {
            override val id = "singbox"
            override fun start(configJson: String): Nothing = error("Invalid profile must not start")
            override fun close() {
                closed++
                throw IOException("close failed")
            }
        }
        val result = desktop.connectPolicyProxyEngine(
            engine, "{", emptyList(), false, engine.id, ipv6Enabled = false,
        ).get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
        assertFalse(result.cleanupComplete)
        assertEquals(1, closed)
        assertNull(desktop.policyRuntime.currentPolicySession)
    }

    @Test
    fun `backup restore blocks replacing an otherwise valid FPTN token`() {
        saveLocalFptnToken()
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            val stored = checkNotNull(fptnTokenStore.load())
            val server = selectedFptnServer
            desktopBackupRestoring = true
            assertFalse(saveFptnTokenText(stored.rawToken))
            assertEquals("Дождитесь завершения операции и отключите FPTN перед заменой токена.", fptnImportError)
            assertEquals(stored.rawToken, fptnTokenStore.load()?.rawToken)
            assertEquals(server, selectedFptnServer)
            desktopBackupRestoring = false
            assertTrue(saveFptnTokenText(stored.rawToken))
            assertNull(fptnImportError)
        }
    }

    @Test
    fun `switch owners read live idle state and local IDs use the independent sing-box selection`() {
        with(desktop) {
            assertEquals(
                setOf("MANUAL_PROXY", "POLICY", "CONNECTION", "WARP", "FPTN", "BYEDPI", "URNETWORK"),
                switchSessionsByOwner.keys,
            )
            switchSessionsByOwner.forEach { (owner, session) ->
                assertEquals(State.STOPPED, session.readState(), owner)
            }
        }
        val id = "a".repeat(48)
        val preferences = DesktopUserPreferences(lastEngineId = "singbox", selectedServerId = "sb-$id")
        assertTrue(preferences.isLocalSingboxSelection())
        assertTrue(
            preferences.copy(lastEngineId = "warp", selectedServerId = "warp-profile-1").isLocalSingboxSelection(),
        )
        assertFalse(preferences.copy(singboxSelectionId = "sb-${id.uppercase()}").isLocalSingboxSelection())
    }
}
