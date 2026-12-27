package ru.ozero.desktop

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import javax.swing.SwingUtilities
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity

internal val LINUX_NATIVE_POLICY_ENGINES = setOf("warp", "fptn", "urnetwork")

internal fun isLinuxNativePolicyEngine(engineId: String): Boolean =
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
        engineId.lowercase() in LINUX_NATIVE_POLICY_ENGINES

internal fun DesktopAppState.linuxConfiguredNativeTargetIds(
    warpSlot: DesktopWarpProfileSlot? = selectedWarpProfile,
): List<String> = buildList {
    if (isLinuxNativePolicyEngine("warp")) {
        if (warpSlot != null && warpRuntimeSupport.canConnect) add("warp")
        if (fptnToken != null && selectedFptnServer != null) add("fptn")
        if (UrnetworkDesktopHostAdapter.isSupportedPlatform()) {
            add("urnetwork")
        }
    }
}

/** Start every native target under one policy owner, including the selected primary engine. */
internal fun DesktopAppState.startLinuxNativePolicy(
    engineId: String,
    consentHandover: Boolean,
    warpSlot: DesktopWarpProfileSlot?,
    cancellation: DesktopEngineSwitch.Cancellation?,
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
): CompletableFuture<DesktopEngineStartOutcome> {
    val active = engineId.lowercase()
    val ipv6 = userPreferences.ipv6Enabled
    val factories = try {
        configuredProxyTargetFactories(
            requiredPolicyEngineIds(active), emptySet(), ipv6, consentHandover,
            warpSlot = if (active == "warp") warpSlot else selectedWarpProfile,
            handoverIdentity = handoverIdentity,
            cancellation = cancellation,
        ).sortedBy { if (it.engineId == active) 0 else 1 }
    } catch (failure: Exception) {
        return failedBeforeStart(failure.message ?: "Не удалось подготовить правила маршрутизации.")
    }
    return startPreparedDesktopTargets(cancellation, emptyList()) {
        policyRuntime.startTargets(
            targets = emptyList(),
            bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
            targetFactories = factories,
            activeEngineId = active,
            consentHandover = consentHandover,
            handoverIdentity = handoverIdentity,
            ipv6Enabled = ipv6,
            dnsServerAddress = policyDnsServerAddress,
            onCancelledCleanup = { cancellation?.confirmCancelledStartupCleanup() },
        )
    }
}

internal fun DesktopAppState.configuredLinuxNativeFactories(
    required: Set<String>,
    ipv6: Boolean,
    consentHandover: Boolean,
    warpSlot: DesktopWarpProfileSlot?,
    policyGroupId: String? = null,
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
): List<PolicyTunTargetFactory> = buildList {
    if (required.none { it in LINUX_NATIVE_POLICY_ENGINES }) return@buildList
    val group = policyGroupId ?: java.util.UUID.randomUUID().toString()
    if ("warp" in required) {
        add(warpPolicyFactory(checkNotNull(warpSlot), group, ipv6, consentHandover, handoverIdentity))
    }
    if ("fptn" in required) {
        add(fptnPolicyFactory(group))
    }
    if ("urnetwork" in required) {
        add(urNetworkPolicyFactory(group, ipv6))
    }
}

private fun DesktopAppState.warpPolicyFactory(
    slot: DesktopWarpProfileSlot,
    group: String,
    ipv6: Boolean,
    consentHandover: Boolean,
    handoverIdentity: LinuxRouteHandoverIdentity?,
): PolicyTunTargetFactory {
    val owner = NativeAttemptOwner(warpConnection::closeEgressSession)
    return PolicyTunTargetFactory("warp", owner) {
        val result = awaitNativeStart(
            warpConnection.connectEgressOnly(
                slot.profile, slot.name, consentHandover, ipv6, group, handoverIdentity,
            ),
            warpConnection::cancelConnect,
        ) { outcome ->
            if (outcome == DesktopWarpConnection.StartupAttemptResult.Active ||
                outcome == DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending
            ) {
                owner.claim()
            }
        }
        if (result != DesktopWarpConnection.StartupAttemptResult.Active) {
            val snapshot = warpConnection.snapshot()
            throw IllegalStateException(snapshot.errorMessage ?: "WARP egress не готов.", snapshot.diagnosticFailure)
        }
        PolicyTunTargetBridge.fromWarp(
            engineId = "warp",
            target = checkNotNull(warpConnection.egressTarget()),
            owner = owner,
            isAlive = {
                warpConnection.snapshot().state in setOf(
                    DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                    DesktopWarpConnection.State.VERIFIED,
                )
            },
            policyGroupId = group,
        )
    }
}

private fun DesktopAppState.fptnPolicyFactory(group: String): PolicyTunTargetFactory {
    val token = checkNotNull(fptnToken)
    val candidates = fptnServerCandidates.also { check(it.isNotEmpty()) }
    val sni = fptnSni
    val censorshipStrategy = userPreferences.fptnBypassMethod.strategyName
    val automatic = fptnAutomaticSelection
    val owner = NativeAttemptOwner { check(fptnConnection.disconnectAndWait()) }
    return PolicyTunTargetFactory("fptn", owner) {
        val result = awaitNativeStart(
            fptnConnection.connectEgressAsync(token, candidates, sni, group, censorshipStrategy, automatic),
            fptnConnection::cancelConnect,
        ) { outcome ->
            if (outcome == FptnDesktopConnection.StartAttemptResult.ACTIVE ||
                outcome == FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED
            ) {
                owner.claim()
            }
        }
        if (result != FptnDesktopConnection.StartAttemptResult.ACTIVE) {
            val snapshot = fptnConnection.snapshot()
            throw IllegalStateException(snapshot.errorMessage ?: "FPTN egress не готов.", snapshot.diagnosticFailure)
        }
        PolicyTunTargetBridge.fromFptn(
            "fptn", checkNotNull(fptnConnection.activeEgressTarget()), owner, policyGroupId = group,
        )
    }
}

private fun DesktopAppState.urNetworkPolicyFactory(group: String, ipv6: Boolean): PolicyTunTargetFactory {
    val owner = NativeAttemptOwner {
        try {
            urNetworkConnection.disconnect()
        } finally {
            SwingUtilities.invokeLater { urNetworkSnapshot = urNetworkConnection.snapshot() }
        }
    }
    return PolicyTunTargetFactory("urnetwork", owner) {
        val target = urNetworkConnection.prepareEgressTarget(
            ipv6Enabled = ipv6, policyGroupId = group, onAdmission = owner::claim,
        )
        SwingUtilities.invokeLater { urNetworkSnapshot = urNetworkConnection.snapshot() }
        urNetworkConnection.reportOwnedExitOnEdt(target.exitSignal()) { profileError = it }
        PolicyTunTargetBridge.fromUrnetwork("urnetwork", target, owner, policyGroupId = group)
    }
}

/** A rejected start never acquires or closes somebody else's pre-existing native session. */
internal class NativeAttemptOwner(private val closeOwned: () -> Unit) : AutoCloseable {
    private var claimed = false

    fun claim() {
        claimed = true
    }

    override fun close() {
        if (!claimed) return
        closeOwned()
        claimed = false
    }
}

internal fun <T> awaitNativeStart(
    start: CompletableFuture<T>,
    cancel: () -> Boolean,
    observe: (T) -> Unit,
): T {
    val result = try {
        start.get()
    } catch (_: InterruptedException) {
        // The interrupted policy worker cannot abandon an asynchronously prepared egress
        // before knowing whether the native owner retained cleanup resources.
        val cancelled = CancellationException("Native policy target startup cancelled")
        runCatching(cancel).onFailure(cancelled::addSuppressed)
        observe(start.join())
        throw cancelled
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    }
    observe(result)
    return result
}
