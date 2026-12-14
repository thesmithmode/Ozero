package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.masterdns.createMasterDnsPolicyTargetFactory
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyEnginePlan
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.PolicyTunTargetProxy
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails

internal fun DesktopAppState.configuredProxyTargetFactories(
    requiredEngineIds: Set<String>,
    alreadyPreparedEngineIds: Set<String>,
    ipv6Enabled: Boolean,
): List<PolicyTunTargetFactory> {
    val needed = DesktopPolicyEnginePlan.additionalTargetIds(
        required = requiredEngineIds,
        alreadyPrepared = alreadyPreparedEngineIds,
        configured = configuredProxyEngineIds(),
    ).toSet()
    val factories = buildList {
        val selected = profile
        if (selected != null && "singbox" in needed) {
            add(
                PolicyTunTargetFactory("singbox") {
                    val runtime = BundledSingboxRuntime.extract()
                    val engine = OwnedSingboxProxyEngine(runtime, selected)
                    PolicyTunTargetProxy.start(engine, selected.sourceJson, selected.upstreamHosts, "singbox")
                }
            )
        }
        if (selected != null && "byedpi-singbox" in needed && byeDpiCapabilities.availableForFullTunnel) {
            val byeDpiConfig = byeDpiSettings.runtimeConfig()
            add(
                PolicyTunTargetFactory("byedpi-singbox") {
                    var head: BundledByeDpiRuntime? = null
                    var tailRuntime: BundledSingboxRuntime? = null
                    var chain: DesktopProxyChainEngine? = null
                    try {
                        val headRuntime = BundledByeDpiRuntime().also { head = it }
                        check(headRuntime.availability().availableForFullTunnel) {
                            headRuntime.availability().reason
                        }
                        val singboxRuntime = BundledSingboxRuntime.extract().also { tailRuntime = it }
                        val tail = singboxRuntime.createEngine(selected)
                        chain = DesktopProxyChainEngine(
                            head = headRuntime,
                            tail = tail,
                            headConfigJson = byeDpiConfig,
                            tailConfigJson = selected.sourceJson,
                            ownedResources = listOf(singboxRuntime),
                        )
                        head = null
                        tailRuntime = null
                        PolicyTunTargetProxy.start(
                            checkNotNull(chain),
                            "",
                            selected.upstreamHosts,
                            "byedpi-singbox",
                        )
                    } catch (failure: Throwable) {
                        runCatching {
                            if (chain != null) {
                                chain?.close()
                            } else {
                                head?.close()
                                tailRuntime?.close()
                            }
                        }.onFailure(failure::addSuppressed)
                        throw failure
                    }
                }
            )
        }
        val operaAddress = userPreferences.operaServerAddress
        if (operaAddress != null && "opera" in needed) {
            val config = org.json.JSONObject()
                .put("region", userPreferences.operaRegion)
                .put("selection", userPreferences.operaSelection)
                .put("serverAddress", operaAddress)
                .toString()
            val upstream = operaAddress.substringAfter(',').substringBefore(':')
            add(
                PolicyTunTargetFactory("opera") {
                    PolicyTunTargetProxy.start(
                        DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.OPERA_ID),
                        config,
                        listOf(upstream),
                        "opera",
                    )
                }
            )
        }
        val masqueProfile = masqueSettings.profile
        if (masqueProfile != null && "masque" in needed) {
            val profileJson = masqueProfile.exportJson()
            val fields = org.json.JSONObject(profileJson)
            val upstreamHosts = listOf("endpoint_v4", "endpoint_h2_v4", "endpoint_v6", "endpoint_h2_v6")
                .mapNotNull { field -> fields.optString(field).takeIf(String::isNotBlank) }
            val config = org.json.JSONObject()
                .put("profileJson", profileJson)
                .put("transport", masqueSettings.transport.name)
                .put("ipv6Enabled", ipv6Enabled)
                .toString()
            add(
                PolicyTunTargetFactory("masque") {
                    PolicyTunTargetProxy.start(
                        DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.MASQUE_ID),
                        config,
                        upstreamHosts,
                        "masque",
                    )
                }
            )
        }
        createMasterDnsPolicyTargetFactory(
            needed,
            masterDnsConfig.configToml,
            masterDnsConfig.resolvers,
            masterDnsConfig.resolvers.map(::masterDnsResolverHost),
        )?.let(::add)
    }
    val available = factories.map(PolicyTunTargetFactory::engineId).toSet()
    val missing = needed - available
    require(missing.isEmpty()) {
        "Routing policy references unavailable live targets: ${missing.sorted().joinToString()}. " +
            "Only configured SOCKS engines can be started alongside the selected Bridge target."
    }
    return factories
}

internal fun DesktopAppState.failedBeforeStart(message: String): CompletableFuture<DesktopEngineStartOutcome> =
    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = message))

internal fun DesktopAppState.connectPolicyProxyEngine(
    engine: ru.ozero.desktop.vpn.core.DesktopProxyEngine,
    config: String,
    upstreamHosts: List<String>,
    bypassLan: Boolean,
    routingEngineId: String,
    consentHandover: Boolean = false,
    ipv6Enabled: Boolean = false,
    dnsServerAddress: String = policyDnsServerAddress,
): CompletableFuture<DesktopEngineStartOutcome> {
    if (!routingEditor.valid) {
        runCatching { (engine as? AutoCloseable)?.close() }
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(true, "Исправьте ошибки правил маршрутизации перед подключением."),
        )
    }
    val additional = try {
        configuredProxyTargetFactories(
            requiredPolicyEngineIds(routingEngineId),
            setOf(routingEngineId),
            ipv6Enabled,
        )
    } catch (failure: Throwable) {
        val closed = runCatching {
            (engine as? AutoCloseable)?.close()
            true
        }.getOrDefault(false)
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                closed,
                failure.message ?: "Правила требуют target, который нельзя безопасно запустить.",
            ),
        )
    }
    return policyRuntime.connectWithOutcome(
        engine,
        config,
        upstreamHosts,
        bypassLan,
        routingEngineId,
        additional,
        consentHandover,
        ipv6Enabled,
        dnsServerAddress,
    ).thenApply { result ->
        when (result) {
            DesktopProxyConnection.StartOutcome.Started -> DesktopEngineStartOutcome.Started
            DesktopProxyConnection.StartOutcome.Cancelled -> DesktopEngineStartOutcome.Cancelled
            DesktopProxyConnection.StartOutcome.Rejected -> {
                val closed = runCatching {
                    (engine as? AutoCloseable)?.close()
                    true
                }.getOrDefault(false)
                if (closed) {
                    DesktopEngineStartOutcome.Rejected
                } else {
                    DesktopEngineStartOutcome.Failed(false, "Не удалось закрыть неиспользованный runtime движка.")
                }
            }
            is DesktopProxyConnection.StartOutcome.Failed -> {
                val details = linuxHelperFailureDetails(result.failure)
                DesktopEngineStartOutcome.Failed(
                    result.cleanupComplete,
                    result.message,
                    details?.errorCode,
                    details?.conflictInterface,
                    details?.conflictOwner,
                    details?.handoverManager,
                )
            }
        }
    }
}

internal fun DesktopAppState.connectProxyEngine(
    engineId: String,
    config: String,
    upstreamHosts: List<String>,
    bypassLan: Boolean,
    consentHandover: Boolean = false,
    ipv6Enabled: Boolean = false,
    dnsServerAddress: String = policyDnsServerAddress,
): CompletableFuture<DesktopEngineStartOutcome> {
    val engine = try {
        DesktopProxyEngineFactory.create(engineId)
    } catch (failure: Throwable) {
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(true, failure.message ?: "Движок недоступен в этом desktop-пакете."),
        )
    }
    return connectPolicyProxyEngine(
        engine,
        config,
        upstreamHosts,
        bypassLan,
        engineId.lowercase(),
        consentHandover,
        desktopIpv6EnabledForEngine(ipv6Enabled, engineId),
        dnsServerAddress,
    )
}

internal fun DesktopAppState.startPolicyTargets(
    targets: List<ru.ozero.desktop.engines.singbox.PolicyTunTarget>,
    bypassLan: Boolean,
    consentHandover: Boolean = false,
    ipv6Enabled: Boolean = false,
    dnsServerAddress: String = policyDnsServerAddress,
): CompletableFuture<DesktopEngineStartOutcome> {
    if (!routingEditor.valid) {
        val cleaned = runCatching {
            targets.asReversed().forEach(AutoCloseable::close)
            true
        }.getOrDefault(false)
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                cleaned,
                "Исправьте ошибки правил маршрутизации перед подключением.",
            ),
        )
    }
    val activeEngineId = targets.firstOrNull()?.engineId.orEmpty()
    val additional = try {
        configuredProxyTargetFactories(
            requiredPolicyEngineIds(activeEngineId),
            targets.map(PolicyTunTarget::engineId).toSet(),
            ipv6Enabled,
        )
    } catch (failure: Throwable) {
        val cleaned = runCatching {
            targets.asReversed().forEach(AutoCloseable::close)
            true
        }.getOrDefault(false)
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                cleaned,
                failure.message ?: "Правила требуют target, который нельзя безопасно запустить.",
            ),
        )
    }
    return policyRuntime.startTargets(
        targets = targets,
        bypassLan = bypassLan,
        targetFactories = additional,
        activeEngineId = activeEngineId,
        consentHandover = consentHandover,
        ipv6Enabled = ipv6Enabled,
        dnsServerAddress = dnsServerAddress,
    ).thenApply { result ->
        when (result) {
            DesktopProxyConnection.StartOutcome.Started -> DesktopEngineStartOutcome.Started
            DesktopProxyConnection.StartOutcome.Cancelled -> DesktopEngineStartOutcome.Cancelled
            DesktopProxyConnection.StartOutcome.Rejected -> {
                val closed = runCatching {
                    targets.asReversed().forEach(AutoCloseable::close)
                    true
                }.getOrDefault(false)
                if (closed) {
                    DesktopEngineStartOutcome.Rejected
                } else {
                    DesktopEngineStartOutcome.Failed(false, "Не удалось закрыть неиспользуемый egress target.")
                }
            }
            is DesktopProxyConnection.StartOutcome.Failed -> {
                val details = linuxHelperFailureDetails(result.failure)
                DesktopEngineStartOutcome.Failed(
                    result.cleanupComplete,
                    result.message,
                    details?.errorCode,
                    details?.conflictInterface,
                    details?.conflictOwner,
                    details?.handoverManager,
                )
            }
        }
    }
}

internal val DesktopAppState.switchSessions get() = switchSessionsByOwner.values.toList()
