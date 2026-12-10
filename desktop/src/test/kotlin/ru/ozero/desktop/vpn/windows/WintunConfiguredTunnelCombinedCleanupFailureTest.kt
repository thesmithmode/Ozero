package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.TunnelOptions

class WintunConfiguredTunnelCombinedCleanupFailureTest {
    @Test
    fun `cleanup and device failures are both retained and independently retried`() {
        val events = mutableListOf<String>()
        var cleanupAttempts = 0
        var deviceCloseAttempts = 0
        val cleanupFailure = IllegalStateException("interface cleanup failed")
        val deviceFailure = IllegalArgumentException("packet session close failed")
        val tunnel = ConfiguredWindowsTunnel(
            delegate = device {
                deviceCloseAttempts++
                events += "device-$deviceCloseAttempts"
                if (deviceCloseAttempts == 1) throw deviceFailure
            },
            options = TunnelOptions(name = "Ozero", mtu = 1420),
            configurator = object : WindowsTunnelConfigurator {
                override fun configure(options: TunnelOptions) = Unit

                override fun cleanup(options: TunnelOptions) {
                    cleanupAttempts++
                    events += "cleanup-$cleanupAttempts"
                    if (cleanupAttempts == 1) throw cleanupFailure
                }
            },
        )

        val firstFailure = assertThrows(IllegalStateException::class.java) { tunnel.close() }

        assertSame(cleanupFailure, firstFailure)
        assertEquals(listOf(deviceFailure), firstFailure.suppressed.toList())
        assertEquals(listOf("cleanup-1", "device-1"), events)

        tunnel.close()
        tunnel.close()

        assertEquals(listOf("cleanup-1", "device-1", "cleanup-2", "device-2"), events)
        assertEquals(2, cleanupAttempts)
        assertEquals(2, deviceCloseAttempts)
    }

    private fun device(close: () -> Unit) = object : PacketTunnelDevice {
        override val name = "Ozero"
        override fun readPacket(): ByteArray? = null
        override fun writePacket(packet: ByteArray) = Unit
        override fun close() = close()
    }
}
