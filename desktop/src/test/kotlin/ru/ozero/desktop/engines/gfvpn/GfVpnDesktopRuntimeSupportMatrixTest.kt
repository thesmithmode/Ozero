package ru.ozero.desktop.engines.gfvpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnDesktopRuntimeSupportMatrixTest {
    @Test
    fun `desktop runtime stays unavailable and fails explicitly instead of falling back`() {
        assertFalse(GfVpnDesktopRuntimeSupport.AVAILABLE)
        val failure = assertThrows(UnsupportedOperationException::class.java) {
            GfVpnDesktopRuntimeSupport.requireAvailable()
        }

        assertEquals(GfVpnDesktopRuntimeSupport.REASON, failure.message)
        assertTrue(failure.message.orEmpty().contains("Android-only"))
        assertTrue(failure.message.orEmpty().contains("Windows x64"))
        assertTrue(failure.message.orEmpty().contains("Linux x64"))
    }

    @Test
    fun `catalog notice distinguishes local selection from runtime and live server checks`() {
        val notice = GfVpnDesktopRuntimeSupport.USER_NOTICE

        assertTrue(notice.contains("статичный список ID"))
        assertTrue(notice.contains("не обновляется"))
        assertTrue(notice.contains("не проверяет доступность серверов"))
        assertTrue(notice.contains("выбор не запускает VPN"))
    }
}
