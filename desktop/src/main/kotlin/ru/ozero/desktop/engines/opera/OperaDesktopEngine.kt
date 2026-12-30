package ru.ozero.desktop.engines.opera

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.engines.opera.OperaStartupDiagnostics.Event
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.DesktopLogStore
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
) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    // Three sequential 10s upstream calls and up to 15s for FASTEST, shared across retries.
    constructor(binary: Path, workingRoot: Path, startupTimeoutMs: Long = 45_000) :
        this(binary, workingRoot, startupTimeoutMs, OperaDesktopRuntime.system())

    override val id: String = "OPERA"
    private var activeRuntime: OwnedRuntime? = null
    private var pendingCleanup: OwnedRuntime? = null

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        pendingCleanup?.let(::cleanOwned)
        check(activeRuntime == null) { "Previous Opera runtime is still owned" }
        val config = OperaDesktopConfig.parse(configJson)
        check(Files.isRegularFile(binary)) { "Opera desktop binary is missing" }
        if (!runtime.isWindows() && !Files.isExecutable(binary)) {
            throw IllegalStateException("Opera desktop binary is not executable")
        }
        require(runtime.isSupportedPlatform()) { "Opera desktop runtime supports Linux and Windows x86_64 only" }
        Files.createDirectories(workingRoot)
        val deadline = runtime.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs)
        fun attempt(options: OperaDesktopConfig): ProxyEngineSession? = DesktopLoopbackPorts.withFreshPort(
            allocate = runtime.reserveEphemeralPort,
            isTaken = { port ->
                val idle = pendingCleanup == null && activeRuntime == null
                idle && canRetry(deadline) && runtime.isPortTaken(port)
            },
        ) { port -> startOn(options, port, deadline) }
        attempt(config)?.let { return it }
        val selection = if (config.serverAddress == null && config.selection == OperaDesktopSelection.FASTEST) {
            OperaDesktopSelection.FIRST
        } else {
            config.selection
        }
        return checkNotNull(attempt(config.copy(alternateBootstrap = true, selection = selection)))
    }

    private fun startOn(config: OperaDesktopConfig, port: Int, deadline: Long): ProxyEngineSession? {
        val diagnostics = OperaStartupDiagnostics(runtime.record)
        diagnostics.emit(if (config.serverAddress == null) Event.AUTO_START else Event.CSV_START)
        if (config.alternateBootstrap) diagnostics.emit(Event.ALTERNATE_BOOTSTRAP)
        val workDir = Files.createTempDirectory(workingRoot, "opera-")
        var owned = OwnedRuntime(null, null, workDir, null, diagnostics)
        var observation: OperaEndpointObservation? = null
        var failure = Event.LAUNCH_FAILED
        try {
            val csv = createServerCsv(config, workDir)
            owned = owned.copy(serverCsv = csv)
            checkCancellation()
            check(runtime.nanoTime() < deadline) { "Opera startup deadline exceeded" }
            val launched = runtime.launch(buildCommand(config, port, csv), workDir)
            owned = owned.copy(process = launched)
            diagnostics.emit(Event.PROCESS_STARTED)
            observation = if (csv == null) {
                OperaEndpointObservation {
                    diagnostics.emit(Event.ENDPOINT_FAILED)
                    launched.destroyForcibly()
                }
            } else {
                null
            }
            val logger = DesktopEngineOutputLogger(id)
            val reader = logger.drainProtocol(
                launched.inputStream,
                {
                    try {
                        observation?.finish()
                    } finally {
                        diagnostics.finish()
                    }
                },
            ) { line ->
                observation?.accept(line)
                diagnostics.accept(line)
            }
            owned = owned.copy(reader = reader)
            failure = Event.SOCKS_TIMEOUT
            awaitSocksReady(launched, port, deadline)
            diagnostics.emit(Event.SOCKS_READY)
            failure = Event.ENDPOINT_FAILED
            val selected = observation?.await(deadline - runtime.nanoTime())
            if (selected != null) diagnostics.emit(Event.ENDPOINT_CONFIRMED)
            val session = createSession(owned, launched, port, selected)
            checkCancellation()
            check(launched.isAlive) { "Opera process exited during startup" }
            failure = Event.STARTUP_TIMEOUT
            check(runtime.nanoTime() < deadline) { "Opera startup deadline exceeded before session publication" }
            activeRuntime = owned
            return session
        } catch (interrupted: InterruptedException) {
            // Cancellation must not interrupt retirement of the exact child and its output reader.
            Thread.interrupted()
            try {
                diagnostics.emit(Event.CANCELLED)
                runCatching { cleanOwned(owned) }.onFailure(interrupted::addSuppressed)
            } finally {
                Thread.currentThread().interrupt()
            }
            throw IllegalStateException("Opera desktop process failed to become ready", interrupted)
        } catch (error: Exception) {
            val exit = owned.process?.let { runCatching { it.exitValue() }.getOrNull() }
            if (exit == null) diagnostics.emit(failure) else diagnostics.exited(exit)
            val cleanup = runCatching { cleanOwned(owned) }.onFailure(error::addSuppressed)
            // A reported endpoint (including malformed or duplicate output) is never a bootstrap failure.
            val bootstrapExit = exit != null && exit in setOf(9, 10, 12)
            val beforeSelection = failure == Event.SOCKS_TIMEOUT && observation?.hasReportedEndpoint != true
            val eligible = bootstrapExit && beforeSelection && !config.alternateBootstrap
            if (eligible && cleanup.isSuccess && canRetry(deadline)) return null
            throw IllegalStateException("Opera desktop process failed to become ready", error)
        }
    }

    private fun createSession(
        owner: OwnedRuntime,
        launched: Process,
        port: Int,
        selected: String?,
    ): ProxyEngineSession = ProxyEngineSession(
        "127.0.0.1",
        port,
        onExit = launched.onExit().thenApply { it.exitValue() },
        operaSelectedUpstreamHost = selected,
    ) {
        synchronized(this) {
            if (activeRuntime === owner || pendingCleanup === owner) cleanOwned(owner)
        }
    }

    private fun canRetry(deadline: Long): Boolean =
        !Thread.currentThread().isInterrupted && runtime.nanoTime() < deadline

    private fun checkCancellation() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    @Synchronized
    override fun close() {
        (pendingCleanup ?: activeRuntime)?.let(::cleanOwned)
    }

    private fun cleanOwned(owned: OwnedRuntime) {
        try {
            val exited = owned.process?.isAlive == false
            if (exited && activeRuntime === owned) {
                runCatching { owned.process?.exitValue() }.getOrNull()?.let(owned.diagnostics::exited)
            }
            owned.process?.let(runtime.stopProcess)
            check(owned.process?.isAlive != true) { "Opera process did not stop" }
            // Consume buffered final markers before deciding whether an exited child can be replaced.
            if (exited) owned.reader?.join(1_000)
            owned.process?.inputStream?.close()
            owned.reader?.join(1_000)
            check(owned.reader?.isAlive != true) { "Opera native output reader did not stop" }
            cleanup(owned.serverCsv, owned.workDir)
            pendingCleanup = null
            if (activeRuntime === owned) activeRuntime = null
            owned.diagnostics.emit(Event.CLEANED)
        } catch (interrupted: InterruptedException) {
            owned.diagnostics.emit(Event.CLEANUP_FAILED)
            pendingCleanup = owned
            Thread.currentThread().interrupt()
            throw IllegalStateException("Opera runtime cleanup is incomplete", interrupted)
        } catch (failure: Exception) {
            owned.diagnostics.emit(Event.CLEANUP_FAILED)
            pendingCleanup = owned
            throw IllegalStateException("Opera runtime cleanup is incomplete", failure)
        }
    }

    private data class OwnedRuntime(
        val process: Process?,
        val serverCsv: Path?,
        val workDir: Path,
        val reader: Thread?,
        val diagnostics: OperaStartupDiagnostics,
    )

    private fun buildCommand(config: OperaDesktopConfig, port: Int, serverCsv: Path?): List<String> =
        buildDesktopOperaCommand(binary, config, port, serverCsv)

    private fun createServerCsv(config: OperaDesktopConfig, workDir: Path): Path? {
        val address = config.serverAddress ?: return null
        val (host, ip, port) = OperaServerAddress.parse(address)
        val csv = Files.createTempFile(workDir, "opera-endpoint-", ".csv")
        Files.writeString(csv, "country_code,host,ip_address,port\n${config.region.name},$host,$ip,$port\n")
        return csv
    }

    private fun awaitSocksReady(process: Process, port: Int, deadline: Long) {
        var lastError: Exception? = null
        while (runtime.nanoTime() < deadline) {
            if (!process.isAlive) {
                throw IllegalStateException("Opera process exited before SOCKS readiness")
            }
            lastError = probeSocks(port)
            val remaining = deadline - runtime.nanoTime()
            if (remaining <= 0) break
            if (lastError == null) {
                check(process.isAlive) { "Opera process exited during SOCKS readiness" }
                return
            }
            runtime.sleep(TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, 100L))
        }
        throw IllegalStateException("Timed out waiting for Opera SOCKS5 listener", lastError)
    }

    private fun probeSocks(port: Int): Exception? = try {
        if (runtime.isSocks5Ready(port)) null else IllegalStateException("Opera SOCKS5 no-auth negotiation failed")
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        throw interrupted
    } catch (error: Exception) {
        error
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
    val record: (DesktopLogStore.Level, String) -> Unit = { _, _ -> },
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
            record = { level, message -> DesktopLogStore().append(level, "OPERA", message) },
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

/** Adapts the shared command while retaining desktop's IP-only bootstrap and endpoint observation. */
internal fun buildDesktopOperaCommand(
    binary: Path,
    config: OperaDesktopConfig,
    port: Int,
    serverCsv: Path?,
): List<String> {
    val sharedConfig = ru.ozero.engineopera.OperaProxyConfig(
        region = config.region,
        selection = config.selection,
        serverAddress = config.serverAddress,
    )
    val shared = ru.ozero.engineopera.OperaProxyCommand.build(
        binary.toAbsolutePath().toFile(), sharedConfig, port, serverCsv?.toAbsolutePath()?.toFile(),
    )
    return adaptDesktopOperaCommand(shared, config.alternateBootstrap)
}

internal fun adaptDesktopOperaCommand(shared: List<String>, alternateBootstrap: Boolean): List<String> {
    val args = shared.toMutableList()
    val verbosity = args.indexOf("-verbosity")
    check(verbosity > 0 && args.count { it == "-verbosity" } == 1 && args.getOrNull(verbosity + 1) == "40")
    check("-bootstrap-dns" !in args && "-server-selection-test-url" !in args)
    args[verbosity + 1] = "20"
    args += listOf(
        "-bootstrap-dns",
        if (alternateBootstrap) {
            "https://8.8.8.8/dns-query,https://8.8.4.4/dns-query"
        } else {
            "https://1.1.1.1/dns-query,https://1.0.0.1/dns-query"
        },
    )
    if (alternateBootstrap) args += listOf("-server-selection-test-url", "https://example.com/")
    return args
}
