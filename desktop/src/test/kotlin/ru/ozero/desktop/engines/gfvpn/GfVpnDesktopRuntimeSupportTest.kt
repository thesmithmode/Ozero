package ru.ozero.desktop.engines.gfvpn

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnDesktopRuntimeSupportTest {
    @Test
    fun `runtime is unavailable without platform SDK and session API`() {
        assertFalse(GfVpnDesktopRuntimeSupport.AVAILABLE)
        assertTrue(GfVpnDesktopRuntimeSupport.REASON.contains("Android ARM64"))
        assertTrue(GfVpnDesktopRuntimeSupport.REASON.contains("Windows x64"))
        assertTrue(GfVpnDesktopRuntimeSupport.REASON.contains("Linux x64"))
        assertTrue(GfVpnDesktopRuntimeSupport.REASON.contains("network, DNS, and CAPTCHA callbacks"))
        assertThrows(UnsupportedOperationException::class.java) {
            GfVpnDesktopRuntimeSupport.requireAvailable()
        }
    }

    @Test
    fun `server selection notice makes clear it cannot connect`() {
        assertTrue(GfVpnDesktopRuntimeSupport.USER_NOTICE.contains("Windows и Linux"))
        assertTrue(GfVpnDesktopRuntimeSupport.USER_NOTICE.contains("только на Android"))
        assertTrue(GfVpnDesktopRuntimeSupport.USER_NOTICE.contains("статичный список ID"))
        assertTrue(GfVpnDesktopRuntimeSupport.USER_NOTICE.contains("не проверяет доступность серверов"))
        assertTrue(GfVpnDesktopRuntimeSupport.USER_NOTICE.contains("не запускает VPN"))
    }
}
