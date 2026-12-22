package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.gfvpn.GfVpnIpv4Endpoints
import ru.ozero.desktop.engines.gfvpn.GfVpnLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnNode
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnProtocol
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine
import ru.ozero.desktop.engines.gfvpn.ipv4Probe

/** Everything the policy runtime needs to start gfVPN v2. */
class DesktopGfVpnStartPlan(
    createEngine: () -> StagedGfVpnV2Engine,
    val configJson: String,
    val upstreamHosts: List<String>,
) {
    val engine: StagedGfVpnV2Engine by lazy(createEngine)
}

/** Non-UI logic behind the gfVPN settings screen: persistence, refresh, latency and start planning. */
class DesktopGfVpnController(
    private val store: DesktopGfVpnSettingsStore = DesktopGfVpnSettingsStore(),
    private val catalog: GfVpnV2Catalog = GfVpnV2Catalog(),
    private val probe: GfVpnLatencyProbe = GfVpnTcpLatencyProbe(),
    private val runtime: () -> GfVpnV2Runtime = GfVpnV2Runtime::bundled,
    private val clock: () -> Long = System::currentTimeMillis,
    private val resolveIpv4: (List<String>) -> Map<String, List<String>> = GfVpnIpv4Endpoints()::resolve,
) {
    val supported: Boolean get() = runtime().supported

    fun load(): Result<GfVpnV2Settings> = runCatching { store.load() }

    fun nodes(settings: GfVpnV2Settings): List<GfVpnNode> = catalog.nodes(settings)

    fun save(settings: GfVpnV2Settings): Result<GfVpnV2Settings> = runCatching {
        store.save(settings)
        settings
    }

    /** Refreshes subscriptions/get_config and persists the cache; returns per-source errors. */
    fun refresh(
        settings: GfVpnV2Settings,
        persist: Boolean = true,
    ): Result<Pair<GfVpnV2Settings, List<String>>> = runCatching {
        val result = catalog.refresh(settings, clock())
        if (persist) store.save(result.settings)
        result.settings to result.errors
    }

    fun measure(settings: GfVpnV2Settings, ipv6Enabled: Boolean = true): Map<String, Long?> {
        val nodes = catalog.nodes(settings)
        val effectiveProbe = if (ipv6Enabled) probe else ipv4Probe(resolveIpv4(nodes.map { it.host }), probe)
        val ranked = GfVpnNodeSelector.rank(nodes, effectiveProbe).toMap()
        return nodes.associate { node -> node.key to ranked[node] }
    }

    /** Checks the same inputs as prepareStart without allocating a runtime workspace. */
    fun validateStart(settings: GfVpnV2Settings): Result<Unit> = runCatching {
        if (needsInitialRefresh(settings)) {
            check(runtime().supported) { GfVpnV2Runtime.UNSUPPORTED_MESSAGE }
        } else {
            resolveStart(settings)
        }
        Unit
    }

    /** Returns a start plan, or a user-facing reason why gfVPN cannot start. */
    fun prepareStart(
        settings: GfVpnV2Settings,
        ipv6Enabled: Boolean = true,
    ): Result<DesktopGfVpnStartPlan> = runCatching {
        val effective = if (needsInitialRefresh(settings)) catalog.refresh(settings, clock()).settings else settings
        val start = resolveStart(effective)
        if (ipv6Enabled) {
            DesktopGfVpnStartPlan({ start.runtime.createEngine() }, start.config, start.upstreamHosts)
        } else {
            val selected = GfVpnNodeSelector.filter(catalog.nodes(effective), effective.selection)
                .filter { node ->
                    node.protocol != GfVpnProtocol.WIREGUARD || node.localAddresses.any { address -> ':' !in address }
                }
            val addresses = resolveIpv4(selected.map { it.host })
            val hosts = addresses.values.flatten().distinct()
            check(hosts.isNotEmpty()) { "Нет доступных серверов gfVPN с IPv4." }
            DesktopGfVpnStartPlan({ start.runtime.createEngine(addresses) }, start.config, hosts)
        }
    }

    private fun needsInitialRefresh(settings: GfVpnV2Settings): Boolean {
        val sources = settings.subscriptionUrls.filter(String::isNotBlank)
            .map { GfVpnV2Catalog.SUBSCRIPTION + it.trim() }
            .let { if (settings.backendSpec.isNotBlank()) it + GfVpnV2Catalog.BACKEND else it }
        return sources.any { source -> settings.cachedLinks.none { it.source == source } }
    }

    private fun resolveStart(settings: GfVpnV2Settings): StartConfiguration {
        val bundled = runtime()
        check(bundled.supported) { GfVpnV2Runtime.UNSUPPORTED_MESSAGE }
        val config = checkNotNull(catalog.engineConfig(settings)) { MISSING_NODES_MESSAGE }
        val selected = GfVpnNodeSelector.filter(catalog.nodes(settings), settings.selection)
        check(selected.isNotEmpty()) { "Нет серверов gfVPN для выбранного режима." }
        check(selected.map { it.protocol.runtime }.distinct().any(bundled::hasRuntime)) {
            "Runtime gfVPN для выбранных серверов отсутствует в пакете."
        }
        val hosts = selected.map(GfVpnNode::host).distinct()
        check(hosts.isNotEmpty()) { MISSING_NODES_MESSAGE }
        return StartConfiguration(bundled, config, hosts)
    }

    private data class StartConfiguration(
        val runtime: GfVpnV2Runtime,
        val config: String,
        val upstreamHosts: List<String>,
    )

    companion object {
        const val MISSING_NODES_MESSAGE: String = "Добавьте ссылку на сервер или подписку gfVPN перед подключением."
    }
}
