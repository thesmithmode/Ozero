package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import ru.ozero.desktop.engines.byedpi.shouldUseByeDpiSingboxChain
import ru.ozero.desktop.engines.byedpi.startStandaloneByeDpi
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopSingboxChainConfig
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.warpStartupFailureOutcome
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopLoopbackPorts
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal val DesktopAppState.startIdleDesktopEngine: DesktopEngineStarter get() = {
        engineId,
        consentHandover,
        warpProfileForAttempt
    ->
    if (engineId != DesktopEngineOption.BYEDPI.name && !routingEditor.valid) {
        failedBeforeStart("Исправьте ошибки правил маршрутизации перед подключением.")
    } else {
        when (engineId) {
            DesktopEngineOption.URNETWORK.name -> {
                CompletableFuture.supplyAsync<CompletableFuture<DesktopEngineStartOutcome>> {
                    if (!userPreferences.urNetworkTermsAccepted) {
                        CompletableFuture.completedFuture(
                            DesktopEngineStartOutcome.Failed(
                                true,
                                "Подтвердите условия URnetwork перед Auto-подключением.",
                            ),
                        )
                    } else {
                        try {
                            val target = urNetworkConnection.prepareEgressTarget(termsAccepted = true)
                            urNetworkSnapshot = urNetworkConnection.snapshot()
                            target.exitSignal()?.whenComplete { failure, _ ->
                                if (failure != null) {
                                    SwingUtilities.invokeLater {
                                        profileError =
                                            failure.message
                                                ?: "URnetwork-сеанс завершился неожиданно; " +
                                                "защита маршрутов сохранена."
                                    }
                                }
                            }
                            val policyTarget = PolicyTunTargetBridge.fromUrnetwork(
                                engineId = "urnetwork",
                                target = target,
                                owner = AutoCloseable { urNetworkConnection.disconnect() },
                            )
                            startPolicyTargets(
                                listOf(policyTarget),
                                userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                consentHandover,
                                userPreferences.ipv6Enabled,
                            )
                        } catch (failure: Throwable) {
                            urNetworkSnapshot = urNetworkConnection.snapshot()
                            CompletableFuture.completedFuture(
                                DesktopEngineStartOutcome.Failed(
                                    urNetworkConnection.startupCleanupComplete(),
                                    failure.message ?: "Не удалось безопасно очистить URnetwork-сеанс.",
                                ),
                            )
                        }
                    }
                }.thenCompose { it }
            }
            DesktopEngineOption.WARP.name -> {
                val slot = warpProfileForAttempt
                if (slot == null) {
                    failedBeforeStart("Импортируйте профиль WARP перед подключением.")
                } else {
                    warpConnection.connectEgressOnly(
                        slot.profile,
                        slot.name,
                        consentHandover = consentHandover,
                    ).thenCompose { result ->
                        when (result) {
                            DesktopWarpConnection.StartupAttemptResult.Active -> {
                                val target = warpConnection.egressTarget()
                                if (target == null) {
                                    CompletableFuture.completedFuture(
                                        DesktopEngineStartOutcome.Failed(
                                            false,
                                            "WARP egress interface is not ready; cleanup is retained.",
                                        ),
                                    )
                                } else {
                                    val policyTarget = PolicyTunTargetBridge.fromWarp(
                                        engineId = "warp",
                                        target = target,
                                        owner = AutoCloseable { warpConnection.closeEgressSession() },
                                        isAlive = {
                                            warpConnection.snapshot().state in setOf(
                                                DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                                                DesktopWarpConnection.State.VERIFIED,
                                            )
                                        },
                                    )
                                    startPolicyTargets(
                                        listOf(policyTarget),
                                        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                        consentHandover,
                                        userPreferences.ipv6Enabled,
                                    )
                                }
                            }
                            DesktopWarpConnection.StartupAttemptResult.Cancelled ->
                                CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                            DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete ->
                                CompletableFuture.completedFuture(
                                    warpStartupFailureOutcome(
                                        cleanupComplete = true,
                                        safeError = warpConnection.snapshot().errorMessage,
                                        failure = warpConnection.snapshot().diagnosticFailure,
                                    ),
                                )
                            DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending ->
                                CompletableFuture.completedFuture(
                                    warpStartupFailureOutcome(
                                        cleanupComplete = false,
                                        safeError = warpConnection.snapshot().errorMessage,
                                        failure = warpConnection.snapshot().diagnosticFailure,
                                    ),
                                )
                            DesktopWarpConnection.StartupAttemptResult.NotStarted ->
                                CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
                        }
                    }
                }
            }
            DesktopEngineOption.BYEDPI.name -> {
                if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                    val selected = profile
                    if (!shouldUseByeDpiSingboxChain(selected != null, userPreferences.desktopProxyChainEnabled)) {
                        startStandaloneByeDpi(
                            capabilities = byeDpiCapabilities,
                            settings = byeDpiSettings,
                            bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                            connectRuntime = { id, config, bypassLan, ipv6Enabled ->
                                byeDpiRuntime.connect(id, config, bypassLan, ipv6Enabled)
                            },
                            startupCleanupComplete = { byeDpiRuntime.startupCleanupComplete },
                            failure = { byeDpiRuntime.failure },
                            ipv6Enabled = userPreferences.ipv6Enabled,
                        )
                    } else {
                        val chainProfile = checkNotNull(selected)
                        runCatching { byeDpiSettings.runtimeConfig() }.fold(
                            onSuccess = { byeDpiConfig ->
                                runCatching {
                                    configuredProxyTargetFactories(
                                        requiredPolicyEngineIds("byedpi-singbox"),
                                        setOf("byedpi-singbox", "singbox"),
                                        userPreferences.ipv6Enabled,
                                    )
                                }.fold(
                                    onSuccess = { additionalTargets ->
                                        startByeDpiSingboxChainWithOutcome(
                                            chainProfile,
                                            policyRuntime,
                                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                            byeDpiConfig,
                                            additionalTargets,
                                            consentHandover,
                                            userPreferences.ipv6Enabled,
                                            policyDnsServerAddress,
                                        )
                                    },
                                    onFailure = { failure ->
                                        val message = failure.message ?: "Правила требуют недоступный target."
                                        failedBeforeStart(message)
                                    },
                                )
                            },
                            onFailure = {
                                failedBeforeStart("Параметры ByeDPI некорректны.")
                            },
                        )
                    }
                } else {
                    startStandaloneByeDpi(
                        capabilities = byeDpiCapabilities,
                        settings = byeDpiSettings,
                        bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                        connectRuntime = { id, config, bypassLan, ipv6Enabled ->
                            byeDpiRuntime.connect(id, config, bypassLan, ipv6Enabled)
                        },
                        startupCleanupComplete = { byeDpiRuntime.startupCleanupComplete },
                        failure = { byeDpiRuntime.failure },
                        ipv6Enabled = userPreferences.ipv6Enabled,
                    )
                }
            }
            DesktopEngineOption.SINGBOX.name -> profile?.let { singboxProfile ->
                val wrapperIds = if (selectedSubscriptionProfileId == null) {
                    emptyList()
                } else {
                    userPreferences.singboxChainProfileIds.filterNot { it == selectedSubscriptionProfileId }
                }
                val wrappers = subscriptionGroups.asSequence()
                    .flatMap { it.profiles.asSequence() }
                    .filter { it.id in wrapperIds }
                    .associateBy(DesktopSubscriptionProfile::id)
                if (wrappers.size != wrapperIds.size) {
                    failedBeforeStart("Обновите подписку: один из узлов цепочки больше недоступен.")
                } else {
                    runCatching {
                        wrapperIds.map { wrapperId ->
                            SingboxDesktopProfile.parse(wrappers.getValue(wrapperId).profileJson)
                        }
                    }.fold(
                        onSuccess = { chainProfiles ->
                            val bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN
                            if (userPreferences.desktopProxyChainEnabled) {
                                val composedProfile = runCatching {
                                    SingboxDesktopProfile.parse(
                                        DesktopSingboxChainConfig.build(
                                            singboxProfile.sourceJson,
                                            chainProfiles.map(SingboxDesktopProfile::sourceJson),
                                        ),
                                    )
                                }.getOrElse {
                                    return@fold failedBeforeStart(
                                        "Не удалось собрать цепочку sing-box из выбранных профилей.",
                                    )
                                }
                                val byeDpiConfig = runCatching { byeDpiSettings.runtimeConfig() }.getOrElse {
                                    return@fold failedBeforeStart("Параметры ByeDPI некорректны.")
                                }
                                val additionalTargets = runCatching {
                                    configuredProxyTargetFactories(
                                        requiredPolicyEngineIds("byedpi-singbox"),
                                        setOf("byedpi-singbox", "singbox"),
                                        userPreferences.ipv6Enabled,
                                    )
                                }.getOrElse {
                                    return@fold failedBeforeStart(
                                        it.message ?: "Правила требуют недоступный target."
                                    )
                                }
                                startByeDpiSingboxChainWithOutcome(
                                    composedProfile,
                                    policyRuntime,
                                    bypassLan,
                                    byeDpiConfig,
                                    additionalTargets,
                                    consentHandover,
                                    userPreferences.ipv6Enabled,
                                    policyDnsServerAddress,
                                )
                            } else {
                                val profileWithChain = if (chainProfiles.isEmpty()) {
                                    singboxProfile
                                } else {
                                    runCatching {
                                        SingboxDesktopProfile.parse(
                                            DesktopSingboxChainConfig.build(
                                                singboxProfile.sourceJson,
                                                chainProfiles.map(SingboxDesktopProfile::sourceJson),
                                            ),
                                        )
                                    }.getOrElse {
                                        return@fold failedBeforeStart(
                                            "Не удалось собрать цепочку sing-box из выбранных профилей.",
                                        )
                                    }
                                }
                                runCatching {
                                    val runtime = BundledSingboxRuntime.extract()
                                    val ownedEngine = OwnedSingboxProxyEngine(runtime, profileWithChain)
                                    connectPolicyProxyEngine(
                                        ownedEngine,
                                        profileWithChain.sourceJson,
                                        profileWithChain.upstreamHosts,
                                        bypassLan,
                                        "singbox",
                                        consentHandover,
                                        userPreferences.ipv6Enabled,
                                    )
                                }.getOrElse {
                                    failedBeforeStart(it.message ?: "Не удалось подготовить sing-box runtime.")
                                }
                            }
                        },
                        onFailure = {
                            failedBeforeStart("Не удалось собрать цепочку sing-box из выбранных профилей.")
                        },
                    )
                }
            } ?: failedBeforeStart("Импортируйте профиль sing-box в настройках движка.")
            DesktopEngineOption.FPTN.name -> {
                val token = fptnToken
                val server = selectedFptnServer
                if (token == null || server == null) {
                    failedBeforeStart("Импортируйте токен и выберите сервер FPTN перед подключением.")
                } else {
                    fptnConnection.connectEgressAsync(
                        token,
                        server,
                        fptnSni,
                    ).thenCompose { result ->
                        when (result) {
                            FptnDesktopConnection.StartAttemptResult.ACTIVE -> {
                                val target = fptnConnection.activeEgressTarget()
                                if (target == null) {
                                    CompletableFuture.completedFuture(
                                        DesktopEngineStartOutcome.Failed(
                                            false,
                                            "FPTN egress target is not ready; cleanup is retained.",
                                        ),
                                    )
                                } else {
                                    val policyTarget = PolicyTunTargetBridge.fromFptn(
                                        engineId = "fptn",
                                        target = target,
                                        owner = AutoCloseable { fptnConnection.disconnect() },
                                    )
                                    startPolicyTargets(
                                        listOf(policyTarget),
                                        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                        consentHandover,
                                        userPreferences.ipv6Enabled,
                                    )
                                }
                            }
                            FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP ->
                                CompletableFuture.completedFuture(
                                    DesktopEngineStartOutcome.Failed(true, "Не удалось запустить FPTN."),
                                )
                            FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED ->
                                CompletableFuture.completedFuture(
                                    DesktopEngineStartOutcome.Failed(
                                        false,
                                        "Не удалось очистить FPTN route lease.",
                                    ),
                                )
                            FptnDesktopConnection.StartAttemptResult.CANCELLED ->
                                CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                            FptnDesktopConnection.StartAttemptResult.NOT_STARTED ->
                                CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
                        }
                    }
                }
            }
            DesktopEngineOption.OPERA.name -> {
                userPreferences.operaServerAddress?.let { serverAddress ->
                    val config = org.json.JSONObject()
                        .put("region", userPreferences.operaRegion)
                        .put("selection", userPreferences.operaSelection)
                        .put("serverAddress", serverAddress)
                        .toString()
                    val upstreamHost = serverAddress.substringAfter(',').substringBefore(':')
                    connectProxyEngine(
                        DesktopProxyEngineFactory.OPERA_ID,
                        config,
                        listOf(upstreamHost),
                        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                        consentHandover,
                        userPreferences.ipv6Enabled,
                    )
                } ?: failedBeforeStart("Закрепите сервер Opera перед подключением.")
            }
            DesktopEngineOption.MASQUE.name -> {
                val masqueProfile = masqueSettings.profile
                if (masqueProfile == null) {
                    failedBeforeStart("Зарегистрируйте MASQUE-профиль перед подключением.")
                } else {
                    val profileJson = masqueProfile.exportJson()
                    val profileFields = org.json.JSONObject(profileJson)
                    val upstreamHosts = listOf("endpoint_v4", "endpoint_h2_v4", "endpoint_v6", "endpoint_h2_v6")
                        .mapNotNull { field -> profileFields.optString(field).takeIf(String::isNotBlank) }
                    val config = masqueSettings.engineConfigJson(userPreferences.ipv6Enabled)
                    connectProxyEngine(
                        DesktopProxyEngineFactory.MASQUE_ID,
                        config,
                        upstreamHosts,
                        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                        consentHandover,
                        userPreferences.ipv6Enabled,
                    )
                }
            }
            DesktopEngineOption.MASTERDNS.name -> {
                if (masterDnsConfig.configToml.isBlank() || masterDnsConfig.resolvers.isEmpty()) {
                    failedBeforeStart("Добавьте конфигурацию MasterDNS перед подключением.")
                } else {
                    val upstreamHosts = masterDnsConfig.resolvers.map(::masterDnsResolverHost)
                    val config = org.json.JSONObject()
                        .put("configToml", masterDnsConfig.configToml)
                        .put("resolvers", org.json.JSONArray(masterDnsConfig.resolvers))
                        .put("socksPort", DesktopLoopbackPorts.allocate())
                        .toString()
                    connectProxyEngine(
                        DesktopProxyEngineFactory.MASTER_DNS_ID,
                        config,
                        upstreamHosts,
                        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                        consentHandover,
                        userPreferences.ipv6Enabled,
                    )
                }
            }
            DesktopEngineOption.GFVPN.name -> gfVpnController.prepareStart(gfVpnSettings).fold(
                onSuccess = { plan ->
                    connectPolicyProxyEngine(
                        plan.engine,
                        plan.configJson,
                        plan.upstreamHosts,
                        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                        GFVPN_ENGINE_ID,
                        consentHandover,
                        userPreferences.ipv6Enabled,
                    )
                },
                onFailure = { failedBeforeStart(it.message ?: DesktopGfVpnController.MISSING_NODES_MESSAGE) },
            )
            else -> failedBeforeStart("Для этого движка на ПК ещё не подключён runtime.")
        }
    }
}

internal val DesktopAppState.activeEngineId get() = when {
    proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ->
        proxyConnectionSnapshot.engineId?.uppercase()?.let { id ->
            if (id == "BYEDPI-SINGBOX") DesktopEngineOption.BYEDPI.name else id
        }
    connectionSnapshot.state != DesktopVpnController.State.STOPPED -> DesktopEngineOption.SINGBOX.name
    warpSessionBusy -> DesktopEngineOption.WARP.name
    fptnSnapshot.state != DesktopVpnController.State.STOPPED -> DesktopEngineOption.FPTN.name
    byeDpiState != DesktopVpnController.State.STOPPED -> DesktopEngineOption.BYEDPI.name
    urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED -> DesktopEngineOption.URNETWORK.name
    else -> null
}
