package ru.ozero.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DefaultWindowExceptionHandlerFactory
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.util.concurrent.Executors
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.app.ui.components.LayeredContent
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTime
import ru.ozero.desktop.engines.singbox.PolicyWakeDetector
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRelay
import ru.ozero.desktop.engines.urnetwork.UrnetworkRelayDeviceFactory
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopProvideNetwork
import ru.ozero.desktop.engines.urnetwork.UrnetworkNetworkCost
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopRuleSetAutoUpdate
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.desktop.settings.checkSavedRegistrationAtLaunch
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.settings.recoverPendingXdgDisable
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.linux.LinuxAuthPrompt
import ru.ozero.desktop.vpn.linux.LinuxAuthPromptBridge
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

fun main(args: Array<String>) {
    recordWindowsHealthcheckStage("main-entered")
    DesktopApplicationExceptionLogging.installDefaultUncaughtExceptionHandler()
    val command = desktopCliCommand(args)
    if (command != null) {
        DesktopCommandRunner().run(command)
        return
    }
    val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val instanceLock = DesktopSingleInstanceLock.acquire(
        DesktopPaths.current.log().resolveSibling("ozero-single-instance.lock"),
    )
    if (instanceLock == null) {
        runCatching {
            DesktopLogStore().append(
                DesktopLogStore.Level.WARN,
                "Application",
                "Ozero уже запущен в другом окне.",
            )
        }
        return
    }
    try {
        launchDesktopUi(
            isWindows = isWindows,
            status = WindowsElevationGate.currentStatus(),
            showBlockedMessage = {
                JOptionPane.showMessageDialog(
                    null,
                    "Ozero cannot run elevated. Close this instance and launch normally, without Run as administrator. Windows VPN system changes are handled by the installed Ozero network service.",
                    "Ozero",
                    JOptionPane.WARNING_MESSAGE,
                )
            },
            launch = {
                if (recoverInterruptedDesktopRestore()) runDesktopApplication()
            },
        )
    } finally {
        instanceLock.close()
    }
}

private fun recoverInterruptedDesktopRestore(): Boolean {
    return try {
        DesktopBackupRecoveryJournal().recoverIfPresent()
        true
    } catch (failure: Exception) {
        DesktopApplicationExceptionLogging.recordCaught("Backup", "Recover interrupted backup restore", failure)
        JOptionPane.showMessageDialog(
            null,
            "Не удалось завершить откат прерванного импорта настроек. " +
                "Ozero не запускает VPN с частично восстановленными данными. Проверьте доступ к каталогу настроек.",
            "Ozero",
            JOptionPane.ERROR_MESSAGE,
        )
        false
    }
}

internal class DesktopCommandRunner(
    private val stage: (String) -> Unit = ::recordWindowsHealthcheckStage,
    private val byeDpi: () -> Unit = { desktopPackageChecks().byeDpi() },
    private val linuxFirstLaunch: () -> Unit = { desktopPackageChecks().linuxFirstLaunch() },
    private val linuxPackage: () -> Unit = { desktopPackageChecks().linuxPackage() },
    private val linuxVpn: () -> Unit = { desktopPackageChecks().linuxVpn() },
    private val linuxHandover: () -> Unit = { desktopPackageChecks().linuxHandover() },
    private val linuxGfVpn: () -> Boolean = { desktopPackageChecks().linuxGfVpn() },
    private val windowsPackage: ((String) -> Unit) -> Unit = { desktopPackageChecks().windowsPackage(it) },
    private val service: () -> Unit = { ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.run() },
    private val health: (java.util.UUID, (String) -> Unit) -> Unit = { id, report ->
        ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient.shared.healthCheck(id, report)
    },
    private val exit: (Int) -> Nothing = { kotlin.system.exitProcess(it) },
) {
    fun run(command: DesktopCliCommand) {
        when (command) {
            DesktopCliCommand.LINUX_BYE_DPI_UI_SMOKE -> byeDpi()
            DesktopCliCommand.LINUX_FIRST_LAUNCH_SMOKE -> linuxFirstLaunch()
            DesktopCliCommand.LINUX_PACKAGE_SMOKE -> {
                linuxPackage()
                System.out.flush()
                exit(0)
            }
            DesktopCliCommand.LINUX_INSTALLED_VPN_SMOKE -> runLinuxVpn()
            DesktopCliCommand.LINUX_INSTALLED_GFVPN_SMOKE -> {
                val success = linuxGfVpn()
                System.out.flush()
                exit(if (success) 0 else 1)
            }
            DesktopCliCommand.LINUX_INSTALLED_VPN_HANDOVER_SMOKE -> {
                try {
                    linuxHandover()
                } catch (_: Throwable) {
                    System.out.println("OZERO_HANDOVER_FAILED")
                    System.out.flush()
                    exit(1)
                }
                System.out.flush()
                exit(0)
            }
            DesktopCliCommand.WINDOWS_PACKAGE_SMOKE -> runWindowsPackage()
            DesktopCliCommand.WINDOWS_NETWORK_SERVICE -> service()
            DesktopCliCommand.WINDOWS_NETWORK_SERVICE_HEALTHCHECK -> checkHealth()
        }
    }

    private fun runLinuxVpn() {
        try {
            linuxVpn()
        } catch (failure: Throwable) {
            DesktopApplicationExceptionLogging.recordCaught(
                "Installed Linux VPN smoke",
                "Run installed VPN lifecycle smoke",
                failure,
            )
            val safeMessage = failure.message
                ?.replace(Regex("[\\r\\n\\t]+"), " ")
                ?.take(240)
                .orEmpty()
            System.out.println(
                "OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_FAILED type=${failure.javaClass.name} " +
                    "message=$safeMessage",
            )
            System.out.flush()
            exit(1)
        }
    }

    private fun runWindowsPackage() {
        try {
            windowsPackage(stage)
        } catch (failure: Throwable) {
            val failureType = failure.javaClass.simpleName
                .takeIf { it.matches(Regex("[A-Za-z0-9]{1,64}")) }
                ?: "Unknown"
            stage("package:failed type=$failureType")
            runCatching {
                DesktopLogStore().appendFailure("Windows installed VPN", "Package smoke failed", failure)
            }
            exit(1)
        }
    }

    private fun checkHealth() {
        val requestId = java.util.UUID.randomUUID()
        val clientProcessId = ProcessHandle.current().pid()
        stage("health-rpc-entered")
        stage("health-rpc-entered request=$requestId clientPid=$clientProcessId")
        try {
            health(requestId) { stage ->
                this.stage("request=$requestId clientPid=$clientProcessId client:$stage")
            }
        } catch (failure: Throwable) {
            val failureCategory = when (failure) {
                is java.io.IOException -> "IO"
                is SecurityException -> "SECURITY"
                is IllegalArgumentException -> "INVALID_ARGUMENT"
                is IllegalStateException -> "INVALID_STATE"
                else -> "OTHER"
            }
            stage(
                "request=$requestId clientPid=$clientProcessId client:health-check-failed " +
                    "category=$failureCategory",
            )
            DesktopApplicationExceptionLogging.recordCaught(
                "Windows network service",
                "Run health check",
                failure,
            )
            exit(1)
        }
        stage("health-rpc-returned")
        stage("health-rpc-returned request=$requestId clientPid=$clientProcessId")
    }
}

internal enum class DesktopCliCommand(val argument: String) {
    LINUX_BYE_DPI_UI_SMOKE("--linux-bye-dpi-ui-smoke"),
    LINUX_FIRST_LAUNCH_SMOKE("--linux-first-launch-smoke"),
    LINUX_PACKAGE_SMOKE("--linux-package-smoke"),
    LINUX_INSTALLED_VPN_SMOKE("--linux-installed-vpn-smoke"),
    LINUX_INSTALLED_GFVPN_SMOKE("--linux-installed-gfvpn-smoke"),
    LINUX_INSTALLED_VPN_HANDOVER_SMOKE("--linux-installed-vpn-handover-smoke"),
    WINDOWS_PACKAGE_SMOKE("--windows-package-smoke"),
    WINDOWS_NETWORK_SERVICE("--windows-network-service"),
    WINDOWS_NETWORK_SERVICE_HEALTHCHECK("--windows-network-service-healthcheck"),
}

internal fun desktopCliCommand(args: Array<String>): DesktopCliCommand? =
    DesktopCliCommand.entries.singleOrNull { command -> args.contentEquals(arrayOf(command.argument)) }

private fun recordWindowsHealthcheckStage(stage: String) {
    val path = System.getenv("OZERO_WINDOWS_HEALTHCHECK_STAGE") ?: return
    appendWindowsHealthcheckStage(java.nio.file.Path.of(path), stage)
}

internal fun appendWindowsHealthcheckStage(path: java.nio.file.Path, stage: String) {
    synchronized(windowsHealthcheckStageLock) {
        runCatching {
            java.nio.file.Files.writeString(
                path,
                stage + System.lineSeparator(),
                Charsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        }
    }
}

private val windowsHealthcheckStageLock = Any()

private fun desktopShutdownExecutor() = Executors.newSingleThreadExecutor { task ->
    Thread(task, "ozero-desktop-shutdown").apply { isDaemon = true }
}

@Composable
private fun rememberUrnetworkDesktopConnection() = remember {
    UrnetworkDesktopConnection(
        UrnetworkDesktopHostAdapter(
            DesktopPaths.current.urNetwork(),
            "desktop-1",
            performanceSettings = { DesktopPreferencesStore().load().urNetworkPerformance },
            selectedLocation = { DesktopPreferencesStore().load().urNetworkLocation },
            provideSettings = { DesktopPreferencesStore().load().urNetworkProvideNetwork },
        ),
    )
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun rememberWindowExceptionHandlerFactory(desktopLogStore: DesktopLogStore) = remember(desktopLogStore) {
    WindowExceptionHandlerFactory { window ->
        DesktopApplicationExceptionLogging.composeWindowExceptionHandler(
            desktopLogStore,
            DefaultWindowExceptionHandlerFactory.exceptionHandler(window),
        )
    }
}

@Composable
private fun rememberDesktopUiOverrides(initialOnboarding: Boolean) = remember(initialOnboarding) {
    DesktopAppUiOverrides(
        initialOnboarding = initialOnboarding,
        autoUpdateRuleSets = true,
        seedBundledSubscriptions = true,
    )
}

internal class DesktopAuthPromptDelivery(
    private val enqueue: (() -> Unit) -> Unit,
    private val display: (LinuxAuthPrompt?) -> Unit,
) {
    private var active = true
    private var current: LinuxAuthPrompt? = null

    fun deliver(request: LinuxAuthPrompt?) {
        enqueue {
            if (active) {
                current = request
                display(request)
            } else {
                request?.cancel()
            }
        }
    }

    fun dispose() {
        active = false
        current?.cancel()
        current = null
        display(null)
    }
}

@Composable
private fun DesktopAuthPromptEffect(
    host: DesktopTrayHost,
    authRequest: androidx.compose.runtime.MutableState<LinuxAuthPrompt?>,
) {
    DisposableEffect(host) {
        val delivery = DesktopAuthPromptDelivery(
            enqueue = { SwingUtilities.invokeLater(it) },
            display = { request ->
                authRequest.value = request
                if (request != null) host.show()
            },
        )
        val listener: (LinuxAuthPrompt?) -> Unit = delivery::deliver
        LinuxAuthPromptBridge.prompt = listener
        onDispose {
            if (LinuxAuthPromptBridge.prompt === listener) LinuxAuthPromptBridge.prompt = null
            delivery.dispose()
        }
    }
}

private fun createUrnetworkRelay(
    connection: SingboxDesktopConnection,
    warpConnection: DesktopWarpConnection,
    policyRuntime: DesktopPolicyRuntime,
    byeDpiRuntime: LinuxDesktopVpnRuntime,
    fptnConnection: FptnDesktopConnection,
    urNetworkConnection: UrnetworkDesktopConnection,
): UrnetworkDesktopRelay {
    val factory = UrnetworkRelayDeviceFactory(DesktopPaths.current.urNetwork(), "desktop-1")
    return UrnetworkDesktopRelay(
        connected = {
            fun connected(state: DesktopVpnController.State) =
                state == DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                    state == DesktopVpnController.State.VERIFIED
            val singbox = connection.refreshSnapshot()
            val warp = warpConnection.snapshot()
            val proxy = policyRuntime.snapshot()
            val fptn = fptnConnection.snapshot()
            val singboxConnected = connected(singbox.state) && !singbox.operationPending && !singbox.disconnecting
            val warpConnected =
                (
                    warp.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED ||
                        warp.state == DesktopWarpConnection.State.VERIFIED
                    ) &&
                    !warp.operationPending
            val proxyConnected = connected(proxy.state) && !proxy.operationPending && !proxy.disconnecting
            val fptnConnected = connected(fptn.state) && !fptn.operationPending
            val coreConnected = singboxConnected || warpConnected || proxyConnected
            urNetworkConnection.snapshot().state == UrnetworkDesktopConnection.State.STOPPED &&
                (coreConnected || connected(byeDpiRuntime.state) || fptnConnected)
        },
        policy = {
            DesktopPreferencesStore().load().urNetworkProvideNetwork == UrnetworkDesktopProvideNetwork.ALL ||
                UrnetworkNetworkCost.unmetered()
        },
        open = factory::open,
    )
}

@OptIn(ExperimentalComposeUiApi::class)
internal fun runDesktopApplication(
    exitProcessOnExit: Boolean = true,
) = application(exitProcessOnExit = exitProcessOnExit) {
    val initialOnboarding = remember { shouldShowDesktopOnboarding() }
    val connection = remember { SingboxDesktopConnection() }
    val warpConnection = remember { DesktopWarpConnection() }
    val proxyConnection = remember { DesktopProxyConnection() }
    val routingPolicyStore = remember { DesktopRoutingPolicyStore() }
    val policyRuntime = remember(routingPolicyStore) { DesktopPolicyRuntime(routingPolicyStore) }
    val byeDpiRuntime = remember { LinuxDesktopVpnRuntime() }
    val (fptnConnection, urNetworkConnection, urNetworkRelay) = rememberUrnetworkRelayLifecycle(
        connection, warpConnection, policyRuntime, byeDpiRuntime,
    )
    val trafficStatsStore = remember { DesktopTrafficStatsStore() }
    val autoConnectCoordinator = remember { DesktopAutoConnectCoordinator() }
    val desktopLogStore = remember { DesktopLogStore() }
    val manualProxyOwner = remember { DesktopManualProxyOwner() }
    val shutdownExecutor = remember { desktopShutdownExecutor() }
    val shutdownScope = rememberCoroutineScope()
    val shutdownState = remember { mutableStateOf(DesktopShutdownUiState.IDLE) }
    val windowExceptionHandlerFactory = rememberWindowExceptionHandlerFactory(desktopLogStore)
    val windowIcon = remember { BitmapPainter(desktopLauncherIcon().toComposeImageBitmap()) }

    val uiOverrides = rememberDesktopUiOverrides(initialOnboarding)

    val shutdown = remember {
        DesktopShutdownController(
            state = shutdownState,
            scope = shutdownScope,
            executor = shutdownExecutor,
            blocked = { uiOverrides.backupRestoration.get() },
            beginShutdown = autoConnectCoordinator::beginShutdown,
            closeCoordinator = autoConnectCoordinator::close,
            stop = {
                val stopped = DesktopShutdownSequence(
                    stopPolicy = { policyRuntime.stopAndClose() },
                    stopEngines = listOf(
                        manualProxyOwner::stop,
                        urNetworkRelay::stopAndClose,
                        DesktopProxyEngineFactory::stopMasqueRegistrationAndClose,
                        DesktopProxyEngineFactory::stopOperaCatalogAndClose,
                        uiOverrides.singboxServerProbe::stopAndClose,
                        uiOverrides.byeDpiStrategyScan::stopAndClose,
                        connection::stopAndClose,
                        warpConnection::stopAndClose,
                        proxyConnection::stopAndClose,
                        {
                            byeDpiRuntime.close()
                            true
                        },
                        fptnConnection::stopAndClose,
                        urNetworkConnection::stopAndClose,
                    ),
                    finishTrafficHistory = { stopped ->
                        trafficStatsStore.sessionRecorder().finishAllSessions(
                            endedAt = System.currentTimeMillis(),
                            failed = !stopped,
                        )
                        trafficStatsStore.finishRunningSessions(failed = !stopped)
                    },
                ).stop()
                reportDesktopDiagnosticFlush(stopped, uiOverrides.flushDiagnostics.get())
                stopped
            },
            exit = { exitApplication() },
        )
    }

    CompositionLocalProvider(
        LocalWindowExceptionHandlerFactory provides windowExceptionHandlerFactory,
        LocalDesktopAppUiOverrides provides uiOverrides,
    ) {
        DesktopApplicationWindow(
            windowIcon, shutdown, shutdownState.value, connection, warpConnection, byeDpiRuntime,
            fptnConnection, trafficStatsStore, autoConnectCoordinator, urNetworkConnection, policyRuntime,
            routingPolicyStore, desktopLogStore, manualProxyOwner,
        )
    }
}

@Composable
private fun rememberUrnetworkRelayLifecycle(
    connection: SingboxDesktopConnection,
    warpConnection: DesktopWarpConnection,
    policyRuntime: DesktopPolicyRuntime,
    byeDpiRuntime: LinuxDesktopVpnRuntime,
): Triple<FptnDesktopConnection, UrnetworkDesktopConnection, UrnetworkDesktopRelay> {
    val fptnConnection = remember { FptnDesktopConnection() }
    val urNetworkConnection = rememberUrnetworkDesktopConnection()
    val urNetworkRelay = remember {
        createUrnetworkRelay(
            connection, warpConnection, policyRuntime, byeDpiRuntime, fptnConnection, urNetworkConnection,
        )
    }
    DisposableEffect(urNetworkRelay) {
        urNetworkRelay.start()
        onDispose { urNetworkRelay.stopAndClose() }
    }
    return Triple(fptnConnection, urNetworkConnection, urNetworkRelay)
}

@Composable
private fun androidx.compose.ui.window.ApplicationScope.DesktopApplicationWindow(
    windowIcon: BitmapPainter,
    shutdown: DesktopShutdownController,
    shutdownState: DesktopShutdownUiState,
    connection: SingboxDesktopConnection,
    warpConnection: DesktopWarpConnection,
    byeDpiRuntime: LinuxDesktopVpnRuntime,
    fptnConnection: FptnDesktopConnection,
    trafficStatsStore: DesktopTrafficStatsStore,
    autoConnectCoordinator: DesktopAutoConnectCoordinator,
    urNetworkConnection: UrnetworkDesktopConnection,
    policyRuntime: DesktopPolicyRuntime,
    routingPolicyStore: DesktopRoutingPolicyStore,
    desktopLogStore: DesktopLogStore,
    manualProxyOwner: DesktopManualProxyOwner,
) {
    Window(
        icon = windowIcon,
        onCloseRequest = shutdown::requestShutdown,
        title = "Ozero VPN",
        state = rememberWindowState(width = 460.dp, height = 800.dp),
    ) {
        DisposableEffect(window) {
            val binding = applyDesktopWindowIcons(window)
            onDispose { binding.close() }
        }
        val exit by rememberUpdatedState(shutdown::requestShutdown)
        val host = remember(window) { DesktopTrayHost(window) { exit() } }
        val authRequest = remember { mutableStateOf<LinuxAuthPrompt?>(null) }
        DesktopAuthPromptEffect(host, authRequest)
        CompositionLocalProvider(
            LocalDesktopTray provides host,
            LocalLinuxAuthPrompt provides authRequest.value,
        ) {
            OzeroDesktopApp(
                connection, warpConnection, byeDpiRuntime, fptnConnection, trafficStatsStore,
                autoConnectCoordinator, urNetworkConnection, policyRuntime, routingPolicyStore,
                desktopLogStore, manualProxyOwner,
            ) {
                DesktopShutdownDialog(shutdownState, shutdown::requestShutdown, shutdown::leaveWithLeaseWarning)
            }
        }
    }
}

@Composable
internal fun DesktopShutdownDialog(
    shutdownState: DesktopShutdownUiState,
    onRetry: () -> Unit,
    onLeave: () -> Unit,
) {
    when (shutdownState) {
        DesktopShutdownUiState.IDLE -> Unit
        DesktopShutdownUiState.STOPPING -> AlertDialog(
            onDismissRequest = {},
            title = { Text(desktopString("dialog_shutdown_stopping")) },
            text = { Text(desktopString("dialog_shutdown_wait")) },
            confirmButton = {},
        )
        DesktopShutdownUiState.FAILED -> AlertDialog(
            onDismissRequest = {},
            title = { Text(desktopString("dialog_shutdown_failed")) },
            text = { Text(desktopString("dialog_shutdown_warning")) },
            confirmButton = {
                Button(onClick = onRetry) { Text(desktopString("dialog_shutdown_retry")) }
            },
            dismissButton = {
                TextButton(onClick = onLeave) {
                    Text(desktopString("dialog_shutdown_close"))
                }
            },
        )
    }
}

internal enum class DesktopShutdownUiState {
    IDLE,
    STOPPING,
    FAILED,
}

internal class DesktopPreflightDependencies(
    val routes: () -> Set<DesktopVpnRouteOwner>?,
    val handover: KaringHandover,
)

@Composable
internal fun OzeroDesktopApp(
    connection: SingboxDesktopConnection,
    warpConnection: DesktopWarpConnection,
    byeDpiRuntime: LinuxDesktopVpnRuntime,
    fptnConnection: FptnDesktopConnection,
    desktopTrafficStatsStore: DesktopTrafficStatsStore,
    autoConnectCoordinator: DesktopAutoConnectCoordinator,
    urNetworkConnection: UrnetworkDesktopConnection,
    policyRuntime: DesktopPolicyRuntime,
    routingPolicyStore: DesktopRoutingPolicyStore,
    desktopLogStore: DesktopLogStore,
    suppliedManualProxyOwner: DesktopManualProxyOwner? = null,
    preflight: DesktopPreflightDependencies? = null,
    shutdownDialog: @Composable () -> Unit = {},
) {
    val manualProxyOwner = remember(suppliedManualProxyOwner) { suppliedManualProxyOwner ?: DesktopManualProxyOwner() }
    val ui = LocalDesktopAppUiOverrides.current
    val navigationState = ui.navigationState ?: remember { DesktopAppNavigationState() }
    val initialOnboarding = ui.initialOnboarding
    val state =
        remember(
            connection,
            warpConnection,
            byeDpiRuntime,
            fptnConnection,
            desktopTrafficStatsStore,
            autoConnectCoordinator,
            urNetworkConnection,
            policyRuntime,
            routingPolicyStore,
            desktopLogStore,
            navigationState,
            manualProxyOwner,
            preflight,
        ) {
            DesktopAppState(
                connection,
                warpConnection,
                byeDpiRuntime,
                fptnConnection,
                desktopTrafficStatsStore,
                autoConnectCoordinator,
                urNetworkConnection,
                policyRuntime,
                routingPolicyStore,
                desktopLogStore,
                navigationState,
                initialOnboarding,
                manualProxyOwner = manualProxyOwner,
            ).apply {
                preflight?.let {
                    takeoverRouteSnapshot = it.routes
                    karingHandover = it.handover
                }
            }
        }
    ConfigureDesktopAppState(state, ui)
    LayeredContent(modifier = Modifier.fillMaxSize(), base = {
        // Keep navigation and scroll positions, but cancel work owned by the previous runtime.
        key(state) {
            WindowsNetworkServiceHelpHost(
                support = state.warpRuntimeSupport,
                languageTag = ru.ozero.desktop.settings.DesktopStrings.resolveTag(state.userPreferences.languageTag),
                onRetry = { state.warpProbeGeneration++ },
                autoNotify = ui.warpRuntimeSupport == null && LocalDesktopWarpProbe.current.isSystemProbe,
                overrides = ui.windowsServiceHelp,
            ) { state.DesktopSession() }
        }
    }, overlay = {
        CompositionLocalProvider(
            LocalDesktopLanguageTag provides DesktopStrings.resolveTag(state.userPreferences.languageTag),
        ) {
            shutdownDialog()
        }
    })
}

@Composable
private fun ConfigureDesktopAppState(state: DesktopAppState, ui: DesktopAppUiOverrides) {
    state.ui = ui
    state.settingsScrollState = ui.settingsScrollState ?: rememberLazyListState()
    state.singboxSettingsScrollState = ui.singboxSettingsScrollState ?: rememberLazyListState()
    state.fptnSettingsScrollState = ui.fptnSettingsScrollState ?: rememberScrollState()
    state.gfVpnSettingsScrollState = rememberLazyListState()
    state.warpSettingsScrollState = ui.warpSettingsScrollState ?: rememberScrollState()
    state.masqueSettingsScrollState = ui.masqueSettingsScrollState ?: rememberScrollState()
    state.splitTunnelScrollState = ui.splitTunnelScrollState ?: rememberScrollState()
    state.operaSettingsScrollState = ui.operaSettingsScrollState ?: rememberScrollState()
    state.trafficStatsListState = ui.trafficStatsListState ?: rememberLazyListState()
    state.backupDialogLauncher = ui.backupDialogLauncher ?: remember(state) {
        SystemDesktopBackupDialogLauncher { state.userPreferences.languageTag }
    }
    state.warpRuntimeSupport = ui.warpRuntimeSupport
        ?: rememberDesktopWarpRuntimeSupport(retryGeneration = state.warpProbeGeneration)
    state.policyProbe = LocalDesktopPolicyProbe.current
}

@Composable
private fun DesktopAppState.DesktopSession() {
    coroutineScope = rememberCoroutineScope { coroutineExceptionHandler }
    val flush = remember(this) { { diagnosticQueue.closeAndFlush() } }
    val sessionUi = ui
    androidx.compose.runtime.DisposableEffect(sessionUi, flush) {
        sessionUi.flushDiagnostics.set(flush)
        onDispose { sessionUi.flushDiagnostics.compareAndSet(flush, null) }
    }
    // A pending rollback is never a usable workspace. Stop background mutators and
    // retain only the recovery notice and normal window shutdown.
    if (desktopBackupRecoveryRequired) {
        DesktopAppContent()
        return
    }
    if (ui.autoUpdateRuleSets && !desktopBackupRestoring) {
        DesktopRuleSetAutoUpdate(ruleSetStore, routingPolicyStore) {
            runCatching { routingBackupBoundary.committedConfig() }.getOrNull()
        }
    }
    MonitorDesktopConnections()

    LaunchedEffect(engineUnavailableReason) {
        engineUnavailableReason?.let { recordDesktopEvent(DesktopLogStore.Level.WARN, "Connection", it) }
    }

    LaunchedEffect(activeEngineId, policyRuntime.currentPolicySession) {
        val lookupSession = desktopConnectionIpMetadata?.session
        if (lookupSession != null && lookupSession !== policyRuntime.currentPolicySession) {
            cancelDesktopIpMetadataLookup()
        }
        if (activeEngineId == null) {
            if (previousActiveEngineId != null) cancelDesktopIpMetadataLookup()
        } else {
            val metadataEngineId = desktopIpMetadataLookup.get()?.engineId
            if (metadataEngineId != null && !metadataEngineId.equals(activeEngineId, ignoreCase = true)) {
                cancelDesktopIpMetadataLookup()
            }
        }
        previousActiveEngineId = activeEngineId
    }
    LaunchedEffect(settingsDestination) {
        if (settingsDestination == SettingsDestination.Logs) refreshDesktopLogs()
    }
    LaunchedEffect(Unit) {
        recordDesktopEvent(
            DesktopLogStore.Level.INFO,
            "Ozero",
            "Desktop запущен: ${System.getProperty("os.name")}",
        )
    }

    DesktopAppContent()
}

@Composable
internal fun DesktopAppState.MonitorDesktopConnections(publishProxySnapshot: () -> Boolean = { true }) {
    MonitorDesktopBackgroundTasks()
    LaunchedEffect(connectionMonitor) {
        val warpNetworkObserver = DesktopWarpNetworkObserver(
            activeGeneration = warpConnection::activeNetworkGuardGeneration,
            markChanged = warpConnection::markPhysicalNetworkChanged,
            fingerprint = { withContext(Dispatchers.IO) { DesktopPhysicalNetworkFingerprint.currentForPolicy() } },
        )
        // Engine publishers hold their controller locks. Dispatch collectors outside Compose to avoid
        // lock inversion when the UI reads a snapshot during a switch.
        launch(Dispatchers.Default) { connectionMonitor.collectSingboxState() }
        launch(Dispatchers.Default) { connectionMonitor.collectFptnState() }
        launch(Dispatchers.Default) { connectionMonitor.collectWarpState() }
        launch(Dispatchers.IO) {
            warpConnection.observedState
                .map { warpConnection.activeNetworkGuardGeneration() }
                .distinctUntilChanged()
                .collect { warpNetworkObserver.observeSession(it) }
        }
        launch(Dispatchers.IO) {
            DesktopVpnNetworkChanges.policyEvents().drop(1).collect { event ->
                singboxCandidateMemory.onPolicyEvent(event)
                manualProxyOwner.networkChanged()
                withContext(Dispatchers.Main) { manualProxySnapshot = manualProxyOwner.snapshot() }
                launch {
                    manualProxyOwner.recheck()
                    withContext(Dispatchers.Main) { manualProxySnapshot = manualProxyOwner.snapshot() }
                }
                policyRuntime.networkChanged()
                warpNetworkObserver.recheck()
            }
        }
        launch(Dispatchers.IO) {
            while (isActive) {
                delay(30_000)
                manualProxyOwner.recheck()
            }
        }
        val wakeDetector = PolicyWakeDetector()
        connectionMonitor.run { tick ->
            if (wakeDetector.observe(PolicyTime.now())) {
                policyRuntime.networkChanged()
                manualProxyOwner.networkChanged()
                manualProxySnapshot = manualProxyOwner.snapshot()
                launch(Dispatchers.IO) {
                    manualProxyOwner.recheck()
                    withContext(Dispatchers.Main) { manualProxySnapshot = manualProxyOwner.snapshot() }
                }
                warpNetworkObserver.recheck()
            }
            withContext(Dispatchers.IO) { scheduleDesktopPolicyRecheck() }
            for (event in tick.transition.events) {
                val failure = event.failure
                if (failure != null) {
                    recordDesktopFailure(event.component, event.message, failure)
                } else {
                    recordDesktopEvent(event.level, event.component, event.message)
                }
            }
            tick.transition.profileError?.let { profileError = it }
            publishTrafficHistoryUpdate(tick.traffic)
            manualProxySnapshot = manualProxyOwner.snapshot()
            connectionSnapshot = tick.snapshots.singbox
            warpConnectionSnapshot = tick.snapshots.warp
            if (publishProxySnapshot()) proxyConnectionSnapshot = tick.snapshots.proxy
            byeDpiState = tick.snapshots.byeDpiState
            byeDpiFailure = tick.snapshots.byeDpiFailure
            fptnSnapshot = tick.snapshots.fptn
            urNetworkSnapshot = tick.snapshots.urNetwork
        }
    }
}

@Composable
private fun DesktopAppState.MonitorDesktopBackgroundTasks() {
    LaunchedEffect(warpAutoConfig) {
        while (isActive) {
            warpCooldownRemainingMs = warpAutoConfig.remainingCooldownMs()
            delay(WARP_COOLDOWN_POLL_MS)
        }
    }
    LaunchedEffect(Unit) {
        if (autoConnectAtLaunch) {
            runCatching {
                autoStartManager.checkSavedRegistrationAtLaunch()
            }.onSuccess { warning ->
                setLoginNotice(warning)
            }.onFailure {
                autoStartErrorMessage.setResource(loginMessageKey(it.message, "desktop_login_enable"))
            }
        } else if (!preferenceGenerationBlocked && !userPreferences.autoConnect) {
            runCatching {
                autoStartManager.recoverPendingXdgDisable(preferencesStore)
            }.onSuccess { warning ->
                if (warning != null) {
                    autoStartErrorMessage.setResource(loginMessageKey(warning, "desktop_login_disable"))
                }
            }.onFailure {
                autoStartErrorMessage.setResource(loginMessageKey(it.message, "desktop_login_disable"))
            }
        }
    }
    LaunchedEffect(subscriptionGroups, userPreferences.singboxSelectionId) {
        if (profile == null && !singboxAutomaticSelected && userPreferences.singboxSelectionId != null) {
            val selectedId = selectedSubscriptionProfileId
            val saved = selectedId?.let { id ->
                subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }.firstOrNull { it.id == id }
            }
            if (saved != null) {
                val unsupported = "Сохранённый сервер подписки больше не поддерживается desktop."
                runCatching { SingboxDesktopProfile.parse(saved.profileJson) }
                    .onSuccess {
                        profile = it
                        if (subscriptionError == unsupported) subscriptionError = null
                    }
                    .onFailure { subscriptionError = unsupported }
            }
        }
    }
    val currentRefreshDueSubscriptions = rememberUpdatedState(refreshDueSubscriptions)
    LaunchedEffect(subscriptionStore, onboarding, ui.seedBundledSubscriptions) {
        var seeded = !ui.seedBundledSubscriptions
        while (isActive) {
            if (!onboarding) {
                if (!seeded) seeded = seedBundledSingboxSubscriptions()
                currentRefreshDueSubscriptions.value()
            }
            refreshDueGfVpn()
            delay(SUBSCRIPTION_AUTO_UPDATE_TICK_MS)
        }
    }
}
