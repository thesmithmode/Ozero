package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails

internal fun startByeDpiSingboxChainWithOutcome(
    profile: SingboxDesktopProfile,
    connection: DesktopPolicyRuntime,
    bypassLan: Boolean,
    byeDpiConfigJson: String = "{\"socksPort\":0}",
    additionalTargetFactories: List<PolicyTunTargetFactory> = emptyList(),
    consentHandover: Boolean = false,
    ipv6Enabled: Boolean = false,
    dnsServerAddress: String = "1.1.1.1",
): CompletableFuture<DesktopEngineStartOutcome> {
    var head: BundledByeDpiRuntime? = null
    var tailRuntime: BundledSingboxRuntime? = null
    var chain: DesktopProxyChainEngine? = null
    return try {
        val headRuntime = BundledByeDpiRuntime().also { head = it }
        check(headRuntime.availability().availableForFullTunnel) { headRuntime.availability().reason }
        val singboxRuntime = BundledSingboxRuntime.extract().also { tailRuntime = it }
        val singbox = singboxRuntime.createEngine(profile)
        chain = DesktopProxyChainEngine(
            head = headRuntime,
            tail = singbox,
            headConfigJson = byeDpiConfigJson,
            tailConfigJson = profile.sourceJson,
            ownedResources = listOf(singboxRuntime),
        )
        head = null
        tailRuntime = null
        val engineChain = checkNotNull(chain)
        connection.connectWithOutcome(
            engineChain,
            "",
            profile.upstreamHosts,
            bypassLan,
            routingEngineId = "byedpi-singbox",
            additionalTargetFactories = additionalTargetFactories,
            consentHandover = consentHandover,
            ipv6Enabled = ipv6Enabled,
            dnsServerAddress = dnsServerAddress,
        ).thenApply { result ->
            when (result) {
                DesktopProxyConnection.StartOutcome.Started -> DesktopEngineStartOutcome.Started
                DesktopProxyConnection.StartOutcome.Cancelled -> DesktopEngineStartOutcome.Cancelled
                DesktopProxyConnection.StartOutcome.Rejected -> {
                    val closed = runCatching {
                        engineChain.close()
                        true
                    }.getOrDefault(false)
                    if (closed) {
                        DesktopEngineStartOutcome.Rejected
                    } else {
                        DesktopEngineStartOutcome.Failed(false, "Не удалось закрыть неиспользованную цепочку движков.")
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
    } catch (failure: Throwable) {
        val cleaned = runCatching {
            if (chain != null) {
                chain?.close()
            } else {
                head?.close()
                tailRuntime?.close()
            }
            true
        }.getOrDefault(false)
        CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                cleanupComplete = cleaned,
                message = failure.message ?: "Не удалось подготовить цепочку ByeDPI → Sing-box.",
            ),
        )
    }
}

internal class OwnedSingboxProxyEngine(
    runtime: BundledSingboxRuntime,
    profile: SingboxDesktopProfile,
) : ru.ozero.desktop.vpn.core.DesktopProxyEngine, AutoCloseable {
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
