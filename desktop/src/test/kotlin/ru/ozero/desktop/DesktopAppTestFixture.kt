package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.scrollTo(node: SemanticsNodeInteraction): SemanticsNodeInteraction {
    val previousAutoAdvance = mainClock.autoAdvance
    mainClock.autoAdvance = true
    return try {
        node.performScrollTo()
        node
    } finally {
        mainClock.autoAdvance = previousAutoAdvance
    }
}

internal class DesktopAppTestFixture(
    home: Path,
    val routingPolicyStore: DesktopRoutingPolicyStore = DesktopRoutingPolicyStore(),
    val logStore: DesktopLogStore = DesktopLogStore(),
) : AutoCloseable {
    private val connection = SingboxDesktopConnection()
    private val warpConnection = DesktopWarpConnection()
    private val policyRuntime = DesktopPolicyRuntime(routingPolicyStore)
    private val byeDpiRuntime = LinuxDesktopVpnRuntime()
    private val fptnConnection = FptnDesktopConnection()
    private val urNetworkConnection = UrnetworkDesktopConnection(
        UrnetworkDesktopHostAdapter(home.resolve(".config/Ozero/urnetwork"), "desktop-test"),
    )
    val autoConnectCoordinator = DesktopAutoConnectCoordinator()
    private val trafficStatsStore = DesktopTrafficStatsStore()

    @Composable
    fun Content(settingsScrollState: ScrollState? = null) {
        Box(Modifier.size(460.dp, 800.dp)) {
            if (settingsScrollState == null) {
                OzeroDesktopApp(
                    connection,
                    warpConnection,
                    byeDpiRuntime,
                    fptnConnection,
                    trafficStatsStore,
                    autoConnectCoordinator,
                    urNetworkConnection,
                    policyRuntime,
                    routingPolicyStore,
                    logStore,
                )
            } else {
                OzeroDesktopApp(
                    connection,
                    warpConnection,
                    byeDpiRuntime,
                    fptnConnection,
                    trafficStatsStore,
                    autoConnectCoordinator,
                    urNetworkConnection,
                    policyRuntime,
                    routingPolicyStore,
                    logStore,
                    settingsScrollState = settingsScrollState,
                )
            }
        }
    }

    override fun close() {
        autoConnectCoordinator.close()
        policyRuntime.stopAndClose()
        connection.stopAndClose()
        warpConnection.stopAndClose()
        byeDpiRuntime.close()
        fptnConnection.stopAndClose()
        urNetworkConnection.stopAndClose()
    }
}
