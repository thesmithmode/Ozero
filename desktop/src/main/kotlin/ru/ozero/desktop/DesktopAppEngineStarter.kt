package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import ru.ozero.desktop.engines.byedpi.shouldUseByeDpiSingboxChain
import ru.ozero.desktop.engines.byedpi.startStandaloneByeDpi
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopSingboxChainConfig
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.tgwss.TelegramWssRuntime
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.warpStartupFailureOutcome
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

private const val FPTN_SETUP = "Импортируйте токен и выберите сервер FPTN перед подключением."
private const val OPERA_SETUP = "Закрепите сервер Opera перед подключением."
private const val MASQUE_SETUP = "Зарегистрируйте MASQUE-профиль перед подключением."
private const val SINGBOX_SETUP = "Импортируйте профиль sing-box в настройках движка."
private const val BYEDPI_CONFIG = "Параметры ByeDPI некорректны."
private const val URNETWORK_TERMS = "Подтвердите условия URnetwork перед Auto-подключением."

/** Standalone ByeDPI has no policy classifier or configurable tunnel DNS. */
internal fun standaloneByeDpiPolicyFailure(config: RoutingConfig, bypassLan: Boolean): String? = when {
    config.enabledGroups.isNotEmpty() ||
        config.finalAction != RoutingGroupAction.Auto ||
        config.dnsProvider != DnsProvider.ENGINE ->
        "Полный туннель ByeDPI требует DNS движка и изменения правил. " +
            "Чтобы сохранить правила, включите цепочку с профилем sing-box."
    bypassLan && !config.privateDirect ->
        "Обход локальной сети несовместим с запретом прямого доступа к ней."
    else -> null
}

internal fun DesktopAppState.desktopRoutingSetupFailure(engineId: String): String? {
    if (!routingEditor.valid) return "Исправьте ошибки правил маршрутизации перед подключением."
    val linux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
    val missingChainProfile = userPreferences.desktopProxyChainEnabled && profile == null
    if (engineId == DesktopEngineOption.BYEDPI.name && linux && missingChainProfile) {
        return SINGBOX_SETUP
    }
    val chained = linux &&
        shouldUseByeDpiSingboxChain(profile != null, userPreferences.desktopProxyChainEnabled)
    if (engineId != DesktopEngineOption.BYEDPI.name || chained) return null
    return standaloneByeDpiPolicyFailure(
        routingEditor.config,
        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
    )
}

internal fun requiresDesktopSystemVpn(
    engineId: String,
    expectedPolicyEngineId: String?,
    linux: Boolean,
    byeDpiFullTunnelAvailable: Boolean,
): Boolean = expectedPolicyEngineId != null ||
    (
        engineId == DesktopEngineOption.BYEDPI.name &&
            linux &&
            byeDpiFullTunnelAvailable
        )

internal fun DesktopAppState.karingStartupSetupFailure(engineId: String): String? = when (engineId) {
    DesktopEngineOption.FPTN.name -> FPTN_SETUP.takeIf { fptnToken == null || selectedFptnServer == null }
    DesktopEngineOption.OPERA.name -> OPERA_SETUP.takeIf { userPreferences.operaServerAddress == null }
    DesktopEngineOption.MASQUE.name -> MASQUE_SETUP.takeIf { masqueSettings.profile == null }
    DesktopEngineOption.GFVPN.name -> gfVpnController.validateStart(gfVpnSettings).exceptionOrNull()?.let {
        it.message ?: DesktopGfVpnController.MISSING_NODES_MESSAGE
    }
    DesktopEngineOption.URNETWORK.name -> URNETWORK_TERMS.takeIf { !userPreferences.urNetworkTermsAccepted }
    DesktopEngineOption.SINGBOX.name -> resolveConfiguredSingbox().exceptionOrNull()?.let {
        it.message ?: SINGBOX_SETUP
    }
    DesktopEngineOption.BYEDPI.name -> {
        val chainRequested = System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
            userPreferences.desktopProxyChainEnabled
        if (chainRequested) {
            resolveConfiguredSingbox().exceptionOrNull()?.let { it.message ?: SINGBOX_SETUP }
                ?: runCatching { byeDpiSettings.runtimeConfig() }.exceptionOrNull()?.let { BYEDPI_CONFIG }
        } else if (!byeDpiCapabilities.availableForFullTunnel) {
            byeDpiCapabilities.reason
        } else {
            runCatching { byeDpiSettings.runtimeConfig() }.exceptionOrNull()?.let { BYEDPI_CONFIG }
        }
    }
    else -> null
}

internal fun DesktopAppState.karingPolicySetupFailure(engineId: String): String? = runCatching {
    configuredProxyTargetFactories(requiredPolicyEngineIds(engineId), setOf(engineId), userPreferences.ipv6Enabled)
}.exceptionOrNull()?.let { it.message ?: "Не удалось проверить конфигурацию маршрутизации." }

internal val DesktopAppState.startIdleDesktopEngine: DesktopEngineStarter get() = { engineId, consent, profile ->
    startIdleDesktopEngineAttempt(engineId, consent, profile, null)
}

internal fun startPreparedDesktopTarget(
    cancellation: DesktopEngineSwitch.Cancellation?,
    target: AutoCloseable,
    cleanupComplete: () -> Boolean = { true },
    start: () -> CompletableFuture<DesktopProxyConnection.StartOutcome>,
): CompletableFuture<DesktopEngineStartOutcome> =
    startPreparedDesktopTargets(cancellation, listOf(target), cleanupComplete, start)

internal fun startPreparedDesktopTargets(
    cancellation: DesktopEngineSwitch.Cancellation?,
    targets: List<AutoCloseable>,
    cleanupComplete: () -> Boolean = { true },
    start: () -> CompletableFuture<DesktopProxyConnection.StartOutcome>,
): CompletableFuture<DesktopEngineStartOutcome> {
    val registered = if (cancellation == null) start() else cancellation.whileActive(start)
    if (registered != null) {
        return registered.thenApply {
            val outcome = it.toPolicyOutcome(targets, "Не удалось закрыть неиспользуемый egress target.")
            if (outcome == DesktopEngineStartOutcome.Rejected && !cleanupComplete()) {
                DesktopEngineStartOutcome.Failed(false, "Не удалось очистить отменённое подключение.")
            } else {
                outcome
            }
        }
    }
    return CompletableFuture.completedFuture(
        if (closeUnusedResources(targets) && cleanupComplete()) {
            DesktopEngineStartOutcome.Cancelled
        } else {
            DesktopEngineStartOutcome.Failed(false, "Не удалось очистить отменённое подключение.")
        },
    )
}

private fun DesktopAppState.startPreparedPolicyTarget(
    cancellation: DesktopEngineSwitch.Cancellation?,
    target: PolicyTunTarget,
    consentHandover: Boolean,
    ipv6Enabled: Boolean,
    cleanupComplete: () -> Boolean = { true },
): CompletableFuture<DesktopEngineStartOutcome> = startPolicyTargets(
    targets = listOf(target),
    bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
    consentHandover = consentHandover,
    ipv6Enabled = ipv6Enabled,
    cancellation = cancellation,
    cleanupComplete = cleanupComplete,
)

internal fun DesktopAppState.startIdleDesktopEngineAttempt(
    engineId: String,
    consentHandover: Boolean,
    warpProfileForAttempt: DesktopWarpProfileSlot?,
    cancellation: DesktopEngineSwitch.Cancellation?,
): CompletableFuture<DesktopEngineStartOutcome> {
    val routingFailure = desktopRoutingSetupFailure(engineId)
    return if (routingFailure != null) {
        failedBeforeStart(routingFailure)
    } else {
        when (engineId) {
            DesktopEngineOption.URNETWORK.name -> {
                CompletableFuture.supplyAsync<CompletableFuture<DesktopEngineStartOutcome>> {
                    val worker = Thread.currentThread()
                    if (cancellation?.isCancelled == true) {
                        CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                    } else if (!userPreferences.urNetworkTermsAccepted) {
                        CompletableFuture.completedFuture(
                            DesktopEngineStartOutcome.Failed(
                                true,
                                URNETWORK_TERMS,
                            ),
                        )
                    } else if (cancellation != null && !cancellation.onCancel { worker.interrupt() }) {
                        CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                    } else {
                        var prepared = false
                        try {
                            val ipv6Enabled = userPreferences.ipv6Enabled
                            val target = urNetworkConnection.prepareEgressTarget(
                                termsAccepted = true,
                                ipv6Enabled = ipv6Enabled,
                            )
                            prepared = true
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
                                owner = AutoCloseable {
                                    try {
                                        urNetworkConnection.disconnect()
                                    } finally {
                                        urNetworkSnapshot = urNetworkConnection.snapshot()
                                    }
                                },
                            )
                            startPreparedPolicyTarget(cancellation, policyTarget, consentHandover, ipv6Enabled)
                        } catch (failure: Throwable) {
                            val cleaned = if (prepared) {
                                urNetworkConnection.stopAndClose()
                            } else {
                                urNetworkConnection.startupCleanupComplete()
                            }
                            urNetworkSnapshot = urNetworkConnection.snapshot()
                            CompletableFuture.completedFuture(
                                if (cancellation?.isCancelled == true && cleaned) {
                                    DesktopEngineStartOutcome.Cancelled
                                } else {
                                    DesktopEngineStartOutcome.Failed(
                                        cleaned,
                                        failure.message ?: "Не удалось безопасно очистить URnetwork-сеанс.",
                                    )
                                },
                            )
                        } finally {
                            cancellation?.clearCancelCallback()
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
                        ipv6Enabled = userPreferences.ipv6Enabled,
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
                                    startPreparedPolicyTarget(
                                        cancellation, policyTarget, consentHandover, userPreferences.ipv6Enabled,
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
            DesktopEngineOption.TGWSS.name -> {
                val slot = warpProfileForAttempt
                if (!DesktopEngineReadiness().isSupported(engineId)) {
                    failedBeforeStart(DESKTOP_TGWSS_BLOCKER_UI)
                } else if (slot == null) {
                    failedBeforeStart("Импортируйте профиль WARP перед подключением.")
                } else {
                    telegramWssRuntime.start(
                        slot.profile, slot.name, consentHandover, userPreferences.ipv6Enabled,
                    ).thenApply { result ->
                        when (result) {
                            TelegramWssRuntime.Result.Active -> DesktopEngineStartOutcome.Started
                            TelegramWssRuntime.Result.Cancelled -> DesktopEngineStartOutcome.Cancelled
                            TelegramWssRuntime.Result.Rejected -> DesktopEngineStartOutcome.Rejected
                            is TelegramWssRuntime.Result.Failed -> DesktopEngineStartOutcome.Failed(
                                result.cleanupComplete, "Не удалось запустить Telegram WSS.",
                            )
                        }
                    }
                }
            }
            DesktopEngineOption.BYEDPI.name -> {
                if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
                    userPreferences.desktopProxyChainEnabled
                ) {
                    resolveConfiguredSingbox().fold(
                        onSuccess = { startConfiguredByeDpiChain(it, consentHandover) },
                        onFailure = { failedBeforeStart(it.message ?: SINGBOX_SETUP) },
                    )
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
            DesktopEngineOption.SINGBOX.name -> startConfiguredSingbox(consentHandover)
            DesktopEngineOption.FPTN.name -> {
                val token = fptnToken
                val server = selectedFptnServer
                if (token == null || server == null) {
                    failedBeforeStart(FPTN_SETUP)
                } else {
                    fptnConnection.connectEgressAsync(
                        token,
                        server,
                        fptnSni,
                    ).thenComposeAsync { result ->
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
                                        owner = AutoCloseable { check(fptnConnection.disconnectAndWait()) },
                                    )
                                    startPreparedPolicyTarget(
                                        cancellation,
                                        policyTarget,
                                        consentHandover,
                                        userPreferences.ipv6Enabled,
                                        cleanupComplete = {
                                            fptnConnection.snapshot().state == DesktopVpnController.State.STOPPED
                                        },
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
                } ?: failedBeforeStart(OPERA_SETUP)
            }
            DesktopEngineOption.MASQUE.name -> {
                val masqueProfile = masqueSettings.profile
                if (masqueProfile == null) {
                    failedBeforeStart(MASQUE_SETUP)
                } else {
                    val profileJson = masqueProfile.exportJson()
                    val profileFields = org.json.JSONObject(profileJson)
                    val upstreamHosts = masqueUpstreamHosts(
                        profileFields, masqueSettings.transport, userPreferences.ipv6Enabled,
                    )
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
            DesktopEngineOption.GFVPN.name -> startGfVpnEngine(consentHandover)
            else -> failedBeforeStart("Для этого движка на ПК ещё не подключён runtime.")
        }
    }
}

private fun DesktopAppState.startConfiguredByeDpiChain(
    selected: SingboxDesktopProfile,
    consentHandover: Boolean,
): CompletableFuture<DesktopEngineStartOutcome> {
    val config = runCatching { byeDpiSettings.runtimeConfig() }.getOrElse {
        return failedBeforeStart(BYEDPI_CONFIG)
    }
    val additionalTargets = runCatching {
        configuredProxyTargetFactories(
            requiredPolicyEngineIds("byedpi-singbox"),
            setOf("byedpi-singbox"),
            userPreferences.ipv6Enabled,
        )
    }.getOrElse {
        return failedBeforeStart(it.message ?: "Правила требуют недоступный target.")
    }
    return startByeDpiSingboxChainWithOutcome(
        selected,
        policyRuntime,
        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
        config,
        additionalTargets,
        consentHandover,
        userPreferences.ipv6Enabled,
        policyDnsServerAddress,
    )
}

internal fun DesktopAppState.resolveConfiguredSingbox(): Result<SingboxDesktopProfile> = runCatching {
    val selected = checkNotNull(profile) { SINGBOX_SETUP }
    val selectedId = selectedSubscriptionProfileId
    val wrapperIds = if (selectedId == null) {
        emptyList()
    } else {
        userPreferences.singboxChainProfileIds.filterNot { it == selectedId }
    }
    val wrappers = subscriptionGroups.asSequence()
        .flatMap { it.profiles.asSequence() }
        .filter { it.id in wrapperIds }
        .associateBy(DesktopSubscriptionProfile::id)
    check(wrappers.size == wrapperIds.size) { "Обновите подписку: один из узлов цепочки больше недоступен." }

    val useByeDpi = userPreferences.desktopProxyChainEnabled
    if (useByeDpi || wrapperIds.isNotEmpty()) {
        runCatching {
            val sources = wrapperIds.map { SingboxDesktopProfile.parse(wrappers.getValue(it).profileJson).sourceJson }
            SingboxDesktopProfile.parse(DesktopSingboxChainConfig.build(selected.sourceJson, sources))
        }.getOrElse { throw IllegalArgumentException("Не удалось собрать цепочку sing-box из выбранных профилей.", it) }
    } else {
        selected
    }
}

private fun DesktopAppState.startConfiguredSingbox(
    consentHandover: Boolean,
): CompletableFuture<DesktopEngineStartOutcome> {
    val composed = resolveConfiguredSingbox().getOrElse {
        return failedBeforeStart(it.message ?: SINGBOX_SETUP)
    }
    if (userPreferences.desktopProxyChainEnabled) return startConfiguredByeDpiChain(composed, consentHandover)
    val runtime = runCatching { BundledSingboxRuntime.extract() }.getOrElse {
        return failedBeforeStart(it.message ?: "Не удалось подготовить sing-box runtime.")
    }
    val ownedEngine = try {
        OwnedSingboxProxyEngine(runtime, composed)
    } catch (failure: Throwable) {
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                closeUnusedResources(listOf(runtime)),
                failure.message ?: "Не удалось подготовить sing-box runtime.",
            ),
        )
    }
    // Once handed to the policy runtime, a thrown start has unknown cleanup status.
    return connectPolicyProxyEngine(
        ownedEngine,
        composed.sourceJson,
        composed.upstreamHosts,
        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
        "singbox",
        consentHandover,
        userPreferences.ipv6Enabled,
    )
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
