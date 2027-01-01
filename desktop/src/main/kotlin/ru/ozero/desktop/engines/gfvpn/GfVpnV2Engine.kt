package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Comparator
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.settings.DesktopPrivateFiles
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.singboxfmt.VLESSBean

/**
 * gfVPN v2: runs the official Xray-core, hysteria2 or sing-box binary as a child process for one node
 * and publishes its authenticated loopback SOCKS5 listener for the policy TUN.
 *
 * Selection is auto, performance, reliability, a country or an exact node key.
 * Cyberportal-only selection is filtered before the runtime receives the configuration.
 * With several candidates the fastest reachable node is started; on failure the next is tried.
 */
class GfVpnV2Engine(
    private val binaries: (GfVpnRuntimeKind) -> Path?,
    private val workingRoot: Path,
    private val latencyProbe: GfVpnLatencyProbe = GfVpnTcpLatencyProbe(),
    private val startupTimeoutMs: Long = DEFAULT_STARTUP_TIMEOUT_MS,
    private val shutdownTimeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    ipv4Hosts: Map<String, List<String>>? = null,
    private val ipv6Enabled: Boolean = ipv4Hosts == null,
    private val processStarter: (ProcessBuilder) -> Process = { it.start() },
    private val trafficProbe: ((Int, SocksCredentials) -> Boolean)? = null,
    private val removeDirectory: (Path) -> Unit = { deleteTree(it) },
    private val overallStartupTimeoutMs: Long = DEFAULT_OVERALL_STARTUP_TIMEOUT_MS,
    private val record: (String) -> Unit = { message ->
        DesktopLogStore().append(DesktopLogStore.Level.INFO, "gfVPN", message)
    },
) : DesktopLoopbackOnlyProxyEngine {
    internal var reserveLoopbackPort: () -> Int = DesktopLoopbackPorts::allocate

    override val id: String = ID
    private val ipv4Hosts = ipv4Hosts?.mapValues { (_, addresses) -> addresses.toList() }
    internal var attemptHistory = GfVpnAttemptHistory()

    @Volatile
    var activeNode: GfVpnNode? = null
        private set

    private var activeUpstreamHost: String? = null

    /** Only the endpoint actually selected and dialed may bypass the policy TUN. */
    @Synchronized
    internal fun policyUpstreamHosts(candidates: List<String>): List<String> {
        val selected = checkNotNull(activeUpstreamHost) { "gfVPN has no active upstream endpoint" }
        require(selected in candidates) { "The active gfVPN endpoint is not among its admitted candidates" }
        return listOf(selected)
    }

    private var ownedProcess: Process? = null
    private var ownedDirectory: Path? = null

    init {
        require(startupTimeoutMs in 1..MAX_TIMEOUT_MS) { "Invalid gfVPN startup timeout" }
        require(shutdownTimeoutMs in 1..MAX_TIMEOUT_MS) { "Invalid gfVPN shutdown timeout" }
        require(maxAttempts >= 1) { "Invalid gfVPN attempt count" }
        require(overallStartupTimeoutMs in 1..MAX_TIMEOUT_MS) { "Invalid gfVPN overall startup timeout" }
        require(ipv4Hosts.orEmpty().values.all { addresses -> addresses.all(::isAllowedEndpoint) }) {
            "Invalid gfVPN endpoint address"
        }
    }

    private fun isAllowedEndpoint(address: String): Boolean =
        runCatching { RouteInputs.ip(address).family.let { it == 4 || (ipv6Enabled && it == 6) } }
            .getOrDefault(false)

    /** Starts exactly the imported profile, without ranking or falling back to another node. */
    @Synchronized
    internal fun startImported(bean: VLESSBean): ProxyEngineSession {
        check(ownedProcess == null && ownedDirectory == null) { "Предыдущий runtime gfVPN ещё не остановлен" }
        checkStartupNotInterrupted()
        val node = ImportedXhttpXrayConfig.node(bean)
        require(node.supportsAddressFamily(ipv6Enabled)) { "Unsupported address family" }
        require(ipv4Hosts == null || !ipv4Hosts[node.host].isNullOrEmpty()) { "No admitted upstream address" }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(overallStartupTimeoutMs)
        val round = attemptHistory.begin(listOf(node), node.key, ipv6Enabled, ipv4Hosts)
        val attempts = candidateAttempts(listOf(node), emptyMap())
        return startCandidates(round.prioritizeAttempts(attempts).take(maxAttempts), round, deadline)
    }

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        check(ownedProcess == null && ownedDirectory == null) { "Предыдущий runtime gfVPN ещё не остановлен" }
        checkStartupNotInterrupted()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(overallStartupTimeoutMs)
        val (nodes, selection) = parseConfig(configJson)
        val selectedKey = GfVpnNodeSelector.canonicalSelection(nodes, selection)
        val eligible = nodes.filter { node ->
            node.supportsAddressFamily(ipv6Enabled) && (ipv4Hosts == null || !ipv4Hosts[node.host].isNullOrEmpty())
        }
        val reachableAddresses = ConcurrentHashMap<String, String>()
        val probe = if (ipv4Hosts == null) {
            latencyProbe
        } else {
            ipv4Probe(ipv4Hosts, latencyProbe) { node, address -> reachableAddresses[node.key] = address }
        }
        val selected = GfVpnNodeSelector.filter(eligible, selectedKey)
        val round = attemptHistory.begin(selected, selectedKey, ipv6Enabled, ipv4Hosts)
        lifecycle("ranking started")
        val rankBudget = minOf(GfVpnNodeSelector.rankingTimeoutMs(selectedKey), remainingMillis(deadline))
        val candidates = round.prioritizeNodes(
            GfVpnNodeSelector.candidatesWithin(round.prioritizeNodes(selected), selectedKey, probe, rankBudget),
        )
        lifecycle("ranking completed")
        remainingMillis(deadline)
        // Ranking retains unmeasured nodes. Only completed negative probes drop out.
        // Even one reachable node must not pin an otherwise dead 128-node window on retry.
        if (candidates.size < selected.size) round.unreachable(selected - candidates.toSet())
        check(candidates.isNotEmpty()) { "Нет доступных серверов gfVPN для выбранного режима" }
        val ranked = if (selectedKey == GfVpnNodeSelector.RELIABILITY) {
            attemptHistory.prioritizeCandidates(candidates)
        } else {
            candidates
        }
        val endpoints = candidateAttempts(ranked, reachableAddresses)
        val ordered = if (selectedKey == GfVpnNodeSelector.RELIABILITY) {
            distinctUpstreamsFirst(endpoints)
        } else {
            endpoints
        }
        return startCandidates(round.prioritizeAttempts(ordered).take(maxAttempts), round, deadline)
    }

    private fun startCandidates(
        candidates: List<Pair<GfVpnNode, GfVpnNode>>,
        round: GfVpnAttemptHistory.Round,
        deadline: Long,
    ): ProxyEngineSession {
        val attempts = ArrayDeque(candidates)
        var lastFailure: Exception? = null
        var attempt = 0
        while (attempts.isNotEmpty()) {
            val (node, runtimeNode) = attempts.removeFirst()
            checkStartupNotInterrupted()
            remainingMillis(deadline)
            attempt++
            lifecycle("attempt=$attempt runtime=${node.protocol.runtime.name.lowercase(Locale.ROOT)}")
            try {
                return startCandidate(node, runtimeNode, round, deadline)
            } catch (exit: GfVpnRuntimeExit) {
                lifecycle("runtime exited during startup")
                remainingMillis(deadline)
                if (exit.kind != GfVpnExitCause.LOCAL_BIND && exit.kind != GfVpnExitCause.PERMISSION) {
                    round.failed(node, runtimeNode)
                }
                lastFailure = exit
            } catch (_: InterruptedException) {
                lifecycle("startup cancelled")
                Thread.currentThread().interrupt()
                throw IllegalStateException("Запуск gfVPN прерван")
            } catch (failure: GfVpnStopFailure) {
                throw failure
            } catch (failure: Exception) {
                checkStartupNotInterrupted()
                lifecycle("attempt failed")
                remainingMillis(deadline)
                round.failed(node, runtimeNode)
                lastFailure = failure
            }
        }
        throw IllegalStateException(
            "Не удалось подключиться к серверу gfVPN: " + safeStartReason(lastFailure),
        )
    }

    private fun startCandidate(
        node: GfVpnNode,
        runtimeNode: GfVpnNode,
        round: GfVpnAttemptHistory.Round,
        deadline: Long,
    ): ProxyEngineSession {
        val session = startNode(node, runtimeNode, deadline)
        try {
            remainingMillis(deadline)
            round.succeeded(node, runtimeNode)
            return session
        } catch (failure: Throwable) {
            cleanupFailedStart()
            throw failure
        }
    }

    private fun safeStartReason(failure: Exception?): String {
        val message = failure?.message.orEmpty()
        return when {
            failure is GfVpnRuntimeExit -> failure.safeDescription
            failure != null && failure.message == null -> "неизвестная ошибка"
            message.matches(Regex("Runtime завершился при запуске: код -?[0-9]+")) -> message
            message.matches(Regex("Runtime (xray|hysteria|singbox) отсутствует в пакете")) -> message
            message == "Истекло время ожидания SOCKS5 gfVPN" -> message
            message == "Истекло общее время запуска gfVPN" -> message
            message == "Не удалось подтвердить HTTPS через runtime gfVPN" -> message
            else -> "ошибка запуска runtime"
        }
    }

    private fun candidateAttempts(
        nodes: List<GfVpnNode>,
        reachableAddresses: Map<String, String>,
    ): List<Pair<GfVpnNode, GfVpnNode>> {
        val addresses = nodes.map { node ->
            ipv4Hosts?.get(node.host)?.let { resolved ->
                // Prefer the actual IP whose probe ranked this node, not its first DNS answer.
                resolved.distinct().sortedBy { if (it == reachableAddresses[node.key]) 0 else 1 }
                    .map { node to node.withIpv4Address(it) }
            } ?: listOf(node to node)
        }
        val count = addresses.maxOfOrNull { it.size } ?: 0
        return (0 until count).flatMap { index -> addresses.mapNotNull { it.getOrNull(index) } }
    }

    private fun startNode(node: GfVpnNode, runtimeNode: GfVpnNode, deadline: Long): ProxyEngineSession {
        val binary = binaries(node.protocol.runtime)?.toAbsolutePath()?.normalize()
        check(binary != null && Files.isRegularFile(binary) && Files.isExecutable(binary)) {
            "Runtime " + node.protocol.runtime.name.lowercase() + " отсутствует в пакете"
        }
        remainingMillis(deadline)
        var retryablePort: Int? = null
        return DesktopLoopbackPorts.withFreshPort(
            attempts = 2,
            allocate = reserveLoopbackPort,
            isTaken = { port ->
                !Thread.currentThread().isInterrupted &&
                    ownedProcess == null &&
                    ownedDirectory == null &&
                    retryablePort == port
            },
        ) { port ->
            retryablePort = null
            try {
                startNodeOnPort(node, runtimeNode, binary, port, deadline)
            } catch (failure: GfVpnRuntimeExit) {
                if (failure.kind == GfVpnExitCause.LOCAL_BIND) retryablePort = port
                throw failure
            }
        }
    }

    private fun startNodeOnPort(
        node: GfVpnNode, runtimeNode: GfVpnNode, binary: Path, port: Int, deadline: Long,
    ): ProxyEngineSession {
        Files.createDirectories(workingRoot)
        secureGfVpnDirectory(workingRoot)
        val workDir = createPrivateDirectory(workingRoot)
        ownedDirectory = workDir
        try {
            val credentials = SocksCredentials("ozero", randomSecret())
            val configFile = writePrivateConfig(workDir, runtimeNode, port, credentials)
            val builder = ProcessBuilder(
                GfVpnRuntimeConfigs.command(node.protocol.runtime, binary.toString(), configFile.toString()),
            ).directory(workDir.toFile()).redirectErrorStream(true)
            builder.environment()["XRAY_LOCATION_ASSET"] = workDir.toString()
            builder.environment()["HYSTERIA_DISABLE_UPDATE_CHECK"] = "1"
            if (node.protocol.runtime == GfVpnRuntimeKind.SINGBOX) {
                val libraryPath = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                    "PATH"
                } else {
                    "LD_LIBRARY_PATH"
                }
                val existing = builder.environment()[libraryPath].orEmpty().trim()
                builder.environment()[libraryPath] = listOfNotNull(
                    binary.parent.toString(),
                    existing.takeIf(String::isNotEmpty),
                ).joinToString(System.getProperty("path.separator"))
            }
            remainingMillis(deadline)
            val launched = processStarter(builder)
            ownedProcess = launched
            val output = GfVpnStartupOutput(port) { launched.inputStream }
            awaitSocks(launched, port, credentials, output, deadline)
            lifecycle("SOCKS ready")
            checkStartupNotInterrupted()
            remainingMillis(deadline)
            val verified = trafficProbe?.invoke(port, credentials)
                ?: GfVpnTrafficProbe.verifyWithin(port, credentials, deadline) { launched.isAlive }
            checkStartupNotInterrupted()
            remainingMillis(deadline)
            if (!verified || !launched.isAlive) {
                lifecycle("HTTPS verification failed")
                error("Не удалось подтвердить HTTPS через runtime gfVPN")
            }
            lifecycle("HTTPS verified")
            activeNode = node
            activeUpstreamHost = runtimeNode.host
            return ProxyEngineSession(
                GfVpnRuntimeConfigs.LOOPBACK,
                port,
                onExit = launched.onExit().thenApply { it.exitValue() },
                socksCredentials = credentials,
            ) {
                closeOwnedProcess(launched)
            }
        } catch (_: InterruptedException) {
            try {
                cleanupFailedStart()
            } finally {
                Thread.currentThread().interrupt()
            }
            throw IllegalStateException("Запуск gfVPN прерван")
        } catch (failure: Throwable) {
            cleanupFailedStart()
            throw failure
        }
    }

    private fun cleanupFailedStart() {
        lifecycle("cleanup started")
        try {
            closeOwnedProcess()
            lifecycle("cleanup completed")
        } catch (_: Exception) {
            lifecycle("cleanup failed")
            throw GfVpnStopFailure()
        }
    }

    private fun lifecycle(message: String) {
        runCatching { record(message) }
    }

    private fun remainingMillis(deadline: Long): Long {
        checkStartupNotInterrupted()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) {
            lifecycle("startup deadline reached")
            error("Истекло общее время запуска gfVPN")
        }
        return ((remaining - 1) / 1_000_000 + 1).coerceAtLeast(1)
    }

    private fun checkStartupNotInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            lifecycle("startup cancelled")
            throw IllegalStateException("Запуск gfVPN прерван")
        }
    }

    /** Retains ownership on failure so stopping can be retried before staged files are removed. */
    @Synchronized
    internal fun closeOwnedProcess(expected: Process? = null) {
        val process = ownedProcess
        if (expected != null && process !== expected) return
        try {
            process?.let(::stopProcess)
            ownedDirectory?.let(removeDirectory)
        } catch (_: Exception) {
            throw GfVpnStopFailure()
        }
        activeNode = null
        activeUpstreamHost = null
        ownedProcess = null
        ownedDirectory = null
    }

    private fun writePrivateConfig(workDir: Path, node: GfVpnNode, port: Int, credentials: SocksCredentials): Path {
        val file = workDir.resolve("config.json")
        DesktopPrivateFiles.create(file)
        DesktopPrivateFiles.secureOwnedFile(file)
        val config = GfVpnRuntimeConfigs.build(node, port, credentials, ipv6Enabled = ipv6Enabled)
        Files.writeString(file, config, StandardCharsets.UTF_8)
        return file
    }

    private fun awaitSocks(
        process: Process,
        port: Int,
        credentials: SocksCredentials,
        output: GfVpnStartupOutput,
        overallDeadline: Long,
    ) {
        val deadline = minOf(overallDeadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs))
        while (System.nanoTime() < deadline) {
            checkStartupNotInterrupted()
            if (!process.isAlive) {
                throw output.failure(process.exitValue())
            }
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) break
            val remaining = ((remainingNanos - 1) / 1_000_000 + 1).coerceAtLeast(1)
            if (probeAuthenticatedSocks(port, credentials, minOf(PROBE_TIMEOUT_MS.toLong(), remaining).toInt()) &&
                process.isAlive
            ) {
                return
            }
            checkStartupNotInterrupted()
            val sleepMs = minOf(POLL_INTERVAL_MS, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))
            if (sleepMs > 0) Thread.sleep(sleepMs)
        }
        if (System.nanoTime() >= overallDeadline) remainingMillis(overallDeadline)
        lifecycle("SOCKS readiness timed out")
        throw IllegalStateException("Истекло время ожидания SOCKS5 gfVPN")
    }

    private fun stopProcess(process: Process) {
        if (!process.isAlive) return
        var interrupted = Thread.interrupted()
        fun waitForExit(timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (process.isAlive) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                try {
                    return process.waitFor(remaining, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            return true
        }
        try {
            process.destroy()
            if (waitForExit(shutdownTimeoutMs)) return
            process.destroyForcibly()
            check(waitForExit(FORCE_STOP_TIMEOUT_MS) || !process.isAlive) { "Runtime gfVPN не остановлен" }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private class GfVpnStopFailure : IllegalStateException("Не удалось остановить runtime gfVPN")

    internal fun parseConfig(source: String): Pair<List<GfVpnNode>, String> {
        require(source.length <= MAX_CONFIG_LENGTH) { "Конфигурация gfVPN слишком большая" }
        val json = try {
            JSONObject(source)
        } catch (_: JSONException) {
            throw IllegalArgumentException("Некорректная конфигурация gfVPN")
        }
        val links =
            json.opt("links") as? JSONArray ?: throw IllegalArgumentException("В конфигурации gfVPN нет серверов")
        val countries = json.optJSONObject("countries")
        val nodes = (0 until links.length()).mapNotNull { index ->
            (links.opt(index) as? String)?.let { runCatching { GfVpnShareLinks.parse(it) }.getOrNull() }?.let { node ->
                val country = countries?.optString(node.key)?.let(GfVpnCountries::normalize)
                    ?: countries?.optString(node.legacyKey)?.let(GfVpnCountries::normalize)
                if (country == null) node else node.copy(countryCode = country)
            }
        }.distinctBy(GfVpnNode::key)
        require(nodes.isNotEmpty()) { "В конфигурации gfVPN нет поддерживаемых серверов" }
        return nodes to json.optString("selection", GfVpnNodeSelector.AUTO)
    }

    companion object {
        const val ID: String = "GFVPN"
        const val DEFAULT_STARTUP_TIMEOUT_MS: Long = 20_000
        const val DEFAULT_OVERALL_STARTUP_TIMEOUT_MS: Long = 60_000
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS: Long = 3_000
        const val DEFAULT_MAX_ATTEMPTS: Int = 5
        private const val MAX_TIMEOUT_MS: Long = 600_000
        private const val FORCE_STOP_TIMEOUT_MS: Long = 2_000
        private const val MAX_CONFIG_LENGTH = 4 * 1024 * 1024
        private const val POLL_INTERVAL_MS = 100L
        private const val SECRET_BYTES = 24
        private const val PROBE_TIMEOUT_MS = 1_000
        private const val SOCKS_VERSION: Byte = 0x05
        private const val USERNAME_PASSWORD_METHOD: Byte = 0x02
        private val random = SecureRandom()

        /** Builds the engine config JSON from share links and a selection. */
        fun configJson(
            links: List<String>,
            selection: String = GfVpnNodeSelector.AUTO,
            countries: Map<String, String> = emptyMap(),
        ): String = JSONObject().put("links", JSONArray(links)).put("selection", selection)
            .put("countries", JSONObject(countries)).toString()

        private fun randomSecret(): String = HexFormat.of().formatHex(ByteArray(SECRET_BYTES).also(random::nextBytes))

        private fun createPrivateDirectory(parent: Path): Path =
            Files.createTempDirectory(parent, "gfvpn2-").let(::secureNewGfVpnDirectory)

        internal fun deleteTree(root: Path) {
            if (!Files.exists(root)) return
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }

        /** RFC 1928/1929 username-password negotiation against the runtime's listener. */
        internal fun probeAuthenticatedSocks(
            port: Int, credentials: SocksCredentials, timeoutMs: Int = PROBE_TIMEOUT_MS,
        ): Boolean = try {
            // Direct loopback only, as in Android GfVpnSocksProbe. A channel also lets
            // cancellation close a pending SOCKS handshake on a platform thread.
            SocketChannel.open().use { channel ->
                val socket = channel.socket()
                socket.soTimeout = timeoutMs
                socket.connect(InetSocketAddress(GfVpnRuntimeConfigs.LOOPBACK, port), timeoutMs)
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
