package ru.ozero.desktop.session

import ru.ozero.desktop.DesktopEngineSessionVerifier
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal data class DesktopEngineSnapshots(
    val singbox: SingboxDesktopConnection.Snapshot,
    val warp: DesktopWarpConnection.Snapshot,
    val proxy: DesktopProxyConnection.Snapshot,
    val byeDpiState: DesktopVpnController.State,
    val byeDpiFailure: String?,
    val byeDpiDiagnosticFailure: Throwable?,
    val fptn: FptnDesktopConnection.Snapshot,
    val urNetwork: UrnetworkDesktopConnection.Snapshot,
) {
    val policyByeDpiActive: Boolean get() = DesktopEngineSessionVerifier.isPolicyByeDpiEngine(proxy.engineId)

    companion object {
        const val POLICY_BYEDPI_ID = "byedpi-singbox"

        fun read(
            singbox: () -> SingboxDesktopConnection.Snapshot,
            warp: () -> DesktopWarpConnection.Snapshot,
            proxy: () -> DesktopProxyConnection.Snapshot,
            byeDpiState: () -> DesktopVpnController.State,
            byeDpiFailure: () -> Throwable?,
            fptn: () -> FptnDesktopConnection.Snapshot,
            urNetwork: () -> UrnetworkDesktopConnection.Snapshot,
        ): DesktopEngineSnapshots {
            val proxySnapshot = proxy()
            val policyByeDpi = DesktopEngineSessionVerifier.isPolicyByeDpiEngine(proxySnapshot.engineId)
            val standaloneFailure = if (policyByeDpi) null else byeDpiFailure()
            return DesktopEngineSnapshots(
                singbox = singbox(),
                warp = warp(),
                proxy = proxySnapshot,
                byeDpiState = if (policyByeDpi) proxySnapshot.state else byeDpiState(),
                byeDpiFailure = if (policyByeDpi) proxySnapshot.errorMessage else standaloneFailure?.message,
                byeDpiDiagnosticFailure = if (policyByeDpi) proxySnapshot.diagnosticFailure else standaloneFailure,
                fptn = fptn(),
                urNetwork = urNetwork(),
            )
        }
    }
}
