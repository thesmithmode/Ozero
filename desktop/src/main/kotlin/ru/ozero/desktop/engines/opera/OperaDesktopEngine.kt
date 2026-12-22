package ru.ozero.desktop.engines.opera

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts
import ru.ozero.desktop.vpn.core.ProxyEngineSession

/**
 * Starts the pinned upstream Opera proxy CLI and exposes its verified local SOCKS5 listener.
 * This is an engine process adapter; system-wide VPN routing is provided by a separate tunnel layer.
 */
class OperaDesktopEngine internal constructor(
    private val binary: Path,
    private val workingRoot: Path,
    private val startupTimeoutMs: Long,
    private val runtime: OperaDesktopRuntime,
) : DesktopLoopbackOnlyProxyEngine {
    constructor(binary: Path, workingRoot: Path, startupTimeoutMs: Long = 25_000) :
        this(binary, workingRoot, startupTimeoutMs, OperaDesktopRuntime.system())

    override val id: String = "OPERA"
    private var activeProcess: Process? = null
    private var pendingCleanup: OwnedRuntime? = null

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        pendingCleanup?.let(::cleanOwned)
        check(activeProcess == null) { "Previous Opera runtime is still owned" }
        val config = OperaDesktopConfig.parse(configJson)
        check(Files.isRegularFile(binary)) { "Opera desktop binary is missing: $binary" }
        if (!runtime.isWindows() && !Files.isExecutable(binary)) {
            throw IllegalStateException("Opera desktop binary is not executable: $binary")
        }
        require(runtime.isSupportedPlatform()) { "Opera desktop runtime supports Linux and Windows x86_64 only" }
        Files.createDirectories(workingRoot)
        return DesktopLoopbackPorts.withFreshPort(
            allocate = runtime.reserveEphemeralPort,
            isTaken = runtime.isPortTaken,
        ) { port -> startOn(config, port) }
    }

    private fun startOn(config: OperaDesktopConfig, port: Int): ProxyEngineSession {
        val workDir = Files.createTempDirectory(workingRoot, "opera-")
        var serverCsv: Path? = null
        var process: Process? = null
        try {
            serverCsv = createServerCsv(config, workDir)
            val command = buildCommand(config, port, serverCsv)
            val launched = runtime.launch(command, workDir)
            process = launched
            DesktopEngineOutputLogger(id).drain(launched.inputStream)
            awaitSocksReady(launched, port)
            activeProcess = launched
            return ProxyEngineSession(
                "127.0.0.1",
                port,
                onExit = launched.onExit().thenApply { it.exitValue() },
            ) {
                synchronized(this) {
                    if (activeProcess === launched || pendingCleanup?.process === launched) {
                        cleanOwned(OwnedRuntime(launched, serverCsv, workDir))
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            runCatching { cleanOwned(OwnedRuntime(process, serverCsv, workDir)) }.onFailure(interrupted::addSuppressed)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Opera desktop process failed to become ready", interrupted)
        } catch (error: Exception) {
            runCatching { cleanOwned(OwnedRuntime(process, serverCsv, workDir)) }.onFailure(error::addSuppressed)
            throw IllegalStateException("Opera desktop process failed to become ready", error)
        }
    }

    private fun cleanOwned(owned: OwnedRuntime) {
        try {
            owned.process?.let(runtime.stopProcess)
            check(owned.process?.isAlive != true) { "Opera process did not stop" }
            cleanup(owned.serverCsv, owned.workDir)
            pendingCleanup = null
            if (activeProcess === owned.process) activeProcess = null
        } catch (interrupted: InterruptedException) {
            pendingCleanup = owned
            Thread.currentThread().interrupt()
            throw IllegalStateException("Opera runtime cleanup is incomplete", interrupted)
        } catch (failure: Exception) {
            pendingCleanup = owned
            throw IllegalStateException("Opera runtime cleanup is incomplete", failure)
        }
    }

    private data class OwnedRuntime(val process: Process?, val serverCsv: Path?, val workDir: Path)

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
                addAll(
                    listOf(
                        "-bootstrap-dns",
                        "https://1.1.1.1/dns-query,https://8.8.8.8/dns-query,https://dns.quad9.net/dns-query",
                        "-server-selection-test-url",
                        "https://example.com/",
                    )
                )
            }
            serverCsv?.let { addAll(listOf("-discover-csv", it.toAbsolutePath().toString())) }
        }
    }

    private fun createServerCsv(config: OperaDesktopConfig, workDir: Path): Path? {
        val address = config.serverAddress ?: return null
        val (host, ip, port) = OperaServerAddress.parse(address)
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
        val deadline = runtime.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs)
        var lastError: Exception? = null
        while (runtime.nanoTime() < deadline) {
            if (!process.isAlive) {
                throw IllegalStateException("Opera process exited before SOCKS readiness")
            }
            try {
                if (runtime.isSocks5Ready(port)) {
                    check(process.isAlive) { "Opera process exited during SOCKS readiness" }
                    return
                }
                lastError = IllegalStateException("Opera SOCKS5 no-auth negotiation failed")
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw interrupted
            } catch (error: Exception) {
                lastError = error
            }
            runtime.sleep(100)
        }
        throw IllegalStateException("Timed out waiting for Opera SOCKS5 listener", lastError)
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
}

internal class OperaDesktopRuntime(
    val launch: (List<String>, Path) -> Process,
    val reserveEphemeralPort: () -> Int,
    val isSocks5Ready: (Int) -> Boolean,
    val nanoTime: () -> Long,
    val sleep: (Long) -> Unit,
    val stopProcess: (Process) -> Unit,
    val isWindows: () -> Boolean,
    val isSupportedPlatform: () -> Boolean,
    val isPortTaken: (Int) -> Boolean = { false },
) {
    companion object {
        fun system(): OperaDesktopRuntime = OperaDesktopRuntime(
            launch = { command, workDir ->
                ProcessBuilder(parentBoundCommand(command))
                    .directory(workDir.toFile())
                    .redirectErrorStream(true)
                    .let(::startParentBoundProcess)
            },
            reserveEphemeralPort = DesktopLoopbackPorts::allocate,
            isSocks5Ready = ::probeSocks5,
            nanoTime = System::nanoTime,
            sleep = Thread::sleep,
            stopProcess = ::stopProcess,
            isWindows = { System.getProperty("os.name").lowercase(java.util.Locale.ROOT).contains("windows") },
            isSupportedPlatform = ::isSupportedPlatform,
            isPortTaken = DesktopLoopbackPorts::isTaken,
        )

        private fun probeSocks5(port: Int): Boolean = Socket().use { socket ->
            socket.soTimeout = 500
            socket.connect(InetSocketAddress("127.0.0.1", port), 300)
            socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
            socket.getOutputStream().flush()
            val reply = socket.getInputStream().readNBytes(2)
            reply.size == 2 && reply[0] == 0x05.toByte() && reply[1] == 0x00.toByte()
        }

        private fun stopProcess(process: Process) {
            if (!process.isAlive) return
            process.destroy()
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                check(process.waitFor(2, TimeUnit.SECONDS)) { "Opera process did not stop" }
            }
        }

        private fun isSupportedPlatform(): Boolean {
            val os = System.getProperty("os.name").lowercase(java.util.Locale.ROOT)
            val arch = System.getProperty("os.arch").lowercase(java.util.Locale.ROOT)
            val x64 = arch in setOf("amd64", "x86_64", "x64")
            return x64 && (os.contains("linux") || os.contains("windows"))
        }
    }
}
