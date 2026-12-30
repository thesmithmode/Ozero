package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.ImportedXhttpXrayConfig
import ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine
import ru.ozero.desktop.engines.gfvpn.cleanupGfVpnOnFailure
import ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean

/** Owns one selected imported profile and its pinned Xray runtime. */
internal class ImportedXhttpDesktopEngine(
    bean: VLESSBean,
    upstreamHosts: List<String>,
    private val staged: StagedGfVpnV2Engine,
    private val verifyRunningSession: Boolean = false,
) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    private val bean = snapshot(bean)
    val upstreamHosts = admittedHosts(upstreamHosts)
    override val id = "singbox"

    override fun start(configJson: String): ProxyEngineSession {
        require(configJson.isEmpty()) { "An imported XHTTP target cannot use another profile" }
        val session = staged.engine.startImported(bean)
        return if (verifyRunningSession) {
            verifyAutomaticXhttpSession(session) { probeRunningXhttpSession(it) }
        } else {
            session
        }
    }

    fun policyUpstreamHosts(): List<String> = staged.engine.policyUpstreamHosts(upstreamHosts)

    override fun close() = staged.close()

    companion object {
        fun create(
            runtime: GfVpnV2Runtime,
            bean: VLESSBean,
            upstreamHosts: List<String>,
            ipv6Enabled: Boolean,
            verifyRunningSession: Boolean = false,
        ): ImportedXhttpDesktopEngine {
            val selected = snapshot(bean)
            val hosts = admittedHosts(upstreamHosts)
            require(ipv6Enabled || hosts.all { RouteInputs.ip(it).family == 4 }) {
                "IPv6 upstream addresses are disabled"
            }
            val staged = runtime.createEngine(mapOf(selected.serverAddress to hosts), ipv6Enabled)
            return cleanupGfVpnOnFailure(staged::close) {
                ImportedXhttpDesktopEngine(selected, hosts, staged, verifyRunningSession)
            }
        }

        private fun snapshot(bean: VLESSBean): VLESSBean {
            val node = ImportedXhttpXrayConfig.node(bean)
            val copy = KryoSerializer.copy(bean)
            val copiedNode = ImportedXhttpXrayConfig.node(copy)
            val settings = checkNotNull(node.xhttpSettings)
            val copiedSettings = checkNotNull(copiedNode.xhttpSettings)
            require(
                node.copy(xhttpSettings = null) == copiedNode.copy(xhttpSettings = null) &&
                    settings.mode == copiedSettings.mode &&
                    settings.noGRPCHeader == copiedSettings.noGRPCHeader &&
                    settings.noSSEHeader == copiedSettings.noSSEHeader &&
                    settings.xPaddingObfsMode == copiedSettings.xPaddingObfsMode,
            ) { "Imported XHTTP profile cannot be preserved" }
            return copy
        }

        private fun admittedHosts(hosts: List<String>): List<String> {
            require(hosts.isNotEmpty() && hosts.distinct().size == hosts.size) { "Invalid upstream addresses" }
            require(hosts.all { runCatching { RouteInputs.ip(it) }.isSuccess }) { "Upstream addresses must be numeric" }
            return hosts.toList()
        }
    }
}

internal fun verifyAutomaticXhttpSession(
    session: ProxyEngineSession,
    probe: (ProxyEngineSession) -> Boolean,
): ProxyEngineSession = try {
    check(probe(session)) { "XHTTP server probe failed" }
    session
} catch (failure: Throwable) {
    failPolicyTargetStartup(failure, listOf(session))
}
