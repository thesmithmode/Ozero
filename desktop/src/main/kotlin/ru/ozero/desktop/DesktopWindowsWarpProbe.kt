package ru.ozero.desktop

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.windows.WindowsTunnelProbe
import ru.ozero.desktop.vpn.windows.WindowsTunnelProbePath
import ru.ozero.desktop.vpn.windows.WindowsTunnelProbeTransport

/** Standalone WARP proof uses its captured service lease and never adopts another active tunnel. */
internal suspend fun verifyWindowsWarpLease(lease: DesktopWarpConnection.WindowsProbeLease): LinuxPolicyProbeResult =
    withContext(Dispatchers.IO) {
        val path = WindowsTunnelProbePath(lease.verify, lease.interfaceName, expectedDns = lease.dnsServers)
        val environment = WindowsTunnelProbeTransport(path, allowPolicyFakeIp = false)
        WindowsTunnelProbe(environment).verify(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), "warp")
    }

/** Publishes only for the still-live connection and the attempt that owns its cancellation. */
internal suspend fun DesktopAppState.verifyStandaloneWindowsWarp(
    cancellation: DesktopEngineSwitch.Cancellation,
    metadataRequestGeneration: Long,
): LinuxPolicyProbeResult? {
    val lease = warpConnection.windowsProbeLease() ?: return null
    val proof = supervisorScope {
        val job = async(Dispatchers.IO, start = CoroutineStart.LAZY) { verifyWindowsWarpLease(lease) }
        if (!cancellation.onCancel { job.cancel() }) {
            job.cancel()
            return@supervisorScope null
        }
        try {
            job.await()
        } catch (_: Exception) {
            LinuxPolicyProbeResult.Unavailable("Не удалось подтвердить доступ в интернет через туннель Windows.")
        } finally {
            cancellation.clearCancelCallback()
        }
    } ?: return null
    if (cancellation.whileActive { warpConnection.completeWindowsProbe(lease.generation, proof) } != true) return null
    if (proof is LinuxPolicyProbeResult.Verified) {
        val published = withContext(Dispatchers.Main) {
            cancellation.whileActive {
                warpConnection.withCurrentWindowsVerifiedProbe(lease.generation) {
                    if (desktopIpMetadataRequestGeneration.get() == metadataRequestGeneration) {
                        desktopConnectionIpMetadata = DesktopConnectionIpMetadata("WARP", proof.info)
                    }
                }
            }
        }
        if (published != true) return null
    }
    return proof
}
