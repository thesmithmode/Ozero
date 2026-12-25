package ru.ozero.desktop.engines.opera

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OperaDesktopEngineLifecycleTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `Linux readiness and client traffic use the owned loopback listener`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 2, loopback).use { listener ->
            listener.soTimeout = 5_000
            val peer = CompletableFuture.runAsync {
                serveSocksGreeting(listener)
                serveSocksTraffic(listener)
            }
            val process = FakeProcess()
            val runtime = OperaDesktopRuntime(
                launch = { _, _ -> process },
                reserveEphemeralPort = { listener.localPort },
                isSocks5Ready = OperaDesktopRuntime.system().isSocks5Ready,
                nanoTime = System::nanoTime,
                sleep = Thread::sleep,
                stopProcess = { it.destroy() },
                isWindows = { false },
                isSupportedPlatform = { true },
            )
            val binary = Files.createFile(directory.resolve("opera-proxy"))
            assertTrue(binary.toFile().setExecutable(true))
            val session = OperaDesktopEngine(binary, workingRoot(), 5_000, runtime).start("{}")
            assertEquals("93.184.216.34", session.operaSelectedUpstreamHost)
            try {
                Socket(loopback, session.port).use { socket ->
                    socket.soTimeout = 5_000
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    output.write(byteArrayOf(5, 1, 0))
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    output.write(byteArrayOf(5, 1, 0, 1, 192.toByte(), 0, 2, 1, 1, 187.toByte()))
                    val reply = ByteArray(10)
                    input.readFully(reply)
                    assertEquals(0, reply[1].toInt())
                    output.write("traffic".toByteArray())
                    val echoed = ByteArray(7)
                    input.readFully(echoed)
                    assertEquals("traffic", echoed.toString(Charsets.UTF_8))
                }
                peer.get(5, TimeUnit.SECONDS)
            } finally {
                session.close()
            }
            assertFalse(process.isAlive)
            assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        }
    }

    private fun serveSocksGreeting(listener: ServerSocket) {
        listener.accept().use { socket ->
            socket.soTimeout = 5_000
            val input = DataInputStream(socket.getInputStream())
            check(input.readUnsignedByte() == 5 && input.readUnsignedByte() == 1 && input.readUnsignedByte() == 0)
            socket.getOutputStream().write(byteArrayOf(5, 0))
        }
    }

    private fun serveSocksTraffic(listener: ServerSocket) {
        listener.accept().use { socket ->
            socket.soTimeout = 5_000
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            check(input.readUnsignedByte() == 5 && input.readUnsignedByte() == 1 && input.readUnsignedByte() == 0)
            output.write(byteArrayOf(5, 0))
            val request = ByteArray(10)
            input.readFully(request)
            check(request.contentEquals(byteArrayOf(5, 1, 0, 1, 192.toByte(), 0, 2, 1, 1, 187.toByte())))
            output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
            val payload = ByteArray(7)
            input.readFully(payload)
            output.write(payload)
        }
    }

    @Test
    fun `startup failure stops process and removes session files`() {
        val process = FakeProcess().apply { finish(1) }
        val runtime = fakeRuntime(process, socksReady = { false })
        val engine = engine(runtime)

        assertThrows(IllegalStateException::class.java) { engine.start("{}") }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        assertFalse(process.isAlive)
        assertEquals(1, process.exitValue())
    }

    @Test
    fun `readiness timeout stops process and removes session files`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(process, socksReady = { false })
        val engine = engine(runtime, startupTimeoutMs = 250)

        assertThrows(IllegalStateException::class.java) { engine.start("{}") }

        assertFalse(process.isAlive)
        assertEquals(1, process.destroyCalls)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `rejects ready endpoint after process exits during probe`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(process, socksReady = {
            process.finish(1)
            true
        })

        assertThrows(IllegalStateException::class.java) { engine(runtime).start("{}") }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `close stops process and deletes working directory and pinned server file`() {
        val process = FakeProcess()
        val engine = engine(fakeRuntime(process, socksReady = { true }))
        val session = engine.start("""{"serverAddress":"vpn.example,198.51.100.8:443"}""")

        val hasCsv = Files.walk(workingRoot()).use { paths ->
            paths.anyMatch { it.fileName.toString().endsWith(".csv") }
        }
        assertTrue(hasCsv)
        session.close()

        assertFalse(process.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `failed startup cleanup retains process and files until the next start retries`() {
        val first = FakeProcess()
        val second = FakeProcess()
        var launches = 0
        var stopAttempts = 0
        var clock = 0L
        val runtime = OperaDesktopRuntime(
            launch = { _, _ -> if (++launches == 1) first else second },
            reserveEphemeralPort = { 43123 },
            isSocks5Ready = { launches > 1 },
            nanoTime = { clock },
            sleep = { clock += TimeUnit.MILLISECONDS.toNanos(it) },
            stopProcess = {
                if (++stopAttempts == 1) error("stop temporarily failed")
                it.destroy()
            },
            isWindows = { true },
            isSupportedPlatform = { true },
        )
        val engine = engine(runtime)
        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start("""{"serverAddress":"vpn.example,198.51.100.8:443"}""")
        }
        assertTrue(failure.cause!!.suppressed.isNotEmpty())
        assertTrue(first.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isPresent })

        engine.start("{}").close()

        assertFalse(first.isAlive)
        assertFalse(second.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `failed close is retried before restart and stale close leaves replacement running`() {
        val first = FakeProcess()
        val second = FakeProcess()
        var launches = 0
        var stops = 0
        val runtime = OperaDesktopRuntime(
            launch = { _, _ -> if (++launches == 1) first else second },
            reserveEphemeralPort = { 43123 },
            isSocks5Ready = { true },
            nanoTime = { 0L },
            sleep = { error("Unexpected wait") },
            stopProcess = {
                if (++stops == 1) error("stop temporarily failed")
                it.destroy()
            },
            isWindows = { true },
            isSupportedPlatform = { true },
        )
        val engine = engine(runtime)
        val stale = engine.start("{}")
        assertThrows(IllegalStateException::class.java) { stale.close() }
        assertTrue(first.isAlive)

        val replacement = engine.start("{}")
        assertFalse(first.isAlive)
        stale.close()
        assertTrue(second.isAlive)
        assertEquals(2, stops)
        replacement.close()
        assertFalse(second.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `default command binds loopback and uses configured fastest selection without discovery file`() {
        val process = FakeProcess()
        var command: List<String>? = null
        val runtime = fakeRuntime(
            process,
            socksReady = { true },
            onLaunch = { launched, _ -> command = launched },
        )

        engine(runtime).start("{}").close()

        val arguments = requireNotNull(command)
        assertTrue(arguments.containsAll(listOf("-bind-address", "127.0.0.1:43123", "-socks-mode")))
        assertTrue(arguments.containsAll(listOf("-country", "EU", "-server-selection", "fastest")))
        assertEquals(
            "https://1.1.1.1/dns-query,https://1.0.0.1/dns-query",
            arguments[arguments.indexOf("-bootstrap-dns") + 1],
        )
        assertFalse(arguments.contains("-discover-csv"))
    }

    @Test
    fun `automatic selection cannot publish SOCKS without its exact selected endpoint`() {
        val invalid = listOf(
            "",
            "Selected endpoint address: 93.184.216.34:443\n",
            "MAIN    : 2026/12/24 12:00:00 main.go:1: INFO     Selected endpoint address: 127.0.0.1:443\n",
            "MAIN    : 2026/12/24 12:00:00 main.go:1: INFO     Selected endpoint address: host.example:443\n",
        )
        val binary = Files.createFile(directory.resolve("opera-proxy"))
        for (line in invalid) {
            val child = FakeProcess(line)
            val engine = OperaDesktopEngine(binary, workingRoot(), 500, fakeRuntime(child, socksReady = { true }))
            assertThrows(IllegalStateException::class.java) { engine.start("{}") }
            assertFalse(child.isAlive)
            assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        }
    }

    @Test
    fun `custom server writes discovery csv and alternate bootstrap arguments`() {
        val process = FakeProcess()
        var command: List<String>? = null
        val runtime = fakeRuntime(
            process,
            socksReady = { true },
            onLaunch = { launched, _ -> command = launched },
        )
        val config = """
            {
              "region":"AS",
              "selection":"random",
              "alternateBootstrap":true,
              "serverAddress":"vpn.example,198.51.100.8:443"
            }
        """.trimIndent()
        val session = engine(runtime).start(config)

        val arguments = requireNotNull(command)
        assertTrue(arguments.containsAll(listOf("-country", "AS", "-server-selection", "first")))
        assertEquals(
            "https://1.1.1.1/dns-query,https://1.0.0.1/dns-query",
            arguments[arguments.indexOf("-bootstrap-dns") + 1],
        )
        assertTrue(arguments.contains("https://example.com/"))
        val csvPath = Path.of(arguments[arguments.indexOf("-discover-csv") + 1])
        assertEquals(workingRoot(), csvPath.parent.parent)
        assertEquals(
            "country_code,host,ip_address,port\nAS,vpn.example,198.51.100.8,443\n",
            Files.readString(csvPath),
        )
        assertTrue(Files.exists(csvPath))

        session.close()

        assertFalse(Files.exists(csvPath))
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `unsupported runtime is rejected before creating session files`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(process, socksReady = { true }, supported = false)

        assertThrows(IllegalArgumentException::class.java) { engine(runtime).start("{}") }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        assertEquals(0, process.destroyCalls)
    }

    @Test
    fun `port reservation failure cleans the created working directory`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(process, socksReady = { true }, reservePort = { error("no free port") })

        assertThrows(IllegalStateException::class.java) { engine(runtime).start("{}") }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `launch failure removes pinned server csv and working directory`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(
            process,
            socksReady = { true },
            launchFailure = IllegalStateException("launcher unavailable"),
        )

        assertThrows(IllegalStateException::class.java) {
            engine(runtime).start("""{"serverAddress":"vpn.example,198.51.100.8:443"}""")
        }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        assertEquals(0, process.destroyCalls)
    }

    private fun engine(runtime: OperaDesktopRuntime, startupTimeoutMs: Long = 250): OperaDesktopEngine {
        val binary = Files.createFile(directory.resolve("opera-proxy"))
        return OperaDesktopEngine(binary, workingRoot(), startupTimeoutMs, runtime)
    }

    private fun workingRoot(): Path = directory.resolve("runtime-data").also { Files.createDirectories(it) }

    private fun fakeRuntime(
        process: FakeProcess,
        socksReady: (Int) -> Boolean,
        onLaunch: (List<String>, Path) -> Unit = { _, _ -> },
        supported: Boolean = true,
        reservePort: () -> Int = { 43123 },
        launchFailure: Exception? = null,
    ) = OperaDesktopRuntime(
        launch = { command, workDir ->
            onLaunch(command, workDir)
            launchFailure?.let { throw it }
            process
        },
        reserveEphemeralPort = reservePort,
        isSocks5Ready = socksReady,
        nanoTime = { clockNanos },
        sleep = { millis -> clockNanos += TimeUnit.MILLISECONDS.toNanos(millis) },
        stopProcess = { running ->
            if (running.isAlive) running.destroy()
            check(!running.isAlive)
        },
        isWindows = { true },
        isSupportedPlatform = { supported },
    )

    private var clockNanos = 0L

    private class FakeProcess(
        private val nativeOutput: String =
            "MAIN    : 2026/12/24 12:00:00 main.go:1044: INFO     Selected endpoint address: 93.184.216.34:443\n",
    ) : Process() {
        private val exit = CompletableFuture<Process>()

        @Volatile private var alive = true
        private var exitCode = 0
        var destroyCalls = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(nativeOutput.toByteArray())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else exitCode
        override fun destroy() {
            destroyCalls++
            finish(0)
        }
        override fun isAlive(): Boolean = alive
        override fun destroyForcibly(): Process {
            finish(137)
            return this
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun onExit(): CompletableFuture<Process> = exit

        fun finish(code: Int) {
            alive = false
            exitCode = code
            exit.complete(this)
        }
    }
}
