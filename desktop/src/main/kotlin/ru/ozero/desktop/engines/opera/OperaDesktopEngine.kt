package ru.ozero.desktop.engines.opera

import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession

/**
 * Starts the pinned upstream Opera proxy CLI and exposes its verified local SOCKS5 listener.
 * This is an engine process adapter; system-wide VPN routing is provided by a separate tunnel layer.
 */
class OperaDesktopEngine(
    private val binary: Path,
    private val workingRoot: Path,
    private val startupTimeoutMs: Long = 25_000,
) : DesktopProxyEngine {
    override val id: String = "OPERA"

    override fun start(configJson: String): ProxyEngineSession {
        val config = OperaDesktopConfig.parse(configJson)
        check(Files.isRegularFile(binary)) { "Opera desktop binary is missing: $binary" }
        if (!isWindows() && !Files.isExecutable(binary)) {
            throw IllegalStateException("Opera desktop binary is not executable: $binary")
        }
        require(isSupportedPlatform()) { "Opera desktop runtime supports Linux and Windows x86_64 only" }
        Files.createDirectories(workingRoot)
        val workDir = Files.createTempDirectory(workingRoot, "opera-")
        var serverCsv: Path? = null
        var process: Process? = null
        try {
            val port = reserveEphemeralPort()
            serverCsv = createServerCsv(config, workDir)
            val command = buildCommand(config, port, serverCsv)
            val launched = ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start()
            process = launched
            Thread({
                runCatching { launched.inputStream.use { it.transferTo(OutputStream.nullOutputStream()) } }
            }, "opera-desktop-output").apply {
                isDaemon = true
                start()
            }
            awaitSocksReady(launched, port)
            return ProxyEngineSession(
                "127.0.0.1",
                port,
                onExit = launched.onExit().thenApply { it.exitValue() },
            ) {
                try {
                    stopProcess(launched)
                } finally {
                    cleanup(serverCsv, workDir)
                }
            }
        } catch (error: Exception) {
            try {
                process?.let(::stopProcess)
            } finally {
                cleanup(serverCsv, workDir)
            }
            throw IllegalStateException("Opera desktop process failed to become ready", error)
        }
    }

    private fun buildCommand(config: OperaDesktopConfig, port: Int, serverCsv: Path?): List<String> {
        val selection = if (serverCsv != null) OperaDesktopSelection.FIRST else config.selection
        return buildList {
            add(binary.toAbsolutePath().toString())
            addAll(listOf("-bind-address", "127.0.0.1:$port", "-socks-mode"))
            addAll(listOf("-country", config.region.name))
            addAll(listOf("-server-selection", selection.argument))
            addAll(listOf("-server-selection-timeout", "15s", "-server-selection-dl-limit", "65536"))
            addAll(listOf("-timeout", "10s", "-init-retries", "1", "-verbosity", "40"))
            if (config.alternateBootstrap) {
                addAll(listOf(
                    "-bootstrap-dns",
                    "https://1.1.1.1/dns-query,https://8.8.8.8/dns-query,https://dns.quad9.net/dns-query",
                    "-server-selection-test-url",
                    "https://example.com/",
                ))
            }
            serverCsv?.let { addAll(listOf("-discover-csv", it.toAbsolutePath().toString())) }
        }
    }

    private fun createServerCsv(config: OperaDesktopConfig, workDir: Path): Path? {
        val address = config.serverAddress ?: return null
        val match = Regex("([A-Za-z0-9.-]+),([0-9.]+):([1-9][0-9]{0,4})").matchEntire(address)
            ?: throw IllegalArgumentException("Invalid Opera server address")
        val (host, ip, port) = match.destructured
        val csv = Files.createTempFile(workDir.parent, "opera-endpoint-", ".csv")
        try {
            Files.writeString(
                csv,
                "country_code,host,ip_address,port\n${config.region.name},$host,$ip,$port\n",
            )
            return csv
        } catch (error: Exception) {
            Files.deleteIfExists(csv)
            throw error
        }
    }

    private fun awaitSocksReady(process: Process, port: Int) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs)
        var lastError: Exception? = null
        while (System.nanoTime() < deadline) {
            if (!process.isAlive) {
                throw IllegalStateException("Opera process exited before SOCKS readiness")
            }
            try {
                Socket().use { socket ->
                    socket.soTimeout = 500
                    socket.connect(InetSocketAddress("127.0.0.1", port), 300)
                    socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                    socket.getOutputStream().flush()
                    val reply = socket.getInputStream().readNBytes(2)
                    if (reply.size == 2 && reply[0] == 0x05.toByte() && reply[1] == 0x00.toByte()) return
                    lastError = IllegalStateException("Opera SOCKS5 no-auth negotiation failed")
                }
            } catch (error: Exception) {
                lastError = error
            }
            Thread.sleep(100)
        }
        throw IllegalStateException("Timed out waiting for Opera SOCKS5 listener", lastError)
    }

    private fun reserveEphemeralPort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun stopProcess(process: Process) {
        if (!process.isAlive) return
        process.destroy()
        if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            check(process.waitFor(2, TimeUnit.SECONDS)) { "Opera process did not stop" }
        }
    }

    private fun cleanup(serverCsv: Path?, workDir: Path) {
        try {
            serverCsv?.let(Files::deleteIfExists)
        } finally {
            deleteTree(workDir)
        }
    }

    private fun deleteTree(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private fun isWindows(): Boolean = System.getProperty("os.name").lowercase(java.util.Locale.ROOT).contains("windows")

    private fun isSupportedPlatform(): Boolean {
        val os = System.getProperty("os.name").lowercase(java.util.Locale.ROOT)
        val arch = System.getProperty("os.arch").lowercase(java.util.Locale.ROOT)
        val x64 = arch in setOf("amd64", "x86_64", "x64")
        return x64 && (os.contains("linux") || os.contains("windows"))
    }
}
