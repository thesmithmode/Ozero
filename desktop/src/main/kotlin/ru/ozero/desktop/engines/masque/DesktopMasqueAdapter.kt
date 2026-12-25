package ru.ozero.desktop.engines.masque

import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** A disconnected session or an invalid revision cannot establish a current proof. */
internal fun readMasqueRevision(readyMarker: Path): String? {
    val revision = readyMarker.resolveSibling("${readyMarker.fileName}.revision")
    return try {
        if (!Files.isRegularFile(readyMarker, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(revision, LinkOption.NOFOLLOW_LINKS)
        ) {
            return null
        }
        Files.newInputStream(revision, LinkOption.NOFOLLOW_LINKS).use { input ->
            val bytes = input.readNBytes(33)
            bytes.toString(Charsets.US_ASCII).takeIf {
                it.matches(MASQUE_REVISION) && Files.isRegularFile(readyMarker, LinkOption.NOFOLLOW_LINKS)
            }
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

private val MASQUE_REVISION = Regex("[0-9a-f]{32}")

/**
 * Portable usque process boundary. A successful start provides a verified local SOCKS5
 * endpoint; it does not itself create a system VPN tunnel. The desktop tunnel controller
 * must route traffic through this endpoint before presenting the VPN as connected.
 */
class DesktopMasqueAdapter internal constructor(
    private val binary: Path,
    private val privateDirectory: Path,
    private val runtime: DesktopMasqueRuntime,
) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    constructor(
        binary: Path,
        privateDirectory: Path,
        readinessProbe: (Int) -> Boolean = ::probeTlsThroughSocks,
    ) : this(binary, privateDirectory, DesktopMasqueRuntime.system(readinessProbe))

    override val id: String = "MASQUE"

    @Volatile
    private var active: ActiveProcess? = null
    private val cleanup = MasqueProcessCleanup()

    fun availability(): MasqueAvailability {
        if (!Files.isRegularFile(binary)) return MasqueAvailability.Unavailable("usque executable not found")
        val windows = System.getProperty("os.name").lowercase(Locale.ROOT).startsWith("windows")
        if (!windows && !Files.isExecutable(binary)) {
            return MasqueAvailability.Unavailable("usque is not executable")
        }
        return MasqueAvailability.Available
    }

    /** Registration runs only after explicit acceptance of Cloudflare's terms. */
    @Synchronized
    fun register(acceptedTerms: Boolean): MasqueProfile {
        require(acceptedTerms) { "Cloudflare terms must be accepted explicitly" }
        ensureAvailable()
        cleanup.retry()
        val workspace = newWorkspace()
        val config = workspace.resolve(CONFIG_NAME)
        var child: Process? = null
        val registration = runCatching {
            try {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val output = launch(
                    listOf(
                        binary.toAbsolutePath().toString(),
                        "--config",
                        config.toString(),
                        "register",
                        "--accept-tos",
                    ),
                    workspace,
                )
                val process = output.process
                child = process
                if (!process.waitFor(REGISTRATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw MasqueException("MASQUE registration timed out (${output.lastLine() ?: "no output"})")
                }
                if (process.exitValue() != 0) {
                    throw MasqueException(
                        "MASQUE registration failed (exit ${process.exitValue()}: " +
                            "${output.lastLine() ?: "no output"})",
                    )
                }
                val json = Files.readString(config)
                restrictExistingFile(config)
                MasqueProfile.parse(json)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw MasqueException("MASQUE registration interrupted", e)
            } catch (e: IOException) {
                throw MasqueException("MASQUE registration could not access its private workspace", e)
            }
        }
        val retirement = runCatching { cleanup.clean(child, workspace) }
        registration.exceptionOrNull()?.let { original ->
            retirement.exceptionOrNull()?.takeIf { it !== original }?.let(original::addSuppressed)
            throw original
        }
        retirement.getOrThrow()
        return registration.getOrThrow()
    }

    internal val hasPendingRegistrationCleanup: Boolean
        @Synchronized get() = cleanup.pending

    /**
     * Starts usque and waits for both its readiness marker and a TLS request through SOCKS5.
     * Each transport has a bounded startup deadline. Call off the UI thread.
     */
    /**
     * Serialized engine config shape: {"profileJson":"...","transport":"AUTO|H3|H2","ipv6Enabled":false}.
     * The returned session represents only the local MASQUE SOCKS endpoint, not an OS tunnel.
     */
    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        val config = try {
            JSONObject(configJson)
        } catch (e: JSONException) {
            throw IllegalArgumentException("Invalid MASQUE desktop config", e)
        }
        require(config.keys().asSequence().all { it in CONFIG_KEYS }) { "Unknown MASQUE desktop config field" }
        require(config.opt("profileJson") is String) { "MASQUE profile JSON is required" }
        require(config.opt("transport") is String) { "MASQUE transport is required" }
        require(config.opt("ipv6Enabled") is Boolean) { "MASQUE IPv6 setting is required" }
        val selectedTransport = try {
            MasqueTransport.valueOf(config.getString("transport"))
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Unsupported MASQUE transport", e)
        }
        val socks = start(config.getString("profileJson"), selectedTransport, config.getBoolean("ipv6Enabled"))
        val running = active?.takeIf { it.port == socks.port }
            ?: throw IllegalStateException("MASQUE process was not available after startup")
        val child = running.process
        return ProxyEngineSession(
            socks.host,
            socks.port,
            onExit = child.onExit().thenApply { it.exitValue() },
            readRevision = { readMasqueRevision(running.readyMarker) },
        ) { stopIfProcess(child) }
    }

    @Synchronized
    fun start(
        profileJson: String,
        transport: MasqueTransport = MasqueTransport.AUTO,
        ipv6Enabled: Boolean = false,
    ): MasqueSocksSession {
        ensureAvailable()
        if (!runtime.readyHookAvailable(binary.resolveSibling(readyHookName()))) {
            throw MasqueException("MASQUE readiness hook is missing or not executable")
        }
        val profile = MasqueProfile.parse(profileJson)
        stopLocked()

        val attempts = when (transport) {
            MasqueTransport.AUTO -> listOf(MasqueTransport.H3, MasqueTransport.H2)
            MasqueTransport.H3 -> listOf(MasqueTransport.H3)
            MasqueTransport.H2 -> listOf(MasqueTransport.H2)
        }
        val failures = mutableListOf<String>()
        for (attempt in attempts) {
            val endpointModes = if (ipv6Enabled && profile.hasIpv6Endpoint(attempt)) {
                listOf(false, true)
            } else {
                listOf(false)
            }
            for (endpointIpv6 in endpointModes) {
                val started = tryEndpoint(profile, attempt, ipv6Enabled, endpointIpv6) { lastLine ->
                    val endpoint = if (endpointIpv6) "IPv6" else "IPv4"
                    failures += "${attempt.name}/$endpoint: ${lastLine ?: "no output"}"
                }
                if (started != null) {
                    active = started
                    return MasqueSocksSession(LOOPBACK, started.port, attempt)
                }
            }
        }
        throw MasqueException(
            "MASQUE did not become ready on any configured transport (${failures.joinToString("; ")})",
        )
    }

    @Synchronized
    fun isReady(): Boolean {
        if (cleanup.pending) return false
        val session = active ?: return false
        return session.process.isAlive &&
            hasCurrentProof(session.readyMarker, session.port) &&
            session.process.isAlive
    }

    @Synchronized
    fun stop() = stopLocked()

    override fun close() = stop()

    private fun tryEndpoint(
        profile: MasqueProfile,
        transport: MasqueTransport,
        ipv6Enabled: Boolean,
        endpointIpv6: Boolean,
        onFailure: (String?) -> Unit,
    ): ActiveProcess? {
        var retryablePort: Int? = null
        var lastFailure: String? = null
        return try {
            val result = DesktopLoopbackPorts.withFreshPort(
                attempts = 2,
                allocate = runtime.allocateLoopbackPort,
                isTaken = { port -> !Thread.currentThread().isInterrupted && retryablePort == port },
            ) { port ->
                retryablePort = null
                tryStartOnPort(profile, transport, ipv6Enabled, endpointIpv6, port) { detail, collision ->
                    lastFailure = detail
                    if (collision) retryablePort = port
                }
            }
            if (result == null) onFailure(lastFailure)
            result
        } catch (failure: RetryableMasquePortBind) {
            if (Thread.currentThread().isInterrupted) throw MasqueException("MASQUE startup interrupted", failure)
            onFailure(lastFailure)
            null
        } catch (failure: IOException) {
            throw MasqueException("MASQUE could not create its private runtime config", failure)
        }
    }

    private fun tryStartOnPort(
        profile: MasqueProfile,
        transport: MasqueTransport,
        ipv6Enabled: Boolean,
        endpointIpv6: Boolean,
        port: Int,
        onFailure: (String?, Boolean) -> Unit,
    ): ActiveProcess? {
        val workspace = newWorkspace()
        val config = workspace.resolve(CONFIG_NAME)
        var child: Process? = null
        var output: OutputTail? = null
        var keepWorkspace = false
        try {
            writePrivateFile(config, profile.json)
            output = try {
                launch(buildCommand(config, port, transport, ipv6Enabled, endpointIpv6), workspace, port)
            } catch (e: IOException) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                DesktopApplicationExceptionLogging.recordCaught("MASQUE", "Launch usque ${transport.name}", e)
                val detail = DesktopLogStore.sanitizeForDisplay(e.message ?: e.javaClass.simpleName).take(300)
                onFailure("could not launch usque: $detail", false)
                return null
            }
            child = output.process
            val marker = workspace.resolve(READY_NAME)
            val timeoutMs = if (transport == MasqueTransport.H2) H2_STARTUP_TIMEOUT_MS else H3_STARTUP_TIMEOUT_MS
            if (awaitReady(child, marker, port, timeoutMs)) {
                keepWorkspace = true
                return ActiveProcess(child, workspace, marker, port)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw MasqueException("MASQUE startup interrupted", e)
        } catch (e: RetryableMasquePortBind) {
            throw e
        } catch (e: IOException) {
            throw MasqueException("MASQUE could not create its private runtime config", e)
        } finally {
            if (!keepWorkspace) {
                cleanup.clean(child, workspace)
            }
        }
        val detail = output?.lastLine()
        if (output?.localBindCollision == true) {
            onFailure(detail, true)
            throw RetryableMasquePortBind()
        }
        onFailure(detail, false)
        return null
    }

    private fun awaitReady(child: Process, marker: Path, port: Int, timeoutMs: Long): Boolean {
        val deadline = runtime.nanoTime() + timeoutMs * 1_000_000
        while (runtime.nanoTime() < deadline && child.isAlive) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (hasCurrentProof(marker, port) && child.isAlive) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                return true
            }
            runtime.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    private fun hasCurrentProof(marker: Path, port: Int): Boolean {
        val revision = readMasqueRevision(marker) ?: return false
        return runtime.readinessProbe(port) && readMasqueRevision(marker) == revision
    }

    private fun buildCommand(
        config: Path,
        port: Int,
        transport: MasqueTransport,
        ipv6Enabled: Boolean,
        endpointIpv6: Boolean,
    ): List<String> = buildList {
        add(binary.toAbsolutePath().toString())
        add("--config")
        add(config.toString())
        add("socks")
        add("--bind")
        add(LOOPBACK)
        add("--port")
        add(port.toString())
        add("--always-reconnect")
        add("--on-connect")
        add(binary.resolveSibling(readyHookName()).toAbsolutePath().toString())
        add("--on-disconnect")
        add(binary.resolveSibling(readyHookName()).toAbsolutePath().toString())
        if (!ipv6Enabled) {
            add("--no-tunnel-ipv6")
            add("--dns")
            add("9.9.9.9")
            add("--dns")
            add("149.112.112.112")
        }
        if (endpointIpv6) add("--ipv6")
        if (transport == MasqueTransport.H2) add("--http2")
    }

    private fun launch(command: List<String>, workspace: Path, localPort: Int? = null): OutputTail {
        val process = runtime.launch(command, workspace, workspace.resolve(READY_NAME))
        val tail = OutputTail(process, localPort)
        return tail
    }

    /** Retains the latest failure and the last line for startup diagnostics. */
    private class OutputTail(val process: Process, localPort: Int?) {
        @Volatile var localBindCollision = false
            private set
        private val last = AtomicReference<String?>(null)
        private val failure = AtomicReference<String?>(null)
        val reader = DesktopEngineOutputLogger("MASQUE").drain(process.inputStream) { line ->
            if (localPort != null && isMasqueLocalBindCollision(line, localPort)) localBindCollision = true
            val safe = DesktopLogStore.sanitizeNetworkOutput(line).take(MAX_LINE)
            last.set(safe)
            if (FAILURE_LINE.containsMatchIn(line)) failure.set(safe)
        }

        fun lastLine(): String? {
            reader.join(OUTPUT_DRAIN_MS)
            return failure.get() ?: last.get()
        }

        private companion object {
            val FAILURE_LINE = Regex("(?i)\\b(failed|failure|error|timeout|refused|closed)\\b")
            const val MAX_LINE = 300
            const val OUTPUT_DRAIN_MS = 500L
        }
    }

    private fun newWorkspace(): Path {
        val root = privateDirectory.toAbsolutePath().normalize()
        Files.createDirectories(root)
        require(!Files.isSymbolicLink(root)) { "MASQUE private directory must not be a symlink" }
        val realRoot = root.toRealPath(LinkOption.NOFOLLOW_LINKS)
        return if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.createTempDirectory(realRoot, "masque-", PRIVATE_DIRECTORY_PERMISSIONS)
        } else {
            // On Windows, callers must place this under the current user's private app-data directory.
            Files.createTempDirectory(realRoot, "masque-")
        }
    }

    private fun writePrivateFile(path: Path, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        try {
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                Files.createFile(path, PRIVATE_FILE_PERMISSIONS)
            } else {
                Files.createFile(path)
            }
            Files.newOutputStream(path, StandardOpenOption.WRITE).use { it.write(bytes) }
        } finally {
            bytes.fill(0)
        }
    }

    private fun restrictExistingFile(path: Path) {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        }
    }

    @Synchronized
    private fun stopIfProcess(process: Process) {
        if (active?.process === process || cleanup.owns(process)) stopLocked()
    }

    private fun stopLocked() {
        cleanup.retry()
        val session = active ?: return
        // Transfer ownership before cleanup so a retry never cleans the same workspace twice.
        active = null
        cleanup.clean(session.process, session.workspace)
    }

    private fun ensureAvailable() {
        when (val result = availability()) {
            MasqueAvailability.Available -> Unit
            is MasqueAvailability.Unavailable -> throw MasqueException(result.reason)
        }
    }

    private data class ActiveProcess(
        val process: Process,
        val workspace: Path,
        val readyMarker: Path,
        val port: Int,
    )

    companion object {
        private const val LOOPBACK = "127.0.0.1"
        private val CONFIG_KEYS = setOf("profileJson", "transport", "ipv6Enabled")
        private const val CONFIG_NAME = "config.json"
        private const val READY_NAME = "ready"
        private const val REGISTRATION_TIMEOUT_SECONDS = 80L
        private const val H3_STARTUP_TIMEOUT_MS = 6_000L
        private const val H2_STARTUP_TIMEOUT_MS = 20_000L
        private const val POLL_INTERVAL_MS = 100L
        private fun readyHookName(): String = if (
            System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
        ) {
            "ozero-masque-ready.exe"
        } else {
            "ozero-masque-ready"
        }
        private val PRIVATE_DIRECTORY_PERMISSIONS = PosixFilePermissions.asFileAttribute(
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
        private val PRIVATE_FILE_PERMISSIONS = PosixFilePermissions.asFileAttribute(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
    }
}

internal class DesktopMasqueRuntime(
    val launch: (List<String>, Path, Path) -> Process,
    val allocateLoopbackPort: () -> Int,
    val nanoTime: () -> Long,
    val sleep: (Long) -> Unit,
    val readinessProbe: (Int) -> Boolean,
    val readyHookAvailable: (Path) -> Boolean = { true },
) {
    companion object {
        fun system(readinessProbe: (Int) -> Boolean): DesktopMasqueRuntime = DesktopMasqueRuntime(
            launch = { command, workspace, readyFile ->
                val builder = ProcessBuilder(parentBoundCommand(command))
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                val environment = builder.environment()
                environment.keys.removeAll { it.uppercase(Locale.ROOT) in PROXY_ENVIRONMENT }
                environment["OZERO_MASQUE_READY_FILE"] = readyFile.toString()
                startParentBoundProcess(builder)
            },
            allocateLoopbackPort = DesktopLoopbackPorts::allocate,
            nanoTime = System::nanoTime,
            sleep = Thread::sleep,
            readinessProbe = readinessProbe,
            readyHookAvailable = { hook ->
                val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
                Files.isRegularFile(hook) && (isWindows || Files.isExecutable(hook))
            },
        )

        private val PROXY_ENVIRONMENT = setOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY")
    }
}

private class RetryableMasquePortBind(cause: Throwable? = null) : IOException("MASQUE loopback bind failed", cause)

sealed interface MasqueAvailability {
    data object Available : MasqueAvailability
    data class Unavailable(val reason: String) : MasqueAvailability
}

data class MasqueSocksSession(
    val host: String,
    val port: Int,
    val transport: MasqueTransport,
)

enum class MasqueTransport { AUTO, H3, H2 }

class MasqueException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Credentials are intentionally never included in toString output. */
class MasqueProfile private constructor(internal val json: String) {
    override fun toString(): String = "MasqueProfile(***)"

    fun exportJson(): String = json

    internal fun hasIpv6Endpoint(transport: MasqueTransport): Boolean {
        val key = if (transport == MasqueTransport.H2) "endpoint_h2_v6" else "endpoint_v6"
        return JSONObject(json).optString(key).isNotBlank()
    }

    companion object {
        private const val MAX_BYTES = 64 * 1024
        private val REQUIRED = setOf(
            "private_key",
            "endpoint_pub_key",
            "endpoint_v4",
            "ipv4",
            "ipv6",
            "id",
            "access_token",
        )
        private val OPTIONAL = setOf("endpoint_v6", "endpoint_h2_v4", "endpoint_h2_v6", "license")
        private val IPV6_CHARS = Regex("[0-9a-fA-F:.]+")

        fun parse(json: String): MasqueProfile {
            require(json.toByteArray(Charsets.UTF_8).size in 1..MAX_BYTES) { "Invalid MASQUE profile size" }
            val fields = try {
                JSONObject(json)
            } catch (_: JSONException) {
                throw IllegalArgumentException("Invalid MASQUE profile JSON")
            }
            require(REQUIRED.all { fields.opt(it) is String && fields.optString(it).isNotBlank() }) {
                "Incomplete MASQUE profile"
            }
            require(fields.keys().asSequence().all { it in REQUIRED || it in OPTIONAL }) {
                "Unknown MASQUE profile fields"
            }
            require(OPTIONAL.all { !fields.has(it) || fields.opt(it) is String }) {
                "Invalid MASQUE optional field type"
            }
            require(isIpv4(fields.getString("endpoint_v4")) && isIpv4(fields.getString("ipv4"))) {
                "Invalid MASQUE IPv4 address"
            }
            require(isIpv6(fields.getString("ipv6"))) { "Invalid MASQUE IPv6 address" }
            require(fields.optString("endpoint_h2_v4").let { it.isEmpty() || isIpv4(it) }) {
                "Invalid MASQUE HTTP/2 endpoint"
            }
            require(
                listOf("endpoint_v6", "endpoint_h2_v6").all { key ->
                    fields.optString(key).let { value -> value.isEmpty() || isIpv6(value) }
                }
            ) { "Invalid MASQUE IPv6 endpoint" }
            return MasqueProfile(json)
        }

        private fun isIpv4(address: String): Boolean {
            val parts = address.split('.')
            if (parts.size != 4) return false
            return parts.all { part ->
                part.toIntOrNull()?.let { it in 0..255 && it.toString() == part } == true
            }
        }

        private fun isIpv6(address: String): Boolean {
            if (!address.contains(':') || !IPV6_CHARS.matches(address)) return false
            return try {
                InetAddress.getByName(address) is Inet6Address
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("MASQUE", "Resolve MASQUE address", failure)
                false
            }
        }
    }
}

private fun probeTlsThroughSocks(port: Int): Boolean =
    try {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        Socket(proxy).use { socket ->
            socket.soTimeout = 2_000
            socket.connect(InetSocketAddress("1.1.1.1", 443), 2_000)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(socket, "1.1.1.1", 443, true) as SSLSocket).use { tls ->
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.soTimeout = 2_000
                tls.startHandshake()
                verifyMasqueHttpExchange(tls.inputStream, tls.outputStream)
            }
        }
    } catch (_: IOException) {
        false
    }

/** Owns failed cleanup until both the process and its private workspace are removed. */
private class MasqueProcessCleanup {
    private data class Pending(val process: Process?, val workspace: Path)

    private var owned: Pending? = null
    val pending: Boolean get() = owned != null

    fun owns(process: Process): Boolean = owned?.process === process

    fun retry() {
        val previous = owned ?: return
        clean(previous.process, previous.workspace)
    }

    fun clean(process: Process?, workspace: Path) {
        try {
            process?.let(::stopProcess)
            deleteWorkspace(workspace)
            owned = null
        } catch (failure: Exception) {
            owned = Pending(process, workspace)
            throw failure
        }
    }

    private fun deleteWorkspace(workspace: Path) {
        if (!Files.exists(workspace)) return
        Files.walk(workspace).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    fun stopProcess(process: Process) {
        if (!process.isAlive) return
        // Cleanup must still finish when startup or registration has been cancelled.
        var interrupted = Thread.interrupted()
        runCatching { process.outputStream.close() }
        runCatching { process.destroy() }.onFailure { runCatching { process.destroyForcibly() } }
        try {
            repeat(3) {
                if (!process.isAlive) return
                if (waitForStop(process)) interrupted = true
            }
            if (process.isAlive && waitForExit(process)) interrupted = true
            if (process.isAlive) throw MasqueException("MASQUE process did not stop")
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun waitForStop(process: Process): Boolean = try {
        if (!process.waitFor(1, TimeUnit.SECONDS) && process.isAlive) process.destroyForcibly()
        false
    } catch (_: InterruptedException) {
        runCatching { process.destroyForcibly() }
        true
    }

    private fun waitForExit(process: Process): Boolean = try {
        process.waitFor(1, TimeUnit.SECONDS)
        false
    } catch (_: InterruptedException) {
        true
    }
}

/** usque reports the Go listen endpoint in errors. Do not mistake a remote bind error for its own SOCKS port. */
internal fun isMasqueLocalBindCollision(line: String, port: Int): Boolean {
    val prefix = "listen tcp 127.0.0.1:$port: bind: "
    val start = line.indexOf(prefix, ignoreCase = true)
    if (start < 0 || (start > 0 && (line[start - 1].isLetterOrDigit() || line[start - 1] == '_'))) return false
    val reason = line.substring(start + prefix.length)
    return reason.startsWith("address already in use", ignoreCase = true) ||
        reason.startsWith("only one usage of each socket address", ignoreCase = true)
}
