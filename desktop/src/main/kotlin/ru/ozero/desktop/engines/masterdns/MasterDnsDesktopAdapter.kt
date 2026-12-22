package ru.ozero.desktop.engines.masterdns

import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Comparator
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit

/**
 * Owns the MasterDnsVPN client subprocess.
 *
 * Running means only that the subprocess passed a SOCKS5 CONNECT readiness probe.
 * The caller still needs to route the desktop TUN through this SOCKS endpoint.
 */
class MasterDnsDesktopAdapter(
    private val executable: Path,
    private val privateWorkRoot: Path,
    private val startupTimeoutMillis: Long = 9_000,
    private val readinessHost: String = "1.1.1.1",
    private val readinessPort: Int = 443,
    private val connectTimeoutMillis: Int = 3_000,
    private val processLauncher: (Path, Path, Path, Path) -> Process =
        { executable, config, resolvers, directory ->
            launchMasterDnsProcess(executable, config, resolvers, directory)
        },
    private val readinessProbe: (String, Int, String, Int, Int) -> Boolean = ::socksConnectProbe,
    private val engineLog: (DesktopLogStore.Level, String, String) -> Unit = { level, component, message ->
        DesktopLogStore().append(level, component, message)
    },
    private val nanoTime: () -> Long = System::nanoTime,
    private val waitForStartup: (Long) -> Unit = { Thread.sleep(it) },
    private val allocateRetryPort: () -> Int = {
        ServerSocket(0, 1, InetAddress.getByName(LOOPBACK_HOST)).use { it.localPort }
    },
) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    override val id: String = "masterdns"

    @Volatile private var currentState: MasterDnsDesktopState = MasterDnsDesktopState.Idle
    private var lifecycleGeneration: Long = 0
    private var process: Process? = null
    private var runDirectory: Path? = null
    private val processOutputTail = AtomicReference<String?>(null)

    @Volatile private var processOutputReader: Thread? = null

    init {
        require(startupTimeoutMillis > 0)
        require(readinessHost.isNotBlank())
        require(readinessPort in PORT_RANGE)
        require(connectTimeoutMillis > 0)
    }

    @Synchronized
    fun state(): MasterDnsDesktopState {
        val active = process
        if (currentState is MasterDnsDesktopState.Running && active != null && !active.isAlive) {
            val exitCode = runCatching { active.exitValue() }.getOrNull()
            val logFile = (currentState as MasterDnsDesktopState.Running).logFile
            recordLogFile(logFile)
            recordProcessTail()
            process = null
            currentState = MasterDnsDesktopState.Failed("MasterDNS exited after readiness (exit=$exitCode)")
            try {
                cleanupFiles()
            } catch (_: IOException) {
                currentState = MasterDnsDesktopState.Failed("MasterDNS private workspace cleanup is incomplete")
            }
        }
        return currentState
    }

    /**
     * Starts the configured desktop binary and returns its verified SOCKS endpoint.
     * This is an engine proxy session, not proof that OS traffic is tunneled.
     */
    override fun start(configJson: String): ProxyEngineSession {
        val payload = parseMasterDnsDesktopPayload(configJson)
        val requested = Path.of(payload.executable).toAbsolutePath().normalize()
        val configured = executable.toAbsolutePath().normalize()
        require(requested == configured) { "MasterDNS executable does not match the configured runtime path" }
        return when (
            val result = start(MasterDnsDesktopConfig(payload.configToml, payload.resolvers, payload.socksPort))
        ) {
            is MasterDnsDesktopState.Running -> {
                synchronized(this) {
                    if (currentState != result) {
                        throw IllegalStateException(
                            "MasterDNS startup was superseded before the proxy session was published",
                        )
                    }
                    val child = process
                        ?: throw IllegalStateException("MasterDNS process was not available after startup")
                    val generation = lifecycleGeneration
                    ProxyEngineSession(
                        "127.0.0.1",
                        result.socksPort,
                        onExit = child.onExit().thenApply { it.exitValue() },
                    ) {
                        synchronized(this) {
                            if (ownsChild(generation, child)) {
                                lifecycleGeneration++
                                stopLocked()
                            }
                        }
                    }
                }
            }
            is MasterDnsDesktopState.Failed -> throw IllegalStateException(result.reason)
            else -> throw IllegalStateException("MasterDNS did not reach a ready state: $result")
        }
    }

    /** The bundled Linux/arm64 executable cannot serve Windows or Linux/x86_64. */
    fun availability(): MasterDnsDesktopAvailability {
        if (!Files.isRegularFile(executable)) {
            return MasterDnsDesktopAvailability.Unavailable("MasterDNS executable not found: $executable")
        }
        val isWindows = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
        if (!isWindows && !Files.isExecutable(executable)) {
            return MasterDnsDesktopAvailability.Unavailable("MasterDNS executable is not executable: $executable")
        }
        return MasterDnsDesktopAvailability.Available(executable)
    }

    fun start(config: MasterDnsDesktopConfig): MasterDnsDesktopState {
        val generation = synchronized(this) {
            lifecycleGeneration++
            stopLocked()
            lifecycleGeneration
        }
        var attemptConfig = config
        var retries = 0
        while (true) {
            val result = startAttempt(attemptConfig, generation)
            if (result !is MasterDnsDesktopState.Failed || result.reason != PORT_IN_USE_FAILURE) return result
            if (retries == MAX_PORT_IN_USE_RETRIES) return result
            retries++
            currentStateIfStale(generation)?.let { return it }
            val retryPort = try {
                allocateRetryPort()
            } catch (_: IOException) {
                return currentStateIfStale(generation) ?: result
            } catch (_: SecurityException) {
                return currentStateIfStale(generation) ?: result
            }
            currentStateIfStale(generation)?.let { return it }
            if (retryPort !in PORT_RANGE || retryPort == attemptConfig.socksPort) return result
            attemptConfig = config.copy(socksPort = retryPort)
        }
    }

    private fun startAttempt(config: MasterDnsDesktopConfig, generation: Long): MasterDnsDesktopState {
        val preparation = synchronized(this) {
            if (generation != lifecycleGeneration) {
                MasterDnsStartPreparation.Complete(MasterDnsDesktopState.Idle)
            } else {
                val validationFailure = validateStartup(config)
                if (validationFailure != null) {
                    MasterDnsStartPreparation.Complete(fail(validationFailure))
                } else {
                    prepareStart(config)
                }
            }
        }
        return when (preparation) {
            is MasterDnsStartPreparation.Complete -> preparation.state
            is MasterDnsStartPreparation.Ready ->
                awaitReadiness(config, preparation.child, preparation.logFile, generation)
        }
    }

    private fun validateStartup(config: MasterDnsDesktopConfig): String? {
        if (config.socksPort !in PORT_RANGE) return "SOCKS port out of range"
        if (config.configToml.lineSequence().any { line ->
                masterDnsTomlKey(line) == "SOCKS5_AUTH" &&
                    line.substringAfter('=', "").substringBefore('#').trim() != "false"
            }
        ) {
            return "Authenticated MasterDNS SOCKS is not supported by the Desktop bridge"
        }
        if (config.resolvers.any { resolver ->
                resolver.isBlank() || resolver.any { it.code < 0x20 || it.code == 0x7f }
            }
        ) {
            return "Resolver entries must be non-empty single-line values"
        }
        val availability = availability()
        if (availability is MasterDnsDesktopAvailability.Unavailable) return availability.reason
        return null
    }

    private fun prepareStart(config: MasterDnsDesktopConfig): MasterDnsStartPreparation {
        currentState = MasterDnsDesktopState.Starting
        val dir = try {
            Files.createDirectories(privateWorkRoot)
            Files.createTempDirectory(privateWorkRoot, "masterdns-").also {
                setOwnerOnlyPermissions(it, directory = true)
            }
        } catch (e: Exception) {
            return MasterDnsStartPreparation.Complete(
                fail("Cannot create private MasterDNS work directory: ${e.message}"),
            )
        }
        runDirectory = dir
        val configFile = dir.resolve("client_config.toml")
        val resolversFile = dir.resolve("client_resolvers.txt")
        val logFile = dir.resolve("masterdns.log")
        try {
            Files.createFile(configFile)
            Files.createFile(resolversFile)
            Files.createFile(logFile)
            setOwnerOnlyPermissions(configFile, directory = false)
            setOwnerOnlyPermissions(resolversFile, directory = false)
            setOwnerOnlyPermissions(logFile, directory = false)
            Files.writeString(configFile, buildToml(config))
            Files.writeString(
                resolversFile,
                if (config.resolvers.isEmpty()) "" else config.resolvers.joinToString("\n", postfix = "\n"),
            )
            val child = processLauncher(executable, configFile, resolversFile, dir)
            process = child
            processOutputTail.set(null)
            processOutputReader = DesktopEngineOutputLogger(id, engineLog).drain(child.inputStream) { line ->
                processOutputTail.set(line.take(MAX_FAILURE_LOG_CHARS))
            }
            return MasterDnsStartPreparation.Ready(child, logFile)
        } catch (e: Exception) {
            stopLocked()
            return MasterDnsStartPreparation.Complete(fail("Cannot start MasterDNS subprocess: ${e.message}"))
        }
    }

    private fun awaitReadiness(
        config: MasterDnsDesktopConfig,
        child: Process,
        logFile: Path,
        generation: Long,
    ): MasterDnsDesktopState {
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMillis)
        while (nanoTime() < deadline) {
            val startupState = synchronized(this) {
                when {
                    !ownsChild(generation, child) -> MasterDnsDesktopState.Idle
                    currentState == MasterDnsDesktopState.Starting -> null
                    else -> currentState
                }
            }
            if (startupState != null) return startupState
            if (!child.isAlive) return handleExitedChild(config, child, logFile, generation)
            if (readinessProbe("127.0.0.1", config.socksPort, readinessHost, readinessPort, connectTimeoutMillis)) {
                val published = synchronized(this) {
                    if (!ownsChild(generation, child)) {
                        MasterDnsDesktopState.Idle
                    } else if (!child.isAlive) {
                        null
                    } else {
                        MasterDnsDesktopState.Running(config.socksPort, logFile).also { currentState = it }
                    }
                }
                return published ?: handleExitedChild(config, child, logFile, generation)
            }
            try {
                waitForStartup(250)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return synchronized(this) {
                    if (!ownsChild(generation, child)) {
                        return@synchronized MasterDnsDesktopState.Idle
                    }
                    recordLogFile(logFile)
                    stopLocked()
                    fail("Interrupted waiting for MasterDNS readiness")
                }
            }
        }
        return synchronized(this) {
            if (!ownsChild(generation, child)) {
                return@synchronized MasterDnsDesktopState.Idle
            }
            stopLocked()
            fail("MasterDNS SOCKS readiness timed out")
        }
    }

    @Synchronized
    fun stop() {
        lifecycleGeneration++
        stopLocked()
    }

    override fun close() = stop()

    private fun ownsChild(generation: Long, child: Process): Boolean =
        generation == lifecycleGeneration && process === child

    private fun currentStateIfStale(generation: Long): MasterDnsDesktopState? = synchronized(this) {
        if (generation == lifecycleGeneration) null else MasterDnsDesktopState.Idle
    }

    private fun handleExitedChild(
        config: MasterDnsDesktopConfig,
        child: Process,
        logFile: Path,
        generation: Long,
    ): MasterDnsDesktopState = synchronized(this) {
        if (!ownsChild(generation, child)) return@synchronized MasterDnsDesktopState.Idle
        val exitCode = runCatching { child.exitValue() }.getOrNull()
        recordLogFile(logFile)
        val outputTail = recordProcessTail()
        process = null
        try {
            cleanupFiles()
        } catch (_: IOException) {
            return@synchronized fail("MasterDNS private workspace cleanup is incomplete")
        }
        val failure = if (isAddressInUse(outputTail, config.socksPort)) {
            PORT_IN_USE_FAILURE
        } else {
            "MasterDNS exited during startup (exit=$exitCode)"
        }
        fail(failure)
    }

    private fun stopLocked() {
        val logFile = (currentState as? MasterDnsDesktopState.Running)?.logFile
            ?: runDirectory?.resolve("masterdns.log")
        logFile?.let(::recordLogFile)
        try {
            stopProcess()
            recordProcessTail()
            cleanupFiles()
            currentState = MasterDnsDesktopState.Idle
        } catch (failure: Exception) {
            currentState = MasterDnsDesktopState.Failed("MasterDNS cleanup is incomplete")
            throw IllegalStateException("MasterDNS cleanup is incomplete", failure)
        }
    }

    private fun stopProcess() {
        val child = process ?: return
        if (child.isAlive) {
            runCatching { child.destroy() }
            try {
                if (!child.waitFor(750, TimeUnit.MILLISECONDS) && child.isAlive) {
                    child.destroyForcibly()
                    check(child.waitFor(2_000, TimeUnit.MILLISECONDS) || !child.isAlive) {
                        "MasterDNS process did not stop"
                    }
                }
            } catch (interrupted: InterruptedException) {
                runCatching { child.destroyForcibly() }
                Thread.currentThread().interrupt()
                throw IllegalStateException("MasterDNS process cleanup interrupted", interrupted)
            } catch (failure: IllegalStateException) {
                // Some process handles cannot wait after the child has already exited.
                if (child.isAlive) throw failure
            }
        }
        check(!child.isAlive) { "MasterDNS process did not stop" }
        process = null
    }

    private fun cleanupFiles() {
        val dir = runDirectory ?: return
        if (Files.exists(dir)) {
            Files.walk(dir).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        runDirectory = null
    }

    private fun recordLogFile(logFile: Path) {
        runCatching {
            if (!Files.isRegularFile(logFile)) return
            val size = Files.size(logFile)
            val start = (size - MAX_FAILURE_LOG_BYTES).coerceAtLeast(0)
            val bytes = Files.newByteChannel(logFile).use { channel ->
                channel.position(start)
                val buffer = java.nio.ByteBuffer.allocate((size - start).toInt())
                while (buffer.hasRemaining() && channel.read(buffer) >= 0) Unit
                buffer.array()
            }
            val detail = bytes.toString(Charsets.UTF_8).takeLast(MAX_FAILURE_LOG_CHARS).trim()
            if (detail.isNotEmpty()) engineLog(DesktopLogStore.Level.WARN, id, detail)
        }
    }

    private fun recordProcessTail(): String? {
        runCatching { processOutputReader?.join(OUTPUT_DRAIN_TIMEOUT_MILLIS) }
        processOutputReader = null
        val outputTail = processOutputTail.getAndSet(null)
        outputTail?.let {
            runCatching { engineLog(DesktopLogStore.Level.WARN, id, it) }
        }
        return outputTail
    }

    private fun fail(message: String): MasterDnsDesktopState.Failed {
        return MasterDnsDesktopState.Failed(message).also { currentState = it }
    }

    private companion object {
        const val MAX_FAILURE_LOG_BYTES = 4096L
        const val MAX_FAILURE_LOG_CHARS = 2048
        const val OUTPUT_DRAIN_TIMEOUT_MILLIS = 1_000L
        const val MAX_PORT_IN_USE_RETRIES = 2
        const val PORT_IN_USE_FAILURE = "MasterDNS SOCKS port is already in use"
        const val LOOPBACK_HOST = "127.0.0.1"
        val PORT_RANGE = 1..65535
        val OVERRIDDEN_KEYS = setOf(
            "LISTEN_IP", "LISTEN_PORT", "PROTOCOL_TYPE", "LOCAL_DNS_ENABLED", "SOCKS5_AUTH",
            "OZERO_READINESS_HOST", "OZERO_READINESS_PORT", "OZERO_READINESS_TIMEOUT_MS",
            "OZERO_READINESS_POLL_INTERVAL_MS", "OZERO_READINESS_CONNECT_TIMEOUT_MS",
        )

        private fun buildToml(config: MasterDnsDesktopConfig): String {
            val preserved = config.configToml.lineSequence()
                .filterNot { line ->
                    masterDnsTomlKey(line) in OVERRIDDEN_KEYS
                }
                .joinToString("\n")
                .trimEnd()
            return buildString {
                append(preserved)
                append("\n\nLISTEN_IP = \"127.0.0.1\"\n")
                append("LISTEN_PORT = ${config.socksPort}\n")
                append("PROTOCOL_TYPE = \"SOCKS5\"\n")
                // The loopback TUN bridge and readiness probe use unauthenticated SOCKS.
                append("SOCKS5_AUTH = false\n")
                append("LOCAL_DNS_ENABLED = false\n")
            }
        }
    }
}

private fun masterDnsTomlKey(line: String): String =
    line.substringBefore('=').trim().removeSurrounding("\"").removeSurrounding("'").uppercase(Locale.ROOT)

private fun setOwnerOnlyPermissions(path: Path, directory: Boolean) {
    val permissions = buildSet {
        add(PosixFilePermission.OWNER_READ)
        add(PosixFilePermission.OWNER_WRITE)
        if (directory) add(PosixFilePermission.OWNER_EXECUTE)
    }
    runCatching { Files.setPosixFilePermissions(path, permissions) }
}

private fun isAddressInUse(output: String?, port: Int): Boolean {
    val normalized = output?.lowercase(Locale.ROOT) ?: return false
    val listener = "listen tcp 127.0.0.1:$port: bind: "
    return normalized.contains("${listener}address already in use") ||
        normalized.contains("${listener}only one usage of each socket address")
}

private fun launchMasterDnsProcess(
    executable: Path,
    configFile: Path,
    resolversFile: Path,
    directory: Path,
): Process {
    val command = listOf(
        executable.toAbsolutePath().toString(),
        "-config", configFile.toAbsolutePath().toString(),
        "-resolvers", resolversFile.toAbsolutePath().toString(),
    )
    val builder = ProcessBuilder(parentBoundCommand(command))
        .directory(directory.toFile())
        .redirectErrorStream(true)
    clearProxyEnvironment(builder.environment())
    return startParentBoundProcess(builder)
}

internal fun clearProxyEnvironment(environment: MutableMap<String, String>) {
    val proxyVariables = environment.keys.filter { it.uppercase(Locale.ROOT) in PROXY_ENVIRONMENT }
    for (name in proxyVariables) environment.remove(name)
}

private val PROXY_ENVIRONMENT = setOf(
    "HTTP_PROXY",
    "HTTPS_PROXY",
    "ALL_PROXY",
    "NO_PROXY",
    "FTP_PROXY",
    "SOCKS_PROXY",
)

data class MasterDnsDesktopConfig(
    val configToml: String,
    val resolvers: List<String>,
    val socksPort: Int,
)

private data class MasterDnsDesktopPayload(
    val configToml: String,
    val resolvers: List<String>,
    val socksPort: Int,
    val executable: String,
)

private fun parseMasterDnsDesktopPayload(json: String): MasterDnsDesktopPayload =
    MasterDnsJsonReader(json).parse()

/** Small strict parser for the four-field desktop adapter contract; avoids a runtime JSON dependency. */
private class MasterDnsJsonReader(private val input: String) {
    private var index = 0

    fun parse(): MasterDnsDesktopPayload {
        whitespace()
        expect('{')
        var configToml: String? = null
        var resolvers: List<String>? = null
        var socksPort: Int? = null
        var executable: String? = null
        val seen = mutableSetOf<String>()
        whitespace()
        if (!consume('}')) {
            while (true) {
                whitespace()
                val key = string()
                require(seen.add(key)) { "Duplicate MasterDNS config field" }
                whitespace()
                expect(':')
                whitespace()
                when (key) {
                    "configToml" -> configToml = string()
                    "resolvers" -> resolvers = stringArray()
                    "socksPort" -> socksPort = integer()
                    "executable" -> executable = string()
                    else -> throw IllegalArgumentException("Unknown MasterDNS config field")
                }
                whitespace()
                if (consume('}')) break
                expect(',')
            }
        }
        whitespace()
        require(index == input.length) { "Trailing data in MasterDNS config" }
        return MasterDnsDesktopPayload(
            configToml = requireNotNull(configToml) { "Missing configToml" },
            resolvers = requireNotNull(resolvers) { "Missing resolvers" },
            socksPort = requireNotNull(socksPort) { "Missing socksPort" },
            executable = requireNotNull(executable) { "Missing executable" },
        )
    }

    private fun stringArray(): List<String> {
        expect('[')
        whitespace()
        if (consume(']')) return emptyList()
        val values = mutableListOf<String>()
        while (true) {
            whitespace()
            values += string()
            whitespace()
            if (consume(']')) return values
            expect(',')
        }
    }

    private fun integer(): Int {
        val start = index
        consume('-')
        val digitsStart = index
        while (index < input.length && input[index] in '0'..'9') index++
        require(index > digitsStart) { "Expected integer in MasterDNS config" }
        val raw = input.substring(start, index)
        val digits = raw.removePrefix("-")
        require(digits == "0" || !digits.startsWith('0')) { "Invalid integer in MasterDNS config" }
        return raw.toIntOrNull() ?: throw IllegalArgumentException("Invalid integer in MasterDNS config")
    }

    private fun string(): String {
        expect('"')
        return buildString {
            while (true) {
                val char = requireNotNull(next()) { "Unterminated JSON string" }
                when {
                    char == '"' -> return@buildString
                    char == '\\' -> append(escapedCharacter())
                    char.code < 0x20 -> throw IllegalArgumentException("Control character in JSON string")
                    else -> append(char)
                }
            }
        }
    }

    private fun escapedCharacter(): Char {
        val escaped = requireNotNull(next()) { "Incomplete JSON escape" }
        return when (escaped) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> unicodeEscape()
            else -> throw IllegalArgumentException("Invalid JSON escape")
        }
    }

    private fun unicodeEscape(): Char {
        require(index + 4 <= input.length) { "Incomplete JSON unicode escape" }
        val digits = input.substring(index, index + 4)
        require(digits.all { it in HEX_DIGITS }) { "Invalid JSON unicode escape" }
        index += 4
        return digits.toInt(16).toChar()
    }

    private fun whitespace() {
        while (peek()?.let { it in JSON_WHITESPACE } == true) index++
    }

    private fun expect(char: Char) {
        require(next() == char) { "Invalid MasterDNS config JSON" }
    }

    private fun consume(char: Char): Boolean {
        if (peek() != char) return false
        index++
        return true
    }

    private fun peek(): Char? = input.getOrNull(index)

    private fun next(): Char? = input.getOrNull(index++)

    private companion object {
        const val HEX_DIGITS = "0123456789abcdefABCDEF"
        val JSON_WHITESPACE = setOf(' ', '\t', '\n', '\r')
    }
}

sealed interface MasterDnsDesktopAvailability {
    data class Available(val executable: Path) : MasterDnsDesktopAvailability
    data class Unavailable(val reason: String) : MasterDnsDesktopAvailability
}

sealed interface MasterDnsDesktopState {
    data object Idle : MasterDnsDesktopState
    data object Starting : MasterDnsDesktopState
    data class Running(val socksPort: Int, val logFile: Path) : MasterDnsDesktopState
    data class Failed(val reason: String) : MasterDnsDesktopState
}

private sealed interface MasterDnsStartPreparation {
    data class Complete(val state: MasterDnsDesktopState) : MasterDnsStartPreparation
    data class Ready(val child: Process, val logFile: Path) : MasterDnsStartPreparation
}

private fun socksConnectProbe(
    host: String,
    port: Int,
    targetHost: String,
    targetPort: Int,
    timeoutMillis: Int,
): Boolean = runCatching {
    val address = socksTargetAddress(targetHost)
    Socket().use { socket ->
        socket.soTimeout = timeoutMillis
        socket.connect(InetSocketAddress(host, port), timeoutMillis)
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        output.write(byteArrayOf(0x05, 0x01, 0x00))
        output.flush()
        if (input.read() != 0x05 || input.read() != 0x00) return false
        output.write(byteArrayOf(0x05, 0x01, 0x00))
        output.write(address)
        output.write(byteArrayOf((targetPort ushr 8).toByte(), targetPort.toByte()))
        output.flush()
        if (input.read() != 0x05 || input.read() != 0x00) return false
        if (input.read() != 0x00) return false
        val length = when (input.read()) {
            0x01 -> 4
            0x03 -> input.read().takeIf { it > 0 } ?: return false
            0x04 -> 16
            else -> return false
        }
        repeat(length + 2) { if (input.read() < 0) return false }
        true
    }
}.getOrDefault(false)

/** Encode numeric targets directly so the proxy does not resolve IP literals as domain names. */
internal fun socksTargetAddress(host: String): ByteArray {
    if (':' in host) {
        require('%' !in host) { "Scoped IPv6 targets are unsupported" }
        require(host.startsWith('[') == host.endsWith(']')) { "Invalid IPv6 brackets" }
        val literal = host.removePrefix("[").removeSuffix("]")
        val bytes = InetAddress.getByName(literal).address
        require(bytes.size == 16) { "Invalid IPv6 target" }
        return byteArrayOf(0x04) + bytes
    }
    if (host.all { it.isDigit() || it == '.' }) {
        val parts = host.split('.')
        require(parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.toInt() in 0..255 }) {
            "Invalid IPv4 target"
        }
        return byteArrayOf(0x01) + parts.map { it.toInt().toByte() }.toByteArray()
    }
    require(host.isNotEmpty() && host.length <= 255 && host.all { it.code in 1..127 }) {
        "Invalid SOCKS domain target"
    }
    val bytes = host.toByteArray(Charsets.US_ASCII)
    return byteArrayOf(0x03, bytes.size.toByte()) + bytes
}
