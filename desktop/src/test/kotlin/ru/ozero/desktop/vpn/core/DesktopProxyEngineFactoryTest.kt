package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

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
}
