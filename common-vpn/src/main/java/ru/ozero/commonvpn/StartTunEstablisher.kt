package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.commonvpn.split.TunBuilderConfigurator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.PersistentLoggers

internal class StartTunEstablisher(
    private val packageName: String,
    private val deps: StartSequenceCollaborators,
    private val state: StartSequenceState,
    private val stopVpnRequest: () -> Unit,
) {
    var terminalFailure: Boolean = false
        private set

    fun resetFailure() {
        terminalFailure = false
    }

    suspend fun establishTunForEngine(
        engineId: EngineId,
        splitConfig: SplitTunnelConfig,
        ipv6Enabled: Boolean,
        notifyFailure: Boolean,
    ): ParcelFileDescriptor? {
        val plugin = deps.enginePlugins.first { it.id == engineId }
        val spec = plugin.tunSpec() ?: return null
        val routedSpec = spec.forSplitMode(splitConfig.mode)
        val builder = deps.tunBuilderHelper.applyEngineTunSpec(routedSpec, ipv6Enabled)
        TunBuilderConfigurator(packageName).apply(builder, splitConfig, excludeSelf = true)
        PersistentLoggers.debug(
            TAG,
            "engineTUN params: engine=$engineId mode=${splitConfig.mode} " +
                "blocklist=${splitConfig.blocklist.size} " +
                "allowlist=${splitConfig.allowlist.size} " +
                "allowFamilyV4=${spec.allowFamilyV4} allowFamilyV6=${spec.allowFamilyV6} " +
                "routeAllV4=${spec.routeAllV4} routeAllV6=${spec.routeAllV6} " +
                "dns=${spec.dnsServers.size} ipv6Enabled=$ipv6Enabled",
        )
        val before = TunInterfaceStats.snapshotTunInterfaces()
        val pfd = try {
            builder.establish()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            terminalFailure = true
            PersistentLoggers.error(TAG, "engine TUN establish threw: ${t.message}")
            if (notifyFailure && !deps.engineWatchdog.handleEngineFailure(
                    engineId, "VPN slot занят — выключите другой VPN",
                )
            ) {
                stopVpnRequest()
            }
            return null
        }
        if (pfd == null) {
            terminalFailure = true
            PersistentLoggers.error(
                TAG,
                "engine TUN establish returned null — VPN slot занят другим приложением",
            )
            if (notifyFailure && !deps.engineWatchdog.handleEngineFailure(
                    engineId, "VPN slot занят — выключите другой VPN",
                )
            ) {
                stopVpnRequest()
            }
            return null
        }
        val previousFd = state.tunFdRef.getAndSet(pfd)
        captureTunIfaceName(before)
        runCatching { previousFd?.close() }
        val iface = state.tunIfaceNameRef.get()
        Log.i(TAG, "engine TUN established fd=${pfd.fd} engineId=$engineId mtu=${spec.mtu} iface=$iface")
        return pfd
    }

    private fun captureTunIfaceName(before: Set<String>) {
        val after = TunInterfaceStats.snapshotTunInterfaces()
        val picked = TunInterfaceStats.pickNewTunInterface(before, after)
        state.tunIfaceNameRef.set(picked)
        if (picked == null) {
            Log.d(TAG, "tun interface discovery failed — stats logger будет получать null")
        }
    }

    fun establishTun(
        splitConfig: SplitTunnelConfig,
        ipv6: Boolean,
        customDns: List<String>,
    ): ParcelFileDescriptor? {
        val before = TunInterfaceStats.snapshotTunInterfaces()
        val fd = try {
            deps.tunBuilderHelper.buildTunBuilder(
                splitConfig = splitConfig,
                ipv6Enabled = ipv6,
                customDnsServers = customDns,
            ).establish()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            terminalFailure = true
            PersistentLoggers.error(TAG, "establish threw: ${t.message}")
            return null
        }
        if (fd == null) {
            terminalFailure = true
            PersistentLoggers.error(
                TAG,
                "establish returned null — VPN slot занят другим приложением (другой VPN active)",
            )
            return null
        }
        val previousFd = state.tunFdRef.getAndSet(fd)
        captureTunIfaceName(before)
        runCatching { previousFd?.close() }
        Log.i(TAG, "TUN established fd=${fd.fd} iface=${state.tunIfaceNameRef.get()}")
        return fd
    }

    private companion object {
        const val TAG = "StartSequenceCoordinator"
    }
}
