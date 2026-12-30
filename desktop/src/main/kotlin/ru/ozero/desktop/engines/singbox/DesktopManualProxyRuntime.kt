package ru.ozero.desktop.engines.singbox

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import ru.ozero.desktop.OwnedSingboxProxyEngine
import ru.ozero.desktop.DesktopManualProxyService
import ru.ozero.desktop.vpn.core.DesktopLocalProxyRuntime
import ru.ozero.desktop.vpn.core.DesktopLocalProxySession
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.LocalProxySession
import ru.ozero.singboxconfig.TorSession
import ru.ozero.singboxfmt.LocalProxyBean
import kotlin.coroutines.coroutineContext

/** A loopback-only service. Never installs routes, changes system DNS or acquires a TUN. */
internal class DesktopManualProxyRuntime(
    private val createSession: (LocalProxyBean) -> LocalProxySession = { bean ->
        when (bean.protocol) {
            "tor" -> TorSession()
            "psiphon" -> DesktopPsiphonSession()
            else -> error("Unsupported proxy protocol.")
        }
    },
    private val startBridge: (String) -> DesktopLocalProxySession = ::startLocalBridge,
) : DesktopManualProxyService {
    private val startupJob = Job()
    private var upstream: LocalProxySession? = null
    private var bridge: DesktopLocalProxySession? = null
    private var started = false
    private var published = false

    /** Run on a worker thread. The UI can advertise this port only after both probes succeed. */
    @Synchronized
    override fun start(profile: SingboxDesktopProfile): Int {
        check(!started) { "Proxy runtime is already in use or closed." }
        started = true
        require(profile.isLocalProxy && profile.upstreamHosts.isEmpty()) { "Expected a local proxy profile." }
        val bean = requireNotNull(LocalProxyBean.fromJson(profile.sourceJson)) { "Invalid local proxy profile." }
        try {
            return runBlocking(startupJob) {
                coroutineContext.ensureActive()
                val session = createSession(bean).also { upstream = it }
                coroutineContext.ensureActive()
                val port = session.start(bean)
                coroutineContext.ensureActive()
                check(port in 1..65535 && port == session.port && port != profile.socksPort && session.isReady()) {
                    "Локальный прокси недоступен."
                }
                check(session.verifyRoute(port) && session.isReady()) {
                    "Не удалось подтвердить маршрут локального прокси."
                }
                coroutineContext.ensureActive()
                val config = ConfigBuilder.buildLocalProxyConfig(profile.socksPort, port)
                val local = startBridge(config).also { bridge = it }
                coroutineContext.ensureActive()
                check(local.endpoint.port == profile.socksPort && local.isAlive())
                check(session.verifyRoute(local.endpoint.port) && local.isAlive() && session.isReady()) {
                    "Проверка соединения через прокси Ozero не прошла."
                }
                coroutineContext.ensureActive()
                published = true
                local.endpoint.port
            }
        } catch (failure: Throwable) {
            failPolicyTargetStartup(failure, listOf(this))
        }
    }

    override fun cancelStart() {
        startupJob.cancel()
    }

    /** Reconfirm traffic through the published bridge; failed evidence withdraws the endpoint. */
    @Synchronized
    override fun recheck(): Boolean {
        val session = upstream ?: return false
        val local = bridge ?: return false
        val verified = runCatching {
            local.isAlive() &&
                session.isReady() &&
                runBlocking { session.verifyRoute(local.endpoint.port) } &&
                local.isAlive() &&
                session.isReady()
        }.getOrDefault(false)
        published = verified
        return verified
    }

    @Synchronized
    fun isAlive(): Boolean = published && bridge?.isAlive() == true && upstream?.isReady() == true

    @Synchronized
    override fun close() {
        started = true
        published = false
        // A cancelled startup still owns the listener and helper. Keep failed closes retryable.
        val interrupted = Thread.interrupted()
        try {
            closeOwnedResources()
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun closeOwnedResources() {
        var failure: Throwable? = null
        try {
            bridge?.close()
            bridge = null
        } catch (closeFailure: Throwable) {
            failure = closeFailure
        }
        try {
            upstream?.let { session -> runBlocking { session.stop() } }
            upstream = null
        } catch (closeFailure: Throwable) {
            if (failure == null) {
                failure = closeFailure
            } else if (failure !== closeFailure) {
                failure.addSuppressed(closeFailure)
            }
        }
        failure?.let { throw it }
    }
}

private fun startLocalBridge(config: String): DesktopLocalProxySession {
    val profile = SingboxDesktopProfile.parse(config)
    require(profile.upstreamHosts == listOf("127.0.0.1")) { "A local bridge must use loopback only." }
    val runtime = BundledSingboxRuntime.extract()
    val engine = try {
        OwnedSingboxProxyEngine(runtime, profile)
    } catch (failure: Throwable) {
        failPolicyTargetStartup(failure, listOf(runtime))
    }
    return DesktopLocalProxyRuntime.start(engine, config)
}
