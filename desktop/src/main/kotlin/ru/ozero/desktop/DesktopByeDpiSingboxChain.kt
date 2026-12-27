package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import ru.ozero.app.ui.settings.engines.SINGBOX_BYEDPI_CHAIN_LABEL
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity

internal fun startByeDpiSingboxChainWithOutcome(
    profile: SingboxDesktopProfile,
    connection: DesktopPolicyRuntime,
    bypassLan: Boolean,
    byeDpiConfigJson: String = "{\"socksPort\":0}",
    additionalTargetFactories: List<PolicyTunTargetFactory> = emptyList(),
    consentHandover: Boolean = false,
    ipv6Enabled: Boolean = false,
    dnsServerAddress: String = "1.1.1.1",
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
    cancellation: DesktopEngineSwitch.Cancellation? = null,
): CompletableFuture<DesktopEngineStartOutcome> {
    // Preserve the concrete platform refusal and perform no native allocation
    // before the policy accepts ownership.
    try {
        val capability = BundledByeDpiRuntime.preflightAvailability()
        check(capability.availableForFullTunnel) { capability.reason }
    } catch (failure: Exception) {
        return CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                true,
                failure.message ?: "Не удалось подготовить цепочку $SINGBOX_BYEDPI_CHAIN_LABEL."
            ),
        )
    }
    // Prepare the chain on the same policy worker as secondary chains. A rejected
    // or cancelled startup before this factory runs acquires no native runtime.
    val chain = byeDpiChainPolicyFactory(profile, byeDpiConfigJson, ipv6Enabled)
    return connection.startTargets(
        targets = emptyList(),
        bypassLan = bypassLan,
        targetFactories = listOf(chain) + additionalTargetFactories,
        activeEngineId = "byedpi-singbox",
        consentHandover = consentHandover,
        ipv6Enabled = ipv6Enabled,
        dnsServerAddress = dnsServerAddress,
        handoverIdentity = handoverIdentity,
        autoStart = cancellation?.protectedAutoStart,
        onCancelledCleanup = { cancellation?.confirmCancelledStartupCleanup() },
    ).thenApply { result ->
        result.toPolicyOutcome(emptyList(), "Не удалось закрыть неиспользованную цепочку движков.")
    }
}

internal fun DesktopProxyConnection.StartOutcome.toChainOutcome(
    engineChain: AutoCloseable,
): DesktopEngineStartOutcome =
    toPolicyOutcome(listOf(engineChain), "Не удалось закрыть неиспользованную цепочку движков.")

internal class OwnedSingboxProxyEngine(
    runtime: BundledSingboxRuntime,
    profile: SingboxDesktopProfile,
) : ru.ozero.desktop.vpn.core.DesktopLoopbackOnlyProxyEngine, AutoCloseable {
    private val runtimeOwner = runtime
    private val delegate = runtime.createEngine(profile)
    override val id: String = "singbox"

    override fun start(configJson: String) = delegate.start(configJson)

    override fun close() {
        closeOwnedSingboxResources(delegate::close, runtimeOwner::close)
    }
}

internal fun closeOwnedSingboxResources(closeEngine: () -> Unit, closeRuntime: () -> Unit) {
    var failure: Throwable? = null
    try {
        closeEngine()
    } catch (error: Throwable) {
        failure = error
    }
    try {
        closeRuntime()
    } catch (error: Throwable) {
        if (failure == null) failure = error else failure?.addSuppressed(error)
    }
    failure?.let { throw IllegalStateException("The sing-box proxy runtime did not close cleanly", it) }
}
