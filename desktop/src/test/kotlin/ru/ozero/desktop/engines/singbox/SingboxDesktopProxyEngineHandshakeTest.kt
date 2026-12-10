package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SingboxDesktopProxyEngineHandshakeTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `verified SOCKS handshake publishes a live session and closes the child`() {
        EphemeralSocksServer(byteArrayOf(5, 0)).use { server ->
            val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
            val process = ControlledProcess()
            val engine = engine(privateDirectory, server.port, process)

            try {
                val session = engine.start("{}")

                assertEquals("127.0.0.1", session.host)
                assertEquals(server.port, session.port)
                assertTrue(session.isAlive())
                assertTrue(server.greetingSeen.await(2, TimeUnit.SECONDS))
                session.close()

                assertFalse(process.isAlive)
                assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
            } finally {
                engine.close()
            }
        }
    }

    @Test
    fun `incorrect SOCKS method response never publishes a session`() {
        EphemeralSocksServer(byteArrayOf(5, 2)).use { server ->
            val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
            val process = ControlledProcess()
            val engine = engine(privateDirectory, server.port, process, startupTimeoutMillis = 100)

            try {
                assertThrows(IllegalStateException::class.java) { engine.start("{}") }

                assertTrue(server.greetingSeen.await(2, TimeUnit.SECONDS))
                assertFalse(process.isAlive)
                assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
            } finally {
                engine.close()
            }
        }
    }

    private fun engine(
        privateDirectory: Path,
        socksPort: Int,
        process: ControlledProcess,
        startupTimeoutMillis: Long = 1_000,
    ): SingboxDesktopProxyEngine {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "fixture")
        executable.toFile().setExecutable(true)
        return SingboxDesktopProxyEngine(
            executable = executable,
            privateDataDirectory = privateDirectory,
            socksPort = socksPort,
            startupTimeoutMillis = startupTimeoutMillis,
            processStarter = { builder ->
                if (builder.command().contains("check")) ExitedProcess(0) else process
            },
        )
    }

    private class EphemeralSocksServer(private val response: ByteArray) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val greetingSeen = CountDownLatch(1)
        private val worker = Thread(::serve).apply {
            isDaemon = true
            start()
        }

        @Suppress("NestedBlockDepth")
        private fun serve() {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 500
                        val greeting = ByteArray(3)
                        if (socket.getInputStream().readNBytes(greeting, 0, greeting.size) == greeting.size) {
                            greetingSeen.countDown()
                            socket.getOutputStream().write(response)
                            socket.getOutputStream().flush()
                        }
                    }
                } catch (_: java.net.SocketException) {
                    return
                } catch (_: java.io.IOException) {
                    if (server.isClosed) return
                }
            }
        }

        override fun close() {
            server.close()
            worker.join(1_000)
            check(!worker.isAlive) { "SOCKS fixture did not stop" }
        }
    }

    private class ControlledProcess : Process() {
        private val finished = CountDownLatch(1)

        @Volatile private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int {
            finished.await()
            return exitValue()
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = finished.await(timeout, unit)
        override fun exitValue(): Int = if (alive) error("process is still running") else 0
        override fun pid(): Long = 42L
        override fun destroy() {
            alive = false
            finished.countDown()
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun isAlive(): Boolean = alive
    }

    private class ExitedProcess(private val exitCode: Int) : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitCode
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = exitCode
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }
}
