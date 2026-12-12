package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.scrollSettingsPageToTarget(scrollState: ScrollState, targetTag: String) {
    scrollToTarget(scrollState, DesktopSettingsNavTestTags.SCROLL_CONTAINER, onNodeWithTag(targetTag))
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.scrollToTarget(
    scrollState: ScrollState,
    viewportTag: String,
    target: SemanticsNodeInteraction,
) {
    if (mainClock.autoAdvance) {
        target.performScrollTo()
    } else {
        // performScrollTo retries before the paused app clock can lay out the next frame.
        mainClock.advanceTimeByFrame()
        val viewport = onNodeWithTag(viewportTag).fetchSemanticsNode().boundsInRoot
        val node = target.fetchSemanticsNode()
        val delta = node.positionInRoot.y + node.size.height / 2f - viewport.center.y
        runOnIdle { scrollState.dispatchRawDelta(delta) }
        mainClock.advanceTimeBy(500)
    }
    target.assertIsDisplayed()
}

internal class DesktopAppTestFixture(
    home: Path,
    val routingPolicyStore: DesktopRoutingPolicyStore = DesktopRoutingPolicyStore(),
    val logStore: DesktopLogStore = DesktopLogStore(),
    private val trafficStatsStore: DesktopTrafficStatsStore = DesktopTrafficStatsStore(),
    private val backupDialogLauncher: DesktopBackupDialogLauncher = SystemDesktopBackupDialogLauncher,
    private val warpConnection: DesktopWarpConnection = DesktopWarpConnection(),
    private val fptnConnection: FptnDesktopConnection = FptnDesktopConnection(),
    private val policyRuntime: DesktopPolicyRuntime = DesktopPolicyRuntime(routingPolicyStore),
    private val urNetworkConnection: UrnetworkDesktopConnection = UrnetworkDesktopConnection(
        UrnetworkDesktopHostAdapter(home.resolve(".config/Ozero/urnetwork"), "desktop-test"),
    ),
) : AutoCloseable {
    val connection = SingboxDesktopConnection()
    private val byeDpiRuntime = LinuxDesktopVpnRuntime()
    val autoConnectCoordinator = DesktopAutoConnectCoordinator()
    val navigationState = DesktopAppNavigationState()

    @Composable
    fun Content(
        settingsScrollState: ScrollState? = null,
        singboxSettingsScrollState: ScrollState? = null,
        fptnSettingsScrollState: ScrollState? = null,
        masterDnsSettingsScrollState: ScrollState? = null,
        trafficStatsListState: LazyListState? = null,
        splitTunnelScrollState: ScrollState? = null,
        operaSettingsScrollState: ScrollState? = null,
        warpSettingsScrollState: ScrollState? = null,
        masqueSettingsScrollState: ScrollState? = null,
        initialOnboarding: Boolean = false,
        policyProbe: DesktopPolicyProbe? = null,
        warpRuntimeSupport: DesktopWarpRuntimeSupport = windowsWarpSupport(serviceAvailable = false),
    ) {
        CompositionLocalProvider(LocalDesktopPolicyProbe provides policyProbe) {
            Box(Modifier.size(460.dp, 800.dp)) {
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
                    settingsScrollState = settingsScrollState ?: rememberScrollState(),
                    singboxSettingsScrollState = singboxSettingsScrollState ?: rememberScrollState(),
                    fptnSettingsScrollState = fptnSettingsScrollState ?: rememberScrollState(),
                    masterDnsSettingsScrollState = masterDnsSettingsScrollState ?: rememberScrollState(),
                    trafficStatsListState = trafficStatsListState ?: rememberLazyListState(),
                    navigationState = navigationState,
                    backupDialogLauncher = backupDialogLauncher,
                    initialOnboarding = initialOnboarding,
                    warpRuntimeSupport = warpRuntimeSupport,
                    splitTunnelScrollState = splitTunnelScrollState ?: rememberScrollState(),
                    operaSettingsScrollState = operaSettingsScrollState ?: rememberScrollState(),
                    warpSettingsScrollState = warpSettingsScrollState ?: rememberScrollState(),
                    masqueSettingsScrollState = masqueSettingsScrollState ?: rememberScrollState(),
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

internal fun windowsWarpSupport(serviceAvailable: Boolean): DesktopWarpRuntimeSupport {
    val missing = if (serviceAvailable) {
        emptyList()
    } else {
        listOf("The privileged Windows VPN service is not installed or unavailable")
    }
    return DesktopWarpRuntimeSupport(
        state = if (serviceAvailable) {
            DesktopWarpRuntimeState.CONNECT_READY
        } else {
            DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY
        },
        platform = DesktopWarpPlatform.WINDOWS_X64,
        missingRequirements = missing,
        connectionUnavailableReason = missing.joinToString("; "),
    )
}
