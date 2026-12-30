package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.ImportedXhttpXrayConfig
import ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine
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
) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    private val bean = snapshot(bean)
    val upstreamHosts = admittedHosts(upstreamHosts)
    override val id = "singbox"

    override fun start(configJson: String): ProxyEngineSession {
        require(configJson.isEmpty()) { "An imported XHTTP target cannot use another profile" }
        return staged.engine.startImported(bean)
    }

    fun policyUpstreamHosts(): List<String> = staged.engine.policyUpstreamHosts(upstreamHosts)

    override fun close() = staged.close()

    companion object {
        fun create(
            runtime: GfVpnV2Runtime,
            bean: VLESSBean,
            upstreamHosts: List<String>,
            ipv6Enabled: Boolean,
        ): ImportedXhttpDesktopEngine {
            val selected = snapshot(bean)
            val hosts = admittedHosts(upstreamHosts)
            require(ipv6Enabled || hosts.all { RouteInputs.ip(it).family == 4 }) {
                "IPv6 upstream addresses are disabled"
            }
            val staged = runtime.createEngine(mapOf(selected.serverAddress to hosts), ipv6Enabled)
            try {
                return ImportedXhttpDesktopEngine(selected, hosts, staged)
            } catch (failure: Throwable) {
                try {
                    staged.close()
                } catch (cleanup: Throwable) {
                    if (failure !== cleanup) failure.addSuppressed(cleanup)
                }
                throw failure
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
                    settings.mode == copiedSettings.mode && settings.noGRPCHeader == copiedSettings.noGRPCHeader &&
                    settings.noSSEHeader == copiedSettings.noSSEHeader &&
                    settings.xPaddingObfsMode == copiedSettings.xPaddingObfsMode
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
