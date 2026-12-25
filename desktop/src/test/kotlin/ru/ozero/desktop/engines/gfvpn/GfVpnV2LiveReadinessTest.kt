package ru.ozero.desktop.engines.gfvpn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.SocksCredentials

@EnabledOnOs(OS.LINUX)
class GfVpnV2LiveReadinessTest {
    @Test
    fun `interrupt closes a stalled loopback handshake before its read timeout`() {
        val credentials = SocksCredentials("user", "fixture")
        val result = CompletableFuture<Boolean>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val worker = thread(isDaemon = true) {
                val ready = GfVpnV2Engine.probeAuthenticatedSocks(server.localPort, credentials, 30_000)
                result.complete(!ready && Thread.currentThread().isInterrupted)
            }
            server.accept().use { peer ->
                peer.soTimeout = 5_000
                val input = peer.getInputStream()
                assertEquals(3, input.readNBytes(3).size)
                worker.interrupt()
                assertTrue(result.get(5, TimeUnit.SECONDS))
                assertEquals(-1, input.read())
            }
        }
    }

    @Test
    fun `a runtime lost during the HTTPS probe is discarded before trying the next address`(@TempDir temp: Path) {
        val processes = mutableListOf<ProbeProcess>()
        var probes = 0
        val engine = engine(temp, processes) { _, _ ->
            if (++probes == 1) processes.last().finish()
            true
        }
        val session = engine.start(config)
        try {
            assertEquals(2, probes)
            assertEquals(2, processes.size)
            assertFalse(processes.first().isAlive())
            assertTrue(processes.last().isAlive())
            processes.forEach { assertTrue(it.authenticated.get(5, TimeUnit.SECONDS)) }
            assertTrue(session.isAlive())
            assertEquals("server.example", engine.activeNode?.host)
            assertEquals(1L, Files.list(temp.resolve("work")).use { it.count() })
        } finally {
            session.close()
            engine.closeOwnedProcess()
        }
        assertNull(engine.activeNode)
        assertFalse(processes.last().isAlive())
        assertEquals(0L, Files.list(temp.resolve("work")).use { it.count() })
    }

    @Test
    fun `interruption after a successful probe prevents publication and retry`(@TempDir temp: Path) {
        val processes = mutableListOf<ProbeProcess>()
        val engine = engine(temp, processes) { _, _ ->
            Thread.currentThread().interrupt()
            true
        }
        try {
            val failure = assertThrows(IllegalStateException::class.java) { engine.start(config) }
            assertTrue(failure.message.orEmpty().contains("прерван"))
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(1, processes.size)
            assertFalse(processes.single().isAlive())
            assertNull(engine.activeNode)
        } finally {
            Thread.interrupted()
            engine.closeOwnedProcess()
        }
        assertEquals(0L, Files.list(temp.resolve("work")).use { it.count() })
    }

    private fun engine(
        temp: Path,
        processes: MutableList<ProbeProcess>,
        probe: (Int, SocksCredentials) -> Boolean,
    ): GfVpnV2Engine {
        val binary = Files.createFile(temp.resolve("runtime"))
        Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwx------"))
        return GfVpnV2Engine(
            binaries = { binary },
            workingRoot = temp.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1L },
            ipv4Hosts = mapOf("server.example" to listOf("192.0.2.1", "192.0.2.2")),
            processStarter = { builder ->
                val json = JSONObject(Files.readString(builder.directory().toPath().resolve("config.json")))
                val inbound = json.getJSONArray("inbounds").getJSONObject(0)
                val account = inbound.getJSONObject("settings").getJSONArray("accounts").getJSONObject(0)
                ProbeProcess(inbound.getInt("port"), account.getString("user"), account.getString("pass"))
                    .also { processes += it }
            },
            trafficProbe = probe,
        )
    }

    private class ProbeProcess(port: Int, private val user: String, private val password: String) : Process() {
        private val server = ServerSocket(port, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        private val exit = CompletableFuture<Process>()
        val authenticated = CompletableFuture<Boolean>()

        init {
            thread(isDaemon = true) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = DataInputStream(socket.getInputStream())
                        val output = socket.getOutputStream()
                        check(input.readUnsignedByte() == 5)
                        val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
                        check(2.toByte() in methods)
                        output.write(byteArrayOf(5, 2))
                        check(input.readUnsignedByte() == 1)
                        val username = ByteArray(input.readUnsignedByte()).also(input::readFully)
                            .toString(Charsets.UTF_8)
                        val pass = ByteArray(input.readUnsignedByte()).also(input::readFully).toString(Charsets.UTF_8)
                        val valid = username == user && pass == password
                        output.write(byteArrayOf(1, (if (valid) 0 else 1).toByte()))
                        authenticated.complete(valid)
                    }
                } catch (failure: Exception) {
                    authenticated.completeExceptionally(failure)
                }
            }
        }

        fun finish() {
            server.close()
            exit.complete(this)
        }

        override fun isAlive(): Boolean = !exit.isDone
        override fun exitValue(): Int = if (isAlive()) throw IllegalThreadStateException() else 0
        override fun waitFor(): Int = exitValue()
        override fun destroy() = finish()
        override fun onExit(): CompletableFuture<Process> = exit
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
    }

    private val config = GfVpnV2Engine.configJson(
        listOf("vless://b831381d-6324-4d53-ad4f-8cda48b30811@server.example:443?type=tcp&security=none"),
    )
}
