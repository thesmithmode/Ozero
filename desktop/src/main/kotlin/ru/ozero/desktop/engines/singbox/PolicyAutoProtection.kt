package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

internal enum class AutoPolicyLoss { TARGET_EXIT, EGRESS_UNREACHABLE }

internal interface DesktopAutoGuard : AutoCloseable {
    fun requireActive()
    fun runner(): SingboxPolicyTunRunner
    fun beforeTransfer() {}
    fun beforeStop() {}
}

private class LinuxAutoGuard : DesktopAutoGuard {
    private val lease = LinuxRouteConfigurator().createStartupGuardLease()

    override fun requireActive() {
        lease.activeId()
    }

    override fun runner() = SingboxPolicyTunRunner.extractGuardedBundled(lease)

    override fun close() = lease.close()
}

private class WindowsAutoProtection : DesktopAutoGuard {
    private val guard = WindowsNetworkBrokerClient.shared.newAutoGuard()

    override fun requireActive() = guard.requireBrokerGuard()
    override fun runner() = SingboxPolicyTunRunner.extractWindowsGuardedBundled(guard)
    override fun beforeTransfer() = guard.transfer()
    override fun beforeStop() = guard.prepareStop()
    override fun close() = guard.close()
}

private fun desktopAutoGuard(): DesktopAutoGuard =
    if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        WindowsAutoProtection()
    } else {
        LinuxAutoGuard()
    }

internal class ProtectedAutoStart(
    val previous: PolicySession? = null,
    val acquire: () -> DesktopAutoGuard = ::desktopAutoGuard,
)

/** Runtime admission is serialized under the policy lock. Only its executor touches the helper lease. */
internal class PolicyAutoProtection {
    @Volatile private var lease: DesktopAutoGuard? = null
    private var transferredFrom: PolicySession? = null
    var continuing = false
        private set

    val held: Boolean get() = lease != null

    fun admit(request: ProtectedAutoStart?): Boolean {
        val previous = request?.previous
        if (previous == null && held) return false
        if (previous != null && (!held || transferredFrom !== previous)) return false
        transferredFrom = null
        continuing = previous != null
        return true
    }

    fun prepare(request: ProtectedAutoStart) {
        if (request.previous == null) lease = request.acquire()
        checkNotNull(lease).requireActive()
    }

    fun runner(): SingboxPolicyTunRunner = checkNotNull(lease).runner()

    fun beforeTransfer() = checkNotNull(lease).beforeTransfer()

    fun beforeStop() {
        lease?.beforeStop()
    }

    fun transfer(previous: PolicySession) {
        checkNotNull(lease).requireActive()
        transferredFrom = previous
    }

    fun release() {
        lease?.close()
        lease = null
        transferredFrom = null
        continuing = false
    }
}

internal fun PolicySession.confirmedLoss(runner: SingboxPolicyTunRunner): AutoPolicyLoss? {
    if (!everVerified) return null
    if (runner.primaryTargetExited()) return AutoPolicyLoss.TARGET_EXIT
    if (!autoWatch.allowsLoss()) return null
    val failed = probeResult as? LinuxPolicyProbeResult.Failed ?: return null
    if (
        runner.state() != SingboxPolicyTunRunner.State.Active ||
        networkRecovery != PolicyNetworkRecovery.EXHAUSTED
    ) {
        return null
    }
    return when (failed.reason) {
        LinuxPolicyProbeResult.Reason.NETWORK,
        LinuxPolicyProbeResult.Reason.TIMEOUT,
        -> AutoPolicyLoss.EGRESS_UNREACHABLE
        else -> null
    }
}
