package ru.ozero.desktop.engines.byedpi

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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
class ByeDpiDesktopEngine(
    executable: Path,
    private val startupTimeoutMillis: Long = DEFAULT_STARTUP_TIMEOUT_MILLIS,
    private val shutdownTimeoutMillis: Long = DEFAULT_SHUTDOWN_TIMEOUT_MILLIS,
) : DesktopProxyEngine, AutoCloseable {
    override val id: String = "byedpi"

    private val executable = executable.toAbsolutePath().normalize()

    @Volatile
    private var currentState: State = State.Stopped

    private var activeProcess: Process? = null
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
        val capabilities = availability()
        if (!capabilities.availableForFullTunnel) {
            currentState = State.Failed(capabilities.reason)
            throw IllegalStateException(capabilities.reason)
        }

        val config = parseConfig(configJson)
        ensureRuntimeAvailable()
        check(activeProcess?.isAlive != true) { "ByeDPI is already running" }
        clearExitedProcess()

        val port = if (config.socksPort == AUTO_PORT) {
            reserveEphemeralPort()
        } else {
            check(isPortAvailable(config.socksPort)) { "ByeDPI SOCKS port is unavailable" }
            config.socksPort
        }
        val hostArgs = buildHostsArguments(config)
        val command = buildList {
            add(executable.toString())
            addAll(listOf("--ip", LOOPBACK_HOST, "--port", port.toString()))
            addAll(config.arguments)
            addAll(hostArgs)
        }
        val launched = try {
            ProcessBuilder(command)
                .directory(executable.parent?.toFile())
                .redirectErrorStream(true)
                .start()
        } catch (_: Exception) {
            currentState = State.Failed("ByeDPI process could not be started")
            throw IllegalStateException("ByeDPI process could not be started")
        }

        val exitSignal = CompletableFuture<Int>()
        activeProcess = launched
        activeExitSignal = exitSignal
        currentState = State.Starting(port)
        drainOutputWithoutLogging(launched)
        watchExit(launched, exitSignal)

        try {
            awaitSocksReady(launched, port)
        } catch (interrupted: InterruptedException) {
            cleanupFailedStart(launched, exitSignal)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for ByeDPI readiness", interrupted)
        } catch (error: Exception) {
            cleanupFailedStart(launched, exitSignal)
            throw IllegalStateException("ByeDPI did not become ready", error)
        }

        check(activeProcess === launched && launched.isAlive) {
            cleanupFailedStart(launched, exitSignal)
            throw IllegalStateException("ByeDPI exited during startup")
        }
        currentState = State.Running(launched.pid(), port)
        return ProxyEngineSession(LOOPBACK_HOST, port, exitSignal) {
            synchronized(this) { stopProcess(launched) }
        }
    }

    @Synchronized
    fun stop(): State {
        activeProcess?.let(::stopProcess)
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
        val port = when (value) {
            is Int -> value
            is Long -> value.toInt().takeIf { it.toLong() == value }
            is Number -> value.toDouble().takeIf { it % 1.0 == 0.0 }?.toInt()
            else -> null
        } ?: throw IllegalArgumentException("ByeDPI socksPort must be an integer")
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
            require(isValidHost(normalized)) { "Invalid ByeDPI host entry" }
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

    private fun awaitSocksReady(process: Process, port: Int) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMillis)
        while (System.nanoTime() < deadline) {
            if (!process.isAlive) throw IllegalStateException("ByeDPI exited before SOCKS readiness")
            if (probeSocks(port)) return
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

    private fun reserveEphemeralPort(): Int =
        ServerSocket(0, 1, InetAddress.getByName(LOOPBACK_HOST)).use { it.localPort }

    private fun isPortAvailable(port: Int): Boolean = try {
        ServerSocket(port, 1, InetAddress.getByName(LOOPBACK_HOST)).use { true }
    } catch (_: IOException) {
        false
    }

    private fun drainOutputWithoutLogging(process: Process) {
        Thread({
            runCatching { process.inputStream.use { it.copyTo(OutputStream.nullOutputStream()) } }
        }, "ozero-byedpi-output").apply {
            isDaemon = true
            start()
        }
    }

    private fun watchExit(process: Process, exitSignal: CompletableFuture<Int>) {
        process.onExit().whenComplete { exited, failure ->
            val shouldSignal = synchronized(this) {
                if (activeProcess !== process || activeExitSignal !== exitSignal) {
                    false
                } else {
                    activeProcess = null
                    activeExitSignal = null
                    val code = if (failure == null) exited.exitValue() else null
                    currentState = State.Failed(code?.let { "ByeDPI process exited (exit $it)" }
                        ?: "ByeDPI process exit could not be observed")
                    true
                }
            }
            if (shouldSignal) {
                if (failure == null) exitSignal.complete(exited.exitValue())
                else exitSignal.completeExceptionally(failure)
            }
        }
    }

    private fun cleanupFailedStart(process: Process, exitSignal: CompletableFuture<Int>) {
        val stopped = terminate(process)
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

    private fun stopProcess(expected: Process) {
        if (activeProcess !== expected) return
        currentState = State.Stopping
        if (!terminate(expected)) {
            currentState = State.Failed("ByeDPI process did not stop")
            throw IllegalStateException("ByeDPI process did not stop")
        }
        activeProcess = null
        activeExitSignal?.cancel(false)
        activeExitSignal = null
        currentState = State.Stopped
    }

    private fun terminate(process: Process): Boolean {
        if (!process.isAlive) return true
        process.destroy()
        if (waitForExit(process)) return true
        process.destroyForcibly()
        return waitForExit(process)
    }

    private fun waitForExit(process: Process): Boolean = try {
        process.waitFor(shutdownTimeoutMillis, TimeUnit.MILLISECONDS)
    } catch (interrupted: InterruptedException) {
        process.destroyForcibly()
        Thread.currentThread().interrupt()
        !process.isAlive
    }

    private fun clearExitedProcess() {
        if (activeProcess?.isAlive == false) {
            activeProcess = null
            activeExitSignal?.cancel(false)
            activeExitSignal = null
            currentState = State.Stopped
        }
    }

    private fun isValidHost(host: String): Boolean {
        if (host.length !in 1..253 || host.startsWith('.') || host.endsWith('.')) return false
        return host.split('.').all { label ->
            label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-') &&
                label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
        }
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

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 1080
        const val AUTO_PORT = 0
        const val MAX_PORT = 65_535
        const val MAX_CONFIG_LENGTH = 65_536
        const val MAX_HOST_COUNT = 256
        const val DEFAULT_STARTUP_TIMEOUT_MILLIS = 5_000L
        const val DEFAULT_SHUTDOWN_TIMEOUT_MILLIS = 1_500L
        const val MAX_TIMEOUT_MILLIS = 60_000L
        const val PROBE_INTERVAL_MILLIS = 100L
        const val SOCKET_TIMEOUT_MILLIS = 300
        const val SOCKS5_VERSION: Byte = 0x05
        const val SOCKS5_NO_AUTH: Byte = 0x00
        val SOCKS5_NO_AUTH_GREETING = byteArrayOf(0x05, 0x01, 0x00)
        val CONFIG_KEYS = setOf("args", "socksPort", "hostsMode", "hosts")
        const val DEFAULT_ARGUMENTS = "-Kt,h -o1 -e97 -An -Ku -a1 -An"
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

        val reason = if (linux) {
            "ByeDPI full-tunnel use is unavailable on Linux until CIADPI outbound sockets receive an underlay mark"
        } else {
            "ByeDPI full-tunnel use is unavailable on Windows until CIADPI outbound sockets receive process-specific WFP routing"
        }
        return ByeDpiDesktopCapabilities(
            runtimePlatformSupported = true,
            localSocksSupported = true,
            fullTunnelRoutingSupported = false,
            reason = reason,
        )
    }
}
