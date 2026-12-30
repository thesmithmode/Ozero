package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import ru.ozero.desktop.engines.gfvpn.GfVpnRefreshResult
import ru.ozero.desktop.settings.DesktopGfVpnStartPlan
import ru.ozero.desktop.settings.DesktopGfVpnStartFailure
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopEnterpriseVpnEngine
import ru.ozero.desktop.engines.singbox.ImportedXhttpDesktopEngine
import ru.ozero.desktop.engines.singbox.DesktopPolicyEnginePlan
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.PolicyTunTargetProxy
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.runtimeJson
import ru.ozero.desktop.engines.singbox.failPolicyTargetStartup
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails

/** Null address is Android's native auto-selection, not missing configuration. */
internal fun DesktopAppState.operaPolicyInput(): OperaPolicyInput =
    operaPolicyInput(userPreferences.operaAttemptInputs())

internal fun operaPolicyInput(preferences: OperaAttemptInputs): OperaPolicyInput {
    val config = org.json.JSONObject()
        .put("region", preferences.region)
        .put("selection", preferences.selection)
        .put("serverAddress", preferences.serverAddress)
        .toString()
    val hosts = preferences.serverAddress?.let {
        listOf(ru.ozero.desktop.engines.opera.OperaServerAddress.parse(it).ipv4)
    }.orEmpty()
    // In automatic mode the *running* pinned native process supplies the one
    // selected numeric upstream before policy routes can be installed.
    return OperaPolicyInput(config, hosts)
}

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
    try {
        plan.initialRefresh?.let(publishRefresh)
    } catch (failure: Throwable) {
        failPolicyTargetStartup(failure, listOfNotNull(plan.engine as? AutoCloseable))
    }
    PolicyTunTargetProxy.startOwned(plan.engine, plan.configJson, plan.upstreamHosts, GFVPN_ENGINE_ID)
}

private fun DesktopAppState.configuredGfVpnFactory(ipv6Enabled: Boolean): PolicyTunTargetFactory {
    val settings = gfVpnSettings
    // The preflight verifies configuration without reading a remote source or staging binaries.
    gfVpnController.validateStart(settings, ipv6Enabled).getOrThrow()
    return gfVpnPolicyTargetFactory(
        prepare = { gfVpnController.prepareStart(settings, ipv6Enabled).getOrThrow() },
        publishRefresh = { refresh ->
            SwingUtilities.invokeLater { cacheInitialGfVpnRefresh(settings, refresh, ipv6Enabled) }
        },
    )
}

internal fun byeDpiChainPolicyFactory(
    selected: SingboxDesktopProfile,
    byeDpiConfig: String,
    ipv6Enabled: Boolean,
): PolicyTunTargetFactory = PolicyTunTargetFactory("byedpi-singbox") {
    require(selected.upstreamHosts.isNotEmpty()) { "A proxy target must declare upstream bypass endpoints." }
    val tailConfig = selected.runtimeJson(ipv6Enabled)
    val capability = BundledByeDpiRuntime.preflightAvailability()
    check(capability.availableForFullTunnel) { capability.reason }
    var head: BundledByeDpiRuntime? = null
    var tailRuntime: BundledSingboxRuntime? = null
    val chain = try {
        val headRuntime = BundledByeDpiRuntime().also { head = it }
        val singboxRuntime = BundledSingboxRuntime.extract().also { tailRuntime = it }
        val tail = singboxRuntime.createEngine(selected)
        DesktopProxyChainEngine(
            head = headRuntime,
            tail = tail,
            headConfigJson = byeDpiConfig,
            tailConfigJson = tailConfig,
            ownedResources = listOf(singboxRuntime),
        )
    } catch (failure: Throwable) {
        failPolicyTargetStartup(failure, listOfNotNull(tailRuntime, head))
    }
    // The fully constructed chain now owns both engines and the runtime.
    // PolicyTunTargetProxy.startOwned transfers any pending rollback instead of
    // closing a potentially still-owned chain a second time here.
    PolicyTunTargetProxy.startOwned(chain, "", selected.upstreamHosts, "byedpi-singbox")
}

private fun singboxPolicyFactory(
    selected: SingboxDesktopProfile,
    ipv6Enabled: Boolean,
): PolicyTunTargetFactory = PolicyTunTargetFactory("singbox") {
    val config = selected.runtimeJson(ipv6Enabled)
    require(selected.upstreamHosts.isNotEmpty()) { "A proxy target must declare upstream bypass endpoints." }
    val runtime = BundledSingboxRuntime.extract()
    val engine = try {
        OwnedSingboxProxyEngine(runtime, selected)
    } catch (failure: Throwable) {
        failPolicyTargetStartup(failure, listOf(runtime))
    }
    PolicyTunTargetProxy.startOwned(engine, config, selected.upstreamHosts, "singbox")
}

private fun DesktopAppState.masquePolicyFactory(profileJson: String, ipv6Enabled: Boolean): PolicyTunTargetFactory {
    val fields = org.json.JSONObject(profileJson)
    val upstreamHosts = masqueUpstreamHosts(fields, masqueSettings.transport, ipv6Enabled)
    val config = org.json.JSONObject()
        .put("profileJson", profileJson)
        .put("transport", masqueSettings.transport.name)
        .put("ipv6Enabled", ipv6Enabled)
        .toString()
    return PolicyTunTargetFactory("masque") {
        PolicyTunTargetProxy.startOwned(
            DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.MASQUE_ID),
            config,
            upstreamHosts,
            "masque",
        )
    }
}

internal fun DesktopAppState.configuredProxyTargetFactories(
    requiredEngineIds: Set<String>,
    alreadyPreparedEngineIds: Set<String>,
    ipv6Enabled: Boolean,
    consentHandover: Boolean = false,
    warpSlot: ru.ozero.desktop.settings.DesktopWarpProfileSlot? = selectedWarpProfile,
    nativePolicyGroupId: String? = null,
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
    cancellation: DesktopEngineSwitch.Cancellation? = null,
): List<PolicyTunTargetFactory> {
    val configured = configuredProxyEngineIds(warpSlot)
    val needed = DesktopPolicyEnginePlan.additionalTargetIds(
        required = requiredEngineIds,
        alreadyPrepared = alreadyPreparedEngineIds,
        configured = configured,
    ).toSet()
    val factories = buildList {
        addAll(
            configuredLinuxNativeFactories(
                needed, ipv6Enabled, consentHandover, warpSlot, nativePolicyGroupId, handoverIdentity,
            ),
        )
        // Resolve the same subscription wrappers as the primary target before any native runtime
        // is allocated. Never substitute the unwrapped profile for a missing configured hop.
        val selected = if ("singbox" in needed || "byedpi-singbox" in needed) {
            resolveConfiguredSingbox(requireChainConfig = false, attempt = cancellation).getOrThrow().also {
                require(!it.manualOnly) { "Ручной профиль не может быть дополнительным маршрутом." }
            }
        } else {
            null
        }
        if (selected != null && "singbox" in needed) {
            add(singboxPolicyFactory(selected, ipv6Enabled))
        }
        if ("byedpi" in needed) {
            val config = byeDpiSettings.runtimeConfig()
            add(
                PolicyTunTargetFactory("byedpi") {
                    PolicyTunTargetProxy.startOwned(BundledByeDpiRuntime(), config, emptyList(), "byedpi")
                }
            )
        }
        if (selected != null && "byedpi-singbox" in needed && byeDpiCapabilities.availableForFullTunnel) {
            add(byeDpiChainPolicyFactory(selected, byeDpiSettings.runtimeConfig(), ipv6Enabled))
        }
        if ("opera" in needed) {
            val opera = operaPolicyInput(operaInputsForOwner(cancellation) ?: userPreferences.operaAttemptInputs())
            add(
                PolicyTunTargetFactory("opera") {
                    PolicyTunTargetProxy.startOwned(
                        DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.OPERA_ID),
                        opera.configJson,
                        opera.upstreamHosts,
                        "opera",
                    )
                }
            )
        }
        val masqueProfile = masqueSettings.profile
        if (masqueProfile != null && "masque" in needed) {
            add(masquePolicyFactory(masqueProfile.exportJson(), ipv6Enabled))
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
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
    cancellation: DesktopEngineSwitch.Cancellation? = null,
): CompletableFuture<DesktopEngineStartOutcome> {
    val resources = listOfNotNull(engine as? AutoCloseable)
    if (!routingEditor.valid) return rejectInvalidRouting(resources)
    val runtimeConfig = try {
        val nativeSingbox = engine !is DesktopEnterpriseVpnEngine && engine !is ImportedXhttpDesktopEngine
        if (routingEngineId == "singbox" && !ipv6Enabled && nativeSingbox) {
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
            handoverIdentity = handoverIdentity,
            cancellation = cancellation,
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
        handoverIdentity,
        autoStart = cancellation?.protectedAutoStart,
        onCancelledCleanup = { cancellation?.confirmCancelledStartupCleanup() },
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
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
    cancellation: DesktopEngineSwitch.Cancellation? = null,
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
        handoverIdentity,
        cancellation,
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
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
): CompletableFuture<DesktopEngineStartOutcome> {
    if (!routingEditor.valid) return rejectInvalidRouting(targets, cleanupComplete)
    val activeEngineId = targets.firstOrNull()?.engineId.orEmpty()
    val additional = try {
        configuredProxyTargetFactories(
            requiredPolicyEngineIds(activeEngineId),
            targets.map(PolicyTunTarget::engineId).toSet(),
            ipv6Enabled,
            cancellation = cancellation,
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
            handoverIdentity = handoverIdentity,
            ipv6Enabled = ipv6Enabled,
            dnsServerAddress = dnsServerAddress,
            onCancelledCleanup = {
                if (cleanupComplete()) cancellation?.confirmCancelledStartupCleanup()
            },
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
