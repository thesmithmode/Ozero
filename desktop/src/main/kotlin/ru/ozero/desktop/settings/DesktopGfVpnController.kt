package ru.ozero.desktop.settings

import java.util.concurrent.CancellationException
import ru.ozero.desktop.needsCyberportalHandoverRefresh
import ru.ozero.desktop.engines.gfvpn.GfVpnAttemptHistory
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalCatalog
import ru.ozero.desktop.engines.gfvpn.GfVpnCyberportalPack
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshError
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.engines.gfvpn.GfVpnIpv4Endpoints
import ru.ozero.desktop.engines.gfvpn.GfVpnLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnNode
import ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine
import ru.ozero.desktop.engines.gfvpn.configuredGfVpnSources
import ru.ozero.desktop.engines.gfvpn.ipv4Probe
import ru.ozero.desktop.engines.gfvpn.isCyberportalSource
import ru.ozero.desktop.engines.gfvpn.isPublicSourceAddress

/** Everything the policy runtime needs to start gfVPN v2. */
class DesktopGfVpnStartPlan(
    createEngine: () -> StagedGfVpnV2Engine,
    val configJson: String,
    val upstreamHosts: List<String>,
    val initialRefresh: GfVpnRefreshResult? = null,
) {
    val engine: StagedGfVpnV2Engine by lazy(createEngine)
}

/** The attempted refresh remains useful even when no admissible VPN start plan could be built. */
internal class DesktopGfVpnStartFailure(
    val initialRefresh: GfVpnRefreshResult,
    cause: Exception,
) : IllegalStateException(cause.message ?: DesktopGfVpnController.MISSING_NODES_MESSAGE, cause)

/** Non-UI logic behind the gfVPN settings screen: persistence, refresh, latency and start planning. */
class DesktopGfVpnController(
    private val store: DesktopGfVpnSettingsStore = DesktopGfVpnSettingsStore(),
    private val catalog: GfVpnV2Catalog = GfVpnV2Catalog(),
    private val cyberportalCatalog: GfVpnCyberportalCatalog = GfVpnCyberportalCatalog(),
    private val probe: GfVpnLatencyProbe = GfVpnTcpLatencyProbe(),
    private val runtime: () -> GfVpnV2Runtime = GfVpnV2Runtime::bundled,
    private val clock: () -> Long = System::currentTimeMillis,
    private val resolveIpv4: (List<String>) -> Map<String, List<String>> = GfVpnIpv4Endpoints()::resolve,
    private val resolveDual: (List<String>) -> Map<String, List<String>> =
        GfVpnIpv4Endpoints(ipv6Enabled = true)::resolve,
) {
    private val attemptHistory = GfVpnAttemptHistory()
    val supported: Boolean get() = runtime().supported

    fun load(): Result<GfVpnV2Settings> = runCatching { store.load() }

    fun nodes(settings: GfVpnV2Settings): List<GfVpnNode> = catalog.nodes(settings)

    /** Fetch only public labels and fixed Cyberportal URLs after the user asks to browse its packs. */
    fun cyberportalPacks(ipv6Enabled: Boolean = true): Result<List<GfVpnCyberportalPack>> =
        runCatching { cyberportalCatalog.fetch(ipv6Enabled) }

    fun save(settings: GfVpnV2Settings): Result<GfVpnV2Settings> = runCatching {
        store.save(settings)
        settings
    }

    /** Refreshes subscriptions/get_config and persists the cache; returns per-source errors. */
    fun refresh(
        settings: GfVpnV2Settings,
        persist: Boolean = true,
        ipv6Enabled: Boolean = true,
    ): Result<Pair<GfVpnV2Settings, List<GfVpnRefreshError>>> = runCatching {
        val result = refreshBounded(settings, ipv6Enabled)
        if (persist) store.save(result.settings)
        result.settings to result.errors
    }

    private fun refreshBounded(settings: GfVpnV2Settings, ipv6Enabled: Boolean): GfVpnRefreshResult {
        val result = catalog.refresh(settings, clock(), ipv6Enabled)
        return boundRefresh(settings, result)
    }

    /** Only the explicitly selected, never-loaded Cyberportal packs qualify for pre-handover loading. */
    internal fun initialCyberportalRefresh(
        settings: GfVpnV2Settings,
        ipv6Enabled: Boolean,
    ): Result<GfVpnRefreshResult?> = runCatching {
        if (!settings.needsCyberportalHandoverRefresh()) return@runCatching null
        val refresh = refreshBeforeStart(settings, ipv6Enabled)
        resolveStart(refresh.settings, supportedRuntime(), ipv6Enabled)
        refresh
    }

    private fun refreshBeforeStart(settings: GfVpnV2Settings, ipv6Enabled: Boolean): GfVpnRefreshResult {
        if (settings.selection != GfVpnNodeSelector.WHITELIST) return refreshBounded(settings, ipv6Enabled)
        val result = catalog.refresh(settings.cyberportalOnly(), clock(), ipv6Enabled)
        val retained = settings.cachedLinks.filterNot { it.source.isCyberportalSource() }
        val allRefreshed = configuredGfVpnSources(settings).all { it.isCyberportalSource() }
        // Only the selected catalogue was refreshed. Keep the schedule of unrelated sources intact.
        val merged = settings.copy(
            cachedLinks = retained + result.settings.cachedLinks,
            lastRefreshMs = if (allRefreshed) result.settings.lastRefreshMs else settings.lastRefreshMs,
            lastRefreshIncomplete = result.settings.lastRefreshIncomplete ||
                (!allRefreshed && settings.lastRefreshIncomplete),
        )
        return boundRefresh(settings, result.copy(settings = merged))
    }

    private fun boundRefresh(settings: GfVpnV2Settings, result: GfVpnRefreshResult): GfVpnRefreshResult {
        val selection = settings.selection
        val selectedLink = if (GfVpnNodeSelector.isGroup(selection)) {
            null
        } else {
            GfVpnNodeSelector.filter(catalog.nodes(result.settings), selection).firstOrNull()?.link
        }
        val bounded = DesktopGfVpnSettingsStore.boundRefreshedCache(result.settings, selectedLink, result.failedSources)
        val dropped = result.settings.cachedLinks.size - bounded.cachedLinks.size
        return if (dropped == 0) {
            result
        } else {
            result.copy(
                settings = bounded,
                errors = result.errors + GfVpnRefreshError.CacheLimit(dropped),
            )
        }
    }

    fun measure(settings: GfVpnV2Settings, ipv6Enabled: Boolean = true): Map<String, Long?> {
        val nodes = catalog.startNodes(settings)
        val hosts = nodes.map { it.host }
        val resolved = if (ipv6Enabled) resolveDual(hosts) else resolveIpv4(hosts)
        val addresses = publicSourceSafeAddresses(settings, resolved)
        val effectiveProbe = ipv4Probe(addresses, probe)
        return GfVpnNodeSelector.measureCompleted(nodes, effectiveProbe).mapKeys { (node, _) -> node.key }
    }

    /** A valid unloaded source is configured, even before its first network refresh. */
    fun hasStartInput(settings: GfVpnV2Settings, knownNodes: List<GfVpnNode>): Boolean =
        hasGfVpnStartInput(settings, knownNodes)

    /** Checks the same inputs as prepareStart without allocating a runtime workspace. */
    fun validateStart(settings: GfVpnV2Settings, ipv6Enabled: Boolean = true): Result<Unit> = runCatching {
        val bundled = supportedRuntime()
        if (!needsInitialRefresh(settings, catalog.startNodes(settings))) {
            resolveStart(settings, bundled, ipv6Enabled)
        }
        Unit
    }

    /** Returns a start plan, or a user-facing reason why gfVPN cannot start. */
    fun prepareStart(
        settings: GfVpnV2Settings,
        ipv6Enabled: Boolean = true,
        preloadedRefresh: GfVpnRefreshResult? = null,
    ): Result<DesktopGfVpnStartPlan> = runCatching {
        checkStartCancelled()
        require(preloadedRefresh == null || preloadedRefresh.settings == settings)
        val bundled = supportedRuntime()
        val initialRefresh = preloadedRefresh ?: if (needsInitialRefresh(settings, catalog.startNodes(settings))) {
            refreshBeforeStart(settings, ipv6Enabled)
        } else {
            null
        }
        checkStartCancelled()
        val effective = initialRefresh?.settings ?: settings
        try {
            if (initialRefresh?.errors?.isNotEmpty() == true && catalog.startNodes(effective).isEmpty()) {
                error("Не удалось загрузить серверы gfVPN. Проверьте подписку и сеть.")
            }
            val start = resolveStart(effective, bundled, ipv6Enabled)
            val selectedHosts = start.nodes.map(GfVpnNode::host).distinct()
            val resolved = if (ipv6Enabled) resolveDual(selectedHosts) else resolveIpv4(selectedHosts)
            checkStartCancelled()
            val safeAddresses = publicSourceSafeAddresses(effective, resolved)
            checkStartCancelled()
            attemptHistory.markUnresolved(start.nodes, safeAddresses.keys)
            val (addresses, routableNodes) = boundedRoutePlan(start.nodes, safeAddresses)
            val hosts = addresses.values.flatten().distinct()
            check(hosts.isNotEmpty()) { "Нет доступных адресов серверов gfVPN." }
            val config = checkNotNull(catalog.engineConfig(routableNodes, start.selection)) {
                "Нет доступных серверов gfVPN для запуска."
            }
            checkStartCancelled()
            DesktopGfVpnStartPlan(
                { bundled.createEngine(addresses, ipv6Enabled).also { it.engine.attemptHistory = attemptHistory } },
                config, hosts, initialRefresh,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (failure: Exception) {
            checkStartCancelled()
            if (initialRefresh == null) throw failure
            throw DesktopGfVpnStartFailure(initialRefresh, failure)
        }
    }

    private fun checkStartCancelled() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("gfVPN start cancelled")
    }

    private fun supportedRuntime(): GfVpnV2Runtime =
        runtime().also { check(it.supported) { it.unavailableReason() } }

    private fun resolveStart(
        settings: GfVpnV2Settings,
        bundled: GfVpnV2Runtime,
        ipv6Enabled: Boolean,
    ): StartConfiguration {
        val nodes = catalog.startNodes(settings)
        check(nodes.isNotEmpty() || settings.selection != GfVpnNodeSelector.WHITELIST) {
            "Добавьте пакет Cyberportal для режима белого списка."
        }
        check(nodes.isNotEmpty()) { MISSING_NODES_MESSAGE }
        // Resolve old explicit IDs before removing unavailable transports; never change a manual selection.
        val mode = GfVpnNodeSelector.runtimeSelection(settings.selection)
        val selection = GfVpnNodeSelector.canonicalSelection(nodes, mode).ifBlank {
            GfVpnNodeSelector.AUTO
        }
        val selected = GfVpnNodeSelector.filter(nodes, selection)
        check(selected.isNotEmpty()) { "Нет серверов gfVPN для выбранного режима." }
        val available = nodes.filter { bundled.hasRuntime(it.protocol.runtime) }
        val admissible = GfVpnNodeSelector.filter(available, selection)
        check(admissible.isNotEmpty()) { "Runtime gfVPN для выбранных серверов отсутствует в пакете." }
        val familySupported = admissible.filter { it.supportsAddressFamily(ipv6Enabled) }
        check(familySupported.isNotEmpty()) { "Нет серверов gfVPN для выбранного режима IP." }
        return StartConfiguration(selection, boundedCandidates(familySupported, selection))
    }

    private data class StartConfiguration(val selection: String, val nodes: List<GfVpnNode>)

    /** Limit untrusted public catalogs before both engine config generation and route planning. */
    private fun boundedCandidates(nodes: List<GfVpnNode>, selection: String): List<GfVpnNode> {
        val selected = GfVpnNodeSelector.filter(nodes, selection)
        val ordered = if (GfVpnNodeSelector.isGroup(selection)) {
            attemptHistory.prioritizeCandidates(selected)
        } else {
            selected
        }
        return ordered.take(MAX_START_CANDIDATES)
    }

    private fun boundedRoutePlan(
        candidates: List<GfVpnNode>,
        resolved: Map<String, List<String>>,
    ): Pair<Map<String, List<String>>, List<GfVpnNode>> {
        val bounded = linkedMapOf<String, List<String>>()
        val nodes = mutableListOf<GfVpnNode>()
        var remaining = MAX_UPSTREAM_ADDRESSES
        val admittedAddresses = mutableSetOf<String>()
        val admittedKeys = mutableSetOf<String>()
        for (node in candidates) {
            if (!admittedKeys.add(node.key)) continue
            if (bounded.containsKey(node.host)) {
                nodes += node
                continue
            }
            val available = resolved[node.host].orEmpty().distinct()
            val newAddresses = available.filterNot(admittedAddresses::contains).take(remaining)
            val admittedForHost = available.filter { it in admittedAddresses || it in newAddresses }
            if (admittedForHost.isNotEmpty()) {
                bounded[node.host] = admittedForHost
                nodes += node
                admittedAddresses += newAddresses
                remaining = MAX_UPSTREAM_ADDRESSES - admittedAddresses.size
            }
        }
        return bounded to nodes
    }

    companion object {
        const val MISSING_NODES_MESSAGE: String = "Добавьте ссылку на сервер или подписку gfVPN перед подключением."
        internal const val MAX_START_CANDIDATES: Int = 128
        internal const val MAX_UPSTREAM_ADDRESSES: Int = 128
    }
}

/** The home and engine settings must use exactly the same offline readiness rule. */
internal fun hasGfVpnStartInput(settings: GfVpnV2Settings, nodes: List<GfVpnNode>): Boolean =
    if (settings.selection == GfVpnNodeSelector.WHITELIST) {
        settings.subscriptionUrls.any(GfVpnPublicSource::isCyberportalPackUrl)
    } else {
        nodes.isNotEmpty() || needsInitialRefresh(settings, nodes)
    }

private fun needsInitialRefresh(settings: GfVpnV2Settings, nodes: List<GfVpnNode>): Boolean {
    val configuredSources = if (settings.selection == GfVpnNodeSelector.WHITELIST) {
        configuredGfVpnSources(settings.cyberportalOnly())
    } else {
        configuredGfVpnSources(settings)
    }
    if (nodes.isEmpty()) return configuredSources.isNotEmpty()
    if (configuredSources.none { source -> settings.cachedLinks.none { it.source == source } }) return false
    // An explicitly selected, currently admitted manual or cached node can start
    // without waiting for unrelated subscriptions. Auto/group selections still
    // refresh missing sources to rank the complete set of candidates.
    val selectedKey = GfVpnNodeSelector.canonicalSelection(nodes, settings.selection)
    return nodes.none { it.key == selectedKey }
}

/** Public lists are untrusted: never probe or route to private/loopback addresses they publish. */
internal fun publicSourceSafeAddresses(
    settings: GfVpnV2Settings,
    resolved: Map<String, List<String>>,
): Map<String, List<String>> {
    val publicHosts = settings.cachedLinks.asSequence()
        .filter { GfVpnPublicSource.isPublicSubscriptionSource(it.source) }
        .mapNotNull { runCatching { GfVpnShareLinks.parse(it.link).host }.getOrNull() }
        .toSet()
    return resolved.mapNotNull { (host, addresses) ->
        val allowed = if (host in publicHosts) {
            addresses.filter { isPublicSourceAddress(it) }
        } else {
            addresses
        }
        allowed.takeIf { it.isNotEmpty() }?.let { host to it }
    }.toMap()
}
