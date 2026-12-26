package ru.ozero.commonvpn

import android.net.VpnService
import ru.ozero.enginescore.PersistentLoggers

internal class OzeroVpnServiceActionDispatcher(
    private val latestStartIdSetter: (Int) -> Unit,
    private val isChainOrchestratorReady: () -> Boolean,
    private val enterForeground: () -> Boolean,
    private val isTunnelIdle: () -> Boolean,
    private val isStartPending: () -> Boolean,
    private val isTerminalStopPending: () -> Boolean,
    private val clearStopping: () -> Unit,
    private val stopSelf: (Int) -> Unit,
    private val startVpn: (Boolean) -> Unit,
    private val stopVpn: () -> Unit,
    private val restartVpn: () -> Unit,
    private val requirePlatformTunnel: () -> Boolean,
    private val clearPlatformRequest: () -> Unit,
) {
    fun dispatch(action: String?, startId: Int): Int {
        return try {
            latestStartIdSetter(startId)

            // STOP must never promote a service into foreground just to tear it down.
            // Keep the existing START_STICKY return contract: shutdownCoord.stopVpn()
            // owns the final stopSelf(startId), while a system null-intent restart below
            // is terminal and cannot resurrect the VPN or its notification.
            when (action) {
                OzeroVpnService.ACTION_STOP -> {
                    if (!isChainOrchestratorReady()) {
                        PersistentLoggers.error(TAG, "chainOrchestrator not injected - Hilt graph failure")
                        stopSelf(startId)
                        return OzeroVpnServiceStartResult.NOT_STICKY
                    }
                    clearPlatformRequest()
                    stopVpn()
                    return OzeroVpnServiceStartResult.STICKY
                }
                null -> {
                    PersistentLoggers.warn(TAG, "Ignoring null service restart intent")
                    stopSelf(startId)
                    return OzeroVpnServiceStartResult.STICKY
                }
                else -> Unit
            }

            if (action == VpnService.SERVICE_INTERFACE && isTerminalStopPending()) {
                // Transfer this newer startId to the existing shutdown generation. Otherwise
                // Android ignores its older stopSelf(startId), leaving an idle service behind.
                stopVpn()
                return OzeroVpnServiceStartResult.STICKY
            }
            val foregroundOk = enterForeground()
            if (!foregroundOk) {
                stopSelf(startId)
                return OzeroVpnServiceStartResult.NOT_STICKY
            }
            if (!isChainOrchestratorReady()) {
                PersistentLoggers.error(TAG, "chainOrchestrator not injected - Hilt graph failure")
                stopSelf(startId)
                return OzeroVpnServiceStartResult.NOT_STICKY
            }
            when (action) {
                OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG -> {
                    if (isTunnelIdle()) {
                        PersistentLoggers.warn(TAG, "runtime config restart ignored because tunnel is idle")
                        stopSelf(startId)
                    } else {
                        restartVpn()
                    }
                }
                VpnService.SERVICE_INTERFACE -> {
                    // Android can redeliver its always-on request before establish() returns.
                    val replaceProxy = requirePlatformTunnel()
                    if (!isStartPending() && isTunnelIdle()) {
                        startVpn(false)
                    } else if (replaceProxy) {
                        restartVpn()
                    }
                }
                OzeroVpnService.ACTION_START -> {
                    clearStopping()
                    startVpn(true)
                }
                else -> Unit
            }
            OzeroVpnServiceStartResult.STICKY
        } catch (t: Throwable) {
            PersistentLoggers.error(TAG, "onStartCommand threw: ${t.message}")
            runCatching { stopVpn() }
            runCatching { stopSelf(startId) }
            OzeroVpnServiceStartResult.NOT_STICKY
        }
    }

    private companion object {
        const val TAG = "OzeroVpnService"
    }
}

internal object OzeroVpnServiceStartResult {
    const val STICKY = android.app.Service.START_STICKY
    const val NOT_STICKY = android.app.Service.START_NOT_STICKY
}
