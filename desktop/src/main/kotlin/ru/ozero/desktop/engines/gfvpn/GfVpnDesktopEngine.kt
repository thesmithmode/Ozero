package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Comparator
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials

/** Receives user-facing runtime events. Called on the runtime output thread. */
interface GfVpnDesktopRuntimeListener {
    fun onCaptcha(url: String) {}

    fun onStatus(message: String) {}

    companion object {
        val NONE: GfVpnDesktopRuntimeListener = object : GfVpnDesktopRuntimeListener {}
    }
}

/**
 * Runs a vendor desktop gfVPN runtime that implements [GfVpnDesktopRuntimeContract] and publishes its
 * authenticated loopback SOCKS5 listener. System routing is provided by the existing policy TUN layer.
 *
 * Config shape: {"country":"RU","clientId":"<8-64 [A-Za-z0-9-]>","options":"<GfVpnDesktopOptions.encode()>"}.
 */
class GfVpnDesktopEngine(
    binary: Path,
    private val workingRoot: Path,
    private val startupTimeoutMs: Long = DEFAULT_STARTUP_TIMEOUT_MS,
    private val shutdownTimeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS,
    private val listener: GfVpnDesktopRuntimeListener = GfVpnDesktopRuntimeListener.NONE,
) : DesktopLoopbackOnlyProxyEngine {
    private val binary = binary.toAbsolutePath().normalize()

    override val id: String = ID

    @Volatile
    private var lastUpstreamHosts: List<String> = emptyList()
    private var pendingCleanup: Pair<Process?, Path>? = null
    private var activeProcess: Process? = null

    init {
        require(startupTimeoutMs in 1..MAX_TIMEOUT_MS) { "Invalid gfVPN startup timeout" }
        require(shutdownTimeoutMs in 1..MAX_TIMEOUT_MS) { "Invalid gfVPN shutdown timeout" }
    }

    /** Upstream server hosts reported by the runtime in its last ready event; they must bypass the tunnel. */
    fun upstreamHosts(): List<String> = lastUpstreamHosts

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        pendingCleanup?.let { (process, directory) -> cleanOwned(process, directory) }
        check(activeProcess == null) { "Previous gfVPN runtime is still owned" }
        val config = parseConfig(configJson)
        check(Files.isRegularFile(binary) && Files.isExecutable(binary)) {
            "gfVPN desktop runtime is missing or not executable"
        }
        var retryablePort: Int? = null
        return DesktopLoopbackPorts.withFreshPort(
            attempts = 2,
            isTaken = { port ->
                !Thread.currentThread().isInterrupted &&
                    activeProcess == null &&
                    pendingCleanup == null &&
                    retryablePort == port
            },
        ) { port ->
            retryablePort = null
            try {
                startOnPort(config, port)
            } catch (failure: GfVpnLocalBindFailure) {
                retryablePort = port
                throw failure
            }
        }
    }

    private fun startOnPort(config: GfVpnDesktopConfig, port: Int): ProxyEngineSession {
        Files.createDirectories(workingRoot)
        val workDir = createPrivateDirectory(workingRoot)
        var process: Process? = null
        try {
            val credentials = SocksCredentials("ozero", randomSecret())
            val request = GfVpnDesktopRuntimeContract.requestLine(
                workDir.toString(),
                config.country,
                config.clientId,
                port,
                credentials,
                config.options,
            )
            val builder = ProcessBuilder(
                parentBoundCommand(listOf(binary.toString(), GfVpnDesktopRuntimeContract.CONTRACT_ARGUMENT)),
            ).directory(workDir.toFile())
            val launched = startParentBoundProcess(builder)
            process = launched
            DesktopEngineOutputLogger(ID).drain(launched.errorStream)
            val ready = CompletableFuture<List<String>>()
            val eventReader = readEvents(launched, ready, port)
            launched.onExit().thenRun {
                // A final error event may arrive immediately before process exit. Avoid racing it,
                // but bound the wait in case a descendant retained the output pipe.
                try {
                    eventReader.join(200)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                ready.completeExceptionally(IllegalStateException("gfVPN runtime exited before readiness"))
            }
            writeRequest(launched.outputStream, request)
            val hosts = awaitReady(ready)
            requireAuthenticatedListener(launched, port, credentials)
            activeProcess = launched
            lastUpstreamHosts = hosts
            return ProxyEngineSession(
                GfVpnDesktopRuntimeContract.LOOPBACK,
                port,
                onExit = launched.onExit().thenApply { it.exitValue() },
                socksCredentials = credentials,
            ) {
                synchronized(this) {
                    if (activeProcess === launched || pendingCleanup?.first === launched) {
                        cleanOwned(launched, workDir)
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            try {
                cleanOwned(process, workDir)
            } finally {
                Thread.currentThread().interrupt()
            }
            throw IllegalStateException("Interrupted while starting gfVPN runtime", interrupted)
        } catch (failure: GfVpnLocalBindFailure) {
            cleanOwned(process, workDir)
            throw failure
        } catch (failure: Exception) {
            cleanOwned(process, workDir)
            throw safeStartupFailure(failure)
        }
    }

    private fun requireAuthenticatedListener(process: Process, port: Int, credentials: SocksCredentials) {
        if (!probeAuthenticatedSocks(port, credentials) || !process.isAlive) {
            throw GfVpnRuntimeFailure("gfVPN SOCKS5 listener rejected authentication or runtime exited")
        }
    }

    private fun safeStartupFailure(failure: Exception): IllegalStateException {
        val reason = (failure as? GfVpnRuntimeFailure)?.message ?: "gfVPN runtime startup failed"
        return IllegalStateException(reason)
    }

    /** Retain the process and its private files until cleanup succeeds. */
    private fun cleanOwned(process: Process?, workDir: Path) {
        try {
            process?.let(::stopProcess)
            if (Files.exists(workDir)) deleteTree(workDir)
            pendingCleanup = null
            if (activeProcess === process) {
                activeProcess = null
                lastUpstreamHosts = emptyList()
            }
        } catch (_: InterruptedException) {
            pendingCleanup = process to workDir
            Thread.currentThread().interrupt()
            throw IllegalStateException("gfVPN runtime cleanup is incomplete")
        } catch (_: Exception) {
            pendingCleanup = process to workDir
            throw IllegalStateException("gfVPN runtime cleanup is incomplete")
        }
    }

    private fun readEvents(process: Process, ready: CompletableFuture<List<String>>, port: Int): Thread {
        val reader = process.inputStream.bufferedReader(StandardCharsets.UTF_8)
        return Thread({
            try {
                var line = reader.readLine()
                while (line != null) {
                    dispatch(GfVpnDesktopRuntimeContract.parseEvent(line), ready, port)
                    line = reader.readLine()
                }
            } catch (_: IOException) {
                // The runtime closed its stdout; exit handling reports the failure.
            }
        }, "ozero-gfvpn-events").apply {
            isDaemon = true
            start()
        }
    }

    private fun dispatch(event: GfVpnDesktopRuntimeEvent, ready: CompletableFuture<List<String>>, port: Int) {
        when (event) {
            is GfVpnDesktopRuntimeEvent.Ready -> ready.complete(event.upstreamHosts)
            is GfVpnDesktopRuntimeEvent.Captcha -> runCatching { listener.onCaptcha(event.url) }
            is GfVpnDesktopRuntimeEvent.Status -> runCatching { listener.onStatus(event.message) }
            is GfVpnDesktopRuntimeEvent.Failure -> {
                val code = event.code.takeIf { it.matches(Regex("[A-Z0-9_]{1,32}")) } ?: "UNKNOWN"
                val failure = if (isLegacyGfVpnBindFailure(code, event.message, port)) {
                    GfVpnLocalBindFailure()
                } else {
                    GfVpnRuntimeFailure("gfVPN runtime error $code")
                }
                ready.completeExceptionally(failure)
            }
            is GfVpnDesktopRuntimeEvent.Invalid -> ready.completeExceptionally(GfVpnRuntimeFailure(event.reason))
            GfVpnDesktopRuntimeEvent.Ignored -> Unit
        }
    }

    private fun awaitReady(ready: CompletableFuture<List<String>>): List<String> = try {
        ready.get(startupTimeoutMs, TimeUnit.MILLISECONDS)
    } catch (timeout: TimeoutException) {
        throw GfVpnRuntimeFailure("Timed out waiting for gfVPN runtime readiness", timeout)
    } catch (failure: ExecutionException) {
        if (failure.cause is GfVpnLocalBindFailure) throw GfVpnLocalBindFailure(failure)
        val message = (failure.cause as? GfVpnRuntimeFailure)?.message ?: "gfVPN runtime exited before readiness"
        throw GfVpnRuntimeFailure(message, failure)
    }

    private class GfVpnRuntimeFailure(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
    private class GfVpnLocalBindFailure(cause: Throwable? = null) :
        IllegalStateException("gfVPN loopback bind failed", cause)

    private fun writeRequest(output: OutputStream, request: String) {
        output.write((request + "\n").toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    private fun stopProcess(process: Process) {
        try {
            process.outputStream.close()
        } catch (_: IOException) {
            // The runtime already closed stdin; signals below still stop it.
        }
        if (process.waitFor(shutdownTimeoutMs, TimeUnit.MILLISECONDS)) return
        process.destroy()
        if (process.waitFor(shutdownTimeoutMs, TimeUnit.MILLISECONDS)) return
        // SIGKILL cannot be ignored; wait so the session reports exit only after the process is gone.
        process.destroyForcibly().waitFor(FORCE_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        check(!process.isAlive) { "gfVPN runtime did not stop" }
    }

    private fun parseConfig(source: String): GfVpnDesktopConfig {
        require(source.length <= MAX_CONFIG_LENGTH) { "gfVPN desktop config is too large" }
        val json = try {
            JSONObject(source)
        } catch (_: JSONException) {
            throw IllegalArgumentException("Invalid gfVPN desktop config")
        }
        require(json.keySet() == CONFIG_FIELDS) { "Invalid gfVPN desktop config fields" }
        val options = json.opt("options") as? String ?: throw IllegalArgumentException("Invalid gfVPN options")
        val decoded = GfVpnDesktopOptions.decode(options)
        require(decoded.encode() == options) { "Invalid gfVPN options" }
        return GfVpnDesktopConfig(json.optString("country"), json.optString("clientId"), decoded)
    }

    private data class GfVpnDesktopConfig(val country: String, val clientId: String, val options: GfVpnDesktopOptions)

    companion object {
        const val ID: String = "GFVPN"
        const val DEFAULT_STARTUP_TIMEOUT_MS: Long = 120_000
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS: Long = 3_000
        private const val MAX_TIMEOUT_MS: Long = 600_000
        private const val FORCE_STOP_TIMEOUT_MS: Long = 2_000
        private const val MAX_CONFIG_LENGTH = 4_096
        private const val SECRET_BYTES = 24
        private const val PROBE_TIMEOUT_MS = 2_000
        private const val SOCKS_VERSION: Byte = 0x05
        private const val USERNAME_PASSWORD_METHOD: Byte = 0x02
        private val CONFIG_FIELDS = setOf("country", "clientId", "options")
        private val random = SecureRandom()

        private fun randomSecret(): String =
            HexFormat.of().formatHex(ByteArray(SECRET_BYTES).also(random::nextBytes))

        /** Linux-only for now: the vendor runtime contract is defined for the Linux .deb first. */
        private fun createPrivateDirectory(parent: Path): Path = Files.createTempDirectory(
            parent,
            "gfvpn-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
        )

        private fun deleteTree(root: Path) {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }

        /** RFC 1928/1929 username-password negotiation against the runtime's listener. */
        internal fun probeAuthenticatedSocks(port: Int, credentials: SocksCredentials): Boolean = try {
            Socket().use { socket ->
                socket.soTimeout = PROBE_TIMEOUT_MS
                socket.connect(InetSocketAddress(GfVpnDesktopRuntimeContract.LOOPBACK, port), PROBE_TIMEOUT_MS)
                val output = socket.getOutputStream()
                val input = socket.getInputStream()
                output.write(byteArrayOf(SOCKS_VERSION, 0x01, USERNAME_PASSWORD_METHOD))
                output.flush()
                val method = input.readNBytes(2)
                if (method.size != 2 || method[0] != SOCKS_VERSION || method[1] != USERNAME_PASSWORD_METHOD) {
                    false
                } else {
                    val user = credentials.username.toByteArray(StandardCharsets.UTF_8)
                    val pass = credentials.password.toByteArray(StandardCharsets.UTF_8)
                    output.write(byteArrayOf(0x01, user.size.toByte()) + user + byteArrayOf(pass.size.toByte()) + pass)
                    output.flush()
                    val status = input.readNBytes(2)
                    status.size == 2 && status[0] == 0x01.toByte() && status[1] == 0x00.toByte()
                }
            }
        } catch (_: IOException) {
            false
        }
    }
}

/** The vendor must explicitly report that the exact requested loopback listener failed. */
internal fun isLegacyGfVpnBindFailure(code: String, message: String, port: Int): Boolean =
    code == "LOCAL_BIND" &&
        Regex("(?<![A-Za-z0-9_.:])127\\.0\\.0\\.1:$port(?=[:\\s]|$)").containsMatchIn(message)
