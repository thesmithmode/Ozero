package ru.ozero.desktop.engines.singbox

import java.nio.file.Path

internal class PolicyTunRouteLeaseSlot(var lease: AutoCloseable?)

/** Orders classifier, deferred targets, and protected routes without coupling the runner to a platform. */
internal class PolicyTunStartup(
    private val config: SingboxPolicyTunConfig,
    private val processConfig: String,
    private val privateDataDirectory: Path,
    private val process: PolicyTunProcess,
    private val targets: List<PolicyTunTarget>,
    private val routeLease: PolicyTunRouteLeaseSlot,
    private val routeFactory: PolicyTunRouteLeaseFactory,
    private val interfaceProbe: PolicyTunInterfaceProbe,
    private val windowsPolicyHev: WindowsPolicyTunBridge?,
    private val startupTimeoutMillis: Long,
    private val awaitInterface: (String) -> Boolean,
    private val awaitWindowsPolicyHev: (WindowsPolicyTunBridge, Long) -> Boolean,
    private val checkInterrupted: () -> Unit,
    private val consentHandover: Boolean,
) {
    var failureCause: Throwable? = null
        private set

    fun start(): String? {
        checkInterrupted()
        val deferredTargets = targets.filter(PolicyTunTarget::startsAfterProtectedRoutes)
        if (windowsPolicyHev == null && config.bridgeRouteTables.isNotEmpty() && deferredTargets.isEmpty()) {
            if (!interfaceProbe.isConfigured(config.interfaceName)) {
                return "The helper-owned policy TUN interface did not become ready."
            }
            activateRoutes()
        }
        val routesFirst = windowsPolicyHev == null && deferredTargets.isNotEmpty()
        if (routesFirst) return startRoutesFirst(deferredTargets)
        val classifierFailure = startClassifier()
        if (classifierFailure != null) return classifierFailure
        windowsPolicyHev?.registerClassifier(runningPid())
        if (windowsPolicyHev != null && !awaitWindowsPolicyHev(windowsPolicyHev, runningPid())) {
            return "The Windows policy SOCKS listener did not match the sing-box process."
        }
        if (windowsPolicyHev == null && !awaitInterface(config.interfaceName)) {
            return "The owned sing-box TUN interface did not become ready."
        }
        if (!classifierAndTargetsAlive()) {
            return "sing-box or an engine target exited before protected routes were installed."
        }
        checkInterrupted()
        if (routeLease.lease == null) activateRoutes()
        return startDeferredTargets(deferredTargets)
    }

    private fun startRoutesFirst(deferredTargets: List<PolicyTunTarget>): String? {
        if (!interfaceProbe.isConfigured(config.interfaceName)) {
            return "The helper-owned policy TUN interface did not become ready."
        }
        activateRoutes()
        val bypassRoutes = resolvedBypassRoutes()
            ?: throw IllegalStateException("Protected routes did not provide their resolved upstream addresses.")
        deferredTargets.forEach { it.startAfterProtectedRoutes(bypassRoutes) }
        checkInterrupted()
        if (targets.any(PolicyTunTarget::isExited)) return "An engine target exited before sing-box started."
        val classifierFailure = startClassifier()
        if (classifierFailure != null) return classifierFailure
        return if (awaitInterface(config.interfaceName)) {
            null
        } else {
            "The owned sing-box TUN interface did not become ready."
        }
    }

    private fun startDeferredTargets(deferredTargets: List<PolicyTunTarget>): String? {
        if (deferredTargets.isEmpty()) return null
        val bypassRoutes = resolvedBypassRoutes()
            ?: throw IllegalStateException("Protected routes did not provide their resolved upstream addresses.")
        deferredTargets.forEach { it.startAfterProtectedRoutes(bypassRoutes) }
        return if (targets.any(PolicyTunTarget::isExited)) {
            "An engine target exited before sing-box became active."
        } else {
            null
        }
    }

    private fun startClassifier(): String? {
        checkInterrupted()
        return when (
            val state = process.start(
                processConfig,
                privateDataDirectory,
                readinessProbe = { windowsPolicyHev != null || interfaceProbe.isReady(config.interfaceName) },
                readinessTimeoutMillis = startupTimeoutMillis,
            )
        ) {
            is PolicyTunProcess.State.Running -> null
            is PolicyTunProcess.State.Failed -> {
                failureCause = state.cause
                state.failure
            }
            PolicyTunProcess.State.Stopped -> "sing-box did not start."
        }
    }

    private fun runningPid(): Long = (process.state() as? PolicyTunProcess.State.Running)?.pid ?: -1L

    private fun classifierAndTargetsAlive(): Boolean =
        process.state() is PolicyTunProcess.State.Running && targets.none(PolicyTunTarget::isExited)

    private fun resolvedBypassRoutes(): List<String>? =
        (routeLease.lease as? ResolvedPolicyTunRouteLease)?.bypassRoutes

    private fun activateRoutes() {
        routeLease.lease = routeFactory.activate(config, consentHandover)
    }
}
