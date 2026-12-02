package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.TunnelOptions

class WintunConfiguredTunnelCleanupTest {
    @Test
    fun `failed close retains configuration cleanup for retry and closes the packet device once`() {
        var cleanupAttempts = 0
        var deviceCloseAttempts = 0
        val cleanupFailure = IllegalStateException("address cleanup failed")
        val tunnel = ConfiguredWindowsTunnel(
            device(deviceClose = { deviceCloseAttempts++ }),
            options(),
            configurator(cleanup = {
                cleanupAttempts++
                if (cleanupAttempts == 1) throw cleanupFailure
            }),
        )

        assertSame(cleanupFailure, assertThrows(IllegalStateException::class.java) { tunnel.close() })
        assertEquals(1, cleanupAttempts)
        assertEquals(1, deviceCloseAttempts)

        tunnel.close()
        tunnel.close()

        assertEquals(2, cleanupAttempts)
        assertEquals(1, deviceCloseAttempts)
    }

    @Test
    fun `failed startup retains cleanup lease when partial interface cleanup fails`() {
        var configureAttempts = 0
        var cleanupAttempts = 0
        var deviceCloseAttempts = 0
        val configureFailure = IllegalStateException("second address setup failed")
        val cleanupFailure = IllegalStateException("first address could not be removed")
        val pendingCleanup = assertThrows(WintunStartupCleanupException::class.java) {
            configureWindowsTunnel(
                device(deviceClose = { deviceCloseAttempts++ }),
                options(),
                configurator(
                    configure = {
                        configureAttempts++
                        throw configureFailure
                    },
                    cleanup = {
                        cleanupAttempts++
                        if (cleanupAttempts == 1) throw cleanupFailure
                    },
                ),
            )
        }

        assertSame(configureFailure, pendingCleanup.cause)
        assertEquals(listOf(cleanupFailure), configureFailure.suppressed.toList())
        assertEquals(1, configureAttempts)
        assertEquals(1, cleanupAttempts)
        assertEquals(1, deviceCloseAttempts)

        pendingCleanup.pendingCleanup.close()

        assertEquals(2, cleanupAttempts)
        assertEquals(1, deviceCloseAttempts)
    }

    private fun options() = TunnelOptions(name = "OzeroUrnet", mtu = 1420)

    private fun device(deviceClose: () -> Unit) = object : PacketTunnelDevice {
        override val name = "OzeroUrnet"
        override fun readPacket(): ByteArray? = null
        override fun writePacket(packet: ByteArray) = Unit
        override fun close() = deviceClose()
    }

    private fun configurator(
        configure: () -> Unit = {},
        cleanup: () -> Unit,
    ) = object : WindowsTunnelConfigurator {
        override fun configure(options: TunnelOptions) = configure()
        override fun cleanup(options: TunnelOptions) = cleanup()
    }
}
