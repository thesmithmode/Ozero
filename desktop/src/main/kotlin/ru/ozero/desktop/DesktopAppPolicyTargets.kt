package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.settings.DesktopGfVpnStartPlan
import ru.ozero.desktop.settings.DesktopGfVpnStartFailure
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyEnginePlan
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.PolicyTunTargetProxy
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.runtimeJson
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails

internal fun masqueUpstreamHosts(
    fields: org.json.JSONObject,
    transport: MasqueTransport,
    ipv6Enabled: Boolean,
): List<String> = buildList {
    if (transport != MasqueTransport.H2) {
        fields.optString("endpoint_v4").takeIf(String::isNotBlank)?.let(::add)
        if (ipv6Enabled) fields.optString("endpoint_v6").takeIf(String::isNotBlank)?.let(::add)
    }
    if (transport != MasqueTransport.H3) {
        // usque uses this address when endpoint_h2_v4 is absent.
        add(fields.optString("endpoint_h2_v4").takeIf(String::isNotBlank) ?: "162.159.198.2")
        if (ipv6Enabled) fields.optString("endpoint_h2_v6").takeIf(String::isNotBlank)?.let(::add)
    }
}.distinctBy { ru.ozero.desktop.vpn.routing.RouteInputs.ip(it).literal }

/** A gfVPN child owns only its loopback SOCKS listener; the policy runner owns system routes. */
internal fun gfVpnPolicyTargetFactory(
    prepare: () -> DesktopGfVpnStartPlan,
    publishRefresh: (GfVpnRefreshResult) -> Unit = {},
): PolicyTunTargetFactory = PolicyTunTargetFactory(GFVPN_ENGINE_ID) {
    val plan = try {
        prepare()
    } catch (failure: DesktopGfVpnStartFailure) {
        publishRefresh(failure.initialRefresh)
        throw failure
    }
    plan.initialRefresh?.let(publishRefresh)
    PolicyTunTargetProxy.start(plan.engine, plan.configJson, plan.upstreamHosts, GFVPN_ENGINE_ID)
}

private fun DesktopAppState.configuredGfVpnFactory(ipv6Enabled: Boolean): PolicyTunTargetFactory {
    val settings = gfVpnSettings
    // The preflight verifies configuration without reading a remote source or staging binaries.
    gfVpnController.validateStart(settings).getOrThrow()
    return gfVpnPolicyTargetFactory(
        prepare = { gfVpnController.prepareStart(settings, ipv6Enabled).getOrThrow() },
        publishRefresh = { refresh ->
            SwingUtilities.invokeLater { cacheInitialGfVpnRefresh(settings, refresh, ipv6Enabled) }
        },
    )
}

internal fun DesktopAppState.configuredProxyTargetFactories(
    requiredEngineIds: Set<String>,
    alreadyPreparedEngineIds: Set<String>,
    ipv6Enabled: Boolean,
    consentHandover: Boolean = false,
    warpSlot: ru.ozero.desktop.settings.DesktopWarpProfileSlot? = selectedWarpProfile,
): List<PolicyTunTargetFactory> {
    val configured = configuredProxyEngineIds(warpSlot)
    val needed = DesktopPolicyEnginePlan.additionalTargetIds(
        required = requiredEngineIds,
        alreadyPrepared = alreadyPreparedEngineIds,
        configured = configured,
    ).toSet()
    val factories = buildList {
        addAll(configuredLinuxNativeFactories(needed, ipv6Enabled, consentHandover, warpSlot))
        // Resolve the same subscription wrappers as the primary target before any native runtime
        // is allocated. Never substitute the unwrapped profile for a missing configured hop.
        val selected = if ("singbox" in needed || "byedpi-singbox" in needed) {
            resolveConfiguredSingbox(requireChainConfig = false).getOrThrow()
        } else {
            null
        }
        if (selected != null && "singbox" in needed) {
            add(
                PolicyTunTargetFactory("singbox") {
                    val config = selected.runtimeJson(ipv6Enabled)
                    val runtime = BundledSingboxRuntime.extract()
                    val engine = OwnedSingboxProxyEngine(runtime, selected)
                    PolicyTunTargetProxy.start(engine, config, selected.upstreamHosts, "singbox")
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
                        val tailConfig = selected.runtimeJson(ipv6Enabled)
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
                            tailConfigJson = tailConfig,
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
            val upstreamHosts = masqueUpstreamHosts(fields, masqueSettings.transport, ipv6Enabled)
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
        if (GFVPN_ENGINE_ID in needed) add(configuredGfVpnFactory(ipv6Enabled))
    }
    val available = factories.map(PolicyTunTargetFactory::engineId).toSet()
    val missing = needed - available
    require(missing.isEmpty()) {
        "Routing policy references unavailable live targets: ${missing.sorted().joinToString()}. " +
            "Configure the referenced engine before connecting."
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
    val resources = listOfNotNull(engine as? AutoCloseable)
    if (!routingEditor.valid) return rejectInvalidRouting(resources)
    val runtimeConfig = try {
        if (routingEngineId == "singbox" && !ipv6Enabled) {
            SingboxDesktopProfile.parse(config).runtimeJson(false)
        } else {
            config
        }
    } catch (failure: Throwable) {
        val closed = closeUnusedResources(resources)
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(closed, failure.message ?: "Не удалось подготовить профиль sing-box."),
        )
    }
    val additional = try {
        configuredProxyTargetFactories(
            requiredPolicyEngineIds(routingEngineId),
            setOf(routingEngineId),
            ipv6Enabled,
            consentHandover = consentHandover,
        )
    } catch (failure: Throwable) {
        val closed = closeUnusedResources(resources)
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                closed,
                failure.message ?: "Правила требуют target, который нельзя безопасно запустить.",
            ),
        )
    }
    return policyRuntime.connectWithOutcome(
        engine,
        runtimeConfig,
        upstreamHosts,
        bypassLan,
        routingEngineId,
        additional,
        consentHandover,
        ipv6Enabled,
        dnsServerAddress,
    ).thenApply { result ->
        result.toPolicyOutcome(resources, "Не удалось закрыть неиспользованный runtime движка.")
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
    cancellation: DesktopEngineSwitch.Cancellation? = null,
    cleanupComplete: () -> Boolean = { true },
): CompletableFuture<DesktopEngineStartOutcome> {
    if (!routingEditor.valid) return rejectInvalidRouting(targets, cleanupComplete)
    val activeEngineId = targets.firstOrNull()?.engineId.orEmpty()
    val additional = try {
        configuredProxyTargetFactories(
            requiredPolicyEngineIds(activeEngineId),
            targets.map(PolicyTunTarget::engineId).toSet(),
            ipv6Enabled,
        )
    } catch (failure: Throwable) {
        val cleaned = closeUnusedResources(targets)
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                cleaned && cleanupComplete(),
                failure.message ?: "Правила требуют target, который нельзя безопасно запустить.",
            ),
        )
    }
    return startPreparedDesktopTargets(cancellation, targets, cleanupComplete) {
        policyRuntime.startTargets(
            targets = targets,
            bypassLan = bypassLan,
            targetFactories = additional,
            activeEngineId = activeEngineId,
            consentHandover = consentHandover,
            ipv6Enabled = ipv6Enabled,
            dnsServerAddress = dnsServerAddress,
        )
    }
}

private fun rejectInvalidRouting(
    resources: List<AutoCloseable>,
    cleanupComplete: () -> Boolean = { true },
): CompletableFuture<DesktopEngineStartOutcome> =
    CompletableFuture.completedFuture(
        DesktopEngineStartOutcome.Failed(
            closeUnusedResources(resources) && cleanupComplete(),
            "Исправьте ошибки правил маршрутизации перед подключением.",
        ),
    )

internal fun closeUnusedResources(resources: List<AutoCloseable>): Boolean {
    var complete = true
    for (resource in resources.asReversed()) {
        runCatching { resource.close() }.onFailure { complete = false }
    }
    return complete
}

internal fun DesktopProxyConnection.StartOutcome.toPolicyOutcome(
    resources: List<AutoCloseable>,
    cleanupError: String,
): DesktopEngineStartOutcome = when (this) {
    DesktopProxyConnection.StartOutcome.Started -> DesktopEngineStartOutcome.Started
    DesktopProxyConnection.StartOutcome.Cancelled -> DesktopEngineStartOutcome.Cancelled
    DesktopProxyConnection.StartOutcome.Rejected -> {
        if (closeUnusedResources(resources)) {
            DesktopEngineStartOutcome.Rejected
        } else {
            DesktopEngineStartOutcome.Failed(false, cleanupError)
        }
    }
    is DesktopProxyConnection.StartOutcome.Failed -> {
        val details = linuxHelperFailureDetails(failure)
        DesktopEngineStartOutcome.Failed(
            cleanupComplete,
            message,
            details?.errorCode,
            details?.conflictInterface,
            details?.conflictOwner,
            details?.handoverManager,
        )
    }
}

internal val DesktopAppState.switchSessions get() = switchSessionsByOwner.values.toList()
