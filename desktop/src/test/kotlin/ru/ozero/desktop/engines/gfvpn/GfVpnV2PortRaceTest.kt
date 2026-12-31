package ru.ozero.desktop.engines.gfvpn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GfVpnV2PortRaceTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun retriesAnOccupiedPortAndRemovesTheFailedAttemptDirectory() {
        val binary = executable()
        val (firstPort, secondPort) = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
            it.localPort to freePort()
        }
        val allocated = ArrayDeque(listOf(firstPort, secondPort))
        val removed = mutableListOf<Path>()
        var starts = 0
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1 },
            processStarter = {
                starts++
                if (starts == 1) throw GfVpnRuntimeExit(1, GfVpnExitCause.LOCAL_BIND)
                SocksReadyProcess(secondPort)
            },
            trafficProbe = { _, _ -> true },
            removeDirectory = {
                removed.add(it)
                deleteTree(it)
            },
        ).also { it.reserveLoopbackPort = { allocated.removeFirst() } }

        engine.start(config()).use { session -> assertEquals(secondPort, session.port) }
        assertEquals(2, starts)
        assertEquals(2, removed.size)
        assertEquals(0, allocated.size)
    }

    @Test
    fun doesNotRetryAnOrdinaryLaunchFailure() {
        val binary = executable()
        var allocated = 0
        var starts = 0
        val removed = mutableListOf<Path>()
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1 },
            processStarter = {
                starts += 1
                throw java.io.IOException("ordinary launch failure")
            },
            trafficProbe = { _, _ -> true },
            removeDirectory = {
                removed.add(it)
                deleteTree(it)
            },
        ).also { engine ->
            engine.reserveLoopbackPort = {
                allocated += 1
                freePort()
            }
        }

        assertThrows(IllegalStateException::class.java) { engine.start(config()) }
        assertEquals(1, starts)
        assertEquals(1, allocated)
        assertEquals(1, removed.size)
    }

    @Test
    fun cancelledVerificationDoesNotRecordFailureOrChangeManualSelection() {
        val binary = executable()
        val port = freePort()
        val messages = mutableListOf<String>()
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1 },
            processStarter = { SocksReadyProcess(port) },
            trafficProbe = { _, _ ->
                Thread.currentThread().interrupt()
                true
            },
            record = messages::add,
        ).also { it.reserveLoopbackPort = { port } }
        val links = listOf(
            "vless://00000000-0000-0000-0000-000000000001@127.0.0.1:443?type=tcp&security=none#first",
            "vless://00000000-0000-0000-0000-000000000002@127.0.0.1:444?type=tcp&security=none#second",
        )
        val nodes = engine.parseConfig(GfVpnV2Engine.configJson(links)).first
        val history = GfVpnAttemptHistory()
        history.begin(nodes, "reliability", true, null).succeeded(nodes.first(), nodes.first())
        engine.attemptHistory = history
        try {
            assertThrows(IllegalStateException::class.java) {
                engine.start(GfVpnV2Engine.configJson(links, nodes.first().key))
            }
            assertTrue(Thread.currentThread().isInterrupted)
            assertNull(engine.activeNode)
            assertEquals(nodes.first(), history.prioritizeCandidates(nodes).first())
            assertTrue(messages.contains("SOCKS ready"))
            assertFalse(messages.contains("HTTPS verified"))
            assertTrue(messages.contains("cleanup completed"))
            assertTrue(messages.none { it.contains("127.0.0.1") || it.contains("00000000") })
        } finally {
            Thread.interrupted()
            engine.closeOwnedProcess()
        }
    }

    private fun executable(): Path = Files.createTempFile(tempDir, "gfvpn-test-", ".bin").also {
        it.toFile().setExecutable(true, true)
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun config(): String = GfVpnV2Engine.configJson(
        listOf("vless://00000000-0000-0000-0000-000000000001@127.0.0.1:443?type=tcp&security=none#race"),
    )

    private fun deleteTree(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }

    internal class SocksReadyProcess(port: Int) : Process() {
        private val listener = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
        private val exitFuture = CompletableFuture<Process>()

        @Volatile private var running = true

        private val worker = Thread {
            while (running) {
                val socket = runCatching { listener.accept() }.getOrNull() ?: break
                socket.use {
                    val input = it.getInputStream()
                    val output = it.getOutputStream()
                    if (input.readNBytes(3).size == 3) {
                        output.write(byteArrayOf(5, 2))
                        output.flush()
                        val version = input.read()
                        val userLength = input.read()
                        if (version >= 0 && userLength >= 0) {
                            input.readNBytes(userLength)
                            val passwordLength = input.read()
                            if (passwordLength >= 0) input.readNBytes(passwordLength)
                            output.write(byteArrayOf(1, 0))
                            output.flush()
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            worker.join()
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            worker.join(unit.toMillis(timeout))
            return !worker.isAlive
        }
        override fun exitValue(): Int = if (running) throw IllegalThreadStateException() else 0
        override fun destroy() {
            running = false
            listener.close()
            exitFuture.complete(this)
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun isAlive(): Boolean = running
        override fun onExit(): CompletableFuture<Process> = exitFuture
    }
}
