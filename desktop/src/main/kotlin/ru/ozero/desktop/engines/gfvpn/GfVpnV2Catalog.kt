package ru.ozero.desktop.engines.gfvpn

import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import ru.ozero.singboxfmt.isSubscriptionConfirmationAccepted
import ru.ozero.singboxfmt.requiresSubscriptionConfirmation

/** A node remembered from a refreshable source, stored as its standard share link. */
data class GfVpnCachedLink(val link: String, val source: String, val country: String? = null) {
    override fun toString(): String = "GfVpnCachedLink(<redacted>)"
}

/** User settings for gfVPN v2. Empty backend URL disables the get_config source. */
data class GfVpnV2Settings(
    val manualLinks: String = "",
    val subscriptionUrls: List<String> = emptyList(),
    val backendSpec: String = "",
    val backendApiKey: String = "",
    val selection: String = GfVpnNodeSelector.AUTO,
    val cachedLinks: List<GfVpnCachedLink> = emptyList(),
    val lastRefreshMs: Long = 0,
    // Local scheduling state: keep failed sources eligible for the shorter retry interval.
    val lastRefreshIncomplete: Boolean = false,
) {
    /** Keep offline nodes only for sources still selected by the user after an edit. */
    fun withEditedSources(
        manualLinks: String,
        subscriptionUrls: List<String>,
        backendSpec: String,
        backendApiKey: String,
    ): GfVpnV2Settings {
        val keep = subscriptionUrls.mapTo(mutableSetOf()) { GfVpnV2Catalog.SUBSCRIPTION + it.trim() }
        if (backendSpec.isNotBlank() && backendSpec == this.backendSpec && backendApiKey == this.backendApiKey) {
            keep += GfVpnV2Catalog.BACKEND
        }
        return copy(
            manualLinks = manualLinks,
            subscriptionUrls = subscriptionUrls,
            backendSpec = backendSpec,
            backendApiKey = backendApiKey,
            cachedLinks = cachedLinks.filter { it.source in keep },
        )
    }

    internal fun cyberportalOnly(): GfVpnV2Settings = copy(
        manualLinks = "",
        subscriptionUrls = subscriptionUrls.filter(GfVpnPublicSource::isCyberportalPackUrl),
        backendSpec = "",
        backendApiKey = "",
        cachedLinks = cachedLinks.filter { it.source.isCyberportalSource() },
    )

    override fun toString(): String = "GfVpnV2Settings(<redacted>)"
}

sealed interface GfVpnRefreshError {
    data class InvalidAddress(val index: Int) : GfVpnRefreshError
    data class HttpsRequired(val index: Int) : GfVpnRefreshError
    data class Subscription(val index: Int) : GfVpnRefreshError
    data object Backend : GfVpnRefreshError
    data class CacheLimit(val dropped: Int) : GfVpnRefreshError
}

/** Result of refreshing subscriptions and get_config. Failed sources keep their previous nodes. */
data class GfVpnRefreshResult(
    val settings: GfVpnV2Settings,
    val errors: List<GfVpnRefreshError>,
    internal val failedSources: Set<String> = emptySet(),
) {
    // Source URLs may embed credentials; never include them in diagnostic stringification.
    override fun toString(): String = "GfVpnRefreshResult(<redacted>, errors=${errors.size})"
}

/** Merges manual links with cached source nodes and refreshes the configured sources. */
class GfVpnV2Catalog(
    private val subscriptions: GfVpnSubscriptionSource = GfVpnSubscriptionSource(),
    private val backend: GfVpnBackendSource = GfVpnBackendSource(),
) {
    private class NodeCache(val source: GfVpnV2Settings, val all: List<GfVpnNode>) {
        private val nodes = Collections.unmodifiableList(all.take(GfVpnShareLinks.MAX_NODES))

        @Volatile
        private var overflowSelection: Pair<String, List<GfVpnNode>>? = null

        fun selectedNodes(selection: String): List<GfVpnNode> {
            if (GfVpnNodeSelector.isAmbiguousLegacySelection(all, selection)) return emptyList()
            if (all.size <= nodes.size) return nodes
            if (GfVpnNodeSelector.isGroup(selection)) {
                return nodes
            }
            if (nodes.any { it.key == selection }) return nodes
            overflowSelection?.takeIf { it.first == selection }?.let { return it.second }
            val selected = GfVpnNodeSelector.filter(all, selection).firstOrNull() ?: return nodes
            if (nodes.any { it.key == selected.key }) return nodes
            return Collections.unmodifiableList(nodes.dropLast(1) + selected).also {
                overflowSelection = selection to it
            }
        }

        fun matches(settings: GfVpnV2Settings): Boolean =
            source.manualLinks == settings.manualLinks &&
                source.subscriptionUrls == settings.subscriptionUrls &&
                source.backendSpec == settings.backendSpec &&
                source.backendApiKey == settings.backendApiKey &&
                source.cachedLinks == settings.cachedLinks
    }

    // Home, settings and routing may read the same catalogue on each recomposition.
    // Parse once; the bounded visible/runtime catalog follows a selected exact node even after
    // a source changes its order. Selection never requires parsing the same links again.
    @Volatile
    private var parsedNodes: NodeCache? = null

    fun nodes(settings: GfVpnV2Settings): List<GfVpnNode> {
        parsedNodes?.takeIf { it.matches(settings) }?.let { return it.selectedNodes(settings.selection) }
        val snapshot = settings.copy(
            subscriptionUrls = settings.subscriptionUrls.toList(),
            cachedLinks = settings.cachedLinks.toList(),
        )
        val manual = GfVpnShareLinks.parseAll(snapshot.manualLinks)
        val admittedSources = configuredGfVpnSources(snapshot)
        val retained = snapshot.cachedLinks.filter { it.source in admittedSources }
        val cached = interleaveCyberportalPacks(retained).mapNotNull { entry ->
            runCatching {
                val node = GfVpnShareLinks.parse(entry.link)
                if (GfVpnPublicSource.isPublicSubscriptionSource(entry.source) && !safePublicSourceNode(node)) {
                    return@runCatching null
                }
                entry.country?.let(GfVpnCountries::normalize)?.let { node.copy(countryCode = it) } ?: node
            }.getOrNull()
        }
        val parsed = NodeCache(snapshot, (manual + cached).distinctBy(GfVpnNode::key))
        parsedNodes = parsed
        return parsed.selectedNodes(settings.selection)
    }

    /** One large CP pack must not occupy the entire 128-node start window. */
    private fun interleaveCyberportalPacks(links: List<GfVpnCachedLink>): List<GfVpnCachedLink> {
        val grouped = links.groupBy(GfVpnCachedLink::source)
        if (grouped.size < 2 || grouped.keys.any { !it.isCyberportalSource() }) return links
        val queues = grouped.values.mapTo(mutableListOf()) { ArrayDeque(it) }
        return buildList {
            while (queues.isNotEmpty()) {
                queues.forEach { add(it.removeFirst()) }
                queues.removeAll { it.isEmpty() }
            }
        }
    }

    fun refresh(settings: GfVpnV2Settings, nowMs: Long, ipv6Enabled: Boolean = true): GfVpnRefreshResult {
        val sources = settings.subscriptionUrls.filter(String::isNotBlank).map { url -> SUBSCRIPTION + url.trim() }
            .let { if (settings.backendSpec.isNotBlank()) it + BACKEND else it }
        val refreshed = refreshSources(sources, settings, ipv6Enabled)
        checkRefreshCancelled()
        val errors = refreshed.mapNotNull(SourceRefresh::error)
        val retryable = configuredGfVpnSources(settings)
        val failedSources = refreshed.indices.filter { refreshed[it].error != null && sources[it] in retryable }
            .mapTo(mutableSetOf(), sources::get)
        return GfVpnRefreshResult(
            settings.copy(
                cachedLinks = refreshed.flatMap(SourceRefresh::links),
                lastRefreshMs = nowMs,
                lastRefreshIncomplete = failedSources.isNotEmpty(),
            ),
            errors,
            failedSources,
        )
    }

    private data class SourceRefresh(val links: List<GfVpnCachedLink>, val error: GfVpnRefreshError? = null)

    /** Load at most four sources concurrently, preserving configuration order and cancelling all on stop. */
    private fun refreshSources(
        sources: List<String>,
        settings: GfVpnV2Settings,
        ipv6Enabled: Boolean,
    ): List<SourceRefresh> {
        checkRefreshCancelled()
        if (sources.size <= 1) {
            return sources.mapIndexed { index, source -> refreshSource(index, source, settings, ipv6Enabled) }
        }
        val pool = Executors.newFixedThreadPool(sources.size.coerceAtMost(MAX_PARALLEL_SOURCES)) { task ->
            Thread(task, "ozero-gfvpn-source").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<Pair<Int, SourceRefresh>>(pool)
        val futures = sources.mapIndexed { index, source ->
            completion.submit(Callable { index to refreshSource(index, source, settings, ipv6Enabled) })
        }
        try {
            val ordered = arrayOfNulls<SourceRefresh>(sources.size)
            repeat(sources.size) {
                val finished = completion.take()
                val (index, result) = try {
                    finished.get()
                } catch (failure: ExecutionException) {
                    throw failure.cause ?: failure
                }
                ordered[index] = result
            }
            return ordered.map { checkNotNull(it) }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("gfVPN refresh interrupted").apply { initCause(failure) }
        } finally {
            futures.forEach { it.cancel(true) }
            pool.shutdownNow()
        }
    }

    private fun refreshSource(
        index: Int,
        source: String,
        settings: GfVpnV2Settings,
        ipv6Enabled: Boolean,
    ): SourceRefresh {
        checkRefreshCancelled()
        val cached = { settings.cachedLinks.filter { it.source == source } }
        if (source != BACKEND) {
            try {
                GfVpnSources.requireHttpUri(source.removePrefix(SUBSCRIPTION))
            } catch (_: GfVpnSources.HttpsRequired) {
                return SourceRefresh(cached(), GfVpnRefreshError.HttpsRequired(index + 1))
            } catch (_: IllegalArgumentException) {
                return SourceRefresh(cached(), GfVpnRefreshError.InvalidAddress(index + 1))
            }
        }
        return try {
            val admitted = fetch(source, settings, ipv6Enabled)
            if (requiresSnapshotConfirmation(source, cached(), admitted)) {
                val confirmed = fetch(source, settings, ipv6Enabled, noCache = true)
                val first = admitted.map { it.link to it.countryCode }
                val second = confirmed.map { it.link to it.countryCode }
                require(second.isNotEmpty() && isSubscriptionConfirmationAccepted(first, second, false, false))
            }
            SourceRefresh(admitted.map { node -> GfVpnCachedLink(node.link, source, node.countryCode) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            checkRefreshCancelled()
            val reason = if (source == BACKEND) GfVpnRefreshError.Backend else GfVpnRefreshError.Subscription(index + 1)
            SourceRefresh(cached(), reason)
        }
    }

    private fun requiresSnapshotConfirmation(
        source: String,
        cached: List<GfVpnCachedLink>,
        admitted: List<GfVpnNode>,
    ): Boolean {
        val previous = cached.mapNotNull { entry ->
            val node = runCatching { GfVpnShareLinks.parse(entry.link) }.getOrNull()
            node?.takeIf {
                !GfVpnPublicSource.isPublicSubscriptionSource(source) || safePublicSourceNode(it)
            }?.key
        }.distinct()
        val candidate = admitted.filterNot { it.unsupportedXhttp }.map { it.key }.distinct()
        val unsupportedOnly = admitted.isNotEmpty() && candidate.isEmpty() && previous.isNotEmpty()
        require(!unsupportedOnly) { "Некорректные или неподдерживаемые параметры XHTTP" }
        return requiresSubscriptionConfirmation(previous, candidate, truncated = false)
    }

    private fun checkRefreshCancelled() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("gfVPN refresh interrupted")
    }

    /** Config for [GfVpnV2Engine]; null when no usable node is configured. */
    fun engineConfig(settings: GfVpnV2Settings): String? =
        engineConfig(startNodes(settings), GfVpnNodeSelector.runtimeSelection(settings.selection))

    /** Select by source before deduplication. A manual link can have the same display key as a pack node. */
    internal fun startNodes(settings: GfVpnV2Settings): List<GfVpnNode> =
        if (settings.selection == GfVpnNodeSelector.WHITELIST) {
            nodes(settings.cyberportalOnly())
        } else {
            nodes(settings)
        }

    internal fun engineConfig(candidates: List<GfVpnNode>, selection: String): String? {
        val nodes = candidates.filter { it.link.isNotEmpty() }
        val countries = nodes.mapNotNull { node -> node.countryCode?.let { node.key to it } }.toMap()
        if (nodes.isEmpty()) return null
        return GfVpnV2Engine.configJson(nodes.map(GfVpnNode::link), selection, countries)
    }

    /** Servers whose traffic must bypass the policy TUN so the runtime can reach them directly. */
    fun upstreamHosts(settings: GfVpnV2Settings): List<String> = startNodes(settings).map(GfVpnNode::host).distinct()

    private fun fetch(
        source: String,
        settings: GfVpnV2Settings,
        ipv6Enabled: Boolean,
        noCache: Boolean = false,
    ): List<GfVpnNode> =
        if (source == BACKEND) {
            backend.fetchForStorage(
                GfVpnBackendSpec.parse(settings.backendSpec, settings.backendApiKey),
                ipv6Enabled = ipv6Enabled,
                noCache = noCache,
            )
        } else {
            subscriptions.fetchForStorage(source.removePrefix(SUBSCRIPTION), ipv6Enabled, noCache)
        }

    companion object {
        const val SUBSCRIPTION: String = "sub:"
        const val BACKEND: String = "backend"
        private const val MAX_PARALLEL_SOURCES = 4
    }
}

/** Only a currently configured and syntactically valid source may contribute cached endpoints. */
internal fun configuredGfVpnSources(settings: GfVpnV2Settings): Set<String> {
    val sources = settings.subscriptionUrls.filter { url ->
        url.isNotBlank() && runCatching { GfVpnSources.requireHttpUri(url) }.isSuccess
    }.mapTo(mutableSetOf()) { GfVpnV2Catalog.SUBSCRIPTION + it.trim() }
    if (settings.backendSpec.isNotBlank() &&
        runCatching {
            GfVpnSources.requireHttpUri(GfVpnBackendSpec.parse(settings.backendSpec, settings.backendApiKey).url)
        }.isSuccess
    ) {
        sources += GfVpnV2Catalog.BACKEND
    }
    return sources
}

internal fun String.isCyberportalSource(): Boolean = startsWith(GfVpnV2Catalog.SUBSCRIPTION) &&
    GfVpnPublicSource.isCyberportalPackUrl(removePrefix(GfVpnV2Catalog.SUBSCRIPTION))
