package ru.ozero.desktop.session

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.urnetwork.UrnetworkControlPlaneEndpoint
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressMetadata
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.engines.urnetwork.UrnetworkAuthAction
import ru.ozero.desktop.engines.urnetwork.UrnetworkAuthCategory
import ru.ozero.desktop.engines.urnetwork.UrnetworkAuthDiagnostic
import ru.ozero.desktop.reportOwnedExitOnEdt
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkDisconnectReasonChainTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `journal keeps structured auth categories and rejects fabricated details`() {
        val idle = idleSnapshots()
        val messages = UrnetworkAuthAction.entries.flatMap { action ->
            UrnetworkAuthCategory.entries.map { category -> UrnetworkAuthDiagnostic(action, category).safeMessage() } +
                listOf(100, 400, 599).map { status ->
                    UrnetworkAuthDiagnostic(action, UrnetworkAuthCategory.HTTP, status).safeMessage()
                }
        }
        for (message in messages) {
            val state = idle.urNetwork.copy(
                state = UrnetworkDesktopConnection.State.FAILED,
                failure = message,
                diagnosticFailure = IOException(message, IOException("private-cause-marker")),
            )
            val event = desktopConnectionTransition(idle, idle.copy(urNetwork = state)).events.single()
            assertEquals(message, event.message)
            assertEquals(message, event.failure?.message)
            assertEquals(null, event.failure?.cause)
        }
        for (forged in listOf(
            "URnetwork auth: action=login category=timeout private-marker",
            "URnetwork auth: action=private-marker category=timeout",
            "URnetwork auth: action=login category=private-marker",
            "URnetwork auth: action=login category=http status=400private-marker",
            "URnetwork auth: action=login category=http status=999",
        )) {
            val state = idle.urNetwork.copy(
                state = UrnetworkDesktopConnection.State.FAILED,
                failure = forged,
                diagnosticFailure = IOException(forged),
            )
            val event = desktopConnectionTransition(idle, idle.copy(urNetwork = state)).events.single()
            assertEquals("URnetwork connection failed", event.message)
            assertFalse(event.message.contains("private-marker"))
        }
    }

    @Test
    fun `interrupted session keeps internal cause without exposing its message`() {
        val exit = CompletableFuture<Throwable>()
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
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test"), prepareTarget = {
            UrnetworkDesktopEgressTarget(metadata, tunnel, null) { _, _ ->
                object : UrnetworkDesktopRuntimeSession {
                    override fun isReady() = !exit.isDone
                    override fun exitSignal() = exit
                    override fun close() = Unit
                }
            }
        })
        try {
            val target = connection.prepareEgressTarget()
            var userMessage: String? = null
            connection.reportOwnedExitOnEdt(target.exitSignal()) { userMessage = it }
            target.start(metadata.bypassRoutes)
            val previous = idleSnapshots().copy(urNetwork = connection.snapshot())
            val original = InterruptedException("private-interruption-marker")
            exit.complete(original)
            SwingUtilities.invokeAndWait { }
            val snapshot = connection.snapshot()
            val event = desktopConnectionTransition(previous, previous.copy(urNetwork = snapshot)).events.single()
            assertSame(original, snapshot.diagnosticFailure)
            assertEquals("URnetwork-сеанс завершился неожиданно; защита маршрутов сохранена.", userMessage)
            assertEquals("URnetwork connection failed", event.message)
            assertEquals(null, event.failure?.cause)
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun `failed cleanup takes precedence over earlier session exit`() {
        val exit = CompletableFuture<Throwable>()
        val cleanupFailure = IOException("cleanup failed")
        var failClose = true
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
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test"), prepareTarget = {
            UrnetworkDesktopEgressTarget(metadata, tunnel, null) { _, _ ->
                object : UrnetworkDesktopRuntimeSession {
                    override fun isReady() = !exit.isDone
                    override fun exitSignal() = exit
                    override fun close() {
                        if (failClose) throw cleanupFailure
                    }
                }
            }
        })
        val target = connection.prepareEgressTarget()
        target.start(metadata.bypassRoutes)
        exit.complete(IOException("URnetwork packet path failed"))
        val thrown = assertThrows(IOException::class.java) { connection.disconnect() }
        assertEquals("URnetwork egress target cleanup is incomplete", thrown.message)
        assertSame(cleanupFailure, thrown.cause)
        val snapshot = connection.snapshot()
        assertEquals(UrnetworkDesktopConnection.State.FAILED, snapshot.state)
        assertEquals("URnetwork egress target cleanup is incomplete", snapshot.failure)
        assertSame(thrown, snapshot.diagnosticFailure)
        assertTrue(snapshot.cleanupPending)
        val event = desktopConnectionTransition(
            idleSnapshots(),
            idleSnapshots().copy(urNetwork = snapshot),
        ).events.single()
        assertEquals("URnetwork egress target cleanup is incomplete", event.message)
        assertEquals("URnetwork egress target cleanup is incomplete", event.failure?.message)
        assertEquals(null, event.failure?.cause)
        assertTrue(event.failure!!.suppressed.isEmpty())
        failClose = false
        connection.disconnect()
    }

    @Test
    fun `session failure reaches journal and user without private cause`() {
        val exit = CompletableFuture<Throwable>()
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
        val connection = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(directory, "test"), prepareTarget = {
            UrnetworkDesktopEgressTarget(metadata, tunnel, null) { _, _ ->
                object : UrnetworkDesktopRuntimeSession {
                    override fun isReady() = !exit.isDone
                    override fun exitSignal() = exit
                    override fun close() = Unit
                }
            }
        })
        try {
            val target = connection.prepareEgressTarget()
            var userMessage: String? = null
            connection.reportOwnedExitOnEdt(target.exitSignal()) { userMessage = it }
            target.start(metadata.bypassRoutes)
            val previous = idleSnapshots().copy(urNetwork = connection.snapshot())
            val original = IOException("URnetwork provide mode failed", IOException("private-cause-marker")).apply {
                addSuppressed(IOException("private-suppressed-marker"))
                addSuppressed(IOException("URnetwork provide mode failed"))
            }
            exit.complete(original)
            SwingUtilities.invokeAndWait { }
            val snapshot = connection.snapshot()
            val event = desktopConnectionTransition(previous, previous.copy(urNetwork = snapshot)).events.single()
            val logFile = directory.resolve("desktop.log")
            val log = DesktopLogStore(logFile)
            val failure = event.failure
            if (failure == null) {
                log.append(event.level, event.component, event.message)
            } else {
                log.appendFailure(event.component, event.message, failure)
            }
            val journal = Files.readString(logFile)
            assertEquals(UrnetworkDesktopConnection.State.FAILED, snapshot.state)
            assertEquals("URnetwork provide mode failed", userMessage)
            assertTrue(journal.contains("URnetwork provide mode failed"))
            assertFalse(journal.contains("private-cause-marker"))
            assertFalse(journal.contains("private-suppressed-marker"))
            assertFalse(userMessage.orEmpty().contains("private-cause-marker"))
            assertFalse(snapshot.toString().contains("private-cause-marker"))
            assertFalse(snapshot.toString().contains("private-suppressed-marker"))
            assertSame(original, snapshot.diagnosticFailure)
            assertEquals("URnetwork provide mode failed", event.failure?.message)
            assertEquals(null, event.failure?.cause)
            assertEquals("URnetwork provide mode failed", event.failure!!.suppressed.single().message)
            assertEquals(null, event.failure!!.suppressed.single().cause)
        } finally {
            connection.disconnect()
        }
    }
}
