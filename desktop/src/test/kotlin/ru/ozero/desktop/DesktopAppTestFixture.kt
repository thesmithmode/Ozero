package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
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
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Locale
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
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
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

internal fun offlineKaringHandover() = KaringHandover(
    snapshot = { emptySet() },
    send = { error("Unexpected Karing command") },
    windows = { false },
    linuxPreflight = { error("Unexpected privileged preflight") },
)

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.scrollSettingsPageToTarget(scrollState: LazyListState, targetTag: String) {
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

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.scrollToTarget(
    scrollState: LazyListState,
    viewportTag: String,
    target: SemanticsNodeInteraction,
): SemanticsNodeInteraction {
    onNodeWithTag(viewportTag).assertExists()
    if (runCatching { target.assertIsDisplayed() }.isSuccess) return target
    runOnIdle { scrollState.requestScrollToItem(0) }
    mainClock.advanceTimeBy(100)
    repeat(50) {
        if (runCatching { target.assertIsDisplayed() }.isSuccess) return target
        if (!scrollState.canScrollForward) return@repeat
        runOnIdle { scrollState.dispatchRawDelta(240f) }
        mainClock.advanceTimeBy(16)
    }
    target.assertIsDisplayed()
    return target
}

internal class DesktopAppTestFixture(
    home: Path,
    val routingPolicyStore: DesktopRoutingPolicyStore = DesktopRoutingPolicyStore(),
    val logStore: DesktopLogStore = DesktopLogStore(),
    private val trafficStatsStore: DesktopTrafficStatsStore = DesktopTrafficStatsStore(),
    private val backupDialogLauncher: DesktopBackupDialogLauncher? = null,
    private val warpConnection: DesktopWarpConnection = DesktopWarpConnection(),
    private val fptnConnection: FptnDesktopConnection = FptnDesktopConnection(),
    private val policyRuntime: DesktopPolicyRuntime = DesktopPolicyRuntime(routingPolicyStore),
    private val urNetworkConnection: UrnetworkDesktopConnection = UrnetworkDesktopConnection(
        UrnetworkDesktopHostAdapter(home.resolve(".config/Ozero/urnetwork"), "desktop-test"),
    ),
    singboxEngineFactory: ((SingboxDesktopProfile) -> DesktopProxyEngine)? = null,
) : AutoCloseable {
    // The root follows the system UI language like Android; the suite asserts the Russian default resources.
    private val previousDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY).also {
        Locale.setDefault(Locale.Category.DISPLAY, Locale.forLanguageTag("ru-RU"))
    }
    val connection = singboxEngineFactory?.let(::SingboxDesktopConnection) ?: SingboxDesktopConnection()
    private val byeDpiRuntime = LinuxDesktopVpnRuntime()
    val autoConnectCoordinator = DesktopAutoConnectCoordinator()
    val navigationState = DesktopAppNavigationState()
    val backupRestoration = AtomicBoolean(false)
    val preflight = DesktopPreflightDependencies(routes = { emptySet() }, handover = offlineKaringHandover())
    var singboxProfileFile: File? = null
    var warpProfileFile: File? = null

    fun contentState() = DesktopAppState(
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
        navigationState,
        initialOnboarding = false,
    ).apply {
        takeoverRouteSnapshot = preflight.routes
        karingHandover = preflight.handover
        ui = DesktopAppUiOverrides(
            backupRestoration = backupRestoration,
            chooseWarpProfileFile = { warpProfileFile },
            chooseSingboxProfileFile = { singboxProfileFile },
        )
        warpRuntimeSupport = windowsWarpSupport(serviceAvailable = false)
        backupDialogLauncher = this@DesktopAppTestFixture.backupDialogLauncher
            ?: SystemDesktopBackupDialogLauncher { userPreferences.languageTag }
        settingsScrollState = LazyListState()
        singboxSettingsScrollState = LazyListState()
        fptnSettingsScrollState = ScrollState(0)
        gfVpnSettingsScrollState = LazyListState()
        warpSettingsScrollState = ScrollState(0)
        masqueSettingsScrollState = ScrollState(0)
        splitTunnelScrollState = ScrollState(0)
        operaSettingsScrollState = ScrollState(0)
        trafficStatsListState = LazyListState()
    }

    var homeScrollState: ScrollState? = null

    @Composable
    fun Content(
        settingsScrollState: LazyListState? = null,
        singboxSettingsScrollState: LazyListState? = null,
        fptnSettingsScrollState: ScrollState? = null,
        trafficStatsListState: LazyListState? = null,
        splitTunnelScrollState: ScrollState? = null,
        operaSettingsScrollState: ScrollState? = null,
        warpSettingsScrollState: ScrollState? = null,
        masqueSettingsScrollState: ScrollState? = null,
        initialOnboarding: Boolean = false,
        policyProbe: DesktopPolicyProbe? = null,
        warpRuntimeSupport: DesktopWarpRuntimeSupport? = windowsWarpSupport(serviceAvailable = false),
        windowsServiceHelp: WindowsServiceHelpOverrides? = null,
        useDefaultRoot: Boolean = false,
        viewport: Modifier = Modifier.size(460.dp, 800.dp),
    ) {
        val ui = DesktopAppUiOverrides(
            backupRestoration = backupRestoration,
            settingsScrollState = settingsScrollState,
            homeScrollState = homeScrollState,
            singboxSettingsScrollState = singboxSettingsScrollState,
            fptnSettingsScrollState = fptnSettingsScrollState,
            trafficStatsListState = trafficStatsListState,
            navigationState = navigationState,
            backupDialogLauncher = backupDialogLauncher,
            chooseSingboxProfileFile = { singboxProfileFile },
            chooseWarpProfileFile = { warpProfileFile },
            initialOnboarding = initialOnboarding,
            warpRuntimeSupport = warpRuntimeSupport,
            windowsServiceHelp = windowsServiceHelp,
            splitTunnelScrollState = splitTunnelScrollState,
            operaSettingsScrollState = operaSettingsScrollState,
            warpSettingsScrollState = warpSettingsScrollState,
            masqueSettingsScrollState = masqueSettingsScrollState,
        )
        CompositionLocalProvider(
            LocalDesktopPolicyProbe provides policyProbe,
            LocalDesktopAppUiOverrides provides if (useDefaultRoot) DesktopAppUiOverrides() else ui,
        ) {
            Box(viewport) {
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
                    preflight = preflight,
                )
            }
        }
    }

    override fun close() {
        Locale.setDefault(Locale.Category.DISPLAY, previousDisplayLocale)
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
