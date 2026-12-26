package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.core.TunnelOptions
import ru.ozero.desktop.vpn.windows.WindowsTunnelConfigurator

class WindowsPacketTunnelServiceBackendTest {
    private val caller = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
    private val leaseId = UUID.randomUUID()

    @Test
    fun `each engine gets fixed service controlled adapter settings`() {
        for (expected in listOf(
            Expected(WindowsPacketTunnelKind.FPTN, "ozero-fptn", 1420, listOf("10.0.0.1/32", "fd00::1/126")),
            Expected(WindowsPacketTunnelKind.URNETWORK, "OzeroUrnet", 1500, listOf("10.88.0.2/32", "fd88::2/128")),
        )) {
            val calls = mutableListOf<String>()
            val fixture = Fixture(calls)
            val resource = fixture.backend.start(caller, leaseId, expected.kind)
            assertEquals(expected.name, fixture.options?.name)
            assertEquals(expected.mtu, fixture.options?.mtu)
            assertEquals(expected.addresses, fixture.options?.addresses)
            assertEquals(123, fixture.configuredIndex)
            assertEquals(listOf("stage", "open", "configure", "listen"), calls)
            assertEquals(
                listOf(
                    WindowsPacketStartupStage.PACKET_RUNTIME_STARTED,
                    WindowsPacketStartupStage.PACKET_RUNTIME_READY,
                    WindowsPacketStartupStage.PACKET_ADAPTER_STARTED,
                    WindowsPacketStartupStage.PACKET_ADAPTER_READY,
                    WindowsPacketStartupStage.PACKET_CONFIG_STARTED,
                    WindowsPacketStartupStage.PACKET_CONFIG_READY,
                    WindowsPacketStartupStage.PACKET_LISTENER_STARTED,
                    WindowsPacketStartupStage.PACKET_LISTENER_READY,
                ),
                fixture.stages,
            )
            resource.close()
            resource.close()
            assertEquals(
                listOf("stage", "open", "configure", "listen", "listener", "cleanup", "device", "runtime"), calls,
            )
        }
    }

    @Test
    fun `partial configuration retains ordered cleanup until retry succeeds`() {
        val calls = mutableListOf<String>()
        val fixture = Fixture(calls).apply {
            configureFailure = IllegalStateException("configure")
            cleanupFailure = IllegalStateException("cleanup")
        }
        val failure = assertThrows(WindowsPacketStartFailure::class.java) {
            fixture.backend.start(caller, leaseId, WindowsPacketTunnelKind.FPTN)
        }
        assertSame(fixture.configureFailure, failure.cause)
        assertEquals(WindowsPacketStartupStage.PACKET_CONFIG_STARTED, fixture.stages.last())
        assertEquals(listOf("stage", "open", "configure", "cleanup"), calls)
        fixture.cleanupFailure = null
        failure.retained.close()
        assertEquals(listOf("stage", "open", "configure", "cleanup", "cleanup", "device", "runtime"), calls)
    }

    @Test
    fun `failed listener cleanup is retained before interface device or runtime cleanup`() {
        val calls = mutableListOf<String>()
        var retry = false
        val fixture = Fixture(calls).apply {
            listenerFailure = WindowsPacketListenerStartFailure(
                AutoCloseable {
                    calls += "listener"
                    if (!retry) error("busy")
                },
                IllegalStateException("listener start"),
            )
        }
        val failure = assertThrows(WindowsPacketStartFailure::class.java) {
            fixture.backend.start(caller, leaseId, WindowsPacketTunnelKind.URNETWORK)
        }
        assertEquals(listOf("stage", "open", "configure", "listen", "listener"), calls)
        retry = true
        failure.retained.close()
        assertEquals(
            listOf("stage", "open", "configure", "listen", "listener", "listener", "cleanup", "device", "runtime"),
            calls,
        )
    }

    private data class Expected(
        val kind: WindowsPacketTunnelKind,
        val name: String,
        val mtu: Int,
        val addresses: List<String>,
    )

    private inner class Fixture(private val calls: MutableList<String>) {
        val stages = mutableListOf<WindowsPacketStartupStage>()
        var options: TunnelOptions? = null
        var configuredIndex = 0
        var configureFailure: Throwable? = null
        var cleanupFailure: Throwable? = null
        var listenerFailure: Throwable? = null
        private val device = object : PacketTunnelDevice {
            override val name = "fixture"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() {
                calls += "device"
            }
        }
        val backend = WindowsPacketTunnelServiceBackend(
            stage = { id ->
                assertEquals(leaseId, id)
                calls += "stage"
                WindowsStagedWintun(Path.of("fixture.dll")) { calls += "runtime" }
            },
            open = { _, requested ->
                calls += "open"
                options = requested
                WindowsOwnedPacketDevice(device, 123) {}
            },
            configurator = { index ->
                configuredIndex = index
                object : WindowsTunnelConfigurator {
                    override fun configure(options: TunnelOptions) {
                        calls += "configure"
                        configureFailure?.let { throw it }
                    }
                    override fun cleanup(options: TunnelOptions) {
                        calls += "cleanup"
                        cleanupFailure?.let { throw it }
                    }
                }
            },
            listen = { owner, id, actualDevice ->
                assertEquals(caller, owner)
                assertEquals(leaseId, id)
                assertSame(device, actualDevice.tunnel)
                calls += "listen"
                listenerFailure?.let { throw it }
                AutoCloseable { calls += "listener" }
            },
            onStage = { stages.add(it) },
        )
    }
}
