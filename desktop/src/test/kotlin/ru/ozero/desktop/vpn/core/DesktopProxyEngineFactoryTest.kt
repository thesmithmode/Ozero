package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DESKTOP_SELECTABLE_ENGINE_IDS
import ru.ozero.desktop.settings.DESKTOP_TGWSS_RELEASE_GATE
import ru.ozero.desktop.settings.DesktopEngineOption

class DesktopProxyEngineFactoryTest {
    @Test
    fun `lists the verified bundled proxy adapters`() {
        assertEquals(
            setOf(
                DesktopProxyEngineFactory.MASQUE_ID,
                DesktopProxyEngineFactory.MASTER_DNS_ID,
                DesktopProxyEngineFactory.OPERA_ID,
            ),
            DesktopProxyEngineFactory.supportedEngineIds(),
        )
    }

    @Test
    fun `rejects an engine without a verified proxy lifecycle`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopProxyEngineFactory.create("tgwss")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopProxyEngineFactory.create("gfvpn")
        }
    }

    @Test
    fun `TGWSS remains visible but cannot be selected until its routing APIs exist`() {
        assertTrue(DesktopEngineOption.entries.any { it == DesktopEngineOption.TGWSS })
        assertFalse(DesktopEngineOption.TGWSS.name in DESKTOP_SELECTABLE_ENGINE_IDS)
        assertFalse(DesktopEngineOption.TGWSS.name in DesktopProxyEngineFactory.supportedEngineIds())
        assertEquals(
            "Desktop TGWSS requires a desktop WARP SOCKS endpoint and a platform-owned protected socket route.",
            DESKTOP_TGWSS_RELEASE_GATE,
        )
    }

    @Test
    fun `engines without safe desktop lifecycles remain visible but cannot be selected or auto-started`() {
        assertTrue(DesktopEngineOption.entries.any { it == DesktopEngineOption.URNETWORK })
        assertTrue(DesktopEngineOption.entries.any { it == DesktopEngineOption.GFVPN })
        assertTrue(DesktopEngineOption.entries.any { it == DesktopEngineOption.TGWSS })
        assertFalse(DesktopEngineOption.URNETWORK.name in DESKTOP_SELECTABLE_ENGINE_IDS)
        assertFalse(DesktopEngineOption.GFVPN.name in DESKTOP_SELECTABLE_ENGINE_IDS)
        assertFalse(DesktopEngineOption.TGWSS.name in DESKTOP_SELECTABLE_ENGINE_IDS)
        assertFalse(DesktopEngineOption.URNETWORK.name in DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY)
        assertFalse(DesktopEngineOption.GFVPN.name in DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY)
        assertFalse(DesktopEngineOption.TGWSS.name in DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY)
    }
}
