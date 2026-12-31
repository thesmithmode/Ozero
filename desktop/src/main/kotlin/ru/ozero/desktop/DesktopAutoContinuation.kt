package ru.ozero.desktop

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import ru.ozero.desktop.engines.singbox.AutoPolicyLoss
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.routing.RoutingHostname

internal class DesktopAutoPass(priority: List<String>) {
    val order = priority.distinct()

    fun next(engine: String, eligible: (String) -> Boolean): String? {
        val index = order.indexOf(engine)
        if (index < 0) return null
        return order.drop(index + 1).firstOrNull(eligible)
    }

    fun transition(
        engine: String,
        eligible: (String) -> Boolean,
        transferable: (String) -> Boolean,
        canBootstrap: (String) -> Boolean = transferable,
    ): String? = next(engine, eligible)?.takeIf { transferable(engine) && canBootstrap(it) }
}

internal fun DesktopAppState.desktopSelectionAvailable(candidate: String): Boolean =
    desktopEngineAvailable(candidate) &&
        (
            candidate != DesktopEngineOption.SINGBOX.name ||
                desktopAutoMayUseSingbox(
                    localProxy = !singboxAutomaticSelected && manualSingboxProfileForStart?.isLocalProxy == true,
                    automaticEngine = userPreferences.effectiveManualEngineId() == null,
                )
            ) &&
        !(
            candidate == DesktopEngineOption.WARP.name &&
                System.getProperty("os.name").startsWith("Windows", ignoreCase = true) &&
                !isWindowsStandaloneWarpConfig(routingEditor.config)
            )

internal fun DesktopAppState.desktopSelectionCurrent(
    configurationRevision: Long,
    recovery: DesktopAutoRecovery?,
    manualEngineId: String?,
    expectedPriority: List<String>,
): Boolean {
    if (!autoHistory.isCurrent(configurationRevision) || (recovery != null && !recovery.current(this))) return false
    val currentEngine = userPreferences.effectiveManualEngineId()
    return if (manualEngineId == null) {
        currentEngine == null && userPreferences.engineAutoPriority == expectedPriority
    } else {
        currentEngine == manualEngineId
    }
}

internal fun supportsDesktopAutoGuard(platform: String): Boolean =
    platform.startsWith("Linux", ignoreCase = true) || platform.startsWith("Windows", ignoreCase = true)

internal class DesktopAutoGuardRules(
    private val policyId: (String) -> String?,
    private val required: (String) -> Set<String>,
    private val standaloneByeDpi: () -> Boolean,
    private val upstreamHosts: () -> List<String>?,
) {
    fun supports(engine: String): Boolean {
        if (!supportsDesktopAutoGuard(System.getProperty("os.name"))) return false
        val id = policyId(engine) ?: return false
        if (required(id).any { it != id }) return false
        return when (engine) {
            DesktopEngineOption.MASQUE.name, DesktopEngineOption.OPERA.name -> true
            DesktopEngineOption.BYEDPI.name -> standaloneByeDpi()
            DesktopEngineOption.SINGBOX.name -> upstreamHosts()?.let { hosts ->
                hosts.isNotEmpty() && hosts.all(RoutingHostname::isNumericCandidate)
            } == true
            else -> false
        }
    }

    /** Only local bootstrap is possible while the previous policy blocks non-loopback traffic. */
    fun canBootstrap(engine: String): Boolean =
        (engine == DesktopEngineOption.SINGBOX.name || engine == DesktopEngineOption.BYEDPI.name) && supports(engine)
}

private fun DesktopAppState.autoGuardRules() = DesktopAutoGuardRules(
    policyId = this::desktopPolicyEngineIdForAttempt,
    required = this::requiredPolicyEngineIds,
    standaloneByeDpi = this::usesLinuxStandaloneByeDpiPolicy,
    upstreamHosts = { resolveConfiguredSingbox().getOrNull()?.upstreamHosts },
)

internal fun DesktopAppState.supportsProtectedAuto(engine: String): Boolean = autoGuardRules().supports(engine)

internal fun DesktopAppState.canStartUnderAutoGuard(engine: String): Boolean =
    autoGuardRules().canBootstrap(engine)

internal class DesktopAutoContinuation(
    val owner: DesktopEngineSwitch.Cancellation,
    val session: PolicySession,
    val pass: DesktopAutoPass,
    val history: DesktopAutoHistory.Selection,
) {
    fun nextOnCurrentNetwork(state: DesktopAppState): String? = nextOnCurrentNetwork(
        DesktopPhysicalNetworkFingerprint.currentForPolicy(), state.autoHistory,
        state::desktopSelectionAvailable, state.autoGuardRules(),
    )

    fun nextOnCurrentNetwork(
        fingerprint: List<String>?,
        autoHistory: DesktopAutoHistory,
        available: (String) -> Boolean,
        rules: DesktopAutoGuardRules,
    ): String? {
        if (!history.matchesKnownNetwork(fingerprint)) return null
        val allowed = autoHistory.selection(fingerprint, pass.order).candidates
        return pass.transition(
            owner.engineId,
            eligible = { it in allowed && available(it) },
            transferable = rules::supports,
            canBootstrap = rules::canBootstrap,
        )
    }
}

internal fun AtomicReference<DesktopAutoContinuation?>.claimAutoLoss(
    runtime: DesktopPolicyRuntime,
): Pair<DesktopAutoContinuation, AutoPolicyLoss>? {
    val previous = get() ?: return null
    if (runtime.currentPolicySession !== previous.session || !previous.history.isCurrent()) {
        compareAndSet(previous, null)
        return null
    }
    val loss = runtime.confirmedAutoLoss(previous.session) ?: return null
    return if (compareAndSet(previous, null)) previous to loss else null
}

/** Leave a confirmed loss available while network identity or UI admission is temporarily unavailable. */
internal fun AtomicReference<DesktopAutoContinuation?>.scheduleAutoLoss(
    runtime: DesktopPolicyRuntime,
    next: (DesktopAutoContinuation) -> String?,
    dispatch: (() -> Unit) -> Unit,
    background: (() -> Unit) -> Unit,
    current: (DesktopAutoRecovery) -> Boolean,
    start: (DesktopAutoRecovery) -> Unit,
) {
    val previous = get() ?: return
    if (runtime.currentPolicySession !== previous.session || !previous.history.isCurrent()) {
        compareAndSet(previous, null)
        return
    }
    val loss = runtime.confirmedAutoLoss(previous.session) ?: return
    val target = runCatching { next(previous) }.getOrNull() ?: return
    val recovery = DesktopAutoRecovery(previous, target, loss)
    fun valid(): Boolean =
        get() === previous &&
            previous.history.isCurrent() &&
            runtime.currentPolicySession === previous.session &&
            runtime.confirmedAutoLoss(previous.session) == loss &&
            current(recovery)
    dispatch first@{
        if (!valid()) return@first
        background check@{
            if (get() !== previous || runCatching { next(previous) }.getOrNull() != target) return@check
            dispatch last@{
                if (!valid() || !compareAndSet(previous, null)) return@last
                start(recovery)
            }
        }
    }
}

internal fun DesktopEngineStartOutcome.withRecoveryCleanup(runtime: DesktopPolicyRuntime): DesktopEngineStartOutcome =
    if (this is DesktopEngineStartOutcome.Failed && cleanupComplete && runtime.snapshot().state != State.STOPPED) {
        copy(cleanupComplete = false)
    } else {
        this
    }

internal class DesktopAutoRecovery(
    val previous: DesktopAutoContinuation,
    val next: String,
    val loss: AutoPolicyLoss,
) {
    fun current(state: DesktopAppState): Boolean =
        previous.history.isCurrent() &&
            state.userPreferences.effectiveManualEngineId() == null &&
            !state.desktopBackupRestoring &&
            !state.desktopProbeBlocksConnection &&
            state.handoverPrompt == null &&
            !state.autoConnectCoordinator.isClosing &&
            state.switchSessionsByOwner.all { (name, session) ->
                name == "POLICY" || session.readState() == State.STOPPED
            }

    fun eligibleOnCurrentNetwork(state: DesktopAppState): Boolean = next == previous.nextOnCurrentNetwork(state)

    suspend fun rejectRoutingFailure(
        runtime: DesktopPolicyRuntime,
        switch: DesktopEngineSwitch,
        attempt: DesktopEngineSwitch.Cancellation,
        retryGuard: DesktopEngineSwitch.RetryGuard?,
        message: String,
        current: () -> Boolean,
        eligible: () -> Boolean,
        routes: () -> Set<DesktopVpnRouteOwner>? = DesktopVpnRoutes::snapshot,
    ): DesktopEngineStartOutcome {
        val cleanup = cleanupSession(runtime, attempt, current, eligible, routes, retainGuard = true)
        return switch.connect(next, listOf(cleanup), attempt, allowReplacement = false, retryGuard = retryGuard) {
            DesktopEngineStartOutcome.Failed(true, message)
        }.withRecoveryCleanup(runtime)
    }

    fun cleanupSession(
        runtime: DesktopPolicyRuntime,
        attempt: DesktopEngineSwitch.Cancellation,
        current: () -> Boolean,
        eligible: () -> Boolean,
        routes: () -> Set<DesktopVpnRouteOwner>? = DesktopVpnRoutes::snapshot,
        retainGuard: Boolean = false,
    ): DesktopEngineSwitch.Session {
        var pending = true
        var transfer: java.util.concurrent.CompletableFuture<Boolean>? = null
        return DesktopEngineSwitch.Session(
            readState = { if (pending) State.FAILED else State.STOPPED },
            cancelStart = {},
            stop = stop@{
                val permitted = withTimeoutOrNull(3_000) {
                    runInterruptible(Dispatchers.IO) { eligible() && routes()?.isEmpty() == true }
                } == true
                if (attempt.isCancelled) {
                    pending = false
                    return@stop
                }
                if (!permitted || !current() || runtime.confirmedAutoLoss(previous.session) != loss) return@stop
                transfer = attempt.whileActive { runtime.disconnectForAutoLoss(previous.session) }
                pending = transfer?.copy()?.await() == false
            },
        ).also { cleanupSession ->
            cleanupSession.cancelCleanup = {
                val started = transfer
                if (started == null || retainGuard) {
                    true
                } else {
                    val cleanup = started.handle { _, _ -> Unit }
                        .thenCompose { runtime.disconnectForAutoLoss(previous.session, cancelled = true) }
                    withTimeoutOrNull(3_000) { cleanup.copy().await() } == true
                }
            }
        }
    }
}

internal fun desktopAutoMayUseSingbox(localProxy: Boolean, automaticEngine: Boolean): Boolean =
    !localProxy || !automaticEngine
