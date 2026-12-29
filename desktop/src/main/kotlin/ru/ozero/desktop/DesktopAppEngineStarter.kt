package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments
import ru.ozero.desktop.engines.byedpi.startStandaloneByeDpi
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopEnterpriseVpnEngine
import ru.ozero.desktop.engines.singbox.DesktopSingboxChainConfig
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.warpStartupFailureOutcome
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopGfVpnController
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.nativeStartupFailureOutcome
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.routing.RoutingHostname
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction

private const val FPTN_SETUP = "Импортируйте токен и выберите сервер FPTN перед подключением."
private const val MASQUE_SETUP = "Зарегистрируйте MASQUE-профиль перед подключением."
private const val SINGBOX_SETUP = "Импортируйте профиль sing-box в настройках движка."
private const val BYEDPI_CONFIG = "Параметры ByeDPI некорректны."
internal const val LAN_BYPASS_CONFLICT = "Обход локальной сети несовместим с запретом прямого доступа к ней."

private fun invalidLanBypass(config: RoutingConfig, bypassLan: Boolean): Boolean =
    bypassLan && !config.privateDirect

internal fun invalidLinuxPolicyLanBypass(config: RoutingConfig, bypassLan: Boolean): Boolean =
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) && invalidLanBypass(config, bypassLan)

/** The legacy HEV fast path cannot apply custom routing or DNS. */
internal fun requiresStandaloneByeDpiPolicy(config: RoutingConfig): Boolean =
    config.enabledGroups.isNotEmpty() ||
        config.finalAction != RoutingGroupAction.Auto ||
        config.dnsProvider != DnsProvider.ENGINE

internal fun DesktopAppState.usesLinuxStandaloneByeDpiPolicy(): Boolean =
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
        byeDpiCapabilities.availableForFullTunnel &&
        preferStandaloneByeDpiPolicy(routingEditor.config, runCatching { byeDpiSettings.effectiveArgs() }.getOrNull())

internal fun standaloneByeDpiPolicyFailure(
    config: RoutingConfig,
    bypassLan: Boolean,
    customDns: Boolean = false,
): String? = when {
    customDns || requiresStandaloneByeDpiPolicy(config) ->
        "Полный туннель ByeDPI требует DNS движка и изменения правил. " +
            "Чтобы сохранить правила, включите цепочку с профилем sing-box."
    invalidLanBypass(config, bypassLan) -> LAN_BYPASS_CONFLICT
    else -> null
}

internal fun markedByeDpiPolicySetupFailure(config: RoutingConfig, bypassLan: Boolean, args: String): String? {
    if (invalidLanBypass(config, bypassLan)) return LAN_BYPASS_CONFLICT
    val options = ByeDpiDesktopArguments.parse(args) ?: return BYEDPI_CONFIG
    if (config.dnsProvider == DnsProvider.ENGINE && ("-U" in options || "--no-udp" in options)) {
        return "ByeDPI отключает UDP. Выберите защищённый DNS-over-HTTPS или разрешите UDP в параметрах ByeDPI."
    }
    return null
}

internal fun DesktopAppState.desktopRoutingSetupFailure(
    engineId: String,
    warpSlot: DesktopWarpProfileSlot? = selectedWarpProfile,
): String? {
    if (!routingEditor.valid) return "Исправьте ошибки правил маршрутизации перед подключением."
    if (invalidWindowsLanBypass() ||
        invalidLinuxPolicyLanBypass(
            routingEditor.config, userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
        )
    ) {
        return LAN_BYPASS_CONFLICT
    }
    val primary = desktopPolicyEngineIdForAttempt(engineId) ?: engineId.lowercase()
    if (primary == "tgwss" || "tgwss" in requiredPolicyEngineIds(primary)) {
        return DesktopStrings.get("desktop_removed_engine", DesktopStrings.resolveTag(userPreferences.languageTag))
    }
    val byeDpiFailure = if (engineId != DesktopEngineOption.BYEDPI.name) {
        null
    } else if (usesLinuxStandaloneByeDpiPolicy()) {
        markedByeDpiPolicySetupFailure(
            routingEditor.config,
            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
            runCatching { byeDpiSettings.effectiveArgs() }.getOrNull() ?: return BYEDPI_CONFIG,
        )
    } else {
        standaloneByeDpiPolicyFailure(
            routingEditor.config,
            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
            customDns = byeDpiSettings.dnsServers.isNotEmpty(),
        )
    }
    return byeDpiFailure ?: windowsWarpRoutingFailure(engineId, warpSlot)
}

internal fun requiresDesktopSystemVpn(
    engineId: String,
    expectedPolicyEngineId: String?,
    linux: Boolean,
    byeDpiFullTunnelAvailable: Boolean,
    windowsStandaloneWarp: Boolean = false,
): Boolean = expectedPolicyEngineId != null ||
    windowsStandaloneWarp ||
    (
        engineId == DesktopEngineOption.BYEDPI.name &&
            linux &&
            byeDpiFullTunnelAvailable
        )

internal fun DesktopAppState.karingStartupSetupFailure(engineId: String): String? = when (engineId) {
    DesktopEngineOption.WARP.name -> windowsWarpRoutingFailure(engineId, selectedWarpProfile)
    DesktopEngineOption.FPTN.name -> FPTN_SETUP.takeIf { fptnToken == null || selectedFptnServer == null }
    DesktopEngineOption.MASQUE.name -> MASQUE_SETUP.takeIf { masqueSettings.profile == null }
    DesktopEngineOption.GFVPN.name -> gfVpnController.validateStart(gfVpnSettings, userPreferences.ipv6Enabled)
        .exceptionOrNull()?.let {
            it.message ?: DesktopGfVpnController.MISSING_NODES_MESSAGE
        }
    DesktopEngineOption.SINGBOX.name -> resolveConfiguredSingbox().exceptionOrNull()?.let {
        it.publicStartupReason(SINGBOX_SETUP)
    } ?: if (userPreferences.desktopProxyChainEnabled) byeDpiSetupFailure() else null
    DesktopEngineOption.BYEDPI.name -> byeDpiSetupFailure()
    else -> null
}

private fun DesktopAppState.byeDpiSetupFailure(): String? =
    if (!byeDpiCapabilities.availableForFullTunnel) {
        byeDpiCapabilities.reason
    } else {
        runCatching { byeDpiSettings.runtimeConfig() }.exceptionOrNull()?.let { BYEDPI_CONFIG }
    }

internal fun DesktopAppState.karingPolicySetupFailure(engineId: String): String? = runCatching {
    val required = requiredPolicyEngineIds(engineId)
    require("tgwss" !in required) {
        DesktopStrings.get("desktop_removed_engine", DesktopStrings.resolveTag(userPreferences.languageTag))
    }
    configuredProxyTargetFactories(required, setOf(engineId), userPreferences.ipv6Enabled)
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
            cleanedStartupCancellation(cancellation)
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
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
): CompletableFuture<DesktopEngineStartOutcome> = startPolicyTargets(
    targets = listOf(target),
    bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
    consentHandover = consentHandover,
    ipv6Enabled = ipv6Enabled,
    cancellation = cancellation,
    cleanupComplete = cleanupComplete,
    handoverIdentity = handoverIdentity,
)

internal fun DesktopAppState.desktopPolicyEngineIdForAttempt(engineId: String): String? =
    DesktopEngineSessionVerifier.policyEngineIdForAttempt(
        attemptedEngineId = engineId,
        singboxUsesByeDpiChain = engineId == DesktopEngineOption.SINGBOX.name &&
            userPreferences.desktopProxyChainEnabled,
        standaloneByeDpiPolicySupported = engineId == DesktopEngineOption.BYEDPI.name &&
            usesLinuxStandaloneByeDpiPolicy(),
    ).takeUnless { isWindowsStandaloneWarpAttempt(engineId) }

internal fun DesktopAppState.startIdleDesktopEngineAttempt(
    engineId: String,
    consentHandover: Boolean,
    warpProfileForAttempt: DesktopWarpProfileSlot?,
    cancellation: DesktopEngineSwitch.Cancellation?,
    handoverRoute: DesktopVpnRouteOwner? = null,
    operaInputs: OperaAttemptInputs? = null,
): CompletableFuture<DesktopEngineStartOutcome> {
    val handoverFailure = if (consentHandover && requiresManualPolicyHandover(engineId, handoverRoute)) {
        "Правила маршрутизации изменились. Отключите конфликтующий VPN вручную и повторите подключение."
    } else {
        null
    }
    val handoverIdentity = handoverRoute?.let { route ->
        route.handoverManager?.let { manager ->
            route.interfaceIndex?.let { index ->
                LinuxRouteHandoverIdentity(route.interfaceName, index, manager)
            }
        }
    }
    val routingFailure = handoverFailure ?: desktopRoutingSetupFailure(engineId, warpProfileForAttempt)
    if (routingFailure != null) return failedBeforeStart(routingFailure)
    if (isLinuxNativePolicyEngine(engineId) &&
        requiredPolicyEngineIds(engineId.lowercase()).count { it in LINUX_NATIVE_POLICY_ENGINES } > 1
    ) {
        return startLinuxNativePolicy(
            engineId, consentHandover, warpProfileForAttempt, cancellation, handoverIdentity,
        )
    }
    return startSingleDesktopEngine(
        engineId, consentHandover, warpProfileForAttempt, cancellation, handoverRoute, operaInputs,
    )
}

private fun DesktopAppState.startSingleDesktopEngine(
    engineId: String,
    consentHandover: Boolean,
    warpProfileForAttempt: DesktopWarpProfileSlot?,
    cancellation: DesktopEngineSwitch.Cancellation?,
    handoverRoute: DesktopVpnRouteOwner?,
    operaInputs: OperaAttemptInputs?,
): CompletableFuture<DesktopEngineStartOutcome> = when (engineId) {
    DesktopEngineOption.URNETWORK.name -> startUrnetworkEngine(consentHandover, cancellation)
    DesktopEngineOption.WARP.name ->
        startWarpEngine(consentHandover, warpProfileForAttempt, cancellation, handoverRoute)
    DesktopEngineOption.BYEDPI.name -> {
        if (usesLinuxStandaloneByeDpiPolicy()) {
            startMarkedByeDpiPolicy(consentHandover, cancellation)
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
    DesktopEngineOption.SINGBOX.name -> startConfiguredSingbox(consentHandover, handoverRoute, cancellation)
    DesktopEngineOption.FPTN.name -> startFptnEngine(consentHandover, cancellation)
    DesktopEngineOption.OPERA.name -> {
        val inputs = operaInputs ?: userPreferences.operaAttemptInputs()
        val opera = operaPolicyInput(inputs)
        connectProxyEngine(
            DesktopProxyEngineFactory.OPERA_ID,
            opera.configJson,
            opera.upstreamHosts,
            inputs.bypassLan,
            consentHandover,
            inputs.ipv6Enabled,
            handoverIdentity = handoverRoute?.let(::desktopLinuxHandoverIdentity),
            cancellation = cancellation,
        )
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
                handoverIdentity = handoverRoute?.let(::desktopLinuxHandoverIdentity),
                cancellation = cancellation,
            )
        }
    }
    DesktopEngineOption.GFVPN.name -> startGfVpnEngine(consentHandover, cancellation, handoverRoute)
    else -> failedBeforeStart("Для этого движка на ПК ещё не подключён runtime.")
}

private fun DesktopAppState.startUrnetworkEngine(
    consentHandover: Boolean,
    cancellation: DesktopEngineSwitch.Cancellation?,
): CompletableFuture<DesktopEngineStartOutcome> {
    return CompletableFuture.supplyAsync<CompletableFuture<DesktopEngineStartOutcome>>({
        val worker = Thread.currentThread()
        if (cancellation?.isCancelled == true) {
            CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
        } else if (cancellation != null && !cancellation.onCancel { worker.interrupt() }) {
            CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
        } else {
            var prepared = false
            try {
                val ipv6Enabled = userPreferences.ipv6Enabled
                val target = urNetworkConnection.prepareEgressTarget(
                    ipv6Enabled = ipv6Enabled,
                )
                prepared = true
                refreshUrNetworkSnapshot()
                urNetworkConnection.reportOwnedExitOnEdt(target.exitSignal()) { profileError = it }
                val policyTarget = PolicyTunTargetBridge.fromUrnetwork(
                    engineId = "urnetwork",
                    target = target,
                    owner = AutoCloseable {
                        try {
                            urNetworkConnection.disconnect()
                        } finally {
                            refreshUrNetworkSnapshot()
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
                refreshUrNetworkSnapshot()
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
    }, DesktopIoExecutors.executor).thenCompose { it }
}

internal fun UrnetworkDesktopConnection.reportOwnedExitOnEdt(
    signal: CompletableFuture<Throwable>,
    report: (String) -> Unit,
) {
    signal.whenComplete { failure, _ ->
        if (failure == null) return@whenComplete
        SwingUtilities.invokeLater {
            // A disconnect or a new URnetwork session may have overtaken this queued notification.
            if (exitSignal() === signal) {
                report(failure.message ?: "URnetwork-сеанс завершился неожиданно; защита маршрутов сохранена.")
            }
        }
    }
}

private fun DesktopAppState.refreshUrNetworkSnapshot() {
    SwingUtilities.invokeLater { urNetworkSnapshot = urNetworkConnection.snapshot() }
}

internal fun missingEgressTargetOutcome(engine: String, cleanup: () -> Boolean): DesktopEngineStartOutcome.Failed {
    val cleaned = runCatching { cleanup() }.getOrDefault(false)
    return DesktopEngineStartOutcome.Failed(cleaned, "$engine egress target is not ready.")
}

// Use only before resource acquisition or after confirmed rollback. Once policy takes
// ownership its runtime supplies cleanup confirmation separately from the generic outcome.
internal fun cleanedStartupCancellation(cancellation: DesktopEngineSwitch.Cancellation?): DesktopEngineStartOutcome {
    cancellation?.confirmCancelledStartupCleanup()
    return DesktopEngineStartOutcome.Cancelled
}

private fun DesktopAppState.startWarpEngine(
    consentHandover: Boolean,
    warpProfileForAttempt: DesktopWarpProfileSlot?,
    cancellation: DesktopEngineSwitch.Cancellation?,
    handoverRoute: DesktopVpnRouteOwner?,
): CompletableFuture<DesktopEngineStartOutcome> {
    val slot = warpProfileForAttempt
    return if (slot == null) {
        failedBeforeStart("Импортируйте профиль WARP перед подключением.")
    } else if (isWindowsStandaloneWarpAttempt(DesktopEngineOption.WARP.name)) {
        warpConnection.connect(
            slot.profile,
            slot.name,
            bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN &&
                routingEditor.config.privateDirect,
            ipv6Enabled = userPreferences.ipv6Enabled,
            consentHandover = consentHandover,
        ).thenApplyAsync({ result ->
            when (result) {
                DesktopWarpConnection.StartupAttemptResult.Active -> DesktopEngineStartOutcome.Started
                DesktopWarpConnection.StartupAttemptResult.Cancelled -> cleanedStartupCancellation(cancellation)
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete -> warpStartupFailureOutcome(
                    cleanupComplete = true,
                    safeError = warpConnection.snapshot().errorMessage,
                    failure = warpConnection.snapshot().diagnosticFailure,
                )
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending -> warpStartupFailureOutcome(
                    cleanupComplete = false,
                    safeError = warpConnection.snapshot().errorMessage,
                    failure = warpConnection.snapshot().diagnosticFailure,
                )
                DesktopWarpConnection.StartupAttemptResult.NotStarted -> DesktopEngineStartOutcome.Rejected
            }
        }, DesktopIoExecutors.executor)
    } else {
        warpConnection.connectEgressOnly(
            slot.profile,
            slot.name,
            consentHandover = consentHandover,
            ipv6Enabled = userPreferences.ipv6Enabled,
            handoverIdentity = handoverRoute?.let(::desktopLinuxHandoverIdentity),
        ).thenComposeAsync({ result ->
            when (result) {
                DesktopWarpConnection.StartupAttemptResult.Active -> {
                    val target = warpConnection.egressTarget()
                    if (target == null) {
                        CompletableFuture.completedFuture(
                            missingEgressTargetOutcome("WARP") {
                                warpConnection.closeEgressSession()
                                true
                            },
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
                            handoverIdentity = handoverRoute?.let(::desktopLinuxHandoverIdentity),
                        )
                    }
                }
                DesktopWarpConnection.StartupAttemptResult.Cancelled ->
                    CompletableFuture.completedFuture(cleanedStartupCancellation(cancellation))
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
        }, DesktopIoExecutors.executor)
    }
}

private fun DesktopAppState.startFptnEngine(
    consentHandover: Boolean,
    cancellation: DesktopEngineSwitch.Cancellation?,
): CompletableFuture<DesktopEngineStartOutcome> {
    val token = fptnToken
    val candidates = fptnServerCandidates
    return if (token == null || candidates.isEmpty()) {
        failedBeforeStart(FPTN_SETUP)
    } else {
        fptnConnection.connectEgressAsync(
            token,
            candidates,
            fptnSni,
            censorshipStrategy = userPreferences.fptnBypassMethod.strategyName,
            automatic = fptnAutomaticSelection,
        ).thenComposeAsync({ result ->
            when (result) {
                FptnDesktopConnection.StartAttemptResult.ACTIVE -> {
                    val target = fptnConnection.activeEgressTarget()
                    if (target == null) {
                        CompletableFuture.completedFuture(
                            missingEgressTargetOutcome("FPTN") { fptnConnection.disconnectAndWait() },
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
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED -> {
                    val snapshot = fptnConnection.snapshot()
                    CompletableFuture.completedFuture(
                        nativeStartupFailureOutcome(
                            engine = "FPTN",
                            cleanupComplete = result == FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP,
                            safeError = snapshot.errorMessage,
                            failure = snapshot.diagnosticFailure,
                        ),
                    )
                }
                FptnDesktopConnection.StartAttemptResult.CANCELLED ->
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                FptnDesktopConnection.StartAttemptResult.NOT_STARTED ->
                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
            }
        }, DesktopIoExecutors.executor)
    }
}

private fun DesktopAppState.startMarkedByeDpiPolicy(
    consentHandover: Boolean,
    cancellation: DesktopEngineSwitch.Cancellation?,
): CompletableFuture<DesktopEngineStartOutcome> {
    val config = runCatching { byeDpiSettings.runtimeConfig() }.getOrElse { return failedBeforeStart(BYEDPI_CONFIG) }
    val runtime = runCatching { BundledByeDpiRuntime() }.getOrElse {
        return failedBeforeStart(it.message ?: "Не удалось подготовить ByeDPI runtime.")
    }
    // The exact Linux marked process lease, not an arbitrary bypass host, owns this egress.
    return connectPolicyProxyEngine(
        runtime, config, emptyList(), userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
        "byedpi", consentHandover, userPreferences.ipv6Enabled,
        dnsServerAddress = byeDpiSettings.policyDnsAddress(policyDnsServerAddress),
        cancellation = cancellation,
    )
}

private fun DesktopAppState.startConfiguredByeDpiChain(
    selected: SingboxDesktopProfile,
    consentHandover: Boolean,
    handoverRoute: DesktopVpnRouteOwner?,
    cancellation: DesktopEngineSwitch.Cancellation?,
): CompletableFuture<DesktopEngineStartOutcome> {
    val config = runCatching { byeDpiSettings.runtimeConfig() }.getOrElse {
        return failedBeforeStart(BYEDPI_CONFIG)
    }
    val additionalTargets = runCatching {
        configuredProxyTargetFactories(
            requiredPolicyEngineIds("byedpi-singbox"),
            setOf("byedpi-singbox"),
            userPreferences.ipv6Enabled,
            consentHandover = consentHandover,
            handoverIdentity = handoverRoute?.let(::desktopLinuxHandoverIdentity),
            cancellation = cancellation,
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
        byeDpiSettings.policyDnsAddress(policyDnsServerAddress),
        handoverRoute?.let(::desktopLinuxHandoverIdentity),
        cancellation,
    )
}

internal fun Throwable.publicStartupReason(fallback: String): String =
    message?.takeIf { DesktopStartupNotice.known(it) } ?: fallback

internal fun DesktopAppState.resolveConfiguredSingbox(
    requireChainConfig: Boolean = userPreferences.desktopProxyChainEnabled,
    attempt: DesktopEngineSwitch.Cancellation? = null,
): Result<SingboxDesktopProfile> = runCatching {
    if (singboxAutomaticSelected) {
        val automatic = singboxAutomaticPlan(attempt?.singboxCandidateOrder).getOrThrow().profile
        // The protected handover was admitted against the numeric-only preview.
        if (attempt?.protectedAutoStart != null && !automatic.upstreamHosts.all(RoutingHostname::isNumericCandidate)) {
            return@runCatching singboxAutomaticPlan.getOrThrow().profile
        }
        return@runCatching automatic
    }
    val selected = checkNotNull(manualSingboxProfileForStart) { SINGBOX_SETUP }
    if (selected.isLocalProxy) {
        require(
            desktopManualProxyAllowed(
                userPreferences.effectiveManualEngineId(), requireChainConfig,
                userPreferences.desktopProxyChainEnabled, userPreferences.singboxChainProfileIds.isNotEmpty(),
            ),
        ) { "Выберите sing-box вручную и отключите цепочку для локального прокси." }
        return@runCatching selected
    }
    if (selected.isEnterpriseVpn) {
        require(
            userPreferences.effectiveManualEngineId() == DesktopEngineOption.SINGBOX.name &&
                !requireChainConfig &&
                !userPreferences.desktopProxyChainEnabled &&
                userPreferences.singboxChainProfileIds.isEmpty(),
        ) { "Выберите sing-box вручную и отключите цепочку для подключения к VPN-серверу." }
        return@runCatching selected
    }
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

    if (requireChainConfig || wrapperIds.isNotEmpty()) {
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
    handoverRoute: DesktopVpnRouteOwner?,
    cancellation: DesktopEngineSwitch.Cancellation?,
): CompletableFuture<DesktopEngineStartOutcome> {
    val composed = resolveConfiguredSingbox(attempt = cancellation).getOrElse {
        return failedBeforeStart(it.publicStartupReason(SINGBOX_SETUP))
    }
    if (composed.isEnterpriseVpn) {
        runCatching { DesktopEnterpriseVpnEngine.requireSupported(composed) }.getOrElse {
            return failedBeforeStart(it.publicStartupReason(SINGBOX_SETUP))
        }
    }
    if (userPreferences.desktopProxyChainEnabled) {
        return startConfiguredByeDpiChain(composed, consentHandover, handoverRoute, cancellation)
    }
    val runtime = runCatching {
        if (composed.isEnterpriseVpn) BundledSingboxRuntime.extractEnterpriseVpn() else BundledSingboxRuntime.extract()
    }.getOrElse {
        return failedBeforeStart(it.publicStartupReason("Не удалось подготовить sing-box runtime."))
    }
    val ownedEngine: ru.ozero.desktop.vpn.core.DesktopProxyEngine = try {
        if (composed.isEnterpriseVpn) {
            DesktopEnterpriseVpnEngine(runtime, composed, userPreferences.ipv6Enabled)
        } else {
            OwnedSingboxProxyEngine(runtime, composed)
        }
    } catch (failure: Throwable) {
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                closeUnusedResources(listOf(runtime)),
                failure.publicStartupReason("Не удалось подготовить sing-box runtime."),
            ),
        )
    }
    // Once handed to the policy runtime, a thrown start has unknown cleanup status.
    return connectPolicyProxyEngine(
        ownedEngine,
        if (composed.isEnterpriseVpn) "" else composed.sourceJson,
        composed.upstreamHosts,
        userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
        "singbox",
        consentHandover,
        userPreferences.ipv6Enabled,
        handoverIdentity = handoverRoute?.let(::desktopLinuxHandoverIdentity),
        cancellation = cancellation,
    )
}

internal fun desktopLinuxHandoverIdentity(route: DesktopVpnRouteOwner): LinuxRouteHandoverIdentity? {
    val manager = route.handoverManager ?: return null
    val index = route.interfaceIndex ?: return null
    return LinuxRouteHandoverIdentity(route.interfaceName, index, manager)
}

internal val DesktopAppState.activeEngineId get() = when {
    manualProxySnapshot.state != DesktopVpnController.State.STOPPED -> DesktopEngineOption.SINGBOX.name
    proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ->
        proxyConnectionSnapshot.engineId?.uppercase()?.let { id ->
            if (id == "BYEDPI-SINGBOX") DesktopEngineOption.SINGBOX.name else id
        }
    connectionSnapshot.state != DesktopVpnController.State.STOPPED -> DesktopEngineOption.SINGBOX.name
    warpSessionBusy -> DesktopEngineOption.WARP.name
    fptnSnapshot.state != DesktopVpnController.State.STOPPED -> DesktopEngineOption.FPTN.name
    byeDpiState != DesktopVpnController.State.STOPPED -> DesktopEngineOption.BYEDPI.name
    urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED -> DesktopEngineOption.URNETWORK.name
    else -> null
}
