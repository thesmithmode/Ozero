package ru.ozero.desktop.vpn.windows

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.TunnelOptions

class WintunConfiguredOwnershipMatrixTest {
    @ParameterizedTest(name = "startup={0}, configurator retries={1}, device retries={2}")
    @MethodSource("cases")
    fun `partial cleanup retains only failed owners across startup rollback and normal close`(
        startup: String,
        cleanupFailures: Int,
        deviceFailures: Int,
    ) {
        val options = TunnelOptions(name = "ozero")
        val startupError = IOException("configure")
        val configurationErrors = List(cleanupFailures) { IOException("cleanup $it") }
        val deviceErrors = List(deviceFailures) { IOException("close $it") }
        var configurations = 0
        var cleanups = 0
        var closes = 0
        val configurator = object : WindowsTunnelConfigurator {
            override fun configure(options: TunnelOptions) {
                configurations++
                if (startup == "failed") throw startupError
            }

            override fun cleanup(options: TunnelOptions) {
                configurationErrors.getOrNull(cleanups++)?.let { throw it }
            }
        }.takeUnless { startup == "absent" }
        val delegate = object : PacketTunnelDevice {
            override val name = "fake-device"
            var pending: ByteArray? = null

            override fun readPacket() = pending.also { pending = null }

            override fun writePacket(packet: ByteArray) {
                pending = packet.copyOf()
            }

            override fun close() {
                deviceErrors.getOrNull(closes++)?.let { throw it }
            }
        }
        fun verifyFailure(error: Throwable, attempt: Int) {
            val errors = listOfNotNull(configurationErrors.getOrNull(attempt), deviceErrors.getOrNull(attempt))
            assertSame(errors.first(), error)
            assertEquals(errors.drop(1), error.suppressed.toList())
        }

        val retries = maxOf(cleanupFailures, deviceFailures)
        val owner = if (startup == "failed") {
            if (retries == 0) {
                val error = assertThrows(IOException::class.java) {
                    configureWindowsTunnel(delegate, options, configurator)
                }
                assertSame(startupError, error)
                assertEquals(1, cleanups)
                assertEquals(1, closes)
                return
            }
            val error = assertThrows(WintunStartupCleanupException::class.java) {
                configureWindowsTunnel(delegate, options, configurator)
            }
            assertSame(startupError, error.cause)
            verifyFailure(startupError.suppressed.single(), 0)
            error.pendingCleanup
        } else {
            val tunnel = configureWindowsTunnel(delegate, options, configurator)
            verifyPacketRoundTrip(tunnel, delegate.name)
            tunnel
        }

        for (attempt in (if (startup == "failed") 1 else 0) until retries) {
            verifyFailure(assertThrows(IOException::class.java) { owner.close() }, attempt)
        }
        owner.close()
        owner.close()
        assertEquals(if (startup == "absent") 0 else 1, configurations)
        assertEquals(if (startup == "absent") 0 else cleanupFailures + 1, cleanups)
        assertEquals(deviceFailures + 1, closes)
    }

    private fun verifyPacketRoundTrip(tunnel: PacketTunnelDevice, expectedName: String) {
        assertEquals(expectedName, tunnel.name)
        val packet = byteArrayOf(0x45, 0, 0, 4)
        assertNull(tunnel.readPacket())
        tunnel.writePacket(packet)
        assertArrayEquals(packet, tunnel.readPacket())
        assertNull(tunnel.readPacket())
    }

    companion object {
        @JvmStatic
        fun cases() = listOf("absent", "configured", "failed").flatMap { startup ->
            val retries = if (startup == "absent") 0..0 else 0..2
            retries.flatMap { cleanup -> (0..2).map { device -> Arguments.of(startup, cleanup, device) } }
        }
    }
}
