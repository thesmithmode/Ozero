package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class WindowsNativeVpnHandoverTest {
    @Test
    fun `disconnect script separates discovery from identity validation`() {
        val script = WindowsNativeVpnHandover.disconnectScript
        org.junit.jupiter.api.Assertions.assertTrue(script.contains("}\nif ("))
        org.junit.jupiter.api.Assertions.assertTrue(script.contains("OZERO_VPN_GUID"))
        org.junit.jupiter.api.Assertions.assertTrue(script.indexOf("OZERO_VPN_GUID") < script.indexOf("rasdial.exe"))
    }

    @Test
    fun `successful restoration preserves startup failure`() {
        val startup = IllegalStateException("startup")
        var restored = false
        val rollback = WindowsNativeVpnHandover.Rollback { restored = true }

        assertSame(startup, rollback.onFailure(startup))
        assertEquals(true, restored)
    }

    @Test
    fun `failed restoration reports manual recovery and retains both failures`() {
        val startup = IllegalStateException("startup")
        val recovery = IllegalStateException("recovery")
        val failure = WindowsNativeVpnHandover.Rollback { throw recovery }.onFailure(startup)

        assertSame(startup, failure.cause)
        assertSame(recovery, failure.suppressed.single())
        assertEquals(true, failure.message.orEmpty().contains("manual reconnection"))
    }
}
