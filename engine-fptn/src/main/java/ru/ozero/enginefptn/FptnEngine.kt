package ru.ozero.enginefptn

import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.SettingsModel
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "FptnEngine"

class FptnEngine(
    private val configStore: FptnConfigStore,
    private val onEngineFailed: (String) -> Unit = {},
    private val wsClient: FptnWebSocketClient = FptnNativeWebSocket(),
    private val httpsClient: FptnHttpsClient = FptnNativeHttpsClient(),
    private val tunIo: FptnTunIo = AndroidFptnTunIo,
) : EnginePlugin, TunFdAcceptor {

    private val authenticator = FptnAuthenticator(httpsClient)
    private val _stats = MutableStateFlow(EngineStats())
    private val transportMutex = Mutex()
    private val transport = FptnTunTransport(wsClient, tunIo, _stats, onEngineFailed)

    private var _currentServer: FptnServer? = null
    private var _currentServerIp: String? = null
    private var _accessToken: String? = null
    private var _bypassMethod: String = FptnBypassMethod.DEFAULT.strategyName
    private var _sniDomain: String = FptnConfig.DEFAULT_SNI_DOMAIN

    override val id = EngineId.FPTN

    override val capabilities = EngineCapabilities(
        supportsTcp = true,
        supportsUdp = true,
        supportsDoH = false,
        localOnly = false,
        requiresServer = true,
        supportsUpstreamSocks = false,
        providesLocalSocks = false,
    )

    override fun stats(): Flow<EngineStats> = _stats.asStateFlow()

    override suspend fun exitNodeStrategy(socksPort: Int): ExitNodeStrategy {
        val server = _currentServer ?: return ExitNodeStrategy.Unavailable("FPTN not connected")
        val serverIp = _currentServerIp?.takeIf { it.isNotBlank() }
        return fptnExitNodeStrategy(server, serverIp)
    }

    override fun buildManualConfig(settings: SettingsModel?): EngineConfig? {
        val cfg = configStore.currentConfig()
        if (cfg.token.isBlank()) return null
        return EngineConfig.Fptn(
            token = cfg.token,
            selectedServerName = cfg.selectedServerName,
            bypassMethod = cfg.bypassMethod,
            sniDomain = cfg.sniDomain,
            autoSelect = cfg.autoSelect,
            reconnectOnNetworkChange = cfg.reconnectOnNetworkChange,
            reconnectOnIpChange = cfg.reconnectOnIpChange,
            maxReconnectAttempts = cfg.maxReconnectAttempts,
            reconnectPauseSeconds = cfg.reconnectPauseSeconds,
            resetServerOnDisconnect = cfg.resetServerOnDisconnect,
        )
    }

    override suspend fun tunSpec(): TunSpec = TunSpec(
        sessionName = "FPTN",
        mtu = 1500,
        blocking = true,
        ipv4Address = "10.10.0.1",
        ipv4PrefixLength = 32,
        dnsServers = listOf("1.1.1.1", "8.8.8.8"),
        allowFamilyV4 = true,
        allowFamilyV6 = true,
        ipv6Address = "fd00::1",
        ipv6PrefixLength = 128,
        routeAllV4 = true,
        routeAllV6 = true,
    )

    override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
        val previousTransportFailure = cleanupPreviousTransport()
        if (previousTransportFailure != null) return StartResult.Failure(previousTransportFailure)
        val fptn = config as? EngineConfig.Fptn
            ?: return StartResult.Failure("Expected EngineConfig.Fptn")

        if (fptn.token.isBlank()) {
            return StartResult.Failure("FPTN token not configured")
        }

        val tokenData = FptnToken.parse(fptn.token)
            ?: run {
                PersistentLoggers.error(TAG, "start: token parse failed (invalid/expired token format)")
                return StartResult.Failure(FPTN_INVALID_TOKEN)
            }

        val candidates = selectServerCandidates(fptn, tokenData)
        if (candidates.isEmpty()) {
            PersistentLoggers.error(
                TAG,
                "start: no server available - token contained ${tokenData.servers.size} server(s), " +
                    "autoSelect=${fptn.autoSelect}",
            )
            return StartResult.Failure(FPTN_NO_SERVER_AVAILABLE)
        }

        val firstServer = candidates.first()
        PersistentLoggers.debug(
            TAG,
            "start: candidate selected tokenServers=${tokenData.servers.size} " +
                "candidates=${candidates.size} autoSelect=${fptn.autoSelect}",
        )

        wsClient.loadOnce()
        if (!wsClient.libraryLoaded) {
            PersistentLoggers.error(TAG, "native lib load failed: ${wsClient.loadError}")
            return StartResult.Failure(
                "fptn_native_lib not loaded: ${wsClient.loadError}"
            )
        }

        return authenticateStartup(fptn, tokenData, candidates, firstServer)
    }

    private suspend fun cleanupPreviousTransport(): String? = transportMutex.withLock {
        if (!transport.hasOwnedTransport) return@withLock null
        if (!transport.cleanupPending) return@withLock "Previous FPTN session must be stopped"
        try {
            transport.stop()
            null
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            PersistentLoggers.error(TAG, "Previous FPTN cleanup failed: ${failure.javaClass.simpleName}")
            "Previous FPTN transport cleanup failed"
        }
    }

    private suspend fun authenticateStartup(
        fptn: EngineConfig.Fptn,
        tokenData: FptnTokenData,
        candidates: List<FptnServer>,
        firstServer: FptnServer,
    ): StartResult {
        val authStartedNs = System.nanoTime()
        PersistentLoggers.debug(
            TAG,
            "phase=auth_startup result=started candidates=${candidates.size} " +
                "budgetMs=${startupAuthBudgetMs(fptn.autoSelect)} autoSelect=${fptn.autoSelect}",
        )
        val authResult = withContext(Dispatchers.IO) {
            val deadlineMs = System.currentTimeMillis() + startupAuthBudgetMs(fptn.autoSelect)
            withTimeoutOrNull(startupAuthBudgetMs(fptn.autoSelect)) {
                if (fptn.autoSelect) {
                    authenticateAutoSelection(
                        candidates = candidates,
                        data = tokenData,
                        bypassMethod = fptn.bypassMethod,
                        sniDomain = fptn.sniDomain,
                        deadlineMs = deadlineMs,
                    )
                } else {
                    authenticateManualSelection(
                        server = firstServer,
                        data = tokenData,
                        bypassMethod = fptn.bypassMethod,
                        sniDomain = fptn.sniDomain,
                        deadlineMs = deadlineMs,
                    )
                }
            }
        } ?: FptnAuthResult.Failure(FPTN_AUTH_TIMEOUT)

        val authenticated = when (authResult) {
            is FptnAuthResult.Success -> authResult.server
            is FptnAuthResult.Failure -> {
                PersistentLoggers.error(
                    TAG,
                    "phase=auth_startup result=failed reason=${authResult.reason} " +
                        "elapsedMs=${(System.nanoTime() - authStartedNs) / 1_000_000L} " +
                        "budgetMs=${startupAuthBudgetMs(fptn.autoSelect)}",
                )
                return StartResult.Failure(authResult.reason)
            }
        }

        _currentServer = authenticated.server
        _currentServerIp = authenticated.serverIp
        _accessToken = authenticated.accessToken
        _bypassMethod = fptn.bypassMethod
        _sniDomain = fptn.sniDomain

        PersistentLoggers.debug(
            TAG,
            "phase=auth_startup result=success elapsedMs=${(System.nanoTime() - authStartedNs) / 1_000_000L}",
        )
        return StartResult.Success(socksPort = 0)
    }

    override suspend fun attachTun(tunFd: Int): TunAttachResult = transportMutex.withLock {
        val server = _currentServer ?: return@withLock TunAttachResult.Failure("Engine not started")
        val serverIp = _currentServerIp ?: return@withLock TunAttachResult.Failure("No resolved server IP")
        val token = _accessToken ?: return@withLock TunAttachResult.Failure("No access token")
        transport.attach(
            tunFd = tunFd,
            server = server,
            serverIp = serverIp,
            token = token,
            bypassMethod = _bypassMethod,
            sniDomain = _sniDomain,
        )
    }

    override suspend fun awaitReady(): EnginePlugin.ReadyResult = transport.awaitReady()

    override suspend fun stop() {
        transportMutex.withLock {
            try {
                Log.d(TAG, "stop: begin")
                transport.stop()
            } finally {
                _currentServer = null
                _currentServerIp = null
                _accessToken = null
                Log.d(TAG, "stop: done")
            }
        }
    }

    override suspend fun probe(): ProbeResult {
        val token = configStore.config().first().token
        if (token.isBlank()) return ProbeResult.Failure("No token configured")
        val parsed = FptnToken.parse(token) ?: return ProbeResult.Failure("Invalid token")
        val server = parsed.servers.firstOrNull() ?: return ProbeResult.Failure("No servers in token")
        if (server.host.isBlank() || server.port !in 1..65535) {
            return ProbeResult.Failure("FPTN server endpoint is invalid")
        }
        return withContext(Dispatchers.IO) {
            val startedNs = System.nanoTime()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(server.host, server.port), PROBE_CONNECT_TIMEOUT_MS)
                }
                ProbeResult.Success(latencyMs = (System.nanoTime() - startedNs) / 1_000_000L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ProbeResult.Failure("FPTN server unreachable", cause = e)
            }
        }
    }

    internal fun selectServer(
        config: EngineConfig.Fptn,
        data: FptnTokenData,
    ): FptnServer? {
        if (config.autoSelect) return data.servers.firstOrNull()
        val selectedName = config.selectedServerName ?: return null
        return data.servers.firstOrNull { it.name == selectedName }
    }

    internal fun selectServerCandidates(config: EngineConfig.Fptn, data: FptnTokenData): List<FptnServer> {
        if (config.autoSelect) return data.servers
        val selectedName = config.selectedServerName ?: return emptyList()
        val selected = data.servers.firstOrNull { it.name == selectedName } ?: return emptyList()
        return listOf(selected)
    }

    private suspend fun authenticateAutoSelection(
        candidates: List<FptnServer>,
        data: FptnTokenData,
        bypassMethod: String,
        sniDomain: String,
        deadlineMs: Long,
    ): FptnAuthResult {
        val startupCandidates = fptnAutoAuthCandidates(candidates)
        val failures = mutableListOf<String>()
        repeat(AUTO_AUTH_MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            if (System.currentTimeMillis() >= deadlineMs) {
                return FptnAuthResult.Failure(startupFptnFailureReason(failures, startupCandidates.size))
            }
            when (
                val result = authenticateCandidates(
                    candidates = startupCandidates,
                    data = data,
                    bypassMethod = bypassMethod,
                    sniDomain = sniDomain,
                    deadlineMs = deadlineMs,
                    perCandidateMaxTimeoutS = AUTO_AUTH_CANDIDATE_TIMEOUT_S,
                )
            ) {
                is FptnAuthResult.Success -> return result
                is FptnAuthResult.Failure -> {
                    if (result.reason == FPTN_TOKEN_REJECTED) return result
                    failures += result.reason.removePrefix("$FPTN_ALL_CANDIDATES_FAILED: ")
                }
            }
        }
        return FptnAuthResult.Failure(startupFptnFailureReason(failures, startupCandidates.size))
    }

    private suspend fun authenticateManualSelection(
        server: FptnServer,
        data: FptnTokenData,
        bypassMethod: String,
        sniDomain: String,
        deadlineMs: Long,
    ): FptnAuthResult {
        val failures = mutableListOf<String>()
        repeat(MANUAL_AUTH_MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0L) return FptnAuthResult.Failure(FPTN_AUTH_TIMEOUT)
            val result = authenticator.authenticateCandidate(
                server = server,
                data = data,
                bypassMethod = bypassMethod,
                sniDomain = sniDomain,
                timeoutS = authTimeoutSeconds(remainingMs, AUTH_TIMEOUT_S),
                deadlineMs = deadlineMs,
            )
            when (result) {
                is FptnAuthResult.Success -> return result
                is FptnAuthResult.Failure -> {
                    if (result.reason == FPTN_TOKEN_REJECTED) return result
                    failures += result.reason
                }
            }
        }
        return FptnAuthResult.Failure(startupFptnFailureReason(failures, candidateCount = 1))
    }

    private suspend fun authenticateCandidates(
        candidates: List<FptnServer>,
        data: FptnTokenData,
        bypassMethod: String,
        sniDomain: String,
        deadlineMs: Long,
        perCandidateMaxTimeoutS: Int,
    ): FptnAuthResult {
        val failures = mutableListOf<String>()
        val parallelism = fptnStartupAuthParallelism(candidates.size)
        for (batch in candidates.chunked(parallelism)) {
            currentCoroutineContext().ensureActive()
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0L) break
            val timeoutS = authTimeoutSeconds(remainingMs, perCandidateMaxTimeoutS)
            val winner = raceFirstSuccessfulAuth(
                batch = batch,
                data = data,
                bypassMethod = bypassMethod,
                sniDomain = sniDomain,
                timeoutS = timeoutS,
                deadlineMs = deadlineMs,
                failures = failures,
            )
            if (winner != null) return winner
        }
        return FptnAuthResult.Failure(startupFptnFailureReason(failures, candidates.size))
    }

    // Detached SupervisorJob: nativePost/Thread.sleep ignore cancel, so parent must not
    // join peer auth jobs. First success returns immediately; parent cancel still tears down
    // the batch via invokeOnCompletion.
    @Suppress("NestedBlockDepth")
    private suspend fun raceFirstSuccessfulAuth(
        batch: List<FptnServer>,
        data: FptnTokenData,
        bypassMethod: String,
        sniDomain: String,
        timeoutS: Int,
        deadlineMs: Long,
        failures: MutableList<String>,
    ): FptnAuthResult.Success? {
        val dispatcher = currentCoroutineContext()[CoroutineDispatcher] ?: Dispatchers.IO
        val batchJob = SupervisorJob() // detached on purpose
        val cancelOnParentCompletion = currentCoroutineContext()[Job]?.invokeOnCompletion {
            batchJob.cancel()
        }
        try {
            val batchScope = CoroutineScope(dispatcher + batchJob)
            val pending = batch.map { server ->
                batchScope.async {
                    authenticator.authenticateCandidate(
                        server = server,
                        data = data,
                        bypassMethod = bypassMethod,
                        sniDomain = sniDomain,
                        timeoutS = timeoutS,
                        deadlineMs = deadlineMs,
                    )
                }
            }.toMutableList()
            while (pending.isNotEmpty()) {
                val (completed, result) = select<Pair<Deferred<FptnAuthResult>, FptnAuthResult>> {
                    pending.forEach { deferred ->
                        deferred.onAwait { deferred to it }
                    }
                }
                pending.remove(completed)
                when (result) {
                    is FptnAuthResult.Success -> return result
                    is FptnAuthResult.Failure -> failures += result.reason
                }
            }
        } finally {
            cancelOnParentCompletion?.dispose()
            batchJob.cancel()
        }
        return null
    }

    private fun authTimeoutSeconds(remainingMs: Long, perCandidateMaxTimeoutS: Int): Int =
        ((remainingMs + 999L) / 1_000L)
            .coerceAtLeast(1L)
            .coerceAtMost(perCandidateMaxTimeoutS.toLong())
            .toInt()

    companion object {
        internal const val AUTH_TIMEOUT_S = 15
        internal const val AUTO_AUTH_CANDIDATE_TIMEOUT_S = 10
        internal const val AUTO_AUTH_PARALLELISM = 16
        internal const val AUTO_AUTH_MAX_ATTEMPTS = 2
        internal const val MANUAL_AUTH_MAX_ATTEMPTS = 2
        internal const val MANUAL_STARTUP_AUTH_BUDGET_MS = 20_000L
        internal const val AUTO_STARTUP_AUTH_BUDGET_MS = 25_000L
        private const val PROBE_CONNECT_TIMEOUT_MS = 3_000
        internal const val FPTN_INVALID_TOKEN = "Invalid FPTN token"
        internal const val FPTN_NO_SERVER_AVAILABLE = "No FPTN server available"
        internal const val FPTN_DNS_FAILED = "FPTN DNS resolve failed"
        internal const val FPTN_AUTH_TIMEOUT = "FPTN auth timeout"
        internal const val FPTN_API_ERROR = "FPTN API error"
        internal const val FPTN_ALL_CANDIDATES_FAILED = "FPTN all server candidates failed"
        internal const val FPTN_TOKEN_REJECTED = "FPTN token rejected"
    }
}

private class FptnAuthenticator(private val httpsClient: FptnHttpsClient) {
    private val authRequestSequence = AtomicLong()

    suspend fun authenticateCandidate(
        server: FptnServer,
        data: FptnTokenData,
        bypassMethod: String,
        sniDomain: String,
        timeoutS: Int,
        deadlineMs: Long,
    ): FptnAuthResult = when (
        val auth = authenticate(server, data, bypassMethod, sniDomain, timeoutS)
    ) {
        is ServerAuthResult.Failure -> FptnAuthResult.Failure(auth.reason)
        is ServerAuthResult.Success -> {
            val resolveRemainingMs = deadlineMs - System.currentTimeMillis()
            if (resolveRemainingMs <= 0L) {
                FptnAuthResult.Failure(FptnEngine.FPTN_AUTH_TIMEOUT)
            } else {
                val serverIp = withTimeoutOrNull(resolveRemainingMs) { resolveServerIp(server) }
                if (serverIp != null) {
                    FptnAuthResult.Success(AuthenticatedServer(server, serverIp, auth.accessToken))
                } else {
                    PersistentLoggers.warn(TAG, "authenticate: resolved IP missing")
                    FptnAuthResult.Failure(FptnEngine.FPTN_DNS_FAILED)
                }
            }
        }
    }

    private suspend fun authenticate(
        server: FptnServer,
        data: FptnTokenData,
        bypassMethod: String,
        sniDomain: String,
        timeoutS: Int,
    ): ServerAuthResult {
        currentCoroutineContext().ensureActive()
        val request = authRequestSequence.incrementAndGet()
        val candidate = data.servers.indexOf(server) + 1
        val startedNs = System.nanoTime()
        fun diagnose(phase: String, response: FptnNativeResponse? = null, error: String? = null) {
            val status = fptnAuthDiagnosticStatus(response)
            PersistentLoggers.debug(
                TAG,
                "authenticate: request=$request candidate=$candidate phase=$phase $status " +
                    "category=${fptnAuthDiagnosticCategory(response, error ?: response?.error)} " +
                    "elapsedMs=${(System.nanoTime() - startedNs) / 1_000_000L} timeoutS=$timeoutS",
            )
        }
        PersistentLoggers.debug(
            TAG,
            "authenticate: request=$request candidate=$candidate phase=native_create result=started",
        )
        val handle = try {
            httpsClient.nativeCreate(
                host = server.host,
                port = server.port,
                sni = sniDomain,
                md5Fingerprint = server.md5Fingerprint,
                censorshipStrategy = bypassMethod,
            ).also { check(it != 0L) { "Native FPTN HTTP handle is empty" } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnose("native_create", error = e.message)
            return ServerAuthResult.Failure(
                classifyFptnAuthFailure(error = e.message, exceptionName = e.javaClass.simpleName),
            )
        }
        return try {
            currentCoroutineContext().ensureActive()
            PersistentLoggers.debug(
                TAG,
                "authenticate: POST $API_LOGIN_PATH timeout=${timeoutS}s " +
                    "request=$request candidate=$candidate phase=login result=started",
            )
            val body = JSONObject().apply {
                put("username", data.username)
                put("password", data.password)
            }.toString()
            val resp = httpsClient.nativePost(handle, API_LOGIN_PATH, body, timeoutS)
            currentCoroutineContext().ensureActive()
            if (resp.code == 200) {
                val token = JSONObject(resp.body).optString("access_token").takeIf { it.isNotBlank() }
                PersistentLoggers.debug(
                    TAG,
                    "authenticate: request=$request candidate=$candidate phase=login " +
                        "result=${if (token != null) "success" else "missing_access_token"} " +
                        "httpStatus=200 elapsedMs=${(System.nanoTime() - startedNs) / 1_000_000L}",
                )
                token?.let { ServerAuthResult.Success(it) } ?: ServerAuthResult.Failure(FptnEngine.FPTN_API_ERROR)
            } else {
                diagnose("login", resp)
                val reason = classifyFptnAuthFailure(resp)
                ServerAuthResult.Failure(reason, terminal = reason == FptnEngine.FPTN_TOKEN_REJECTED)
            }
        } catch (e: CancellationException) {
            PersistentLoggers.debug(TAG, "authenticate: request=$request phase=login result=cancelled")
            throw e
        } catch (e: Exception) {
            diagnose("login", error = e.message)
            ServerAuthResult.Failure(
                classifyFptnAuthFailure(error = e.message, exceptionName = e.javaClass.simpleName),
            )
        } finally {
            httpsClient.nativeDestroy(handle)
        }
    }

    private suspend fun resolveServerIp(server: FptnServer): String? {
        currentCoroutineContext().ensureActive()
        return try {
            InetAddress.getAllByName(server.host)
                .firstOrNull { it is Inet4Address }
                ?.hostAddress
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PersistentLoggers.warn(TAG, "resolve: failed ${e.javaClass.simpleName}")
            null
        }
    }

    private companion object {
        const val API_LOGIN_PATH = "/api/v1/login"
    }
}

private data class AuthenticatedServer(
    val server: FptnServer,
    val serverIp: String,
    val accessToken: String,
)

private sealed class FptnAuthResult {
    data class Success(val server: AuthenticatedServer) : FptnAuthResult()
    data class Failure(val reason: String) : FptnAuthResult()
}

private sealed class ServerAuthResult {
    data class Success(val accessToken: String) : ServerAuthResult()
    data class Failure(val reason: String, val terminal: Boolean = false) : ServerAuthResult()
}

interface FptnTunIo {
    fun open(tunFd: Int): FptnTunStreams
}

data class FptnTunStreams(
    val pfd: ParcelFileDescriptor?,
    val input: InputStream,
    val output: OutputStream,
    private val onAttachComplete: () -> Unit = {},
    private val onAttachAbort: () -> Unit = {},
) {
    fun completeAttach() = onAttachComplete()

    fun abortAttach() = onAttachAbort()

    fun close() {
        output.runCatching { close() }
        input.runCatching { close() }
        pfd?.runCatching { close() }
    }
}

private object AndroidFptnTunIo : FptnTunIo {
    override fun open(tunFd: Int): FptnTunStreams {
        val callerPfd = ParcelFileDescriptor.adoptFd(tunFd)
        val enginePfd = try {
            ParcelFileDescriptor.dup(callerPfd.fileDescriptor)
        } catch (t: Throwable) {
            callerPfd.detachFd()
            throw t
        }
        return try {
            FptnTunStreams(
                pfd = enginePfd,
                input = FileInputStream(enginePfd.fileDescriptor),
                output = FileOutputStream(enginePfd.fileDescriptor),
                onAttachComplete = { callerPfd.close() },
                onAttachAbort = { callerPfd.detachFd() },
            )
        } catch (t: Throwable) {
            enginePfd.close()
            callerPfd.detachFd()
            throw t
        }
    }
}

internal fun classifyFptnAuthFailure(
    response: FptnNativeResponse? = null,
    error: String? = response?.error,
    body: String? = response?.body,
    exceptionName: String? = null,
): String {
    val code = response?.code
    val signal = listOfNotNull(error, body, exceptionName).joinToString(" ").lowercase(Locale.ROOT)
    return when {
        code == 401 || code == 403 -> FptnEngine.FPTN_TOKEN_REJECTED
        signal.hasAny("unauthorized", "forbidden", "invalid token", "auth failed", "authentication failed") ->
            FptnEngine.FPTN_TOKEN_REJECTED
        code == 608 || signal.hasAny("operation timeout", "timed out", "timeout") ->
            FptnEngine.FPTN_AUTH_TIMEOUT
        signal.hasAny("unknownhost", "unresolved", "resolve", "dns", "nodename nor servname") ->
            FptnEngine.FPTN_DNS_FAILED
        code != null && code != 200 -> FptnEngine.FPTN_API_ERROR
        else -> FptnEngine.FPTN_API_ERROR
    }
}

internal fun fptnAutoAuthCandidates(candidates: List<FptnServer>): List<FptnServer> =
    candidates

internal fun startupAuthBudgetMs(autoSelect: Boolean): Long =
    if (autoSelect) FptnEngine.AUTO_STARTUP_AUTH_BUDGET_MS else FptnEngine.MANUAL_STARTUP_AUTH_BUDGET_MS

internal fun fptnStartupAuthParallelism(candidateCount: Int): Int =
    candidateCount.coerceIn(1, FptnEngine.AUTO_AUTH_PARALLELISM)

internal fun fptnExitNodeStrategy(
    server: FptnServer,
    serverIp: String?,
    displayLocale: Locale = Locale.getDefault(),
): ExitNodeStrategy {
    val countryCode = server.countryCode.normalizedCountryCode()
    val label = countryCode?.displayCountryName(displayLocale) ?: server.name
    return ExitNodeStrategy.ProviderLabel(
        label = label,
        ip = serverIp?.takeIf { it.isNotBlank() },
        countryCode = countryCode,
    )
}

internal fun startupFptnFailureReason(failures: List<String>, candidateCount: Int): String {
    val reason = failures.preferredFptnFailureReason()
    return if (candidateCount > 1 && reason != FptnEngine.FPTN_TOKEN_REJECTED) {
        "${FptnEngine.FPTN_ALL_CANDIDATES_FAILED}: $reason"
    } else {
        reason
    }
}

private fun List<String>.preferredFptnFailureReason(): String = when {
    isEmpty() -> FptnEngine.FPTN_AUTH_TIMEOUT
    contains(FptnEngine.FPTN_TOKEN_REJECTED) -> FptnEngine.FPTN_TOKEN_REJECTED
    all { it == FptnEngine.FPTN_AUTH_TIMEOUT } -> FptnEngine.FPTN_AUTH_TIMEOUT
    contains(FptnEngine.FPTN_DNS_FAILED) -> FptnEngine.FPTN_DNS_FAILED
    contains(FptnEngine.FPTN_API_ERROR) -> FptnEngine.FPTN_API_ERROR
    contains(FptnEngine.FPTN_AUTH_TIMEOUT) -> FptnEngine.FPTN_AUTH_TIMEOUT
    else -> FptnEngine.FPTN_API_ERROR
}

private fun String.hasAny(vararg needles: String): Boolean = needles.any(::contains)

private fun String?.normalizedCountryCode(): String? =
    this?.trim()?.uppercase(Locale.ROOT)?.takeIf { code ->
        code.length == 2 && code.all { it in 'A'..'Z' }
    }

private fun String.displayCountryName(displayLocale: Locale): String? =
    Locale("", this).getDisplayCountry(displayLocale).takeIf { it.isNotBlank() && it != this }

private fun fptnAuthDiagnosticStatus(response: FptnNativeResponse?): String = response?.let {
    if (it.code >= 600) "nativeCode=${it.code}" else "httpStatus=${it.code}"
} ?: "status=exception"

internal fun fptnAuthDiagnosticCategory(response: FptnNativeResponse?, error: String?): String {
    val code = response?.code
    val signal = error.orEmpty().lowercase(Locale.ROOT)
    return when {
        code == 401 || code == 403 -> "credentials_rejected"
        code == 608 || signal.hasAny("timeout", "timed out") -> "timeout"
        code == 603 || signal.hasAny("unknownhost", "resolve", "dns") -> "dns"
        code == 609 || signal.hasAny("unreachable", "no route") -> "unreachable"
        else -> fptnAuthTransportCategory(code, signal)
    }
}

private fun fptnAuthTransportCategory(code: Int?, signal: String): String = when {
    signal.hasAny("certificate", "fingerprint") -> "tls_certificate"
    signal.hasAny("handshake", "ssl", "tls") -> "tls_handshake"
    signal.contains("connection reset") -> "connection_reset"
    signal.contains("refused") -> "connection_refused"
    signal.hasAny("end of file", "eof", "stream truncated") -> "connection_closed"
    code != null && code in 300..599 -> "http_error"
    else -> "transport_unknown"
}
