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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SingboxDesktopProxyEngineTest {
    @Test
    fun `existing SOCKS listener is not readiness when launched process exits during startup`(
        @TempDir temporaryDirectory: Path,
    ) {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        val foreignListener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        foreignListener.soTimeout = 1_000
        val handshakeReceived = CountDownLatch(1)
        val listenerThread = Thread {
            runCatching {
                foreignListener.accept().use { socket ->
                    socket.soTimeout = 1_000
                    val greeting = ByteArray(3)
                    socket.getInputStream().readNBytes(greeting, 0, greeting.size)
                    socket.getOutputStream().write(byteArrayOf(5, 0))
                    socket.getOutputStream().flush()
                    handshakeReceived.countDown()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        val engine = SingboxDesktopProxyEngine(
            executable = executable,
            privateDataDirectory = privateDirectory,
            socksPort = foreignListener.localPort,
            startupTimeoutMillis = 1_000,
            processStarter = { builder ->
                if (builder.command().contains("check")) ExitedProcess(0) else ExitsDuringStartupProcess(80)
            },
        )

        try {
            assertThrows(IllegalStateException::class.java) { engine.start("{}") }
            assertFalse(handshakeReceived.await(100, TimeUnit.MILLISECONDS))
            assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
        } finally {
            engine.close()
            foreignListener.close()
            listenerThread.join(1_000)
        }
        assertFalse(listenerThread.isAlive)
    }

    private class ExitedProcess(private val result: Int) : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = result
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = result
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }

    private class ExitsDuringStartupProcess(delayMillis: Long) : Process() {
        private val finished = CountDownLatch(1)

        @Volatile
        private var alive = true

        init {
            Thread {
                Thread.sleep(delayMillis)
                alive = false
                finished.countDown()
            }.apply {
                isDaemon = true
                start()
            }
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int {
            finished.await()
            return exitValue()
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = finished.await(timeout, unit)
        override fun exitValue(): Int {
            check(!alive) { "process is still running" }
            return 1
        }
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
}
