package ru.ozero.desktop.engines.singbox

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.settings.startParentBoundProcess
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound
import ru.ozero.enginescore.SingboxRoutes

/**
 * Runs the external sing-box CLI and exposes its configured loopback SOCKS inbound.
 *
 * [configJson] must contain a SOCKS inbound bound to [socksHost]:[socksPort]. The class
 * returns a session only after a SOCKS5 no-auth handshake succeeds. This is proxy readiness,
 * not proof that an OS packet tunnel is active.
 */
class SingboxDesktopProxyEngine(
    executable: Path,
    private val privateDataDirectory: Path,
    private val socksPort: Int,
    private val socksHost: String = "127.0.0.1",
    startupTimeoutMillis: Long = 10_000,
    processStarter: (ProcessBuilder) -> Process = ::startParentBoundProcess,
) : DesktopProxyEngine, AutoCloseable {
    override val id: String = "singbox"

    private val runtime = DesktopSingboxProcess(executable, processStarter = processStarter)
    private val startupTimeoutMillis = startupTimeoutMillis.also {
        require(it > 0) { "Startup timeout must be positive" }
    }

    private var activeExitSignal: CompletionStage<Int>? = null
    private var activeRoutes: DesktopSingboxRoutes? = null

    init {
        require(socksHost == "127.0.0.1") {
            "The desktop sing-box proxy must bind to 127.0.0.1."
        }
        require(socksPort in 1..65_535) { "SOCKS port must be between 1 and 65535" }
    }

    override fun start(configJson: String): ProxyEngineSession = start(configJson) { _, _ -> }

    internal fun start(
        configJson: String,
        onRouteError: (RouteNetwork, RouteOutbound) -> Unit,
    ): ProxyEngineSession = start(configJson, null, onRouteError = onRouteError)

    @Synchronized
    internal fun start(
        configJson: String,
        trace: SingboxRouteTrace?,
        exchange: SingboxExchange? = null,
        onRouteError: (RouteNetwork, RouteOutbound) -> Unit,
    ): ProxyEngineSession {
        check(activeExitSignal == null || runtime.state() !is DesktopSingboxProcess.State.ProcessRunning) {
            "sing-box proxy is already running"
        }
        // This callback belongs only to this run, never to check, a probe process, or a previous start.
        val rejectedReality = AtomicBoolean()
        activeRoutes?.close()
        val catalog = SingboxRoutes(configJson)
        val routes = DesktopSingboxRoutes(catalog, trace = trace, onRouteError = onRouteError)
        exchange?.reserve(routes, socksPort)
        val processState = runtime.start(
            configJson = singboxConfigWithPrivateLogging(configJson, observeRoutes = catalog.canObserve, trace = trace),
            privateDataDirectory = privateDataDirectory,
            readinessProbe = ::probeSocks,
            readinessTimeoutMillis = startupTimeoutMillis,
            onStartupOutput = { line ->
                if (isSingboxRealityRejection(line)) rejectedReality.set(true)
                routes.accept(line)
            },
        )
        check(processState is DesktopSingboxProcess.State.ProcessRunning) {
            routes.close()
            "sing-box did not start: $processState"
        }
        val exitSignal = runtime.runningExitSignal()
        if (exitSignal == null || exitSignal.toCompletableFuture().isDone) {
            routes.close()
            stopRuntime()
            error("sing-box exited before session publication")
        }
        activeExitSignal = exitSignal
        activeRoutes = routes
        routes.start()
        exitSignal.whenComplete { _, _ -> routes.close() }
        return ProxyEngineSession(
            socksHost,
            socksPort,
            onExit = exitSignal,
            realityVerificationFailed = rejectedReality::get,
        ) {
            synchronized(this) {
                if (activeExitSignal === exitSignal) stopRuntime()
            }
        }
    }

    @Synchronized
    override fun close() {
        stopRuntime()
    }

    private fun stopRuntime() {
        activeRoutes?.close()
        activeRoutes = null
        val state = runtime.stop()
        check(state is DesktopSingboxProcess.State.Stopped) {
            "sing-box process did not stop cleanly."
        }
        activeExitSignal = null
    }

    private fun probeSocks(): Boolean = runCatching {
        Socket().use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MILLIS
            socket.connect(InetSocketAddress(socksHost, socksPort), SOCKET_TIMEOUT_MILLIS)
            socket.getOutputStream().write(SOCKS5_NO_AUTH_GREETING)
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val version = input.read()
            val method = input.read()
            version == SOCKS5_VERSION && method == SOCKS5_NO_AUTH_VALUE
        }
    }.getOrDefault(false)

    companion object {
        private const val SOCKET_TIMEOUT_MILLIS = 250
        private const val SOCKS5_VERSION = 5
        private const val SOCKS5_NO_AUTH_VALUE = 0
        private val SOCKS5_NO_AUTH_GREETING = byteArrayOf(5, 1, 0)
    }
}
