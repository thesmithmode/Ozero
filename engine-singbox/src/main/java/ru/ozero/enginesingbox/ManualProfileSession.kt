package ru.ozero.enginesingbox

import android.content.Context
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.Upstream
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.LocalProxySession
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.PersistedProtocol
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxconfig.TorSession
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.LocalProxyBean
import ru.ozero.singboxfmt.ManualProfileBean
import java.io.File
import java.util.concurrent.TimeUnit

internal interface ManualProfileSession {
    /** Returns only the local libbox bridge configuration. */
    suspend fun start(bridgePort: Int): String
    fun isReady(): Boolean
    suspend fun monitor(bridgePort: Int): Boolean = isReady()
    suspend fun probe(bridgePort: Int, routed: SingboxRoutedProbe): RoutedProbeResult
    suspend fun stop()
}

internal fun isManualProtocol(id: Int): Boolean =
    id == PersistedProtocol.ENTERPRISE_VPN.id || id == PersistedProtocol.LOCAL_PROXY.id

internal fun EngineConfig.Singbox.manualProfile(upstream: Upstream): ManualProfileBean? {
    if (upstream !is Upstream.None || localSocksBridge || wireGuardConfig != null) return null
    if ((profileId ?: 0L) <= 0L || routingConfigJson != null) return null
    if (chainBeanBlobs.isNotEmpty() || chainProfileIds.isNotEmpty() || missingChainProfileIds.isNotEmpty()) return null
    if (autoSelectBeanBlobs.isNotEmpty() || autoSelectProfileIds.isNotEmpty()) return null
    val recovered = PersistedProfileRecovery.recover(beanBlob, protocolType) as? RecoveryResult.Success
    val bean = recovered?.bean as? ManualProfileBean ?: return null
    if (bean is LocalProxyBean && !proxyMode) return null
    return bean
}

internal fun manualProfileSession(
    context: Context,
    binary: File?,
    bean: ManualProfileBean,
    config: EngineConfig.Singbox,
): ManualProfileSession = when (bean) {
    is EnterpriseVpnBean -> EnterpriseVpnSession(bean, config, checkNotNull(binary))
    is LocalProxyBean -> LocalProxyProfileSession(
        bean,
        when (bean.protocol) {
            "tor" -> TorSession()
            "psiphon" -> AndroidPsiphonSession(context)
            else -> error("unknown local proxy")
        },
    )
    else -> error("unknown manual profile")
}

internal class LocalProxyProfileSession(
    private val bean: LocalProxyBean,
    private val session: LocalProxySession,
    private val nanoTime: () -> Long = System::nanoTime,
) : ManualProfileSession {
    @Volatile private var lastTorCheck = 0L
    override suspend fun start(bridgePort: Int): String {
        val port = session.start(bean)
        check(port in 1..65535 && port != bridgePort && port == session.port && session.isReady())
        lastTorCheck = nanoTime()
        return ConfigBuilder.buildLocalProxyConfig(listenPort = bridgePort, upstreamPort = port)
    }

    override fun isReady(): Boolean = session.isReady()

    override suspend fun monitor(bridgePort: Int): Boolean {
        if (!isReady()) return false
        val now = nanoTime()
        if (bean.protocol != "tor" || now - lastTorCheck < TOR_MONITOR_INTERVAL_NANOS) return true
        lastTorCheck = now
        return session.verifyRoute(bridgePort) && isReady()
    }

    override suspend fun probe(bridgePort: Int, routed: SingboxRoutedProbe): RoutedProbeResult {
        val started = System.nanoTime()
        return if (isReady() && session.verifyRoute(bridgePort) && isReady()) {
            if (bean.protocol == "tor") lastTorCheck = nanoTime()
            RoutedProbeResult.Success(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        } else {
            RoutedProbeResult.Failure(RoutedProbeResult.Reason.CONNECT)
        }
    }

    override suspend fun stop() = session.stop()

    private companion object {
        val TOR_MONITOR_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60)
    }
}
