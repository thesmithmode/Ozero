package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.gfvpn.GfVpnLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnNode
import ru.ozero.desktop.engines.gfvpn.GfVpnNodeSelector
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine

/** Everything the policy runtime needs to start gfVPN v2. */
class DesktopGfVpnStartPlan(
    val engine: StagedGfVpnV2Engine,
    val configJson: String,
    val upstreamHosts: List<String>,
)

/** Non-UI logic behind the gfVPN settings screen: persistence, refresh, latency and start planning. */
class DesktopGfVpnController(
    private val store: DesktopGfVpnSettingsStore = DesktopGfVpnSettingsStore(),
    private val catalog: GfVpnV2Catalog = GfVpnV2Catalog(),
    private val probe: GfVpnLatencyProbe = GfVpnTcpLatencyProbe(),
    private val runtime: () -> GfVpnV2Runtime = GfVpnV2Runtime::bundled,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val supported: Boolean get() = runtime().supported

    fun load(): Result<GfVpnV2Settings> = runCatching { store.load() }

    fun nodes(settings: GfVpnV2Settings): List<GfVpnNode> = catalog.nodes(settings)

    fun save(settings: GfVpnV2Settings): Result<GfVpnV2Settings> = runCatching {
        store.save(settings)
        settings
    }

    /** Refreshes subscriptions/get_config and persists the cache; returns per-source errors. */
    fun refresh(settings: GfVpnV2Settings): Result<Pair<GfVpnV2Settings, List<String>>> = runCatching {
        val result = catalog.refresh(settings, clock())
        store.save(result.settings)
        result.settings to result.errors
    }

    fun measure(settings: GfVpnV2Settings): Map<String, Long?> {
        val nodes = catalog.nodes(settings)
        val ranked = GfVpnNodeSelector.rank(nodes, probe).toMap()
        return nodes.associate { node -> node.key to ranked[node] }
    }

    /** Checks the same inputs as prepareStart without allocating a runtime workspace. */
    fun validateStart(settings: GfVpnV2Settings): Result<Unit> = runCatching {
        resolveStart(settings)
        Unit
    }

    /** Returns a start plan, or a user-facing reason why gfVPN cannot start. */
    fun prepareStart(settings: GfVpnV2Settings): Result<DesktopGfVpnStartPlan> = runCatching {
        val start = resolveStart(settings)
        DesktopGfVpnStartPlan(start.runtime.createEngine(), start.config, start.upstreamHosts)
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
        val hosts = catalog.upstreamHosts(settings)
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
