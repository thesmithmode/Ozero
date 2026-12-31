package ru.ozero.desktop.engines.gfvpn

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import ru.ozero.desktop.vpn.core.SocksCredentials

/** Real sockets and real processes shared by the gfVPN v2 end-to-end tests. */
internal class GfVpnE2eSupport : AutoCloseable {
    private val cleanup = mutableListOf<AutoCloseable>()

    fun register(resource: AutoCloseable) {
        cleanup += resource
    }

    override fun close() {
        cleanup.asReversed().forEach { runCatching { it.close() } }
    }

    fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    /** Starts a process, waits until [ready] holds and stops it on [close]. */
    fun startProcess(command: List<String>, log: Path, workDir: Path, ready: () -> Boolean): Process {
        val process = ProcessBuilder(command).directory(workDir.toFile())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        register {
            process.destroy()
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(3, TimeUnit.SECONDS)
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            if (ready()) return process
            check(process.isAlive) { "Test server exited: " + Files.readString(log) }
            Thread.sleep(100)
        }
        error("Test server did not become ready: " + Files.readString(log))
    }

    fun tcpOpen(port: Int): Boolean = runCatching { Socket("127.0.0.1", port).close() }.isSuccess

    /** Local TCP echo server; returns its port. */
    fun startEcho(): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        register(server)
        Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    client.use { socket ->
                        val buffer = ByteArray(4096)
                        val input = socket.getInputStream()
                        val output = socket.getOutputStream()
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            output.flush()
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
        return server.localPort
    }

    fun localTrafficProbe(targetPort: Int, timeoutMs: Int = 15_000): (Int, SocksCredentials) -> Boolean =
        { port, credentials ->
            val marker = "gfVPN local readiness".toByteArray()
            runCatching { socksRoundTrip(port, credentials, targetPort, marker, timeoutMs).contentEquals(marker) }
                .getOrDefault(false)
        }

    /** RFC 1928/1929 CONNECT to 127.0.0.1:[targetPort] through the engine, then echoes [payload]. */
    fun socksRoundTrip(
        socksPort: Int,
        credentials: SocksCredentials,
        targetPort: Int,
        payload: ByteArray,
        timeoutMs: Int = 15_000,
    ): ByteArray = withSocksStream(socksPort, credentials, targetPort, payload, timeoutMs) { input ->
        ByteArray(payload.size).also(input::readFully)
    }

    fun assertSocksStreamClosed(socksPort: Int, credentials: SocksCredentials, targetPort: Int) {
        withSocksStream(socksPort, credentials, targetPort, "offline".toByteArray(), 15_000) { input ->
            // Only a reset or EOF after successful authentication, CONNECT and payload is conclusive.
            val first = try {
                input.read()
            } catch (_: SocketException) {
                -1
            }
            assertEquals(-1, first)
        }
    }

    private fun <T> withSocksStream(
        socksPort: Int, credentials: SocksCredentials, targetPort: Int, payload: ByteArray, timeoutMs: Int,
        read: (DataInputStream) -> T,
    ): T {
        Socket().use { socket ->
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress("127.0.0.1", socksPort), 5_000)
            val out = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())
            out.write(byteArrayOf(5, 1, 2))
            out.flush()
            assertArrayEquals(byteArrayOf(5, 2), ByteArray(2).also(input::readFully))
            val user = credentials.username.toByteArray()
            val pass = credentials.password.toByteArray()
            out.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass)
            out.flush()
            assertArrayEquals(byteArrayOf(1, 0), ByteArray(2).also(input::readFully))
            val portBytes = byteArrayOf((targetPort shr 8).toByte(), (targetPort and 0xff).toByte())
            out.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1) + portBytes)
            out.flush()
            val reply = ByteArray(10).also(input::readFully)
            assertEquals(5, reply[0].toInt())
            assertEquals(0, reply[1].toInt(), "SOCKS5 CONNECT through gfVPN v2 must succeed")
            out.write(payload)
            out.flush()
            return read(input)
        }
    }
}
