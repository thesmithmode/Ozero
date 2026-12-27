package ru.ozero.desktop.engines.singbox

import java.util.UUID
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Engine
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.singboxconfig.EnterpriseVpnConfig
import ru.ozero.singboxsubscription.parser.EnterpriseVpnParser

/** One validated endpoint per child. Ozero's existing policy runtime owns the only system TUN. */
internal class DesktopEnterpriseVpnEngine(
    private val runtime: BundledSingboxRuntime,
    private val profile: SingboxDesktopProfile,
    private val ipv6Enabled: Boolean,
    private val process: DesktopSingboxProcess = DesktopSingboxProcess(runtime.executable),
    private val readinessTimeoutMillis: Long = 30_000,
    private val probe: (Int, SocksCredentials) -> Boolean = { port, credentials ->
        GfVpnV2Engine.probeAuthenticatedSocks(port, credentials, timeoutMs = 250)
    },
) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    companion object {
        fun requireSupported(profile: SingboxDesktopProfile) {
            val bean = requireNotNull(EnterpriseVpnParser.parse(profile.sourceJson)) { "Invalid VPN endpoint." }
            require(bean.healthCheckUrl.isEmpty()) { "Internal VPN health checks are not supported on desktop." }
        }
    }

    override val id = "singbox"
    internal val upstreamHosts: List<String> get() = profile.upstreamHosts
    private var started = false
    private var closed = false

    @Synchronized
    override fun start(configJson: String): ProxyEngineSession {
        check(!started && !closed) { "VPN runtime is already in use or closed." }
        started = true
        try {
            require(configJson.isEmpty() && profile.isEnterpriseVpn) { "Unexpected VPN configuration." }
            requireSupported(profile)
            val bean = requireNotNull(EnterpriseVpnParser.parse(profile.sourceJson)) { "Invalid VPN endpoint." }
            require(profile.upstreamHosts == listOf(bean.serverAddress)) { "VPN endpoint address changed." }
            val port = DesktopLoopbackPorts.allocate()
            val credentials = SocksCredentials(UUID.randomUUID().toString(), UUID.randomUUID().toString())
            val generated = EnterpriseVpnConfig.build(
                bean, port, ipv6Enabled,
                socksUsername = credentials.username,
                socksPassword = credentials.password,
            )
            val state = process.startFromStdin(
                generated, runtime.runtimeDirectory, { probe(port, credentials) }, readinessTimeoutMillis,
            )
            check(state is DesktopSingboxProcess.State.ProcessRunning) { "VPN endpoint failed to start. $state" }
            val exitSignal = process.runningExitSignal()
            check(exitSignal != null && !exitSignal.toCompletableFuture().isDone) {
                "VPN endpoint closed during startup."
            }
            return ProxyEngineSession("127.0.0.1", port, onExit = exitSignal, socksCredentials = credentials) {
                close()
            }
        } catch (failure: Throwable) {
            failPolicyTargetStartup(failure, listOf(this))
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        check(process.stop() is DesktopSingboxProcess.State.Stopped) { "VPN process did not stop cleanly." }
        runtime.close()
        closed = true
    }
}
