package ru.ozero.desktop

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.urnetwork.UrnetworkControlPlaneEndpoint
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressMetadata
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class DesktopUrnetworkExitNotificationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `queued exit does not report after disconnect`() = withFixture {
        SwingUtilities.invokeAndWait {
            start().complete(IllegalStateException("old"))
            connection.disconnect()
        }
        assertReports()
    }

    @Test
    fun `queued exit cannot overwrite a new session of the same engine`() = withFixture {
        SwingUtilities.invokeAndWait {
            start().complete(IllegalStateException("old"))
            connection.disconnect()
            start().complete(IllegalStateException("current"))
        }
        assertReports("current")
    }

    @Test
    fun `current owner still reports missing failure message on EDT`() = withFixture {
        start().complete(IllegalStateException())
        assertReports("URnetwork-сеанс завершился неожиданно; защита маршрутов сохранена.")
    }

    private fun withFixture(block: Fixture.() -> Unit) {
        val fixture = Fixture(directory)
        try {
            fixture.block()
        } finally {
            fixture.connection.disconnect()
        }
    }

    private class Fixture(directory: Path) {
        private val messages = mutableListOf<Pair<String, Boolean>>()
        private lateinit var sessionExit: CompletableFuture<Throwable>

        val connection = UrnetworkDesktopConnection(
            UrnetworkDesktopHostAdapter(directory, "test"),
            prepareTarget = { _, _ ->
                val exit = CompletableFuture<Throwable>()
                sessionExit = exit
                val tunnel = object : PacketTunnelDevice {
                    override val name = "ozero-urnet"
                    override fun readPacket(): ByteArray? = null
                    override fun writePacket(packet: ByteArray) = Unit
                    override fun close() = Unit
                }
                val metadata = UrnetworkDesktopEgressMetadata(
                    tunnel.name, listOf("10.88.0.2/32", "fd88::2/128"), 1500,
                    listOf(
                        UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.1"),
                        UrnetworkControlPlaneEndpoint("connect.bringyour.com", "198.51.100.2"),
                    ),
                )
                UrnetworkDesktopEgressTarget(metadata, tunnel, null) { _, _ ->
                    object : UrnetworkDesktopRuntimeSession {
                        override fun isReady() = !exit.isDone
                        override fun exitSignal() = exit
                        override fun close() = Unit
                    }
                }
            },
        )

        fun start(): CompletableFuture<Throwable> {
            val target = connection.prepareEgressTarget(termsAccepted = true)
            connection.reportOwnedExitOnEdt(target.exitSignal()) {
                messages += it to SwingUtilities.isEventDispatchThread()
            }
            target.start(target.metadata.bypassRoutes)
            return sessionExit
        }

        fun assertReports(vararg expected: String) {
            SwingUtilities.invokeAndWait { assertEquals(expected.map { it to true }, messages) }
        }
    }
}
