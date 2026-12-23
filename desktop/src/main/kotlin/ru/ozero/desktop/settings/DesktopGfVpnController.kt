package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.gfvpn.GfVpnBackendSpec
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnSources
import ru.ozero.desktop.engines.gfvpn.GfVpnIpv4Endpoints
import ru.ozero.desktop.engines.gfvpn.GfVpnLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnNode
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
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
    val initialRefresh: GfVpnRefreshResult? = null,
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
    private val resolveDual: (List<String>) -> Map<String, List<String>> =
        GfVpnIpv4Endpoints(ipv6Enabled = true)::resolve,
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
        ipv6Enabled: Boolean = true,
    ): Result<Pair<GfVpnV2Settings, List<String>>> = runCatching {
        val result = catalog.refresh(settings, clock(), ipv6Enabled)
        if (persist) store.save(result.settings)
        result.settings to result.errors
    }

    fun measure(settings: GfVpnV2Settings, ipv6Enabled: Boolean = true): Map<String, Long?> {
        val nodes = catalog.nodes(settings)
        val hosts = nodes.map { it.host }
        val addresses = if (ipv6Enabled) resolveDual(hosts) else resolveIpv4(hosts)
        val effectiveProbe = ipv4Probe(addresses, probe)
        val ranked = GfVpnNodeSelector.rank(nodes, effectiveProbe).toMap()
        return nodes.associate { node -> node.key to ranked[node] }
    }

    /** A valid unloaded source is configured, even before its first network refresh. */
    fun hasStartInput(settings: GfVpnV2Settings, knownNodes: List<GfVpnNode>): Boolean =
        knownNodes.isNotEmpty() || needsInitialRefresh(settings)

    /** Checks the same inputs as prepareStart without allocating a runtime workspace. */
    fun validateStart(settings: GfVpnV2Settings): Result<Unit> = runCatching {
        val bundled = supportedRuntime()
        if (!needsInitialRefresh(settings)) resolveStart(settings, bundled)
        Unit
    }

    /** Returns a start plan, or a user-facing reason why gfVPN cannot start. */
    fun prepareStart(
        settings: GfVpnV2Settings,
        ipv6Enabled: Boolean = true,
    ): Result<DesktopGfVpnStartPlan> = runCatching {
        val bundled = supportedRuntime()
        val initialRefresh = if (needsInitialRefresh(settings)) {
            catalog.refresh(settings, clock(), ipv6Enabled)
        } else {
            null
        }
        val effective = initialRefresh?.settings ?: settings
        val start = resolveStart(effective, bundled)
        val selectedHosts = start.nodes.filter { it.supportsAddressFamily(ipv6Enabled) }.map(GfVpnNode::host)
        val addresses = if (ipv6Enabled) resolveDual(selectedHosts) else resolveIpv4(selectedHosts)
        val hosts = addresses.values.flatten().distinct()
        check(hosts.isNotEmpty()) { "Нет доступных адресов серверов gfVPN." }
        DesktopGfVpnStartPlan({ bundled.createEngine(addresses, ipv6Enabled) }, start.config, hosts, initialRefresh)
    }

    private fun supportedRuntime(): GfVpnV2Runtime =
        runtime().also { check(it.supported) { GfVpnV2Runtime.UNSUPPORTED_MESSAGE } }

    private fun resolveStart(settings: GfVpnV2Settings, bundled: GfVpnV2Runtime): StartConfiguration {
        val config = checkNotNull(catalog.engineConfig(settings)) { MISSING_NODES_MESSAGE }
        val selected = GfVpnNodeSelector.filter(catalog.nodes(settings), settings.selection)
        check(selected.isNotEmpty()) { "Нет серверов gfVPN для выбранного режима." }
        check(selected.map { it.protocol.runtime }.distinct().any(bundled::hasRuntime)) {
            "Runtime gfVPN для выбранных серверов отсутствует в пакете."
        }
        return StartConfiguration(config, selected)
    }

    private data class StartConfiguration(val config: String, val nodes: List<GfVpnNode>)

    companion object {
        const val MISSING_NODES_MESSAGE: String = "Добавьте ссылку на сервер или подписку gfVPN перед подключением."
    }
}

private fun needsInitialRefresh(settings: GfVpnV2Settings): Boolean {
    // Use the catalog's URI validator; malformed inputs must not make the
    // home screen report that a network start is possible.
    val sources = settings.subscriptionUrls.filter { url ->
        url.isNotBlank() && runCatching { GfVpnSources.requireHttpUri(url) }.isSuccess
    }.map { GfVpnV2Catalog.SUBSCRIPTION + it.trim() }
    val backend = settings.backendSpec.isNotBlank() &&
        runCatching {
            GfVpnSources.requireHttpUri(GfVpnBackendSpec.parse(settings.backendSpec, settings.backendApiKey).url)
        }.isSuccess
    val configuredSources = if (backend) sources + GfVpnV2Catalog.BACKEND else sources
    // A selected manual link is independent of subscriptions. Group selections and cached
    // keys still need remote candidates when a configured source has not been loaded.
    if (configuredSources.none { source -> settings.cachedLinks.none { it.source == source } }) return false
    val manual = GfVpnShareLinks.parseAll(settings.manualLinks)
    val selectedKey = GfVpnNodeSelector.canonicalSelection(manual, settings.selection)
    return manual.none { it.key == selectedKey }
}
