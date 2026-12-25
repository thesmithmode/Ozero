package ru.ozero.desktop.engines.byedpi

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.DesktopUiText
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

/**
 * Owns the staged CIADPI process and returns its verified loopback SOCKS5 endpoint.
 * The proxy process is separate from the OS tunnel; the caller must route traffic through
 * the returned endpoint.
 *
 * Serialized config shape: `{"args":"-Kt,h -o1 -e97 -An","socksPort":1080}`.
 * Optional `hostsMode` (`DISABLED`, `WHITELIST`, or `BLACKLIST`) and `hosts` entries mirror
 * the Android engine config. The executable path must point to the staged Linux/Windows x64
 * `ciadpi` runtime.
 */
class ByeDpiDesktopEngine private constructor(
    executable: Path,
    private val startupTimeoutMillis: Long,
    private val shutdownTimeoutMillis: Long,
    private val processLauncherOverride: ByeDpiProcessLauncher?,
    private val availabilityProviderOverride: (() -> ByeDpiDesktopCapabilities)?,
    private val portAllocatorOverride: (() -> Int)?,
    private val isPortTakenOverride: ((Int) -> Boolean)?,
    private val readinessProbeOverride: ((Int) -> Boolean)?,
    private val record: (DesktopLogStore.Level, String) -> Unit = { level, message ->
        DesktopLogStore().append(level, "ByeDPI", message)
    },
) : DesktopProxyEngine, AutoCloseable {
    constructor(
        executable: Path,
        startupTimeoutMillis: Long = DEFAULT_STARTUP_TIMEOUT_MILLIS,
        shutdownTimeoutMillis: Long = DEFAULT_SHUTDOWN_TIMEOUT_MILLIS,
    ) : this(executable, startupTimeoutMillis, shutdownTimeoutMillis, null, null, null, null, null)

    internal companion object {

        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val DEFAULT_PORT = 1080
        private const val AUTO_PORT = 0
        private const val MAX_PORT = 65_535
        private const val MAX_CONFIG_LENGTH = 65_536
        private const val MAX_HOST_COUNT = 256
        private const val DEFAULT_STARTUP_TIMEOUT_MILLIS = 5_000L
        private const val DEFAULT_SHUTDOWN_TIMEOUT_MILLIS = 1_500L
        private const val MAX_TIMEOUT_MILLIS = 60_000L
        private const val PROBE_INTERVAL_MILLIS = 100L
        private const val SOCKET_TIMEOUT_MILLIS = 300
        private const val SOCKS5_VERSION: Byte = 0x05
        private const val SOCKS5_NO_AUTH: Byte = 0x00
        private val SOCKS5_NO_AUTH_GREETING = byteArrayOf(0x05, 0x01, 0x00)
        private val CONFIG_KEYS = setOf("args", "socksPort", "hostsMode", "hosts")
        private const val DEFAULT_ARGUMENTS = "-Kt,h -o1 -e97 -An -Ku -a1 -An"
        fun forTesting(
            executable: Path,
            startupTimeoutMillis: Long = DEFAULT_STARTUP_TIMEOUT_MILLIS,
            shutdownTimeoutMillis: Long = DEFAULT_SHUTDOWN_TIMEOUT_MILLIS,
            processLauncher: ByeDpiProcessLauncher,
            availabilityProvider: () -> ByeDpiDesktopCapabilities = ByeDpiDesktopSupport::currentCapabilities,
            portAllocator: (() -> Int)? = null,
            isPortTaken: ((Int) -> Boolean)? = null,
            readinessProbe: ((Int) -> Boolean)? = null,
            record: (DesktopLogStore.Level, String) -> Unit = { _, _ -> },
        ) = ByeDpiDesktopEngine(
            executable,
            startupTimeoutMillis,
            shutdownTimeoutMillis,
            processLauncher,
            availabilityProvider,
            portAllocator,
            isPortTaken,
            readinessProbe,
            record,
        )
    }

    override val id: String = "byedpi"

    private val executable = executable.toAbsolutePath().normalize()
    private val processLauncher by lazy {
        processLauncherOverride ?: defaultProcessLauncher()
    }
    private val availabilityProvider by lazy {
        availabilityProviderOverride ?: ByeDpiDesktopSupport::currentCapabilities
    }
    private val portAllocator by lazy { portAllocatorOverride ?: ::reserveEphemeralPort }
    private val isPortTaken by lazy { isPortTakenOverride ?: DesktopLoopbackPorts::isTaken }
    private val readinessProbe by lazy { readinessProbeOverride ?: ::probeSocks }

    @Volatile
    private var currentState: State = State.Stopped

    private var activeProcess: ByeDpiProcessOwner? = null
    private var activeExitSignal: CompletableFuture<Int>? = null

    init {
        require(startupTimeoutMillis in 1L..MAX_TIMEOUT_MILLIS) { "Invalid ByeDPI startup timeout" }
        require(shutdownTimeoutMillis in 1L..MAX_TIMEOUT_MILLIS) { "Invalid ByeDPI shutdown timeout" }
    }

    fun state(): State = currentState

    /** Reports the capabilities available to the desktop VPN engine registry. */
    fun availability(): ByeDpiDesktopCapabilities = ByeDpiDesktopSupport.currentCapabilities()

    /** Call off the UI thread; startup waits for a SOCKS5 handshake or the bounded timeout. */
    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        val capabilities = availabilityProvider()
        if (!capabilities.availableForFullTunnel) {
            currentState = State.Failed(capabilities.reason)
            throw IllegalStateException(capabilities.reason)
        }

        val config = parseConfig(configJson)
        ensureRuntimeAvailable()
        activeProcess?.let { previous ->
            check(previous !is ByeDpiManagedProcess || !previous.isAlive()) { "ByeDPI is already running" }
            stopProcess(previous)
        }

        val hostArgs = buildHostsArguments(config)
        if (config.socksPort == AUTO_PORT) {
            var retryablePort: Int? = null
            return DesktopLoopbackPorts.withFreshPort(
                attempts = 2,
                allocate = portAllocator,
                isTaken = { port ->
                    !Thread.currentThread().isInterrupted && activeProcess == null && retryablePort == port
                },
            ) { port ->
                retryablePort = null
                try {
                    if (isPortTaken(port)) throw ByeDpiPortRace(port)
                    startOnPort(config, hostArgs, port)
                } catch (failure: ByeDpiPortRace) {
                    retryablePort = port
                    throw failure
                }
            }
        }
        check(!isPortTaken(config.socksPort)) { "ByeDPI SOCKS port is unavailable" }
        return startOnPort(config, hostArgs, config.socksPort)
    }

    private fun launchChild(port: Int, arguments: List<String>): ByeDpiManagedProcess = try {
        processLauncher.start(executable, port, arguments)
    } catch (failure: ByeDpiLaunchException) {
        activeProcess = failure.pendingProcess
        activeExitSignal = null
        currentState = State.Failed("ByeDPI startup failed; lease cleanup must be retried")
        throw IllegalStateException("ByeDPI startup failed; lease cleanup must be retried", failure)
    } catch (failure: LinuxHelperBrokerException) {
        val issue = if (failure.errorCode == "PORT_IN_USE") {
            ByeDpiPortRace(port, failure)
        } else {
            IllegalStateException("ByeDPI process could not be started", failure)
        }
        DesktopApplicationExceptionLogging.recordCaught("ByeDPI", "Start ByeDPI engine", failure)
        currentState = State.Failed(issue.message.orEmpty())
        throw issue
    } catch (failure: Exception) {
        DesktopApplicationExceptionLogging.recordCaught("ByeDPI", "Start ByeDPI engine", failure)
        currentState = State.Failed("ByeDPI process could not be started")
        throw IllegalStateException("ByeDPI process could not be started", failure)
    }

    private fun startOnPort(config: ByeDpiConfig, hostArgs: List<String>, port: Int): ProxyEngineSession {
        val launched = launchChild(port, config.arguments + hostArgs)
        val exitSignal = CompletableFuture<Int>()
        activeProcess = launched
        activeExitSignal = exitSignal
        currentState = State.Starting(port)

        try {
            launched.drainOutputWithoutLogging()
            watchExit(launched, exitSignal)
            awaitSocksReady(launched, port)
        } catch (interrupted: InterruptedException) {
            cleanupFailedStart(launched, exitSignal, interrupted)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for ByeDPI readiness", interrupted)
        } catch (error: Exception) {
            throw startupFailure(launched, exitSignal, port, error)
        }

        if (activeProcess !== launched || !launched.isAlive()) {
            throw startupFailure(launched, exitSignal, port)
        }
        currentState = State.Running(launched.pid, port)
        return ProxyEngineSession(LOOPBACK_HOST, port, exitSignal, linuxByeDpiLeaseId = launched.linuxHelperLeaseId) {
            synchronized(this) { stopProcess(launched) }
        }
    }

    private fun startupFailure(
        process: ByeDpiManagedProcess,
        exitSignal: CompletableFuture<Int>,
        port: Int,
        error: Exception? = null,
    ): IllegalStateException {
        val exitedBeforeCleanup = !process.isAlive()
        cleanupFailedStart(process, exitSignal, error)
        return when {
            confirmedBindCollision(process, port, exitedBeforeCleanup) -> ByeDpiPortRace(port, error)
            error != null -> IllegalStateException("ByeDPI did not become ready", error)
            else -> IllegalStateException("ByeDPI exited during startup")
        }
    }

    private fun confirmedBindCollision(process: ByeDpiManagedProcess, port: Int, exited: Boolean): Boolean =
        exited &&
            activeProcess == null &&
            process.reportedLocalBindCollision() &&
            !Thread.currentThread().isInterrupted &&
            isPortTaken(port)

    @Synchronized
    fun stop(): State {
        val process = activeProcess
        if (process == null) {
            if (currentState is State.Failed) currentState = State.Stopped
        } else {
            stopProcess(process)
        }
        return currentState
    }

    override fun close() {
        stop()
    }

    private fun parseConfig(source: String): ByeDpiConfig {
        require(source.length <= MAX_CONFIG_LENGTH) { "ByeDPI config is too large" }
        val json = try {
            JSONObject(source)
        } catch (_: JSONException) {
            throw IllegalArgumentException("Invalid ByeDPI desktop config")
        }
        require(json.keys().asSequence().all { it in CONFIG_KEYS }) { "Unknown ByeDPI config field" }

        val args = when (val value = json.opt("args")) {
            null -> DEFAULT_ARGUMENTS
            is String -> value
            else -> throw IllegalArgumentException("ByeDPI args must be a string")
        }
        val parsedArgs = ByeDpiDesktopArguments.parse(args)
            ?: throw IllegalArgumentException("ByeDPI arguments are unsupported or invalid")

        val socksPort = readPort(json.opt("socksPort"))
        val hostsMode = when (val value = json.opt("hostsMode")) {
            null -> HostsMode.DISABLED
            is String -> HostsMode.from(value)
            else -> throw IllegalArgumentException("ByeDPI hostsMode must be a string")
        }
        val hosts = readHosts(json.opt("hosts"))
        return ByeDpiConfig(parsedArgs, socksPort, hostsMode, hosts)
    }

    private fun readPort(value: Any?): Int {
        if (value == null) return DEFAULT_PORT
        require(value is Number) { "ByeDPI socksPort must be an integer" }
        val port = try {
            value.toString().toBigDecimal().intValueExact()
        } catch (_: ArithmeticException) {
            throw IllegalArgumentException("ByeDPI socksPort must be an integer")
        }
        require(port in AUTO_PORT..MAX_PORT) { "ByeDPI socksPort is out of range" }
        return port
    }

    private fun readHosts(value: Any?): List<String> {
        if (value == null) return emptyList()
        val array = value as? JSONArray ?: throw IllegalArgumentException("ByeDPI hosts must be an array")
        require(array.length() <= MAX_HOST_COUNT) { "Too many ByeDPI host entries" }
        return (0 until array.length()).map { index ->
            val host = array.opt(index) as? String ?: throw IllegalArgumentException("Invalid ByeDPI host entry")
            val normalized = host.trim()
            require(ByeDpiDesktopArguments.isDomain(normalized)) { "Invalid ByeDPI host entry" }
            normalized
        }.distinct()
    }

    private fun buildHostsArguments(config: ByeDpiConfig): List<String> {
        if (config.hostsMode == HostsMode.DISABLED || config.hosts.isEmpty()) return emptyList()
        val filter = "-H:${config.hosts.joinToString(" ")}"
        return if (config.hostsMode == HostsMode.BLACKLIST) listOf(filter, "-An") else listOf(filter)
    }

    private fun ensureRuntimeAvailable() {
        val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        require(osName.contains("linux") || osName.contains("windows")) {
            "ByeDPI desktop runtime supports Linux and Windows only"
        }
        val architecture = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
        require(architecture == "x86_64" || architecture == "amd64") {
            "ByeDPI desktop runtime supports x86_64 only"
        }
        require(Files.isRegularFile(executable)) { "ByeDPI executable is unavailable" }
        if (osName.contains("linux")) {
            require(Files.isExecutable(executable)) { "ByeDPI executable is not executable" }
        }
    }

    private fun awaitSocksReady(process: ByeDpiManagedProcess, port: Int) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMillis)
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) throw IllegalStateException("ByeDPI exited before SOCKS readiness")
            if (readinessProbe(port)) return
            Thread.sleep(PROBE_INTERVAL_MILLIS)
        }
        throw IllegalStateException("Timed out waiting for ByeDPI SOCKS readiness")
    }

    private fun probeSocks(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MILLIS
            socket.connect(InetSocketAddress(LOOPBACK_HOST, port), SOCKET_TIMEOUT_MILLIS)
            socket.getOutputStream().write(SOCKS5_NO_AUTH_GREETING)
            socket.getOutputStream().flush()
            val reply = socket.getInputStream().readNBytes(2)
            reply.size == 2 && reply[0] == SOCKS5_VERSION && reply[1] == SOCKS5_NO_AUTH
        }
    } catch (_: IOException) {
        false
    }

    private class ByeDpiPortRace(port: Int, cause: Throwable? = null) :
        IllegalStateException(
            "Порт SOCKS для ByeDPI ($port) уже занят. Освободите порт и повторите подключение.", cause,
        )

    private fun reserveEphemeralPort(): Int = DesktopLoopbackPorts.allocate()

    private fun lifecycle(message: String, level: DesktopLogStore.Level = DesktopLogStore.Level.INFO) {
        runCatching { record(level, message) }
    }

    @Synchronized
    private fun acceptExit(process: ByeDpiManagedProcess, exitSignal: CompletableFuture<Int>, exitCode: Int?): Boolean {
        if (activeProcess !== process || activeExitSignal !== exitSignal || currentState == State.Stopping) return false
        if (currentState is State.Running) {
            val code = exitCode?.toString() ?: "unknown"
            lifecycle("process exit unexpected code=$code", DesktopLogStore.Level.ERROR)
        }
        currentState = State.Failed(
            exitCode?.let { "ByeDPI process exited (exit $it)" } ?: "ByeDPI process exit could not be observed",
        )
        return true
    }

    private fun watchExit(process: ByeDpiManagedProcess, exitSignal: CompletableFuture<Int>) {
        process.observeExit { exitCode, failure ->
            if (!acceptExit(process, exitSignal, exitCode)) return@observeExit
            if (failure == null) {
                exitSignal.complete(exitCode)
            } else {
                exitSignal.completeExceptionally(failure)
            }
        }
    }

    private fun cleanupFailedStart(
        process: ByeDpiManagedProcess,
        exitSignal: CompletableFuture<Int>,
        startupFailure: Throwable? = null,
    ) {
        val stopped = try {
            terminate(process)
        } catch (failure: Exception) {
            if (startupFailure != null && startupFailure !== failure) startupFailure.addSuppressed(failure)
            DesktopApplicationExceptionLogging.recordCaught("ByeDPI", "Clean up failed ByeDPI startup", failure)
            false
        }
        if (activeProcess === process && stopped) {
            activeProcess = null
            if (activeExitSignal === exitSignal) activeExitSignal = null
            exitSignal.cancel(false)
        }
        currentState = if (stopped) {
            State.Failed("ByeDPI failed during startup")
        } else {
            State.Failed("ByeDPI did not stop after startup failure")
        }
    }

    private fun stopProcess(expected: ByeDpiProcessOwner) {
        val wasActive = activeProcess === expected
        if (wasActive) {
            lifecycle(if (currentState is State.Running) "process stop requested" else "process cleanup requested")
            currentState = State.Stopping
        }
        val stopped = try {
            terminate(expected)
        } catch (failure: Exception) {
            if (wasActive) currentState = State.Failed("ByeDPI process did not stop")
            throw failure
        }
        if (!stopped) {
            if (wasActive) currentState = State.Failed("ByeDPI process did not stop")
            throw IllegalStateException("ByeDPI process did not stop")
        }
        if (wasActive) {
            activeProcess = null
            activeExitSignal?.cancel(false)
            activeExitSignal = null
            currentState = State.Stopped
            lifecycle("process stop completed")
        }
    }

    private fun terminate(process: ByeDpiProcessOwner): Boolean = process.terminate(shutdownTimeoutMillis)

    private fun defaultProcessLauncher(): ByeDpiProcessLauncher {
        val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        return if (osName.contains("linux")) LinuxByeDpiProcessLauncher() else JvmByeDpiProcessLauncher()
    }

    sealed interface State {
        data object Stopped : State
        data class Starting(val socksPort: Int) : State
        data class Running(val processId: Long, val socksPort: Int) : State
        data object Stopping : State
        data class Failed(val reason: String) : State
    }

    private data class ByeDpiConfig(
        val arguments: List<String>,
        val socksPort: Int,
        val hostsMode: HostsMode,
        val hosts: List<String>,
    )

    private enum class HostsMode {
        DISABLED,
        WHITELIST,
        BLACKLIST;

        companion object {
            fun from(value: String): HostsMode = entries.firstOrNull { it.name == value }
                ?: throw IllegalArgumentException("Unsupported ByeDPI hostsMode")
        }
    }
}

/** Runtime and routing support advertised for the desktop full-tunnel integration. */
data class ByeDpiDesktopCapabilities(
    val runtimePlatformSupported: Boolean,
    val localSocksSupported: Boolean,
    val fullTunnelRoutingSupported: Boolean,
    val reason: String,
) {
    val availableForFullTunnel: Boolean
        get() = runtimePlatformSupported && localSocksSupported && fullTunnelRoutingSupported
}

/** Central capability gate shared by the adapter and bundled-runtime registry entry. */
object ByeDpiDesktopSupport {
    fun currentCapabilities(): ByeDpiDesktopCapabilities {
        val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        val architecture = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
        val linux = osName.contains("linux")
        val windows = osName.contains("windows")
        val supportedArchitecture = architecture == "x86_64" || architecture == "amd64"

        if (!linux && !windows) {
            return ByeDpiDesktopCapabilities(
                runtimePlatformSupported = false,
                localSocksSupported = false,
                fullTunnelRoutingSupported = false,
                reason = "ByeDPI desktop runtime supports Linux and Windows only",
            )
        }
        if (!supportedArchitecture) {
            return ByeDpiDesktopCapabilities(
                runtimePlatformSupported = false,
                localSocksSupported = false,
                fullTunnelRoutingSupported = false,
                reason = "ByeDPI desktop runtime supports x86_64 only",
            )
        }

        val linuxAvailable = linux && LinuxByeDpiProcessLauncher.isAvailable()
        val reason = when {
            linuxAvailable -> "ByeDPI uses marked CIADPI outbound sockets on Linux x86_64"
            linux -> DesktopUiText.byeDpiLinuxPrerequisite
            else -> "ByeDPI full-tunnel use is unavailable on Windows until process-scoped WFP routing is available"
        }
        return ByeDpiDesktopCapabilities(
            runtimePlatformSupported = true,
            localSocksSupported = true,
            fullTunnelRoutingSupported = linuxAvailable,
            reason = reason,
        )
    }
}
