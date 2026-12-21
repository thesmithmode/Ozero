package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class WindowsNativeVpnHandoverFailureTest {
    private val guid = "00000000-0000-0000-0000-000000000001"

    @Test
    fun `invalid profile names and encoded data never reach disconnect`() {
        val names = listOf("", " ", "/switch", "name\u0000suffix")
        val encoded = names.map { Base64.getEncoder().encodeToString(it.toByteArray()) } + "%%%invalid"
        for (name in encoded) {
            var calls = 0
            assertThrows(IllegalArgumentException::class.java) {
                WindowsNativeVpnHandover.withHandover(true, { _, _ ->
                    calls++
                    "VPN|$name|True|$guid"
                }) { error("Unexpected startup") }
            }
            assertEquals(1, calls)
        }
    }

    @Test
    fun `disconnect and rollback failures report distinct stages and preserve both causes`() {
        val stages = mutableListOf<String>()
        val disconnect = IOException("disconnect")
        val rollback = IOException("rollback")
        var calls = 0
        val failure = assertThrows(RouteConfigurationException::class.java) {
            WindowsNativeVpnHandover.withRasProbe(
                true, { true }, { stages += it }, { _, _ ->
                    when (++calls) {
                        1 -> "VPN|VGVzdA==|True|$guid"
                        2 -> throw disconnect
                        else -> throw rollback
                    }
                },
            ) { error("Unexpected startup") }
        }
        assertSame(disconnect, failure.cause)
        assertSame(rollback, failure.suppressed.single())
        assertEquals(listOf("ras-probe-present", "disconnect-failed", "rollback-failed"), stages)
        assertEquals(3, calls)
    }

    @Test
    fun `diagnostic callback failures do not interrupt handover or startup`() {
        var calls = 0
        val result = WindowsNativeVpnHandover.withRasProbe(
            true, { true }, { throw IOException("diagnostics unavailable") }, { _, _ ->
                calls++
                if (calls == 1) "VPN|VGVzdA==|True|{$guid}" else ""
            },
        ) { "started" }
        assertEquals("started", result)
        assertEquals(2, calls)
    }
}
