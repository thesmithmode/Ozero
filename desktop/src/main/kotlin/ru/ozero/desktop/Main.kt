package ru.ozero.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DefaultWindowExceptionHandlerFactory
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GridLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.io.File
import java.io.FilenameFilter
import java.security.MessageDigest
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import javax.swing.JPasswordField
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopSupport
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.byedpi.shouldUseByeDpiSingboxChain
import ru.ozero.desktop.engines.byedpi.startStandaloneByeDpi
import ru.ozero.desktop.engines.linux.DesktopLinuxTrafficSampler
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.masterdns.createMasterDnsPolicyTargetFactory
import ru.ozero.desktop.settings.FptnDesktopSettingsScreen
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopKillSwitchInfo
import ru.ozero.desktop.settings.UrnetworkDesktopSettingsScreen
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopSingboxChainConfig
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyEnginePlan
import ru.ozero.desktop.engines.singbox.DesktopProxyTargetAvailability
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.engines.singbox.PolicyTunTargetProxy
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.desktopRouteConflictInstructions
import ru.ozero.desktop.vpn.core.desktopRouteConflictPrompt
import ru.ozero.desktop.vpn.core.desktopRouteConflictTitle
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.engines.warp.cancelWarpConnectAttempt
import ru.ozero.desktop.engines.warp.DesktopWarpFirstConnect
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.desktop.engines.warp.warpStartupFailureOutcome
import ru.ozero.desktop.settings.DesktopAboutScreen
import ru.ozero.desktop.settings.DesktopAutoModeSettingsScreen
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsEditor
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DESKTOP_SELECTABLE_ENGINE_IDS
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopLiveTraffic
import ru.ozero.desktop.settings.DesktopSpeedHistory
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopOperaSettingsScreen
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopMasqueSettingsScreen
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.FptnDesktopServerSelection
import ru.ozero.desktop.settings.DesktopFptnSniSettings
import ru.ozero.desktop.settings.FptnSniEditorUiActions
import ru.ozero.desktop.settings.FptnSniEditorUiState
import ru.ozero.desktop.settings.DEFAULT_FPTN_SNI_DOMAIN
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
import ru.ozero.desktop.settings.DesktopMasterDnsConfigStore
import ru.ozero.desktop.settings.DesktopMasterDnsSettingsScreen
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopLogEntryRow
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.desktop.settings.DesktopLogFilter
import ru.ozero.desktop.settings.DesktopServersScreen
import ru.ozero.desktop.engines.gfvpn.GfVpnDesktopRuntimeSupport
import ru.ozero.desktop.settings.DesktopSplitTunnelScreen
import ru.ozero.desktop.settings.DesktopRoutingPolicyAdapter
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopTrafficSessionObservation
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopTrafficStatsScreen
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.DesktopColorModeSettingsScreen
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.enginewarp.DnsPresets
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.settings.editDesktopWarpProfile
import ru.ozero.desktop.settings.DesktopSubscriptionClient
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionRefreshException
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.ALL_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.AUTO_SUBSCRIPTIONS_REFRESH_ID
import ru.ozero.desktop.settings.refreshDesktopSubscriptionBatch
import ru.ozero.desktop.settings.dueDesktopSubscriptions
import ru.ozero.desktop.settings.updateDesktopSubscriptionSource
import ru.ozero.desktop.settings.removeDesktopSubscriptionGroup
import ru.ozero.desktop.settings.SingboxProfileSettingsScreen
import ru.ozero.desktop.settings.WarpProfileSettingsScreen
import ru.ozero.desktop.settings.desktopGfVpnServerOptions
import ru.ozero.desktop.settings.nextDesktopWarpProfileSlotName
import ru.ozero.desktop.settings.resolveDesktopWarpProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.enginewarp.WarpEditDraft

private typealias DesktopEngineStarter =
    (String, Boolean, DesktopWarpProfileSlot?) -> CompletableFuture<DesktopEngineStartOutcome>
private typealias DesktopEngineAttemptStarter = (String, Boolean) -> CompletableFuture<DesktopEngineStartOutcome>

private fun startByeDpiSingboxChainWithOutcome(
    profile: SingboxDesktopProfile,
    connection: DesktopPolicyRuntime,
    bypassLan: Boolean,
    byeDpiConfigJson: String = "{\"socksPort\":0}",
    additionalTargetFactories: List<PolicyTunTargetFactory> = emptyList(),
    consentHandover: Boolean = false,
    ipv6Enabled: Boolean = false,
    dnsServerAddress: String = "1.1.1.1",
): CompletableFuture<DesktopEngineStartOutcome> {
    var head: BundledByeDpiRuntime? = null
    var tailRuntime: BundledSingboxRuntime? = null
    var chain: DesktopProxyChainEngine? = null
    return try {
        val headRuntime = BundledByeDpiRuntime().also { head = it }
        check(headRuntime.availability().availableForFullTunnel) { headRuntime.availability().reason }
        val singboxRuntime = BundledSingboxRuntime.extract().also { tailRuntime = it }
        val singbox = singboxRuntime.createEngine(profile)
        chain = DesktopProxyChainEngine(
            head = headRuntime,
            tail = singbox,
            headConfigJson = byeDpiConfigJson,
            tailConfigJson = profile.sourceJson,
            ownedResources = listOf(singboxRuntime),
        )
        head = null
        tailRuntime = null
        val engineChain = checkNotNull(chain)
        connection.connectWithOutcome(
            engineChain,
            "",
            profile.upstreamHosts,
            bypassLan,
            routingEngineId = "byedpi-singbox",
            additionalTargetFactories = additionalTargetFactories,
            consentHandover = consentHandover,
            ipv6Enabled = ipv6Enabled,
            dnsServerAddress = dnsServerAddress,
        ).thenApply { result ->
            when (result) {
                DesktopProxyConnection.StartOutcome.Started -> DesktopEngineStartOutcome.Started
                DesktopProxyConnection.StartOutcome.Cancelled -> DesktopEngineStartOutcome.Cancelled
                DesktopProxyConnection.StartOutcome.Rejected -> {
                    val closed = runCatching {
                        engineChain.close()
                        true
                    }.getOrDefault(false)
                    if (closed) {
                        DesktopEngineStartOutcome.Rejected
                    } else {
                        DesktopEngineStartOutcome.Failed(false, "Не удалось закрыть неиспользованную цепочку движков.")
                    }
                }
                is DesktopProxyConnection.StartOutcome.Failed -> {
                    val details = linuxHelperFailureDetails(result.failure)
                    DesktopEngineStartOutcome.Failed(
                        result.cleanupComplete,
                        result.message,
                        details?.errorCode,
                        details?.conflictInterface,
                        details?.conflictOwner,
                        details?.handoverManager,
                    )
                }
            }
        }
    } catch (failure: Throwable) {
        val cleaned = runCatching {
            if (chain != null) {
                chain?.close()
            } else {
                head?.close()
                tailRuntime?.close()
            }
            true
        }.getOrDefault(false)
        CompletableFuture.completedFuture(
            DesktopEngineStartOutcome.Failed(
                cleanupComplete = cleaned,
                message = failure.message ?: "Не удалось подготовить цепочку ByeDPI → Sing-box.",
            ),
        )
    }
}

private class OwnedSingboxProxyEngine(
    runtime: BundledSingboxRuntime,
    profile: SingboxDesktopProfile,
) : ru.ozero.desktop.vpn.core.DesktopProxyEngine, AutoCloseable {
    private val runtimeOwner = runtime
    private val delegate = runtime.createEngine(profile)
    override val id: String = "singbox"

    override fun start(configJson: String) = delegate.start(configJson)

    override fun close() {
        var failure: Throwable? = null
        try {
            delegate.close()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            runtimeOwner.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure?.addSuppressed(error)
        }
        failure?.let { throw IllegalStateException("The sing-box proxy runtime did not close cleanly", it) }
    }
}

fun main(args: Array<String>) {
    recordWindowsHealthcheckStage("main-entered")
    DesktopApplicationExceptionLogging.installDefaultUncaughtExceptionHandler()
    if (args.contentEquals(arrayOf("--linux-bye-dpi-ui-smoke"))) {
        runByeDpiPackageUiSmoke()
        return
    }
    if (args.contentEquals(arrayOf("--linux-package-smoke"))) {
        DesktopLinuxPackageSmoke.run(installedPackageSmoke = true)
        System.out.flush()
        kotlin.system.exitProcess(0)
    }
    if (args.contentEquals(arrayOf("--linux-installed-vpn-smoke"))) {
        try {
            InstalledLinuxVpnLifecycleSmoke.run()
        } catch (failure: Throwable) {
            DesktopApplicationExceptionLogging.recordCaught(
                "Installed Linux VPN smoke",
                "Run installed VPN lifecycle smoke",
                failure,
            )
            System.out.println("OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_FAILED type=${failure.javaClass.name}")
            System.out.flush()
            kotlin.system.exitProcess(1)
        }
        return
    }
    if (args.contentEquals(arrayOf("--windows-package-smoke"))) {
        try {
            DesktopWindowsPackageSmoke.run(::recordWindowsHealthcheckStage)
        } catch (failure: Throwable) {
            recordWindowsHealthcheckStage("package:failed type=${failure.javaClass.name}")
            DesktopApplicationExceptionLogging.recordCaught("Windows installed VPN", "Package smoke", failure)
            kotlin.system.exitProcess(1)
        }
        return
    }
    if (args.contentEquals(arrayOf("--windows-network-service"))) {
        ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.run()
        return
    }
    if (args.contentEquals(arrayOf("--windows-network-service-healthcheck"))) {
        val requestId = java.util.UUID.randomUUID()
        val clientProcessId = ProcessHandle.current().pid()
        recordWindowsHealthcheckStage("health-rpc-entered")
        recordWindowsHealthcheckStage("health-rpc-entered request=$requestId clientPid=$clientProcessId")
        try {
            ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient.shared.healthCheck(requestId) { stage ->
                recordWindowsHealthcheckStage("request=$requestId clientPid=$clientProcessId client:$stage")
            }
            recordWindowsHealthcheckStage("health-rpc-returned")
        } catch (failure: Throwable) {
            val failureType = failure.javaClass.name
            recordWindowsHealthcheckStage(
                "request=$requestId clientPid=$clientProcessId client:health-check-failed type=$failureType",
            )
            DesktopApplicationExceptionLogging.recordCaught("Windows network service", "Run health check", failure)
            kotlin.system.exitProcess(1)
        }
        recordWindowsHealthcheckStage("health-rpc-returned")
        recordWindowsHealthcheckStage("health-rpc-returned request=$requestId clientPid=$clientProcessId")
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
            launch = ::runDesktopApplication,
        )
    } finally {
        instanceLock.close()
    }
}

private fun recordWindowsHealthcheckStage(stage: String) {
    val path = System.getenv("OZERO_WINDOWS_HEALTHCHECK_STAGE") ?: return
    runCatching {
        java.nio.file.Files.writeString(
            java.nio.file.Path.of(path),
            stage + System.lineSeparator(),
            Charsets.UTF_8,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.APPEND,
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun runDesktopApplication() = application {
    val connection = remember { SingboxDesktopConnection() }
    val warpConnection = remember { DesktopWarpConnection() }
    val proxyConnection = remember { DesktopProxyConnection() }
    val routingPolicyStore = remember { DesktopRoutingPolicyStore() }
    val policyRuntime = remember(routingPolicyStore) { DesktopPolicyRuntime(routingPolicyStore) }
    val byeDpiRuntime = remember { LinuxDesktopVpnRuntime() }
    val fptnConnection = remember { FptnDesktopConnection() }
    val urNetworkConnection = remember {
        UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(DesktopPaths.current.urNetwork(), "desktop-1"))
    }
    val trafficStatsStore = remember { DesktopTrafficStatsStore() }
    val autoConnectCoordinator = remember { DesktopAutoConnectCoordinator() }
    val desktopLogStore = remember { DesktopLogStore() }
    val shutdownExecutor = remember {
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "ozero-desktop-shutdown").apply { isDaemon = true }
        }
    }
    val shutdownScope = rememberCoroutineScope()
    var shutdownState by remember { mutableStateOf(DesktopShutdownUiState.IDLE) }
    val windowExceptionHandlerFactory = remember(desktopLogStore) {
        WindowExceptionHandlerFactory { window ->
            DesktopApplicationExceptionLogging.composeWindowExceptionHandler(
                desktopLogStore,
                DefaultWindowExceptionHandlerFactory.exceptionHandler(window),
            )
        }
    }
    val windowIcon = remember { BitmapPainter(OzeroDesktopLogo.bitmap) }

    fun requestShutdown() {
        if (shutdownState == DesktopShutdownUiState.STOPPING) return
        shutdownState = DesktopShutdownUiState.STOPPING
        val stopTask = shutdownExecutor.submit<Boolean> {
            DesktopShutdownSequence(
                stopPolicy = { policyRuntime.stopAndClose() },
                stopEngines = listOf(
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
        }
        shutdownScope.launch {
            val stopped = withContext(Dispatchers.IO) {
                try {
                    stopTask.get(DESKTOP_SHUTDOWN_BUDGET_SECONDS, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    stopTask.cancel(true)
                    false
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                } catch (failure: Exception) {
                    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Wait for shutdown", failure)
                    false
                }
            }
            if (stopped) {
                shutdownExecutor.shutdown()
                autoConnectCoordinator.close()
                exitApplication()
            } else {
                shutdownState = DesktopShutdownUiState.FAILED
            }
        }
    }

    fun leaveWithLeaseWarning() {
        shutdownExecutor.shutdownNow()
        autoConnectCoordinator.close()
        exitApplication()
    }

    CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides windowExceptionHandlerFactory) {
        Window(
            icon = windowIcon,
            onCloseRequest = ::requestShutdown,
            title = "Ozero VPN",
            state = rememberWindowState(width = 460.dp, height = 800.dp),
        ) {
            androidx.compose.foundation.layout.Box {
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
                    desktopLogStore,
                )
                when (shutdownState) {
                    DesktopShutdownUiState.IDLE -> Unit
                    DesktopShutdownUiState.STOPPING -> AlertDialog(
                        onDismissRequest = {},
                        title = { Text("Останавливаю подключения") },
                        text = { Text("Подождите, пока Ozero отключит туннели и восстановит сетевые настройки.") },
                        confirmButton = {},
                    )
                    DesktopShutdownUiState.FAILED -> AlertDialog(
                        onDismissRequest = {},
                        title = { Text("Не удалось полностью остановить подключения") },
                        text = {
                            Text(
                                "Повторите остановку. Если закрыть приложение сейчас, защитный сетевой lease " +
                                    "может остаться активным и блокировать интернет до ручной очистки.",
                            )
                        },
                        confirmButton = {
                            Button(onClick = ::requestShutdown) { Text("Повторить остановку") }
                        },
                        dismissButton = {
                            TextButton(onClick = ::leaveWithLeaseWarning) {
                                Text("Закрыть приложение")
                            }
                        },
                    )
                }
            }
        }
    }
}

private enum class DesktopShutdownUiState {
    IDLE,
    STOPPING,
    FAILED,
}

private const val DESKTOP_SHUTDOWN_BUDGET_SECONDS = 60L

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
    settingsScrollState: ScrollState = rememberScrollState(),
) {
    val linuxTrafficSampler = remember { DesktopLinuxTrafficSampler() }
    var selectedTab by remember { mutableStateOf(DesktopTab.Home) }
    val loadedRoutingPolicy = remember(routingPolicyStore) { runCatching { routingPolicyStore.load() } }
    var routingPolicy by remember(routingPolicyStore) {
        mutableStateOf(
            DesktopRoutingPolicyAdapter.toEditor(
                loadedRoutingPolicy.getOrElse {
                    DesktopRoutingPolicyStore.defaultPolicy()
                }
            )
        )
    }
    var routingMatchModes by remember(routingPolicyStore) {
        mutableStateOf(
            DesktopRoutingPolicyAdapter.matchModes(
                loadedRoutingPolicy.getOrElse {
                    DesktopRoutingPolicyStore.defaultPolicy()
                }
            )
        )
    }
    var routingPolicyError by remember {
        mutableStateOf(if (loadedRoutingPolicy.isFailure) "Не удалось загрузить правила маршрутизации." else null)
    }
    var routingPolicyValid by remember(routingPolicyStore) { mutableStateOf(loadedRoutingPolicy.isSuccess) }
    val preferencesStore = remember { DesktopPreferencesStore() }
    var userPreferences by remember(preferencesStore) {
        mutableStateOf(
            runCatching { preferencesStore.loadMigratingLegacyAppMode() }
                .getOrDefault(DesktopUserPreferences()),
        )
    }
    var appMode by remember { mutableStateOf(userPreferences.appMode) }
    var colorModeSaveError by remember { mutableStateOf<String?>(null) }
    var settingsSource by remember { mutableStateOf(DesktopTab.Settings) }
    var settingsDestination by remember { mutableStateOf<SettingsDestination?>(null) }
    var profile by remember { mutableStateOf<SingboxDesktopProfile?>(null) }
    var profileError by remember { mutableStateOf<String?>(null) }
    var handoverPrompt by remember { mutableStateOf<DesktopRouteConflictPrompt?>(null) }
    var handoverRetryInProgress by remember { mutableStateOf(false) }
    var handoverRetryError by remember { mutableStateOf<String?>(null) }
    val subscriptionStore = remember { DesktopSubscriptionStore() }
    val loadedSubscriptionGroups = remember(subscriptionStore) {
        runCatching { subscriptionStore.load() }.onFailure { failure ->
            DesktopApplicationExceptionLogging.recordCaught("sing-box", "Load saved subscriptions", failure)
        }
    }
    var subscriptionGroups by remember(subscriptionStore) {
        mutableStateOf(loadedSubscriptionGroups.getOrDefault(emptyList()))
    }
    var refreshingSubscriptionId by remember { mutableStateOf<String?>(null) }
    var subscriptionError by remember {
        mutableStateOf(if (loadedSubscriptionGroups.isFailure) "Не удалось загрузить подписки sing-box." else null)
    }
    val subscriptionClient = remember { DesktopSubscriptionClient() }
    val desktopIpInfoProvider = remember { DesktopIpInfoProvider() }
    val autoStartManager = remember { DesktopAutoStartManager() }
    var autoStartError by remember { mutableStateOf<String?>(null) }
    val policyDnsServerAddress = remember(userPreferences.dnsPresetId) {
        DnsPresets.ALL.first { it.id == userPreferences.dnsPresetId }.servers.first { '.' in it }
    }
    val autoConnectAtLaunch = remember { userPreferences.autoConnect }
    var autoConnectStartupHandled by remember { mutableStateOf(false) }
    var splitTunnelError by remember { mutableStateOf<String?>(null) }
    val warpProfileStore = remember { DesktopWarpProfileStore() }
    val loadedWarpProfiles = remember(warpProfileStore) { runCatching { warpProfileStore.load() } }
    var warpProfiles by remember(warpProfileStore) {
        mutableStateOf(loadedWarpProfiles.getOrDefault(emptyList()))
    }
    val masqueProfileStore = remember { DesktopMasqueProfileStore() }
    val loadedMasqueSettings = remember(masqueProfileStore) { runCatching { masqueProfileStore.load() } }
    var masqueSettings by remember(masqueProfileStore) {
        mutableStateOf(loadedMasqueSettings.getOrDefault(DesktopMasqueSettings()))
    }
    var masqueBusy by remember { mutableStateOf(false) }
    var masqueError by remember {
        mutableStateOf(if (loadedMasqueSettings.isFailure) "Не удалось загрузить MASQUE-профиль." else null)
    }
    val fptnTokenStore = remember { DesktopFptnTokenStore() }
    val loadedFptnToken = remember(fptnTokenStore) { runCatching { fptnTokenStore.load() } }
    var fptnRawToken by remember(fptnTokenStore) {
        mutableStateOf(loadedFptnToken.getOrNull()?.rawToken)
    }
    val masterDnsConfigStore = remember { DesktopMasterDnsConfigStore() }
    val loadedMasterDnsConfig = remember(masterDnsConfigStore) { runCatching { masterDnsConfigStore.load() } }
    var masterDnsConfig by remember(masterDnsConfigStore) {
        mutableStateOf(loadedMasterDnsConfig.getOrDefault(DesktopMasterDnsConfig()))
    }
    var masterDnsError by remember {
        mutableStateOf(if (loadedMasterDnsConfig.isFailure) "Не удалось загрузить конфигурацию MasterDNS." else null)
    }

    val savedWarpProfileId = userPreferences.selectedServerId
        ?.takeIf { userPreferences.lastEngineId == WARP_ENGINE_ID && it.startsWith(WARP_PROFILE_ID_PREFIX) }
        ?.removePrefix(WARP_PROFILE_ID_PREFIX)
    var preferredWarpProfileId by remember(warpProfileStore) { mutableStateOf(savedWarpProfileId) }
    val selectedWarpProfile = resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)
    val selectedWarpProfileId = selectedWarpProfile?.id
    val warpRuntimeSupport = remember { DesktopWarpSupport.current() }
    var warpProfileError by remember {
        mutableStateOf(
            if (loadedWarpProfiles.isFailure) "Не удалось загрузить сохранённые WARP-профили." else null,
        )
    }
    val warpAutoConfig = remember { DesktopWarpAutoConfig() }
    val warpFirstConnect = remember(warpAutoConfig) { DesktopWarpFirstConnect(warpAutoConfig) }
    var warpRegistrationInProgress by remember { mutableStateOf(false) }
    var warpRegistrationProgress by remember { mutableStateOf<String?>(null) }
    var warpRegistrationCurrent by remember { mutableStateOf(0) }
    var warpRegistrationTotal by remember { mutableStateOf(0) }
    var warpCooldownRemainingMs by remember { mutableStateOf(warpAutoConfig.remainingCooldownMs()) }
    var warpRegistrationJob by remember { mutableStateOf<Job?>(null) }
    val warpFirstConnectCancellation = remember { AtomicReference<AtomicBoolean?>(null) }
    var profileSaveError by remember { mutableStateOf<String?>(null) }
    val desktopDnsSettings = DesktopDnsSettings(
        selectedPresetId = userPreferences.dnsPresetId,
        onPresetSelected = { presetId ->
            val updated = userPreferences.copy(dnsPresetId = presetId)
            runCatching { preferencesStore.save(updated) }
                .onSuccess {
                    userPreferences = updated
                    profileSaveError = null
                }
                .onFailure { profileSaveError = "Не удалось сохранить DNS-сервер." }
        },
    )
    var connectionSnapshot by remember { mutableStateOf(connection.snapshot()) }
    var warpConnectionSnapshot by remember { mutableStateOf(warpConnection.snapshot()) }
    var desktopConnectionIpMetadata by remember { mutableStateOf<DesktopConnectionIpMetadata?>(null) }
    val desktopIpMetadataRequestGeneration = remember { AtomicLong() }
    val desktopIpMetadataLookupJob = remember { AtomicReference<Job?>(null) }
    val desktopIpMetadataLookupEngineId = remember { AtomicReference<String?>(null) }
    val warpSessionBusy = warpConnectionSnapshot.operationPending || warpConnectionSnapshot.sessionPresent
    var proxyConnectionSnapshot by remember { mutableStateOf(policyRuntime.snapshot()) }
    var byeDpiState by remember { mutableStateOf(byeDpiRuntime.state) }
    var byeDpiFailure by remember { mutableStateOf<String?>(byeDpiRuntime.failure?.message) }
    var byeDpiOperationPending by remember { mutableStateOf(false) }
    val byeDpiSettingsStore = remember { DesktopByeDpiSettingsStore() }
    val loadedByeDpiSettings = remember(byeDpiSettingsStore) { runCatching { byeDpiSettingsStore.load() } }
    var byeDpiSettings by remember(byeDpiSettingsStore) {
        mutableStateOf(loadedByeDpiSettings.getOrDefault(DesktopByeDpiSettings()))
    }
    var byeDpiSettingsError by remember {
        mutableStateOf(if (loadedByeDpiSettings.isFailure) "Не удалось загрузить параметры ByeDPI." else null)
    }
    var autoConnectPending by remember { mutableStateOf(false) }
    var fptnSnapshot by remember { mutableStateOf(fptnConnection.snapshot()) }
    var urNetworkSnapshot by remember { mutableStateOf(urNetworkConnection.snapshot()) }
    var fptnToken by remember(fptnTokenStore) {
        mutableStateOf(loadedFptnToken.getOrNull()?.token)
    }
    var selectedFptnServer by remember(fptnTokenStore) {
        mutableStateOf(
            FptnDesktopServerSelection.resolve(
                userPreferences.fptnServerId,
                loadedFptnToken.getOrNull()?.token?.servers.orEmpty(),
            ).server,
        )
    }
    var fptnSni by remember { mutableStateOf(userPreferences.fptnSniDomain) }
    var fptnSniDraft by remember { mutableStateOf(userPreferences.fptnSniDomain) }
    var fptnSniError by remember { mutableStateOf<String?>(null) }
    var fptnImportError by remember {
        mutableStateOf(if (loadedFptnToken.isFailure) "Не удалось загрузить сохранённый FPTN-токен." else null)
    }
    var fptnServerPreferenceError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(fptnToken?.servers, selectedFptnServer, userPreferences.fptnServerId) {
        val resolution = FptnDesktopServerSelection.resolve(
            selectedFptnServer?.let(FptnDesktopServerSelection::serverId) ?: userPreferences.fptnServerId,
            fptnToken?.servers.orEmpty(),
        )
        if (resolution.server != selectedFptnServer) selectedFptnServer = resolution.server
        if (resolution.serverId != userPreferences.fptnServerId) {
            val updated = userPreferences.copy(fptnServerId = resolution.serverId)
            runCatching { preferencesStore.save(updated) }
                .onSuccess {
                    userPreferences = updated
                    fptnServerPreferenceError = null
                }
                .onFailure { fptnServerPreferenceError = "Не удалось сохранить сервер FPTN." }
        }
    }
    val byeDpiCapabilities = remember { ByeDpiDesktopSupport.currentCapabilities() }
    LaunchedEffect(warpAutoConfig) {
        while (isActive) {
            warpCooldownRemainingMs = warpAutoConfig.remainingCooldownMs()
            delay(WARP_COOLDOWN_POLL_MS)
        }
    }
    LaunchedEffect(Unit) {
        if (autoConnectAtLaunch) {
            runCatching {
                if (!autoStartManager.isEnabled()) autoStartManager.enable()
            }.onFailure {
                autoStartError = it.message ?: "Не удалось включить запуск Ozero при входе."
            }
        }
    }
    val coroutineExceptionHandler = remember(desktopLogStore) {
        DesktopApplicationExceptionLogging.coroutineExceptionHandler(desktopLogStore)
    }
    val coroutineScope = rememberCoroutineScope { coroutineExceptionHandler }
    val cancelDesktopIpMetadataLookup = {
        desktopIpMetadataRequestGeneration.incrementAndGet()
        desktopIpMetadataLookupJob.getAndSet(null)?.cancel()
        desktopIpMetadataLookupEngineId.set(null)
        SwingUtilities.invokeLater { desktopConnectionIpMetadata = null }
    }
    val cancelWarpConnect: () -> Boolean = {
        cancelWarpConnectAttempt(
            cancelFirstConnect = {
                warpFirstConnectCancellation.get()?.compareAndSet(false, true) ?: false
            },
            cancelRegistration = {
                warpRegistrationJob?.takeIf(Job::isActive)?.let { job ->
                    job.cancel()
                    true
                } ?: false
            },
            cancelConnection = warpConnection::cancelConnect,
            cancelPolicyRuntime = policyRuntime::cancelConnect,
        )
    }
    var desktopLogEntries by remember(desktopLogStore) {
        mutableStateOf(runCatching { desktopLogStore.readRecent() }.getOrDefault(emptyList()))
    }
    var desktopLogError by remember { mutableStateOf<String?>(null) }
    var desktopLogActionMessage by remember { mutableStateOf<String?>(null) }
    val desktopTrafficSessionRecorder = remember(desktopTrafficStatsStore) {
        desktopTrafficStatsStore.sessionRecorder()
    }
    val initialTrafficHistory = remember(desktopTrafficStatsStore) { runCatching { desktopTrafficStatsStore.load() } }
    var desktopTrafficSessions by remember(desktopTrafficStatsStore) {
        mutableStateOf(initialTrafficHistory.getOrDefault(emptyList()))
    }
    var desktopTrafficStatsError by remember {
        mutableStateOf(if (initialTrafficHistory.isFailure) "Не удалось загрузить историю статистики." else null)
    }
    var activeTrafficSessionId by remember { mutableStateOf<String?>(null) }
    var sampledLinuxTrafficSession by remember { mutableStateOf<String?>(null) }
    var linuxTrafficSessionSequence by remember { mutableStateOf(0L) }
    var activeLinuxTrafficSessionId by remember { mutableStateOf<Long?>(null) }
    val liveTrafficHistory = remember { DesktopSpeedHistory() }
    var liveTraffic by remember { mutableStateOf(DesktopLiveTraffic.EMPTY) }
    var trafficStatsStartAttempted by remember { mutableStateOf(false) }
    var lastTrafficCheckpointAt by remember { mutableStateOf(0L) }
    var desktopBackupMessage by remember { mutableStateOf<String?>(null) }
    var desktopBackupBusy by remember { mutableStateOf(false) }
    val profileId = remember(profile, subscriptionGroups) {
        profile?.sourceJson?.let { source ->
            subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }
                .firstOrNull { it.profileJson == source }
                ?.let { SINGBOX_PROFILE_ID_PREFIX + it.id }
        } ?: profile?.desktopSelectionId()
    }
    val savedProfileId = userPreferences.selectedServerId?.takeIf {
        userPreferences.lastEngineId == SINGBOX_ENGINE_ID && it.startsWith(SINGBOX_PROFILE_ID_PREFIX)
    }
    val selectedSubscriptionProfileId = savedProfileId?.removePrefix(SINGBOX_PROFILE_ID_PREFIX)
    val desktopGfVpnServers = remember { desktopGfVpnServerOptions() }
    val savedDesktopServerId = userPreferences.selectedServerId?.takeIf { selectedId ->
        userPreferences.lastEngineId == GFVPN_ENGINE_ID && desktopGfVpnServers.any { it.id == selectedId }
    }
    var selectedDesktopServerId by remember(preferencesStore) { mutableStateOf(savedDesktopServerId) }
    var desktopServerSelectionError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(subscriptionGroups, userPreferences.lastEngineId, userPreferences.selectedServerId) {
        if (profile == null && userPreferences.lastEngineId == SINGBOX_ENGINE_ID) {
            val selectedId = selectedSubscriptionProfileId
            val saved = selectedId?.let { id ->
                subscriptionGroups.asSequence().flatMap { it.profiles.asSequence() }.firstOrNull { it.id == id }
            }
            if (saved != null) {
                runCatching { SingboxDesktopProfile.parse(saved.profileJson) }
                    .onSuccess { profile = it }
                    .onFailure { subscriptionError = "Сохранённый сервер подписки больше не поддерживается desktop." }
            }
        }
    }
    val recordDesktopEvent: (DesktopLogStore.Level, String, String) -> Unit = { level, component, message ->
        coroutineScope.launch(Dispatchers.IO) {
            try {
                desktopLogStore.append(level, component, message)
                val entries = desktopLogStore.readRecent()
                withContext(Dispatchers.Main) {
                    desktopLogError = null
                    if (settingsDestination == SettingsDestination.Logs) desktopLogEntries = entries
                }
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Write diagnostic event", failure)
                withContext(Dispatchers.Main) {
                    desktopLogError = "Не удалось сохранить журнал на этом устройстве."
                }
            }
        }
    }
    val recordDesktopFailure: (String, String, Throwable) -> Unit = { component, message, failure ->
        coroutineScope.launch(Dispatchers.IO) {
            try {
                DesktopConnectionDiagnostics.recordFailure(desktopLogStore, component, message, failure)
                val entries = desktopLogStore.readRecent()
                withContext(Dispatchers.Main) {
                    desktopLogError = null
                    if (settingsDestination == SettingsDestination.Logs) desktopLogEntries = entries
                }
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Write diagnostic failure", failure)
                withContext(Dispatchers.Main) {
                    desktopLogError = "Не удалось сохранить журнал на этом устройстве."
                }
            }
        }
    }
    val refreshDesktopLogs: () -> Unit = {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val entries = desktopLogStore.readRecent()
                withContext(Dispatchers.Main) {
                    desktopLogEntries = entries
                    desktopLogError = null
                }
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Read diagnostics", failure)
                withContext(Dispatchers.Main) {
                    desktopLogError = "Не удалось прочитать журнал на этом устройстве."
                }
            }
        }
    }
    val clearDesktopLogs: () -> Unit = {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                desktopLogStore.clear()
                withContext(Dispatchers.Main) {
                    desktopLogEntries = emptyList()
                    desktopLogError = null
                }
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Clear diagnostics", failure)
                withContext(Dispatchers.Main) {
                    desktopLogError = "Не удалось очистить журнал на этом устройстве."
                }
            }
        }
    }
    val deleteDesktopTrafficSession: (String) -> Unit = { id ->
        coroutineScope.launch(Dispatchers.IO) {
            val result = runCatching {
                desktopTrafficStatsStore.deleteSession(id)
                desktopTrafficStatsStore.load()
            }
            withContext(Dispatchers.Main) {
                result.onSuccess {
                    desktopTrafficSessions = it
                    desktopTrafficStatsError = null
                }.onFailure {
                    desktopTrafficStatsError = "Не удалось удалить сессию из истории статистики."
                }
            }
        }
    }
    val clearDesktopTrafficSessions: () -> Unit = {
        coroutineScope.launch(Dispatchers.IO) {
            val result = runCatching {
                desktopTrafficStatsStore.clearCompleted()
                desktopTrafficStatsStore.load()
            }
            withContext(Dispatchers.Main) {
                result.onSuccess {
                    desktopTrafficSessions = it
                    desktopTrafficStatsError = null
                }.onFailure {
                    desktopTrafficStatsError = "Не удалось очистить историю статистики."
                }
            }
        }
    }

    val saveWarpProfiles: (List<DesktopWarpProfileSlot>) -> Unit = { profiles ->
        warpProfiles = profiles
        try {
            warpProfileStore.save(profiles)
            warpProfileError = null
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save WARP profile", failure)
            warpProfileError = "Профиль доступен в этом сеансе, но не удалось сохранить его на устройстве."
        }
    }
    val saveWarpProfileSelection: (String?) -> Unit = { id ->
        preferredWarpProfileId = id
        val updatedPreferences = userPreferences.copy(
            lastEngineId = WARP_ENGINE_ID,
            selectedServerId = id?.let { "$WARP_PROFILE_ID_PREFIX$it" },
        )
        try {
            preferencesStore.save(updatedPreferences)
            userPreferences = updatedPreferences
            warpProfileError = null
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save WARP profile selection", failure)
            warpProfileError = "Не удалось сохранить выбранный WARP-профиль в настройках ПК."
        }
    }
    suspend fun persistRegisteredWarpProfile(generatedProfile: DesktopWarpProfile): DesktopWarpProfileSlot {
        val currentProfiles = warpProfiles
        val existing = currentProfiles.firstOrNull {
            it.profile.runtimeConfig() == generatedProfile.runtimeConfig()
        }
        val slot = existing ?: run {
            if (currentProfiles.size >= MAX_DESKTOP_WARP_PROFILES) {
                throw IllegalStateException("Достигнут лимит сохранённых WARP-профилей.")
            }
            DesktopWarpProfileSlot(
                name = nextDesktopWarpProfileSlotName(currentProfiles),
                profile = generatedProfile,
            ).also { created ->
                val nextProfiles = currentProfiles + created
                withContext(Dispatchers.IO) { warpProfileStore.save(nextProfiles) }
                warpProfiles = nextProfiles
            }
        }
        saveWarpProfileSelection(slot.id)
        check(userPreferences.selectedServerId == "$WARP_PROFILE_ID_PREFIX${slot.id}") {
            "Не удалось сохранить выбранный WARP-профиль на устройстве."
        }
        return slot
    }
    suspend fun registerAndSaveWarpProfile(onProgress: ((String) -> Unit)? = null): DesktopWarpProfileSlot =
        warpFirstConnect.register(::persistRegisteredWarpProfile, onProgress)
    val generateWarpProfile: () -> Unit = {
        if (!warpRegistrationInProgress && warpCooldownRemainingMs == 0L) {
            warpRegistrationInProgress = true
            warpRegistrationProgress = null
            warpRegistrationCurrent = 0
            warpRegistrationTotal = 0
            warpProfileError = null
            warpRegistrationJob = coroutineScope.launch {
                try {
                    registerAndSaveWarpProfile { progress ->
                        warpRegistrationProgress = progress
                        val parts = progress.split('/')
                        warpRegistrationCurrent = parts.getOrNull(0)?.toIntOrNull() ?: 0
                        warpRegistrationTotal = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    recordDesktopFailure("WARP", "Profile registration failed", failure)
                    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Generate WARP profile", failure)
                    warpProfileError = failure.message?.takeIf { it.startsWith("Достигнут лимит") }
                        ?: "Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль."
                } finally {
                    warpRegistrationInProgress = false
                    warpRegistrationProgress = null
                    warpRegistrationJob = null
                    warpCooldownRemainingMs = warpAutoConfig.remainingCooldownMs()
                }
            }
        }
    }
    val cancelWarpProfileGeneration: () -> Unit = {
        warpRegistrationJob?.cancel()
    }

    val importSingboxProfile = {
        val selectedFile = chooseSingboxProfileFile()
        if (selectedFile != null) {
            profile = null
            profileError = null
            profileSaveError = null
            try {
                profile = SingboxDesktopProfile.read(selectedFile.toPath())
            } catch (failure: IllegalArgumentException) {
                profileError = failure.message ?: "Профиль sing-box не поддерживается."
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Read sing-box profile", failure)
                profileError = "Не удалось прочитать JSON-файл профиля."
            }
        }
    }
    val saveSingboxProfileSelection = {
        val selectedProfileId = profileId
        if (selectedProfileId != null) {
            val updatedPreferences = userPreferences.copy(
                lastEngineId = SINGBOX_ENGINE_ID,
                selectedServerId = selectedProfileId,
            )
            try {
                preferencesStore.save(updatedPreferences)
                userPreferences = updatedPreferences
                profileSaveError = null
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save sing-box selection", failure)
                profileSaveError = "Не удалось сохранить выбор профиля в настройках ПК."
            }
        }
    }
    val setSubscriptionProfileSortByName: (Boolean) -> Unit = { enabled ->
        val updatedPreferences = userPreferences.copy(singboxSortByName = enabled)
        runCatching { preferencesStore.save(updatedPreferences) }
            .onSuccess {
                userPreferences = updatedPreferences
                profileSaveError = null
            }
            .onFailure { profileSaveError = "Не удалось сохранить порядок серверов sing-box." }
    }
    val refreshSubscription: (String, Boolean?) -> Unit = refresh@{ id, allowInsecureTls ->
        if (refreshingSubscriptionId != null) return@refresh
        val existingGroup = subscriptionGroups.firstOrNull { it.id == id } ?: return@refresh
        val group = allowInsecureTls?.let { existingGroup.copy(allowInsecureTls = it) } ?: existingGroup
        refreshingSubscriptionId = id
        subscriptionError = null
        coroutineScope.launch {
            try {
                val attemptedAt = System.currentTimeMillis()
                val result = withContext(Dispatchers.IO) {
                    try {
                        Result.success(subscriptionClient.refresh(group, attemptedAt))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                }
                val updatedGroup = result.getOrElse { failure ->
                    val errorCode = (failure as? DesktopSubscriptionRefreshException)?.errorCode ?: "unknown"
                    subscriptionError = failure.message ?: "Не удалось обновить подписку."
                    group.copy(lastAttemptAt = attemptedAt, lastRefreshErrorCode = errorCode)
                }
                val updatedGroups = subscriptionGroups.map { current ->
                    if (current.id ==
                        id
                    ) {
                        updatedGroup
                    } else {
                        current
                    }
                }
                val persisted = withContext(Dispatchers.IO) { runCatching { subscriptionStore.save(updatedGroups) } }
                if (persisted.isSuccess) {
                    subscriptionGroups = updatedGroups
                    val selectedId = selectedSubscriptionProfileId
                    if (selectedId != null &&
                        group.profiles.any { it.id == selectedId } &&
                        updatedGroup.profiles.none { it.id == selectedId }
                    ) {
                        profile = null
                        val updatedPreferences = userPreferences.copy(lastEngineId = null, selectedServerId = null)
                        runCatching { preferencesStore.save(updatedPreferences) }
                            .onSuccess { userPreferences = updatedPreferences }
                            .onFailure { profileSaveError = "Обновите выбор sing-box: сервер из подписки изменился." }
                    }
                } else {
                    subscriptionError = "Не удалось безопасно сохранить обновлённую подписку."
                }
            } finally {
                if (refreshingSubscriptionId == id) refreshingSubscriptionId = null
            }
        }
    }
    val refreshSubscriptionBatch: (List<DesktopSubscriptionGroup>, String) -> Unit = refreshBatch@{ requested, busyId ->
        if (refreshingSubscriptionId != null || requested.isEmpty()) return@refreshBatch
        val groupsToRefresh = requested
        refreshingSubscriptionId = busyId
        subscriptionError = null
        coroutineScope.launch {
            try {
                val attemptedAt = System.currentTimeMillis()
                val refreshedGroups = withContext(Dispatchers.IO) {
                    refreshDesktopSubscriptionBatch(groupsToRefresh, attemptedAt) { group, timestamp ->
                        subscriptionClient.refresh(group, timestamp)
                    }
                }
                val refreshedById = refreshedGroups.associateBy(DesktopSubscriptionGroup::id)
                val updatedGroups = subscriptionGroups.map { refreshedById[it.id] ?: it }
                val failedCount = refreshedGroups.count {
                    it.lastAttemptAt == attemptedAt && it.lastRefreshErrorCode != null
                }
                val persisted = withContext(Dispatchers.IO) { runCatching { subscriptionStore.save(updatedGroups) } }
                if (persisted.isSuccess) {
                    subscriptionGroups = updatedGroups
                    if (failedCount > 0) {
                        subscriptionError = if (busyId == AUTO_SUBSCRIPTIONS_REFRESH_ID) {
                            "Не удалось автоматически обновить подписок: $failedCount из ${groupsToRefresh.size}."
                        } else {
                            "Не удалось обновить подписок: $failedCount из ${groupsToRefresh.size}."
                        }
                    }
                    val selectedId = selectedSubscriptionProfileId
                    val selectedWasRefreshed = selectedId != null &&
                        groupsToRefresh.any { old ->
                            old.profiles.any { it.id == selectedId }
                        }
                    val selectedStillExists = selectedId != null &&
                        updatedGroups.any { current ->
                            current.profiles.any { it.id == selectedId }
                        }
                    if (selectedWasRefreshed && !selectedStillExists) {
                        profile = null
                        val updatedPreferences = userPreferences.copy(lastEngineId = null, selectedServerId = null)
                        runCatching { preferencesStore.save(updatedPreferences) }
                            .onSuccess { userPreferences = updatedPreferences }
                            .onFailure { profileSaveError = "Обновите выбор sing-box: сервер из подписки изменился." }
                    }
                } else {
                    subscriptionError = "Не удалось безопасно сохранить обновлённые подписки."
                }
            } finally {
                if (refreshingSubscriptionId == busyId) refreshingSubscriptionId = null
            }
        }
    }
    val refreshAllSubscriptions: () -> Unit = {
        refreshSubscriptionBatch(subscriptionGroups, ALL_SUBSCRIPTIONS_REFRESH_ID)
    }
    val refreshDueSubscriptions: () -> Unit = {
        refreshSubscriptionBatch(
            dueDesktopSubscriptions(subscriptionGroups, System.currentTimeMillis()),
            AUTO_SUBSCRIPTIONS_REFRESH_ID,
        )
    }
    val addSubscription: (String, String) -> Unit = add@{ name, url ->
        if (refreshingSubscriptionId != null) return@add
        val group = DesktopSubscriptionGroup(
            id = DesktopSubscriptionStore.newGroupId(),
            name = name.trim(),
            url = url.trim(),
            userOrder = subscriptionGroups.size,
        )
        val updatedGroups = subscriptionGroups + group
        val saved = runCatching { subscriptionStore.save(updatedGroups) }
        if (saved.isFailure) {
            subscriptionError = saved.exceptionOrNull()?.message ?: "Не удалось сохранить подписку."
        } else {
            subscriptionGroups = updatedGroups
            subscriptionError = null
            refreshSubscription(group.id, null)
        }
    }
    val editSubscription: (String, String, String) -> Unit = { id, name, url ->
        if (refreshingSubscriptionId == null) {
            val group = subscriptionGroups.firstOrNull { it.id == id }
            val updated = updateDesktopSubscriptionSource(subscriptionGroups, id, name, url)
            if (group != null && updated != null) {
                val sourceChanged = group.url != updated.url
                val updatedGroups = subscriptionGroups.map { if (it.id == id) updated else it }
                runCatching { subscriptionStore.save(updatedGroups) }
                    .onSuccess {
                        subscriptionGroups = updatedGroups
                        subscriptionError = null
                        if (sourceChanged &&
                            selectedSubscriptionProfileId != null &&
                            group.profiles.any { it.id == selectedSubscriptionProfileId }
                        ) {
                            profile = null
                            val updatedPreferences = userPreferences.copy(lastEngineId = null, selectedServerId = null)
                            runCatching { preferencesStore.save(updatedPreferences) }
                                .onSuccess { userPreferences = updatedPreferences }
                                .onFailure { profileSaveError = "Не удалось сбросить выбор изменённой подписки." }
                        }
                        if (sourceChanged) refreshSubscription(id, null)
                    }
                    .onFailure { subscriptionError = "Не удалось сохранить подписку. Проверьте название и URL." }
            }
        }
    }
    val removeSubscription: (String) -> Unit = { id ->
        val group = subscriptionGroups.firstOrNull { it.id == id }
        if (group != null && refreshingSubscriptionId == null) {
            val updatedGroups = removeDesktopSubscriptionGroup(subscriptionGroups, id)
            runCatching { subscriptionStore.save(updatedGroups) }
                .onSuccess {
                    subscriptionGroups = updatedGroups
                    val removedProfileIds = group.profiles.map(DesktopSubscriptionProfile::id).toSet()
                    val selectedProfileRemoved = selectedSubscriptionProfileId != null &&
                        selectedSubscriptionProfileId in removedProfileIds
                    val updatedPreferences = userPreferences.copy(
                        lastEngineId = if (selectedProfileRemoved) null else userPreferences.lastEngineId,
                        selectedServerId = if (selectedProfileRemoved) null else userPreferences.selectedServerId,
                        singboxChainProfileIds = userPreferences.singboxChainProfileIds.filterNot {
                            it in
                                removedProfileIds
                        },
                    )
                    if (updatedPreferences != userPreferences) {
                        runCatching { preferencesStore.save(updatedPreferences) }
                            .onSuccess {
                                userPreferences = updatedPreferences
                                if (selectedProfileRemoved) profile = null
                            }
                            .onFailure {
                                profileSaveError = "Не удалось очистить удалённые профили из цепочки sing-box."
                            }
                    }
                    subscriptionError = null
                }
                .onFailure { subscriptionError = "Не удалось удалить подписку." }
        }
    }
    val moveSubscription: (String, Int) -> Unit = { id, offset ->
        val ordered = subscriptionGroups.sortedBy(DesktopSubscriptionGroup::userOrder).toMutableList()
        val from = ordered.indexOfFirst { it.id == id }
        val to = from + offset
        if (from >= 0 && to in ordered.indices) {
            val moved = ordered.removeAt(from)
            ordered.add(to, moved)
            val updatedGroups = ordered.mapIndexed { index, group -> group.copy(userOrder = index) }
            runCatching { subscriptionStore.save(updatedGroups) }
                .onSuccess { subscriptionGroups = updatedGroups }
                .onFailure { subscriptionError = "Не удалось изменить порядок подписок." }
        }
    }
    val allowInsecureTlsRetry: (String) -> Unit = { id ->
        val group = subscriptionGroups.firstOrNull { it.id == id }
        if (group != null) {
            val updatedGroups = subscriptionGroups.map {
                if (it.id == id) it.copy(allowInsecureTls = true) else it
            }
            runCatching { subscriptionStore.save(updatedGroups) }
                .onSuccess {
                    subscriptionGroups = updatedGroups
                    refreshSubscription(id, true)
                }
                .onFailure { subscriptionError = "Не удалось сохранить настройку TLS." }
        }
    }
    val disableInsecureTls: (String) -> Unit = { id ->
        val updatedGroups = subscriptionGroups.map {
            if (it.id == id) it.copy(allowInsecureTls = false) else it
        }
        runCatching { subscriptionStore.save(updatedGroups) }
            .onSuccess { subscriptionGroups = updatedGroups }
            .onFailure { subscriptionError = "Не удалось включить проверку TLS." }
    }
    val toggleSubscriptionAutoUpdate: (String, Boolean) -> Unit = { id, enabled ->
        val updatedGroups = subscriptionGroups.map { if (it.id == id) it.copy(autoUpdate = enabled) else it }
        runCatching { subscriptionStore.save(updatedGroups) }
            .onSuccess { subscriptionGroups = updatedGroups }
            .onFailure { subscriptionError = "Не удалось сохранить Auto-обновление подписки." }
    }
    val selectSubscriptionProfile: (DesktopSubscriptionProfile) -> Unit = { selected ->
        if (connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
            !connectionSnapshot.operationPending &&
            !connectionSnapshot.disconnecting
        ) {
            runCatching { SingboxDesktopProfile.parse(selected.profileJson) }
                .onSuccess { selectedProfile ->
                    val updatedPreferences = userPreferences.copy(
                        lastEngineId = SINGBOX_ENGINE_ID,
                        selectedServerId = SINGBOX_PROFILE_ID_PREFIX + selected.id,
                        singboxChainProfileIds = userPreferences.singboxChainProfileIds.filterNot { it == selected.id },
                    )
                    runCatching { preferencesStore.save(updatedPreferences) }
                        .onSuccess {
                            profile = selectedProfile
                            userPreferences = updatedPreferences
                            profileSaveError = null
                        }
                        .onFailure { profileSaveError = "Не удалось сохранить выбор сервера подписки." }
                }
                .onFailure { subscriptionError = "Этот сервер подписки не поддерживается desktop." }
        } else {
            subscriptionError = "Отключите sing-box перед сменой сервера подписки."
        }
    }
    val currentRefreshDueSubscriptions = rememberUpdatedState(refreshDueSubscriptions)
    LaunchedEffect(subscriptionStore) {
        while (isActive) {
            currentRefreshDueSubscriptions.value()
            delay(SUBSCRIPTION_AUTO_UPDATE_TICK_MS)
        }
    }
    val saveDesktopServerSelection = {
        val selectedId = selectedDesktopServerId
        if (selectedId != null && desktopGfVpnServers.any { it.id == selectedId }) {
            val updatedPreferences = userPreferences.copy(
                lastEngineId = GFVPN_ENGINE_ID,
                selectedServerId = selectedId,
            )
            try {
                preferencesStore.save(updatedPreferences)
                userPreferences = updatedPreferences
                desktopServerSelectionError = null
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("Desktop", "Save gfVPN server selection", failure)
                desktopServerSelectionError = "Не удалось сохранить выбор сервера в настройках ПК."
            }
        }
    }
    val clearDesktopServerSelection = {
        val updatedPreferences = userPreferences.copy(
            lastEngineId = GFVPN_ENGINE_ID,
            selectedServerId = null,
        )
        try {
            preferencesStore.save(updatedPreferences)
            userPreferences = updatedPreferences
            selectedDesktopServerId = null
            desktopServerSelectionError = null
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Desktop", "Clear gfVPN server selection", failure)
            desktopServerSelectionError = "Не удалось очистить выбор сервера в настройках ПК."
        }
    }
    val importWarpProfile = {
        val selectedFile = chooseWarpProfileFile()
        if (selectedFile != null) {
            warpProfileError = null
            if (!selectedFile.name.endsWith(".conf", ignoreCase = true)) {
                warpProfileError = "Выберите файл WARP с расширением .conf."
            } else {
                try {
                    val bytes = selectedFile.inputStream().use { it.readNBytes(MAX_WARP_PROFILE_BYTES + 1) }
                    if (bytes.size > MAX_WARP_PROFILE_BYTES) {
                        warpProfileError = "Файл WARP .conf превышает допустимый размер."
                    } else {
                        val source = Charsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes))
                            .toString()
                        when (val result = DesktopWarpProfile.parse(source)) {
                            is DesktopWarpProfileResult.Parsed -> {
                                if (warpProfiles.size >= MAX_DESKTOP_WARP_PROFILES) {
                                    warpProfileError = "Достигнут лимит сохранённых WARP-профилей."
                                } else {
                                    val fileLabel = selectedFile.name
                                        .substringBeforeLast('.', selectedFile.name)
                                        .filterNot { Character.isISOControl(it) }
                                        .trim()
                                        .take(64)
                                    val slot = DesktopWarpProfileSlot(
                                        name = fileLabel.ifBlank { nextDesktopWarpProfileSlotName(warpProfiles) },
                                        profile = result.profile,
                                    )
                                    saveWarpProfiles(warpProfiles + slot)
                                    saveWarpProfileSelection(slot.id)
                                }
                            }
                            DesktopWarpProfileResult.InvalidProfile -> {
                                warpProfileError = "Не удалось разобрать WARP .conf. Проверьте файл и попробуйте снова."
                            }
                            DesktopWarpProfileResult.TooLarge -> {
                                warpProfileError = "Файл WARP .conf превышает допустимый размер."
                            }
                        }
                    }
                } catch (_: CharacterCodingException) {
                    warpProfileError = "WARP .conf должен быть в кодировке UTF-8."
                } catch (failure: Exception) {
                    DesktopApplicationExceptionLogging.recordCaught("Desktop", "Import WARP profile", failure)
                    warpProfileError = "Не удалось прочитать WARP .conf."
                }
            }
        }
    }
    val createWarpProfileCopy = {
        val selectedSlot = selectedWarpProfile
        if (selectedSlot != null) {
            if (warpProfiles.size >= MAX_DESKTOP_WARP_PROFILES) {
                warpProfileError = "Достигнут лимит сохранённых WARP-профилей."
            } else {
                val slot = DesktopWarpProfileSlot(
                    name = nextDesktopWarpProfileSlotName(warpProfiles),
                    profile = selectedSlot.profile,
                )
                saveWarpProfiles(warpProfiles + slot)
                saveWarpProfileSelection(slot.id)
            }
        }
    }
    val renameWarpProfile: (String, String) -> Unit = { id, name ->
        val safeName = name.trim().filterNot { Character.isISOControl(it) }.take(64)
        if (safeName.isNotBlank()) {
            saveWarpProfiles(
                warpProfiles.map { slot ->
                    if (slot.id == id) slot.copy(name = safeName) else slot
                }
            )
        }
    }
    val editWarpProfile: (WarpEditDraft) -> Boolean = { draft ->
        if (warpRegistrationInProgress ||
            warpConnectionSnapshot.operationPending ||
            warpConnectionSnapshot.sessionPresent
        ) {
            warpProfileError = "Отключите WARP перед изменением профиля."
            false
        } else {
            val existing = warpProfiles.firstOrNull { it.id == draft.slotId }
            val edited = existing?.let { editDesktopWarpProfile(it, draft) }
            if (edited == null) {
                warpProfileError = "Проверьте поля профиля WARP и повторите сохранение."
                false
            } else {
                val updatedProfiles = warpProfiles.map { if (it.id == edited.id) edited else it }
                runCatching { warpProfileStore.save(updatedProfiles) }
                    .onSuccess {
                        warpProfiles = updatedProfiles
                        warpProfileError = null
                    }
                    .onFailure { warpProfileError = "Не удалось безопасно сохранить профиль WARP." }
                    .isSuccess
            }
        }
    }
    val deleteWarpProfile: (String) -> Unit = { id ->
        val remaining = warpProfiles.filterNot { it.id == id }
        saveWarpProfiles(remaining)
        if (selectedWarpProfileId == id) saveWarpProfileSelection(remaining.firstOrNull()?.id)
    }
    val exportDesktopBackup = {
        if (loadedSubscriptionGroups.isFailure) {
            desktopBackupMessage = "Не удалось прочитать подписки, поэтому резервная копия не создана."
        } else {
            val target = chooseDesktopBackupFile(save = true)
            if (target != null) {
                val password = requestDesktopBackupPassword(confirm = true)
                if (password != null) {
                    val backup = DesktopBackupData(
                        preferences = userPreferences,
                        warpProfiles = warpProfiles,
                        singboxProfileJson = profile?.sourceJson,
                        masqueProfileJson = masqueSettings.profile?.exportJson(),
                        masqueTransport = masqueSettings.transport.name,
                        fptnToken = fptnRawToken,
                        masterDnsConfigToml = masterDnsConfig.configToml,
                        masterDnsResolvers = masterDnsConfig.resolvers,
                        subscriptionGroups = subscriptionGroups,
                        byeDpiSettings = byeDpiSettings,
                    )
                    desktopBackupBusy = true
                    desktopBackupMessage = null
                    coroutineScope.launch(Dispatchers.IO) {
                        val saved = runCatching {
                            DesktopBackupArchive.write(target.toPath(), backup, password)
                        }.isSuccess
                        Arrays.fill(password, '\u0000')
                        withContext(Dispatchers.Main) {
                            desktopBackupMessage = if (saved) {
                                "Зашифрованная резервная копия сохранена."
                            } else {
                                "Не удалось создать резервную копию. Проверьте пароль и место сохранения."
                            }
                            desktopBackupBusy = false
                        }
                    }
                }
            }
        }
    }
    val importDesktopBackup = {
        val vpnIsActive = connectionSnapshot.operationPending ||
            connectionSnapshot.state != DesktopVpnController.State.STOPPED ||
            warpConnectionSnapshot.operationPending ||
            warpConnectionSnapshot.sessionPresent ||
            proxyConnectionSnapshot.operationPending ||
            proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ||
            byeDpiOperationPending ||
            byeDpiState != DesktopVpnController.State.STOPPED ||
            fptnSnapshot.operationPending ||
            fptnSnapshot.state != DesktopVpnController.State.STOPPED
        if (vpnIsActive) {
            desktopBackupMessage = "Перед восстановлением отключите все VPN-сеансы."
        } else {
            val source = chooseDesktopBackupFile(save = false)
            if (source != null) {
                val password = requestDesktopBackupPassword(confirm = false)
                if (password != null) {
                    val originalProfiles = warpProfiles
                    val originalMasqueSettings = masqueSettings
                    val originalFptnToken = fptnRawToken
                    val originalMasterDnsConfig = masterDnsConfig
                    val originalSubscriptionGroups = subscriptionGroups
                    val originalUserPreferences = userPreferences
                    val originalByeDpiSettings = byeDpiSettings
                    desktopBackupBusy = true
                    desktopBackupMessage = null
                    coroutineScope.launch(Dispatchers.IO) {
                        val restored = runCatching {
                            val backup = DesktopBackupArchive.read(source.toPath(), password)
                            val restoredSingboxProfile = backup.singboxProfileJson
                                ?.let { SingboxDesktopProfile.parse(it) }
                            val restoredMasqueSettings = DesktopMasqueSettings(
                                profile = backup.masqueProfileJson?.let { MasqueProfile.parse(it) },
                                transport = MasqueTransport.valueOf(backup.masqueTransport),
                            )
                            val restoredFptnToken = backup.fptnToken?.let { rawToken ->
                                when (val parsed = FptnDesktopTokenParser.parse(rawToken)) {
                                    is FptnTokenParseResult.Parsed -> parsed.token
                                    FptnTokenParseResult.InvalidToken,
                                    FptnTokenParseResult.UnsupportedScheme ->
                                        throw IllegalArgumentException("Backup FPTN token is invalid")
                                }
                            }
                            val restoredMasterDnsConfig = DesktopMasterDnsConfig(
                                backup.masterDnsConfigToml,
                                backup.masterDnsResolvers,
                            )
                            val selectedId = backup.preferences.selectedServerId
                                ?.takeIf {
                                    backup.preferences.lastEngineId == WARP_ENGINE_ID &&
                                        it.startsWith(WARP_PROFILE_ID_PREFIX)
                                }
                                ?.removePrefix(WARP_PROFILE_ID_PREFIX)
                            var preferences = backup.preferences
                            val restoredFptnSelection = FptnDesktopServerSelection.resolve(
                                preferences.fptnServerId,
                                restoredFptnToken?.servers.orEmpty(),
                            )
                            preferences = preferences.copy(fptnServerId = restoredFptnSelection.serverId)
                            if (preferences.lastEngineId == WARP_ENGINE_ID &&
                                backup.warpProfiles.none { it.id == selectedId }
                            ) {
                                preferences = preferences.copy(selectedServerId = null)
                            } else if (preferences.lastEngineId == GFVPN_ENGINE_ID &&
                                desktopGfVpnServers.none { it.id == preferences.selectedServerId }
                            ) {
                                preferences = preferences.copy(selectedServerId = null)
                            } else if (preferences.lastEngineId == SINGBOX_ENGINE_ID &&
                                restoredSingboxProfile?.desktopSelectionId() != preferences.selectedServerId &&
                                backup.subscriptionGroups.none { group ->
                                    group.profiles.any { profile ->
                                        preferences.selectedServerId == SINGBOX_PROFILE_ID_PREFIX + profile.id
                                    }
                                }
                            ) {
                                preferences = preferences.copy(selectedServerId = null)
                            }
                            try {
                                warpProfileStore.save(backup.warpProfiles)
                                subscriptionStore.save(backup.subscriptionGroups)
                                masqueProfileStore.save(restoredMasqueSettings)
                                if (backup.fptnToken == null) {
                                    fptnTokenStore.clear()
                                } else {
                                    fptnTokenStore.save(backup.fptnToken)
                                }
                                masterDnsConfigStore.save(restoredMasterDnsConfig)
                                preferencesStore.save(preferences)
                                byeDpiSettingsStore.save(backup.byeDpiSettings)
                            } catch (failure: Exception) {
                                val rollbackFailures = mutableListOf<Throwable>()
                                fun rollback(action: () -> Unit) {
                                    runCatching(action).onFailure(rollbackFailures::add)
                                }
                                rollback { warpProfileStore.save(originalProfiles) }
                                rollback { subscriptionStore.save(originalSubscriptionGroups) }
                                rollback { masqueProfileStore.save(originalMasqueSettings) }
                                rollback {
                                    if (originalFptnToken == null) {
                                        fptnTokenStore.clear()
                                    } else {
                                        fptnTokenStore.save(originalFptnToken)
                                    }
                                }
                                rollback { masterDnsConfigStore.save(originalMasterDnsConfig) }
                                rollback { preferencesStore.save(originalUserPreferences) }
                                rollback { byeDpiSettingsStore.save(originalByeDpiSettings) }
                                if (rollbackFailures.isNotEmpty()) {
                                    rollbackFailures.forEach(failure::addSuppressed)
                                    throw DesktopBackupRollbackException(failure, rollbackFailures.size)
                                }
                                throw failure
                            }
                            Triple(
                                backup,
                                preferences,
                                Triple(
                                    restoredSingboxProfile,
                                    restoredMasqueSettings,
                                    restoredFptnToken to restoredMasterDnsConfig,
                                ),
                            )
                        }
                        Arrays.fill(password, '\u0000')
                        withContext(Dispatchers.Main) {
                            restored.onSuccess { (backup, preferences, restoredProfiles) ->
                                val (restoredSingboxProfile, restoredMasqueSettings, restoredTokenAndDns) =
                                    restoredProfiles
                                val (restoredFptnToken, restoredMasterDnsConfig) = restoredTokenAndDns
                                warpProfiles = backup.warpProfiles
                                subscriptionGroups = backup.subscriptionGroups
                                subscriptionError = null
                                masqueSettings = restoredMasqueSettings
                                masqueError = null
                                fptnRawToken = backup.fptnToken
                                fptnToken = restoredFptnToken
                                selectedFptnServer = FptnDesktopServerSelection.resolve(
                                    preferences.fptnServerId,
                                    restoredFptnToken?.servers.orEmpty(),
                                ).server
                                fptnImportError = null
                                masterDnsConfig = restoredMasterDnsConfig
                                masterDnsError = null
                                byeDpiSettings = backup.byeDpiSettings
                                byeDpiSettingsError = null
                                userPreferences = preferences
                                appMode = preferences.appMode
                                profile = restoredSingboxProfile
                                profileError = null
                                profileSaveError = null
                                selectedDesktopServerId = preferences.selectedServerId
                                    ?.takeIf {
                                        preferences.lastEngineId == GFVPN_ENGINE_ID &&
                                            desktopGfVpnServers.any { server -> server.id == it }
                                    }
                                val selectedId = preferences.selectedServerId
                                    ?.takeIf {
                                        preferences.lastEngineId == WARP_ENGINE_ID &&
                                            it.startsWith(WARP_PROFILE_ID_PREFIX)
                                    }
                                    ?.removePrefix(WARP_PROFILE_ID_PREFIX)
                                preferredWarpProfileId = selectedId
                                    ?.takeIf { id -> backup.warpProfiles.any { it.id == id } }
                                    ?: backup.warpProfiles.firstOrNull()?.id
                                desktopBackupMessage = "Резервная копия восстановлена."
                            }.onFailure { failure ->
                                desktopBackupMessage = if (failure is DesktopBackupRollbackException) {
                                    "Импорт прерван, и откат настроек тоже не завершён. Перезапустите приложение и проверьте сохранённые настройки."
                                } else {
                                    "Не удалось восстановить копию. Проверьте файл и пароль."
                                }
                            }
                            desktopBackupBusy = false
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(connection) {
        while (isActive) {
            val nextConnectionSnapshot = connection.snapshot()
            val nextWarpConnectionSnapshot = warpConnection.snapshot()
            val nextProxyConnectionSnapshot = policyRuntime.snapshot()
            val policyByeDpiActive = nextProxyConnectionSnapshot.engineId == "byedpi-singbox"
            val nextByeDpiState = if (policyByeDpiActive) nextProxyConnectionSnapshot.state else byeDpiRuntime.state
            val nextByeDpiFailure =
                if (policyByeDpiActive) nextProxyConnectionSnapshot.errorMessage else byeDpiRuntime.failure?.message
            val nextByeDpiDiagnosticFailure =
                if (policyByeDpiActive) nextProxyConnectionSnapshot.diagnosticFailure else byeDpiRuntime.failure
            val nextFptnSnapshot = fptnConnection.snapshot()
            val nextUrNetworkSnapshot = urNetworkConnection.snapshot()
            if (nextConnectionSnapshot.state != connectionSnapshot.state ||
                nextConnectionSnapshot.errorMessage != connectionSnapshot.errorMessage ||
                nextConnectionSnapshot.diagnosticFailure !== connectionSnapshot.diagnosticFailure
            ) {
                val level = if (nextConnectionSnapshot.state == DesktopVpnController.State.FAILED) {
                    DesktopLogStore.Level.ERROR
                } else {
                    DesktopLogStore.Level.INFO
                }
                val failure = nextConnectionSnapshot.diagnosticFailure
                if (failure != null) {
                    recordDesktopFailure(
                        "sing-box",
                        nextConnectionSnapshot.errorMessage ?: "sing-box connection failed",
                        failure,
                    )
                    profileError = nextConnectionSnapshot.errorMessage
                        ?: "Proxy-движок завершился с ошибкой. Проверьте журнал."
                } else {
                    recordDesktopEvent(
                        level,
                        "sing-box",
                        nextConnectionSnapshot.errorMessage ?: nextConnectionSnapshot.state.name,
                    )
                }
            }
            if (nextWarpConnectionSnapshot.state != warpConnectionSnapshot.state ||
                nextWarpConnectionSnapshot.errorMessage != warpConnectionSnapshot.errorMessage ||
                nextWarpConnectionSnapshot.diagnosticFailure !== warpConnectionSnapshot.diagnosticFailure
            ) {
                val level = if (nextWarpConnectionSnapshot.state == DesktopWarpConnection.State.FAILED ||
                    nextWarpConnectionSnapshot.diagnosticFailure != null
                ) {
                    DesktopLogStore.Level.ERROR
                } else {
                    DesktopLogStore.Level.INFO
                }
                val failure = nextWarpConnectionSnapshot.diagnosticFailure
                if (failure != null) {
                    recordDesktopFailure(
                        "WARP",
                        nextWarpConnectionSnapshot.errorMessage ?: "WARP connection failed",
                        failure,
                    )
                } else {
                    recordDesktopEvent(
                        level,
                        "WARP",
                        nextWarpConnectionSnapshot.errorMessage ?: nextWarpConnectionSnapshot.state.name,
                    )
                }
            }
            if (nextFptnSnapshot.state != fptnSnapshot.state ||
                nextFptnSnapshot.operationPending != fptnSnapshot.operationPending ||
                nextFptnSnapshot.errorMessage != fptnSnapshot.errorMessage ||
                nextFptnSnapshot.diagnosticFailure !== fptnSnapshot.diagnosticFailure
            ) {
                val level = if (nextFptnSnapshot.state == DesktopVpnController.State.FAILED ||
                    nextFptnSnapshot.diagnosticFailure != null
                ) {
                    DesktopLogStore.Level.ERROR
                } else {
                    DesktopLogStore.Level.INFO
                }
                val transition = "${fptnSnapshot.state} -> ${nextFptnSnapshot.state}"
                val cleanup = if (nextFptnSnapshot.operationPending) "; operation pending" else ""
                val error = nextFptnSnapshot.errorMessage?.let { "; $it" }.orEmpty()
                val failure = nextFptnSnapshot.diagnosticFailure
                if (failure != null) {
                    recordDesktopFailure("FPTN", nextFptnSnapshot.errorMessage ?: "FPTN connection failed", failure)
                } else {
                    recordDesktopEvent(level, "FPTN", "$transition$cleanup$error")
                }
            }
            if (nextUrNetworkSnapshot.state != urNetworkSnapshot.state ||
                nextUrNetworkSnapshot.failure != urNetworkSnapshot.failure ||
                nextUrNetworkSnapshot.diagnosticFailure !== urNetworkSnapshot.diagnosticFailure
            ) {
                val level = if (nextUrNetworkSnapshot.state == UrnetworkDesktopConnection.State.FAILED ||
                    nextUrNetworkSnapshot.diagnosticFailure != null
                ) {
                    DesktopLogStore.Level.ERROR
                } else {
                    DesktopLogStore.Level.INFO
                }
                val transition = "${urNetworkSnapshot.state} -> ${nextUrNetworkSnapshot.state}"
                val error = nextUrNetworkSnapshot.failure?.let { "; $it" }.orEmpty()
                val failure = nextUrNetworkSnapshot.diagnosticFailure
                if (failure != null) {
                    recordDesktopFailure(
                        "URnetwork",
                        nextUrNetworkSnapshot.failure ?: "URnetwork connection failed",
                        failure,
                    )
                } else {
                    recordDesktopEvent(level, "URnetwork", "$transition$error")
                }
            }
            val nowMs = System.currentTimeMillis()
            val warpActive = nextWarpConnectionSnapshot.state in setOf(
                DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                DesktopWarpConnection.State.VERIFIED,
            )
            val warpSessionOpen = warpActive || nextWarpConnectionSnapshot.state == DesktopWarpConnection.State.STOPPING
            val isLinuxHost = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
            val activeLinuxSession = if (isLinuxHost && !warpSessionOpen) {
                when {
                    nextProxyConnectionSnapshot.state.trafficSessionPhase() == DesktopTrafficSessionPhase.ACTIVE ->
                        "policy:${nextProxyConnectionSnapshot.engineId}:${RoutePlan.SINGBOX_LINUX_INTERFACE}"
                    nextByeDpiState.trafficSessionPhase() == DesktopTrafficSessionPhase.ACTIVE ->
                        "byedpi:${byeDpiRuntime.selectedEngineId}:${byeDpiRuntime.tunnelInterfaceName}"
                    else -> null
                }
            } else {
                null
            }
            val activeLinuxInterface = activeLinuxSession?.substringAfterLast(':')
            if (!warpSessionOpen && sampledLinuxTrafficSession != activeLinuxSession) {
                sampledLinuxTrafficSession = activeLinuxSession
                liveTraffic = liveTrafficHistory.reset()
                linuxTrafficSampler.reset()
                activeLinuxTrafficSessionId = if (activeLinuxInterface != null) {
                    linuxTrafficSessionSequence = linuxTrafficSessionSequence + 1L
                    linuxTrafficSessionSequence
                } else {
                    null
                }
            }
            val activeLinuxTraffic = if (activeLinuxInterface != null) {
                activeLinuxTrafficSessionId?.let { linuxTrafficSampler.sample(it, activeLinuxInterface) }
            } else {
                null
            }
            if (warpActive && activeTrafficSessionId == null && !trafficStatsStartAttempted) {
                trafficStatsStartAttempted = true
                runCatching {
                    withContext(Dispatchers.IO) {
                        desktopTrafficStatsStore.startSession("WARP", nowMs)
                    }
                }.onSuccess {
                    activeTrafficSessionId = it
                    lastTrafficCheckpointAt = nowMs
                    desktopTrafficStatsError = null
                }.onFailure {
                    desktopTrafficStatsError = "Не удалось сохранить WARP-сессию в истории статистики."
                }
            }
            // WARP exposes counters from its connection; Linux policy TUN counters are sampled separately.
            val liveReceived = nextWarpConnectionSnapshot.receivedBytes
            val liveSent = nextWarpConnectionSnapshot.sentBytes
            if (warpActive && liveReceived != null && liveSent != null) {
                liveTraffic = liveTrafficHistory.record(nowMs, liveReceived, liveSent)
            } else if (!warpSessionOpen && activeLinuxTraffic != null) {
                liveTraffic = liveTrafficHistory.record(
                    nowMs,
                    activeLinuxTraffic.receivedBytes,
                    activeLinuxTraffic.sentBytes,
                )
            } else if (!warpSessionOpen && liveTraffic !== DesktopLiveTraffic.EMPTY) {
                liveTraffic = liveTrafficHistory.reset()
            }
            val currentTrafficSessionId = activeTrafficSessionId
            if (currentTrafficSessionId != null && warpSessionOpen) {
                val received = nextWarpConnectionSnapshot.receivedBytes
                val sent = nextWarpConnectionSnapshot.sentBytes
                if (received != null && sent != null) {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            desktopTrafficStatsStore.updateTraffic(currentTrafficSessionId, received, sent)
                            if (nowMs - lastTrafficCheckpointAt >= TRAFFIC_STATS_CHECKPOINT_MS) {
                                desktopTrafficStatsStore.checkpoint()
                            }
                        }
                    }.onSuccess {
                        if (nowMs - lastTrafficCheckpointAt >= TRAFFIC_STATS_CHECKPOINT_MS) {
                            lastTrafficCheckpointAt = nowMs
                        }
                    }.onFailure {
                        desktopTrafficStatsError = "Не удалось сохранить счётчики WARP в истории статистики."
                    }
                }
            } else if (currentTrafficSessionId != null &&
                nextWarpConnectionSnapshot.state in
                setOf(DesktopWarpConnection.State.STOPPED, DesktopWarpConnection.State.FAILED)
            ) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        desktopTrafficStatsStore.finishSession(
                            id = currentTrafficSessionId,
                            endedAt = nowMs,
                            failed = nextWarpConnectionSnapshot.state == DesktopWarpConnection.State.FAILED,
                        )
                        desktopTrafficStatsStore.load()
                    }
                }.onSuccess {
                    desktopTrafficSessions = it
                    desktopTrafficStatsError = null
                    activeTrafficSessionId = null
                }.onFailure {
                    desktopTrafficStatsError = "Не удалось завершить WARP-сессию в истории статистики."
                }
            }
            if (!warpActive &&
                activeTrafficSessionId == null &&
                nextWarpConnectionSnapshot.state in
                setOf(DesktopWarpConnection.State.STOPPED, DesktopWarpConnection.State.FAILED)
            ) {
                trafficStatsStartAttempted = false
            }
            val otherTrafficSessionFinished = runCatching {
                withContext(Dispatchers.IO) {
                    desktopTrafficSessionRecorder.observe(
                        observations = listOf(
                            DesktopTrafficSessionObservation(
                                sourceId = "singbox",
                                engineId = "SINGBOX",
                                phase = nextConnectionSnapshot.state.trafficSessionPhase(),
                            ),
                            DesktopTrafficSessionObservation(
                                sourceId = "proxy",
                                engineId = nextProxyConnectionSnapshot.engineId ?: "PROXY",
                                phase = if (nextProxyConnectionSnapshot.disconnecting) {
                                    DesktopTrafficSessionPhase.STOPPING
                                } else {
                                    nextProxyConnectionSnapshot.state.trafficSessionPhase()
                                },
                                receivedBytes = activeLinuxTraffic?.receivedBytes
                                    ?.takeIf {
                                        activeLinuxInterface ==
                                            RoutePlan.SINGBOX_LINUX_INTERFACE
                                    },
                                sentBytes = activeLinuxTraffic?.sentBytes
                                    ?.takeIf {
                                        activeLinuxInterface ==
                                            RoutePlan.SINGBOX_LINUX_INTERFACE
                                    },
                            ),
                            DesktopTrafficSessionObservation(
                                sourceId = "byedpi",
                                engineId = "BYEDPI",
                                phase = nextByeDpiState.trafficSessionPhase(),
                                receivedBytes = activeLinuxTraffic?.receivedBytes
                                    ?.takeIf { activeLinuxInterface == byeDpiRuntime.tunnelInterfaceName },
                                sentBytes = activeLinuxTraffic?.sentBytes
                                    ?.takeIf { activeLinuxInterface == byeDpiRuntime.tunnelInterfaceName },
                            ),
                            DesktopTrafficSessionObservation(
                                sourceId = "fptn",
                                engineId = "FPTN",
                                phase = nextFptnSnapshot.state.trafficSessionPhase(),
                            ),
                            DesktopTrafficSessionObservation(
                                sourceId = "urnetwork",
                                engineId = "URNETWORK",
                                phase = when (urNetworkSnapshot.state) {
                                    UrnetworkDesktopConnection.State.STARTING -> DesktopTrafficSessionPhase.STARTING
                                    UrnetworkDesktopConnection.State.CONNECTED,
                                    UrnetworkDesktopConnection.State.VERIFIED -> DesktopTrafficSessionPhase.ACTIVE
                                    UrnetworkDesktopConnection.State.STOPPING -> DesktopTrafficSessionPhase.STOPPING
                                    UrnetworkDesktopConnection.State.STOPPED -> DesktopTrafficSessionPhase.STOPPED
                                    UrnetworkDesktopConnection.State.FAILED -> DesktopTrafficSessionPhase.FAILED
                                },
                            ),
                        ),
                        now = nowMs,
                    )
                }
            }.onFailure {
                desktopTrafficStatsError = "Не удалось сохранить историю desktop-сессий."
            }.getOrDefault(false)
            if (otherTrafficSessionFinished) {
                runCatching {
                    withContext(Dispatchers.IO) { desktopTrafficStatsStore.load() }
                }.onSuccess {
                    desktopTrafficSessions = it
                    desktopTrafficStatsError = null
                }.onFailure {
                    desktopTrafficStatsError = "Не удалось обновить историю desktop-сессий."
                }
            }
            if (nextProxyConnectionSnapshot.state != proxyConnectionSnapshot.state ||
                nextProxyConnectionSnapshot.errorMessage != proxyConnectionSnapshot.errorMessage ||
                nextProxyConnectionSnapshot.diagnosticFailure !== proxyConnectionSnapshot.diagnosticFailure
            ) {
                val level = if (nextProxyConnectionSnapshot.state == DesktopVpnController.State.FAILED ||
                    nextProxyConnectionSnapshot.diagnosticFailure != null
                ) {
                    DesktopLogStore.Level.ERROR
                } else {
                    DesktopLogStore.Level.INFO
                }
                val failure = nextProxyConnectionSnapshot.diagnosticFailure
                if (failure != null) {
                    recordDesktopFailure(
                        nextProxyConnectionSnapshot.engineId ?: "Proxy engine",
                        nextProxyConnectionSnapshot.errorMessage ?: "Engine startup failed",
                        failure,
                    )
                } else {
                    recordDesktopEvent(
                        level,
                        nextProxyConnectionSnapshot.engineId ?: "Proxy engine",
                        nextProxyConnectionSnapshot.errorMessage ?: nextProxyConnectionSnapshot.state.name,
                    )
                }
                if (nextProxyConnectionSnapshot.state == DesktopVpnController.State.FAILED ||
                    nextProxyConnectionSnapshot.diagnosticFailure != null
                ) {
                    profileError = nextProxyConnectionSnapshot.errorMessage
                        ?: "Proxy-движок завершился с ошибкой. Проверьте журнал."
                }
            }
            if (proxyConnectionSnapshot.engineId == DesktopProxyEngineFactory.MASTER_DNS_ID &&
                nextProxyConnectionSnapshot.errorMessage != null
            ) {
                masterDnsError = nextProxyConnectionSnapshot.errorMessage
            }
            if (nextByeDpiState != byeDpiState ||
                nextByeDpiFailure != byeDpiFailure ||
                nextByeDpiDiagnosticFailure !== if (policyByeDpiActive) {
                    proxyConnectionSnapshot.diagnosticFailure
                } else {
                    byeDpiRuntime.failure
                }
            ) {
                val level = if (nextByeDpiState == DesktopVpnController.State.FAILED) {
                    DesktopLogStore.Level.ERROR
                } else {
                    DesktopLogStore.Level.INFO
                }
                val failure = nextByeDpiDiagnosticFailure
                if (failure != null) {
                    recordDesktopFailure("ByeDPI", nextByeDpiFailure ?: "Startup failed", failure)
                } else {
                    recordDesktopEvent(level, "ByeDPI", nextByeDpiFailure ?: nextByeDpiState.name)
                }
            }
            connectionSnapshot = nextConnectionSnapshot
            warpConnectionSnapshot = nextWarpConnectionSnapshot
            proxyConnectionSnapshot = nextProxyConnectionSnapshot
            byeDpiState = nextByeDpiState
            byeDpiFailure = nextByeDpiFailure
            fptnSnapshot = nextFptnSnapshot
            urNetworkSnapshot = nextUrNetworkSnapshot
            delay(CONNECTION_STATE_POLL_MS)
        }
    }

    val importFptnToken: () -> Unit = {
        val file = chooseFptnTokenFile()
        if (file != null) {
            try {
                require(file.length() <= MAX_FPTN_TOKEN_BYTES) { "Файл токена слишком большой." }
                val raw = file.inputStream().use { input ->
                    val bytes = input.readNBytes((MAX_FPTN_TOKEN_BYTES + 1).toInt())
                    require(bytes.size <= MAX_FPTN_TOKEN_BYTES) { "Файл токена слишком большой." }
                    String(bytes, Charsets.UTF_8)
                }
                when (val parsed = FptnDesktopTokenParser.parse(raw.trim())) {
                    is FptnTokenParseResult.Parsed -> {
                        val storedToken = fptnTokenStore.save(raw.trim())
                        fptnRawToken = storedToken.rawToken
                        fptnToken = storedToken.token
                        selectedFptnServer = FptnDesktopServerSelection.resolve(
                            userPreferences.fptnServerId,
                            storedToken.token.servers,
                        ).server
                        fptnImportError = null
                    }
                    FptnTokenParseResult.UnsupportedScheme -> fptnImportError = "Поддерживаются токены fptn: и fptnb:."
                    FptnTokenParseResult.InvalidToken -> fptnImportError = "Не удалось прочитать токен FPTN."
                }
            } catch (failure: Exception) {
                fptnImportError = failure.message ?: "Не удалось импортировать токен FPTN."
            }
        }
    }
    val updateFptnSni: (String) -> Unit = { candidate ->
        val result = DesktopFptnSniSettings.save(preferencesStore, userPreferences, candidate)
        result.preferences?.let { updated ->
            userPreferences = updated
            fptnSni = updated.fptnSniDomain
            fptnSniDraft = updated.fptnSniDomain
        }
        fptnSniError = result.error
    }
    val saveFptnSni: () -> Unit = { updateFptnSni(fptnSniDraft) }
    val resetFptnSni: () -> Unit = { updateFptnSni(DEFAULT_FPTN_SNI_DOMAIN) }
    val updateFptnSniDraft: (String) -> Unit = { draft ->
        fptnSniDraft = draft
        fptnSniError = null
    }
    val disconnectFptn: () -> Unit = {
        cancelDesktopIpMetadataLookup()
        if (proxyConnectionSnapshot.engineId == "fptn") {
            policyRuntime.disconnect().whenComplete { _, _ ->
                SwingUtilities.invokeLater { fptnSnapshot = fptnConnection.snapshot() }
            }
        } else {
            fptnConnection.disconnect()
            fptnSnapshot = fptnConnection.snapshot()
        }
    }

    val disconnectByeDpi: () -> Unit = {
        cancelDesktopIpMetadataLookup()
        if (proxyConnectionSnapshot.engineId == "byedpi-singbox") {
            policyRuntime.disconnect().whenComplete { _, _ ->
                SwingUtilities.invokeLater { byeDpiState = DesktopVpnController.State.STOPPED }
            }
        } else if (!byeDpiOperationPending) {
            byeDpiOperationPending = true
            coroutineScope.launch {
                try {
                    withContext(Dispatchers.IO) { byeDpiRuntime.stop() }
                } catch (failure: Exception) {
                    byeDpiFailure = failure.message ?: "Не удалось остановить ByeDPI."
                } finally {
                    byeDpiState = byeDpiRuntime.state
                    byeDpiFailure = byeDpiRuntime.failure?.message ?: byeDpiFailure
                    byeDpiOperationPending = false
                }
            }
        }
    }
    val registerMasqueProfile: () -> Unit = {
        if (!masqueBusy) {
            masqueBusy = true
            masqueError = null
            coroutineScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val profile = DesktopProxyEngineFactory.registerMasque(acceptedTerms = true)
                        DesktopMasqueSettings(profile = profile, transport = masqueSettings.transport).also {
                            masqueProfileStore.save(it)
                        }
                    }
                }
                result.onSuccess { masqueSettings = it }
                    .onFailure { masqueError = "Не удалось зарегистрировать MASQUE-профиль. Проверьте сеть и журнал." }
                masqueBusy = false
            }
        }
    }
    val clearMasqueProfile: () -> Unit = {
        if (proxyConnectionSnapshot.state == DesktopVpnController.State.STOPPED &&
            !proxyConnectionSnapshot.operationPending &&
            !masqueBusy
        ) {
            masqueBusy = true
            coroutineScope.launch {
                val cleared = masqueSettings.copy(profile = null)
                val result = withContext(Dispatchers.IO) { runCatching { masqueProfileStore.save(cleared) } }
                result.onSuccess { masqueSettings = cleared }
                    .onFailure { masqueError = "Не удалось удалить MASQUE-профиль." }
                masqueBusy = false
            }
        } else {
            masqueError = "Отключите VPN перед изменением MASQUE-профиля."
        }
    }
    val saveMasqueTransport: (MasqueTransport) -> Unit = { transport ->
        if (!masqueBusy) {
            val updated = masqueSettings.copy(transport = transport)
            runCatching { masqueProfileStore.save(updated) }
                .onSuccess {
                    masqueSettings = updated
                    masqueError = null
                }
                .onFailure { masqueError = "Не удалось сохранить транспорт MASQUE." }
        }
    }
    val setMasqueAutoEnabled: (Boolean) -> Unit = { enabled ->
        val priority = if (enabled) {
            (userPreferences.engineAutoPriority + DesktopEngineOption.MASQUE.name).distinct()
        } else {
            userPreferences.engineAutoPriority
                .filterNot { it == DesktopEngineOption.MASQUE.name }
                .ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY }
        }
        val updated = userPreferences.copy(engineAutoPriority = priority)
        runCatching { preferencesStore.save(updated) }
            .onSuccess {
                userPreferences = updated
                masqueError = null
            }
            .onFailure { masqueError = "Не удалось сохранить Auto-приоритет MASQUE." }
    }
    val saveMasterDnsConfig: (String, List<String>) -> Unit = { toml, resolvers ->
        runCatching {
            DesktopMasterDnsConfig(toml, resolvers).also(masterDnsConfigStore::save)
        }
            .onSuccess {
                masterDnsConfig = it
                masterDnsError = null
            }
            .onFailure { masterDnsError = "Не удалось сохранить конфигурацию MasterDNS." }
    }
    val setMasterDnsAutoEnabled: (Boolean) -> Unit = { enabled ->
        val priority = if (enabled) {
            (userPreferences.engineAutoPriority + DesktopEngineOption.MASTERDNS.name).distinct()
        } else {
            userPreferences.engineAutoPriority
                .filterNot { it == DesktopEngineOption.MASTERDNS.name }
                .ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY }
        }
        val updated = userPreferences.copy(engineAutoPriority = priority)
        runCatching { preferencesStore.save(updated) }
            .onSuccess {
                userPreferences = updated
                masterDnsError = null
            }
            .onFailure { masterDnsError = "Не удалось сохранить Auto-приоритет MasterDNS." }
    }
    val masterDnsSessionActive = proxyConnectionSnapshot.engineId == DesktopProxyEngineFactory.MASTER_DNS_ID
    val masterDnsConnectionState = if (masterDnsSessionActive) {
        when {
            proxyConnectionSnapshot.disconnecting -> DesktopVpnController.State.STOPPING
            proxyConnectionSnapshot.operationPending &&
                proxyConnectionSnapshot.state == DesktopVpnController.State.STOPPED ->
                DesktopVpnController.State.STARTING
            else -> proxyConnectionSnapshot.state
        }
    } else {
        DesktopVpnController.State.STOPPED
    }
    val masterDnsOperationPending = masterDnsSessionActive && proxyConnectionSnapshot.operationPending
    val disconnectMasterDns: () -> Unit = {
        cancelDesktopIpMetadataLookup()
        policyRuntime.disconnect()
    }
    val desktopEngineAvailable: (String) -> Boolean = { engineId ->
        when (engineId) {
            DesktopEngineOption.WARP.name -> warpRuntimeSupport.canConnect
            DesktopEngineOption.BYEDPI.name -> byeDpiCapabilities.availableForFullTunnel
            DesktopEngineOption.SINGBOX.name -> profile != null
            DesktopEngineOption.OPERA.name -> userPreferences.operaServerAddress != null
            DesktopEngineOption.MASQUE.name -> masqueSettings.profile != null
            DesktopEngineOption.MASTERDNS.name -> masterDnsConfig.configToml.isNotBlank() &&
                masterDnsConfig.resolvers.isNotEmpty()
            DesktopEngineOption.FPTN.name -> fptnToken != null && selectedFptnServer != null
            DesktopEngineOption.URNETWORK.name -> UrnetworkDesktopHostAdapter.isSupportedPlatform()
            else -> false
        }
    }
    val desktopEngineSupported: (String) -> Boolean = { engineId ->
        when (engineId) {
            DesktopEngineOption.WARP.name -> warpRuntimeSupport.canConnect
            DesktopEngineOption.BYEDPI.name -> byeDpiCapabilities.availableForFullTunnel
            DesktopEngineOption.URNETWORK.name -> UrnetworkDesktopHostAdapter.isSupportedPlatform()
            DesktopEngineOption.GFVPN.name, DesktopEngineOption.TGWSS.name -> false
            else -> DesktopEngineOption.entries.any { it.name == engineId }
        }
    }
    val manualEngineSetupMessage: (String) -> String? = { engineId ->
        if (!desktopEngineSupported(engineId) || desktopEngineAvailable(engineId)) {
            null
        } else {
            when (engineId) {
                DesktopEngineOption.SINGBOX.name ->
                    "Импортируйте или выберите профиль " + "Sing-box в его настройках."
                DesktopEngineOption.OPERA.name ->
                    "Добавьте адрес сервера Opera Proxy в настройках " + "движка."
                DesktopEngineOption.MASQUE.name ->
                    "Добавьте профиль WARP 2 (MASQUE) в настройках " + "движка."
                DesktopEngineOption.MASTERDNS.name ->
                    "Настройте конфигурацию и резолверы " + "MasterDNS."
                DesktopEngineOption.FPTN.name ->
                    "Импортируйте токен FPTN и выберите сервер в настройках " + "движка."
                else -> null
            }
        }
    }
    val supportedEngineIds = DesktopEngineOption.entries.map { it.name }.filter(desktopEngineSupported).toSet()
    val engineIdsNeedingConfiguration = supportedEngineIds.filter { manualEngineSetupMessage(it) != null }.toSet()

    fun requiredPolicyEngineIds(activeEngineId: String): Set<String> {
        return DesktopPolicyEnginePlan.requiredTargetIds(
            activeEngineId,
            DesktopRoutingPolicyAdapter.fromEditor(routingPolicy),
        )
    }

    fun configuredProxyEngineIds(): List<String> = DesktopPolicyEnginePlan.configuredProxyTargetIds(
        DesktopProxyTargetAvailability(
            singbox = profile != null,
            byeDpiSingbox = profile != null && byeDpiCapabilities.availableForFullTunnel,
            opera = userPreferences.operaServerAddress != null,
            masque = masqueSettings.profile != null,
            masterDns = masterDnsConfig.configToml.isNotBlank() && masterDnsConfig.resolvers.isNotEmpty(),
        ),
    )

    fun configuredProxyTargetFactories(
        requiredEngineIds: Set<String>,
        alreadyPreparedEngineIds: Set<String>,
        ipv6Enabled: Boolean,
    ): List<PolicyTunTargetFactory> {
        val needed = DesktopPolicyEnginePlan.additionalTargetIds(
            required = requiredEngineIds,
            alreadyPrepared = alreadyPreparedEngineIds,
            configured = configuredProxyEngineIds(),
        ).toSet()
        val factories = buildList {
            val selected = profile
            if (selected != null && "singbox" in needed) {
                add(
                    PolicyTunTargetFactory("singbox") {
                        val runtime = BundledSingboxRuntime.extract()
                        val engine = OwnedSingboxProxyEngine(runtime, selected)
                        PolicyTunTargetProxy.start(engine, selected.sourceJson, selected.upstreamHosts, "singbox")
                    }
                )
            }
            if (selected != null && "byedpi-singbox" in needed && byeDpiCapabilities.availableForFullTunnel) {
                val byeDpiConfig = byeDpiSettings.runtimeConfig()
                add(
                    PolicyTunTargetFactory("byedpi-singbox") {
                        var head: BundledByeDpiRuntime? = null
                        var tailRuntime: BundledSingboxRuntime? = null
                        var chain: DesktopProxyChainEngine? = null
                        try {
                            val headRuntime = BundledByeDpiRuntime().also { head = it }
                            check(headRuntime.availability().availableForFullTunnel) {
                                headRuntime.availability().reason
                            }
                            val singboxRuntime = BundledSingboxRuntime.extract().also { tailRuntime = it }
                            val tail = singboxRuntime.createEngine(selected)
                            chain = DesktopProxyChainEngine(
                                head = headRuntime,
                                tail = tail,
                                headConfigJson = byeDpiConfig,
                                tailConfigJson = selected.sourceJson,
                                ownedResources = listOf(singboxRuntime),
                            )
                            head = null
                            tailRuntime = null
                            PolicyTunTargetProxy.start(
                                checkNotNull(chain),
                                "",
                                selected.upstreamHosts,
                                "byedpi-singbox",
                            )
                        } catch (failure: Throwable) {
                            runCatching {
                                if (chain != null) {
                                    chain?.close()
                                } else {
                                    head?.close()
                                    tailRuntime?.close()
                                }
                            }.onFailure(failure::addSuppressed)
                            throw failure
                        }
                    }
                )
            }
            val operaAddress = userPreferences.operaServerAddress
            if (operaAddress != null && "opera" in needed) {
                val config = org.json.JSONObject()
                    .put("region", userPreferences.operaRegion)
                    .put("selection", userPreferences.operaSelection)
                    .put("serverAddress", operaAddress)
                    .toString()
                val upstream = operaAddress.substringAfter(',').substringBefore(':')
                add(
                    PolicyTunTargetFactory("opera") {
                        PolicyTunTargetProxy.start(
                            DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.OPERA_ID),
                            config,
                            listOf(upstream),
                            "opera",
                        )
                    }
                )
            }
            val masqueProfile = masqueSettings.profile
            if (masqueProfile != null && "masque" in needed) {
                val profileJson = masqueProfile.exportJson()
                val fields = org.json.JSONObject(profileJson)
                val upstreamHosts = listOf("endpoint_v4", "endpoint_h2_v4", "endpoint_v6", "endpoint_h2_v6")
                    .mapNotNull { field -> fields.optString(field).takeIf(String::isNotBlank) }
                val config = org.json.JSONObject()
                    .put("profileJson", profileJson)
                    .put("transport", masqueSettings.transport.name)
                    .put("ipv6Enabled", ipv6Enabled)
                    .toString()
                add(
                    PolicyTunTargetFactory("masque") {
                        PolicyTunTargetProxy.start(
                            DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.MASQUE_ID),
                            config,
                            upstreamHosts,
                            "masque",
                        )
                    }
                )
            }
            createMasterDnsPolicyTargetFactory(
                needed,
                masterDnsConfig.configToml,
                masterDnsConfig.resolvers,
                masterDnsConfig.resolvers.map(::masterDnsResolverHost),
            )?.let(::add)
        }
        val available = factories.map(PolicyTunTargetFactory::engineId).toSet()
        val missing = needed - available
        require(missing.isEmpty()) {
            "Routing policy references unavailable live targets: ${missing.sorted().joinToString()}. " +
                "Only configured SOCKS engines can be started alongside the selected Bridge target."
        }
        return factories
    }
    fun failedBeforeStart(message: String): CompletableFuture<DesktopEngineStartOutcome> =
        CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = message))
    fun connectPolicyProxyEngine(
        engine: ru.ozero.desktop.vpn.core.DesktopProxyEngine,
        config: String,
        upstreamHosts: List<String>,
        bypassLan: Boolean,
        routingEngineId: String,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = false,
        dnsServerAddress: String = policyDnsServerAddress,
    ): CompletableFuture<DesktopEngineStartOutcome> {
        if (!routingPolicyValid) {
            runCatching { (engine as? AutoCloseable)?.close() }
            return CompletableFuture.completedFuture(
                DesktopEngineStartOutcome.Failed(true, "Исправьте ошибки правил маршрутизации перед подключением."),
            )
        }
        val additional = try {
            configuredProxyTargetFactories(
                requiredPolicyEngineIds(routingEngineId),
                setOf(routingEngineId),
                ipv6Enabled,
            )
        } catch (failure: Throwable) {
            val closed = runCatching {
                (engine as? AutoCloseable)?.close()
                true
            }.getOrDefault(false)
            return CompletableFuture.completedFuture(
                DesktopEngineStartOutcome.Failed(
                    closed,
                    failure.message ?: "Правила требуют target, который нельзя безопасно запустить.",
                ),
            )
        }
        return policyRuntime.connectWithOutcome(
            engine,
            config,
            upstreamHosts,
            bypassLan,
            routingEngineId,
            additional,
            consentHandover,
            ipv6Enabled,
            dnsServerAddress,
        ).thenApply { result ->
            when (result) {
                DesktopProxyConnection.StartOutcome.Started -> DesktopEngineStartOutcome.Started
                DesktopProxyConnection.StartOutcome.Cancelled -> DesktopEngineStartOutcome.Cancelled
                DesktopProxyConnection.StartOutcome.Rejected -> {
                    val closed = runCatching {
                        (engine as? AutoCloseable)?.close()
                        true
                    }.getOrDefault(false)
                    if (closed) {
                        DesktopEngineStartOutcome.Rejected
                    } else {
                        DesktopEngineStartOutcome.Failed(false, "Не удалось закрыть неиспользованный runtime движка.")
                    }
                }
                is DesktopProxyConnection.StartOutcome.Failed -> {
                    val details = linuxHelperFailureDetails(result.failure)
                    DesktopEngineStartOutcome.Failed(
                        result.cleanupComplete,
                        result.message,
                        details?.errorCode,
                        details?.conflictInterface,
                        details?.conflictOwner,
                        details?.handoverManager,
                    )
                }
            }
        }
    }
    fun connectProxyEngine(
        engineId: String,
        config: String,
        upstreamHosts: List<String>,
        bypassLan: Boolean,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = false,
        dnsServerAddress: String = policyDnsServerAddress,
    ): CompletableFuture<DesktopEngineStartOutcome> {
        val engine = try {
            DesktopProxyEngineFactory.create(engineId)
        } catch (failure: Throwable) {
            return CompletableFuture.completedFuture(
                DesktopEngineStartOutcome.Failed(true, failure.message ?: "Движок недоступен в этом desktop-пакете."),
            )
        }
        return connectPolicyProxyEngine(
            engine,
            config,
            upstreamHosts,
            bypassLan,
            engineId.lowercase(),
            consentHandover,
            ipv6Enabled,
            dnsServerAddress,
        )
    }
    fun startPolicyTargets(
        targets: List<ru.ozero.desktop.engines.singbox.PolicyTunTarget>,
        bypassLan: Boolean,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = false,
        dnsServerAddress: String = policyDnsServerAddress,
    ): CompletableFuture<DesktopEngineStartOutcome> {
        if (!routingPolicyValid) {
            val cleaned = runCatching {
                targets.asReversed().forEach(AutoCloseable::close)
                true
            }.getOrDefault(false)
            return CompletableFuture.completedFuture(
                DesktopEngineStartOutcome.Failed(
                    cleaned,
                    "Исправьте ошибки правил маршрутизации перед подключением.",
                ),
            )
        }
        val activeEngineId = targets.firstOrNull()?.engineId.orEmpty()
        val additional = try {
            configuredProxyTargetFactories(
                requiredPolicyEngineIds(activeEngineId),
                targets.map(PolicyTunTarget::engineId).toSet(),
                ipv6Enabled,
            )
        } catch (failure: Throwable) {
            val cleaned = runCatching {
                targets.asReversed().forEach(AutoCloseable::close)
                true
            }.getOrDefault(false)
            return CompletableFuture.completedFuture(
                DesktopEngineStartOutcome.Failed(
                    cleaned,
                    failure.message ?: "Правила требуют target, который нельзя безопасно запустить.",
                ),
            )
        }
        return policyRuntime.startTargets(
            targets = targets,
            bypassLan = bypassLan,
            targetFactories = additional,
            activeEngineId = activeEngineId,
            consentHandover = consentHandover,
            ipv6Enabled = ipv6Enabled,
            dnsServerAddress = dnsServerAddress,
        ).thenApply { result ->
            when (result) {
                DesktopProxyConnection.StartOutcome.Started -> DesktopEngineStartOutcome.Started
                DesktopProxyConnection.StartOutcome.Cancelled -> DesktopEngineStartOutcome.Cancelled
                DesktopProxyConnection.StartOutcome.Rejected -> {
                    val closed = runCatching {
                        targets.asReversed().forEach(AutoCloseable::close)
                        true
                    }.getOrDefault(false)
                    if (closed) {
                        DesktopEngineStartOutcome.Rejected
                    } else {
                        DesktopEngineStartOutcome.Failed(false, "Не удалось закрыть неиспользуемый egress target.")
                    }
                }
                is DesktopProxyConnection.StartOutcome.Failed -> {
                    val details = linuxHelperFailureDetails(result.failure)
                    DesktopEngineStartOutcome.Failed(
                        result.cleanupComplete,
                        result.message,
                        details?.errorCode,
                        details?.conflictInterface,
                        details?.conflictOwner,
                        details?.handoverManager,
                    )
                }
            }
        }
    }
    val engineSwitch = remember { DesktopEngineSwitch() }
    val switchSessionsByOwner = remember(
        policyRuntime, connection, warpConnection, fptnConnection, byeDpiRuntime, urNetworkConnection,
    ) {
        linkedMapOf(
            "POLICY" to DesktopEngineSwitch.Session(
                readState = { policyRuntime.snapshot().state },
                cancelStart = { policyRuntime.cancelConnect() },
                stop = { policyRuntime.disconnect().await() },
            ),
            "CONNECTION" to DesktopEngineSwitch.Session(
                readState = {
                    val current = connection.snapshot()
                    when {
                        current.disconnecting -> DesktopVpnController.State.STOPPING
                        current.operationPending -> DesktopVpnController.State.STARTING
                        else -> current.state
                    }
                },
                cancelStart = { connection.cancelConnect() },
                stop = { connection.disconnect() },
            ),
            "WARP" to DesktopEngineSwitch.Session(
                readState = {
                    val current = warpConnection.snapshot()
                    when {
                        current.operationPending && current.state == DesktopWarpConnection.State.STOPPED ->
                            DesktopVpnController.State.STOPPING
                        !current.sessionPresent && current.state == DesktopWarpConnection.State.FAILED ->
                            DesktopVpnController.State.STOPPED
                        current.sessionPresent && current.state == DesktopWarpConnection.State.STOPPED ->
                            DesktopVpnController.State.FAILED
                        else -> current.state.toVpnControllerState()
                    }
                },
                cancelStart = { warpConnection.cancelConnect() },
                stop = { warpConnection.disconnect() },
            ),
            "FPTN" to DesktopEngineSwitch.Session(
                readState = {
                    val current = fptnConnection.snapshot()
                    if (current.operationPending && current.state == DesktopVpnController.State.STOPPED) {
                        DesktopVpnController.State.STOPPING
                    } else {
                        current.state
                    }
                },
                cancelStart = { fptnConnection.cancelConnect() },
                stop = { fptnConnection.disconnect() },
            ),
            "BYEDPI" to DesktopEngineSwitch.Session(
                readState = { byeDpiRuntime.state },
                cancelStart = { byeDpiRuntime.cancelConnect() },
                stop = { runInterruptible(Dispatchers.IO) { byeDpiRuntime.stop() } },
            ),
            "URNETWORK" to DesktopEngineSwitch.Session(
                readState = {
                    when (urNetworkConnection.snapshot().state) {
                        UrnetworkDesktopConnection.State.STOPPED -> DesktopVpnController.State.STOPPED
                        UrnetworkDesktopConnection.State.STARTING -> DesktopVpnController.State.STARTING
                        UrnetworkDesktopConnection.State.CONNECTED -> DesktopVpnController.State.ACTIVE_UNVERIFIED
                        UrnetworkDesktopConnection.State.VERIFIED -> DesktopVpnController.State.VERIFIED
                        UrnetworkDesktopConnection.State.STOPPING -> DesktopVpnController.State.STOPPING
                        UrnetworkDesktopConnection.State.FAILED -> DesktopVpnController.State.FAILED
                    }
                },
                cancelStart = { urNetworkConnection.cancelConnect() },
                stop = { runInterruptible(Dispatchers.IO) { urNetworkConnection.disconnect() } },
            ),
        )
    }
    val switchSessions = switchSessionsByOwner.values.toList()
    val startIdleDesktopEngine: DesktopEngineStarter = { engineId, consentHandover, warpProfileForAttempt ->
        if (engineId != DesktopEngineOption.BYEDPI.name && !routingPolicyValid) {
            failedBeforeStart("Исправьте ошибки правил маршрутизации перед подключением.")
        } else {
            when (engineId) {
                DesktopEngineOption.URNETWORK.name -> {
                    CompletableFuture.supplyAsync<CompletableFuture<DesktopEngineStartOutcome>> {
                        if (!userPreferences.urNetworkTermsAccepted) {
                            CompletableFuture.completedFuture(
                                DesktopEngineStartOutcome.Failed(
                                    true,
                                    "Подтвердите условия URnetwork перед Auto-подключением.",
                                ),
                            )
                        } else {
                            try {
                                val target = urNetworkConnection.prepareEgressTarget(termsAccepted = true)
                                urNetworkSnapshot = urNetworkConnection.snapshot()
                                target.exitSignal()?.whenComplete { failure, _ ->
                                    if (failure != null) {
                                        SwingUtilities.invokeLater {
                                            profileError =
                                                failure.message
                                                    ?: "URnetwork-сеанс завершился неожиданно; " +
                                                    "защита маршрутов сохранена."
                                        }
                                    }
                                }
                                val policyTarget = PolicyTunTargetBridge.fromUrnetwork(
                                    engineId = "urnetwork",
                                    target = target,
                                    owner = AutoCloseable { urNetworkConnection.disconnect() },
                                )
                                startPolicyTargets(
                                    listOf(policyTarget),
                                    userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                    consentHandover,
                                    userPreferences.ipv6Enabled,
                                )
                            } catch (failure: Throwable) {
                                urNetworkSnapshot = urNetworkConnection.snapshot()
                                CompletableFuture.completedFuture(
                                    DesktopEngineStartOutcome.Failed(
                                        urNetworkConnection.startupCleanupComplete(),
                                        failure.message ?: "Не удалось безопасно очистить URnetwork-сеанс.",
                                    ),
                                )
                            }
                        }
                    }.thenCompose { it }
                }
                DesktopEngineOption.WARP.name -> {
                    val slot = warpProfileForAttempt
                    if (slot == null) {
                        failedBeforeStart("Импортируйте профиль WARP перед подключением.")
                    } else {
                        warpConnection.connectEgressOnly(
                            slot.profile,
                            slot.name,
                            consentHandover = consentHandover,
                        ).thenCompose { result ->
                            when (result) {
                                DesktopWarpConnection.StartupAttemptResult.Active -> {
                                    val target = warpConnection.egressTarget()
                                    if (target == null) {
                                        CompletableFuture.completedFuture(
                                            DesktopEngineStartOutcome.Failed(
                                                false,
                                                "WARP egress interface is not ready; cleanup is retained.",
                                            ),
                                        )
                                    } else {
                                        val policyTarget = PolicyTunTargetBridge.fromWarp(
                                            engineId = "warp",
                                            target = target,
                                            owner = AutoCloseable { warpConnection.closeEgressSession() },
                                            isAlive = {
                                                warpConnection.snapshot().state in setOf(
                                                    DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                                                    DesktopWarpConnection.State.VERIFIED,
                                                )
                                            },
                                        )
                                        startPolicyTargets(
                                            listOf(policyTarget),
                                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                            consentHandover,
                                            userPreferences.ipv6Enabled,
                                        )
                                    }
                                }
                                DesktopWarpConnection.StartupAttemptResult.Cancelled ->
                                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete ->
                                    CompletableFuture.completedFuture(
                                        warpStartupFailureOutcome(
                                            cleanupComplete = true,
                                            safeError = warpConnection.snapshot().errorMessage,
                                            failure = warpConnection.snapshot().diagnosticFailure,
                                        ),
                                    )
                                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending ->
                                    CompletableFuture.completedFuture(
                                        warpStartupFailureOutcome(
                                            cleanupComplete = false,
                                            safeError = warpConnection.snapshot().errorMessage,
                                            failure = warpConnection.snapshot().diagnosticFailure,
                                        ),
                                    )
                                DesktopWarpConnection.StartupAttemptResult.NotStarted ->
                                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
                            }
                        }
                    }
                }
                DesktopEngineOption.BYEDPI.name -> {
                    if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                        val selected = profile
                        if (!shouldUseByeDpiSingboxChain(selected != null, userPreferences.desktopProxyChainEnabled)) {
                            startStandaloneByeDpi(
                                capabilities = byeDpiCapabilities,
                                settings = byeDpiSettings,
                                bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                connectRuntime = { id, config, bypassLan, ipv6Enabled ->
                                    byeDpiRuntime.connect(id, config, bypassLan, ipv6Enabled)
                                },
                                startupCleanupComplete = { byeDpiRuntime.startupCleanupComplete },
                                failure = { byeDpiRuntime.failure },
                                ipv6Enabled = userPreferences.ipv6Enabled,
                            )
                        } else {
                            val chainProfile = checkNotNull(selected)
                            runCatching { byeDpiSettings.runtimeConfig() }.fold(
                                onSuccess = { byeDpiConfig ->
                                    runCatching {
                                        configuredProxyTargetFactories(
                                            requiredPolicyEngineIds("byedpi-singbox"),
                                            setOf("byedpi-singbox", "singbox"),
                                            userPreferences.ipv6Enabled,
                                        )
                                    }.fold(
                                        onSuccess = { additionalTargets ->
                                            startByeDpiSingboxChainWithOutcome(
                                                chainProfile,
                                                policyRuntime,
                                                userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                                byeDpiConfig,
                                                additionalTargets,
                                                consentHandover,
                                                userPreferences.ipv6Enabled,
                                                policyDnsServerAddress,
                                            )
                                        },
                                        onFailure = { failure ->
                                            val message = failure.message ?: "Правила требуют недоступный target."
                                            failedBeforeStart(message)
                                        },
                                    )
                                },
                                onFailure = {
                                    failedBeforeStart("Параметры ByeDPI некорректны.")
                                },
                            )
                        }
                    } else {
                        startStandaloneByeDpi(
                            capabilities = byeDpiCapabilities,
                            settings = byeDpiSettings,
                            bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                            connectRuntime = { id, config, bypassLan, ipv6Enabled ->
                                byeDpiRuntime.connect(id, config, bypassLan, ipv6Enabled)
                            },
                            startupCleanupComplete = { byeDpiRuntime.startupCleanupComplete },
                            failure = { byeDpiRuntime.failure },
                            ipv6Enabled = userPreferences.ipv6Enabled,
                        )
                    }
                }
                DesktopEngineOption.SINGBOX.name -> profile?.let { singboxProfile ->
                    val wrapperIds = if (selectedSubscriptionProfileId == null) {
                        emptyList()
                    } else {
                        userPreferences.singboxChainProfileIds.filterNot { it == selectedSubscriptionProfileId }
                    }
                    val wrappers = subscriptionGroups.asSequence()
                        .flatMap { it.profiles.asSequence() }
                        .filter { it.id in wrapperIds }
                        .associateBy(DesktopSubscriptionProfile::id)
                    if (wrappers.size != wrapperIds.size) {
                        failedBeforeStart("Обновите подписку: один из узлов цепочки больше недоступен.")
                    } else {
                        runCatching {
                            wrapperIds.map { wrapperId ->
                                SingboxDesktopProfile.parse(wrappers.getValue(wrapperId).profileJson)
                            }
                        }.fold(
                            onSuccess = { chainProfiles ->
                                val bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN
                                if (userPreferences.desktopProxyChainEnabled) {
                                    val composedProfile = runCatching {
                                        SingboxDesktopProfile.parse(
                                            DesktopSingboxChainConfig.build(
                                                singboxProfile.sourceJson,
                                                chainProfiles.map(SingboxDesktopProfile::sourceJson),
                                            ),
                                        )
                                    }.getOrElse {
                                        return@fold failedBeforeStart(
                                            "Не удалось собрать цепочку sing-box из выбранных профилей.",
                                        )
                                    }
                                    val byeDpiConfig = runCatching { byeDpiSettings.runtimeConfig() }.getOrElse {
                                        return@fold failedBeforeStart("Параметры ByeDPI некорректны.")
                                    }
                                    val additionalTargets = runCatching {
                                        configuredProxyTargetFactories(
                                            requiredPolicyEngineIds("byedpi-singbox"),
                                            setOf("byedpi-singbox", "singbox"),
                                            userPreferences.ipv6Enabled,
                                        )
                                    }.getOrElse {
                                        return@fold failedBeforeStart(
                                            it.message ?: "Правила требуют недоступный target."
                                        )
                                    }
                                    startByeDpiSingboxChainWithOutcome(
                                        composedProfile,
                                        policyRuntime,
                                        bypassLan,
                                        byeDpiConfig,
                                        additionalTargets,
                                        consentHandover,
                                        userPreferences.ipv6Enabled,
                                        policyDnsServerAddress,
                                    )
                                } else {
                                    val profileWithChain = if (chainProfiles.isEmpty()) {
                                        singboxProfile
                                    } else {
                                        runCatching {
                                            SingboxDesktopProfile.parse(
                                                DesktopSingboxChainConfig.build(
                                                    singboxProfile.sourceJson,
                                                    chainProfiles.map(SingboxDesktopProfile::sourceJson),
                                                ),
                                            )
                                        }.getOrElse {
                                            return@fold failedBeforeStart(
                                                "Не удалось собрать цепочку sing-box из выбранных профилей.",
                                            )
                                        }
                                    }
                                    runCatching {
                                        val runtime = BundledSingboxRuntime.extract()
                                        val ownedEngine = OwnedSingboxProxyEngine(runtime, profileWithChain)
                                        connectPolicyProxyEngine(
                                            ownedEngine,
                                            profileWithChain.sourceJson,
                                            profileWithChain.upstreamHosts,
                                            bypassLan,
                                            "singbox",
                                            consentHandover,
                                            userPreferences.ipv6Enabled,
                                        )
                                    }.getOrElse {
                                        failedBeforeStart(it.message ?: "Не удалось подготовить sing-box runtime.")
                                    }
                                }
                            },
                            onFailure = {
                                failedBeforeStart("Не удалось собрать цепочку sing-box из выбранных профилей.")
                            },
                        )
                    }
                } ?: failedBeforeStart("Импортируйте профиль sing-box в настройках движка.")
                DesktopEngineOption.FPTN.name -> {
                    val token = fptnToken
                    val server = selectedFptnServer
                    if (token == null || server == null) {
                        failedBeforeStart("Импортируйте токен и выберите сервер FPTN перед подключением.")
                    } else {
                        fptnConnection.connectEgressAsync(
                            token,
                            server,
                            fptnSni,
                        ).thenCompose { result ->
                            when (result) {
                                FptnDesktopConnection.StartAttemptResult.ACTIVE -> {
                                    val target = fptnConnection.activeEgressTarget()
                                    if (target == null) {
                                        CompletableFuture.completedFuture(
                                            DesktopEngineStartOutcome.Failed(
                                                false,
                                                "FPTN egress target is not ready; cleanup is retained.",
                                            ),
                                        )
                                    } else {
                                        val policyTarget = PolicyTunTargetBridge.fromFptn(
                                            engineId = "fptn",
                                            target = target,
                                            owner = AutoCloseable { fptnConnection.disconnect() },
                                        )
                                        startPolicyTargets(
                                            listOf(policyTarget),
                                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                            consentHandover,
                                            userPreferences.ipv6Enabled,
                                        )
                                    }
                                }
                                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP ->
                                    CompletableFuture.completedFuture(
                                        DesktopEngineStartOutcome.Failed(true, "Не удалось запустить FPTN."),
                                    )
                                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED ->
                                    CompletableFuture.completedFuture(
                                        DesktopEngineStartOutcome.Failed(
                                            false,
                                            "Не удалось очистить FPTN route lease.",
                                        ),
                                    )
                                FptnDesktopConnection.StartAttemptResult.CANCELLED ->
                                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                                FptnDesktopConnection.StartAttemptResult.NOT_STARTED ->
                                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
                            }
                        }
                    }
                }
                DesktopEngineOption.OPERA.name -> {
                    userPreferences.operaServerAddress?.let { serverAddress ->
                        val config = org.json.JSONObject()
                            .put("region", userPreferences.operaRegion)
                            .put("selection", userPreferences.operaSelection)
                            .put("serverAddress", serverAddress)
                            .toString()
                        val upstreamHost = serverAddress.substringAfter(',').substringBefore(':')
                        connectProxyEngine(
                            DesktopProxyEngineFactory.OPERA_ID,
                            config,
                            listOf(upstreamHost),
                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                            consentHandover,
                            userPreferences.ipv6Enabled,
                        )
                    } ?: failedBeforeStart("Закрепите сервер Opera перед подключением.")
                }
                DesktopEngineOption.MASQUE.name -> {
                    val masqueProfile = masqueSettings.profile
                    if (masqueProfile == null) {
                        failedBeforeStart("Зарегистрируйте MASQUE-профиль перед подключением.")
                    } else {
                        val profileJson = masqueProfile.exportJson()
                        val profileFields = org.json.JSONObject(profileJson)
                        val upstreamHosts = listOf("endpoint_v4", "endpoint_h2_v4", "endpoint_v6", "endpoint_h2_v6")
                            .mapNotNull { field -> profileFields.optString(field).takeIf(String::isNotBlank) }
                        val config = masqueSettings.engineConfigJson(userPreferences.ipv6Enabled)
                        connectProxyEngine(
                            DesktopProxyEngineFactory.MASQUE_ID,
                            config,
                            upstreamHosts,
                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                            consentHandover,
                            userPreferences.ipv6Enabled,
                        )
                    }
                }
                DesktopEngineOption.MASTERDNS.name -> {
                    if (masterDnsConfig.configToml.isBlank() || masterDnsConfig.resolvers.isEmpty()) {
                        failedBeforeStart("Добавьте конфигурацию MasterDNS перед подключением.")
                    } else {
                        val upstreamHosts = masterDnsConfig.resolvers.map(::masterDnsResolverHost)
                        val config = org.json.JSONObject()
                            .put("configToml", masterDnsConfig.configToml)
                            .put("resolvers", org.json.JSONArray(masterDnsConfig.resolvers))
                            .put("socksPort", java.net.ServerSocket(0).use { it.localPort })
                            .toString()
                        connectProxyEngine(
                            DesktopProxyEngineFactory.MASTER_DNS_ID,
                            config,
                            upstreamHosts,
                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                            consentHandover,
                            userPreferences.ipv6Enabled,
                        )
                    }
                }
                else -> failedBeforeStart("Для этого движка на ПК ещё не подключён runtime.")
            }
        }
    }
    val activeEngineId = when {
        proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ->
            proxyConnectionSnapshot.engineId?.uppercase()?.let { id ->
                if (id == "BYEDPI-SINGBOX") DesktopEngineOption.BYEDPI.name else id
            }
        connectionSnapshot.state != DesktopVpnController.State.STOPPED -> DesktopEngineOption.SINGBOX.name
        warpSessionBusy -> DesktopEngineOption.WARP.name
        fptnSnapshot.state != DesktopVpnController.State.STOPPED -> DesktopEngineOption.FPTN.name
        byeDpiState != DesktopVpnController.State.STOPPED -> DesktopEngineOption.BYEDPI.name
        urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED -> DesktopEngineOption.URNETWORK.name
        else -> null
    }
    var previousActiveEngineId by remember { mutableStateOf(activeEngineId) }
    LaunchedEffect(activeEngineId) {
        if (activeEngineId == null) {
            if (previousActiveEngineId != null) cancelDesktopIpMetadataLookup()
        } else {
            val metadataEngineId = desktopIpMetadataLookupEngineId.get()
            if (metadataEngineId != null && !metadataEngineId.equals(activeEngineId, ignoreCase = true)) {
                cancelDesktopIpMetadataLookup()
            }
        }
        previousActiveEngineId = activeEngineId
    }
    val startDesktopEngineAttempt: DesktopEngineAttemptStarter = { engineId, consentHandover ->
        cancelDesktopIpMetadataLookup()
        val metadataRequestGeneration = desktopIpMetadataRequestGeneration.get()
        val warpCancellation = AtomicBoolean(false).takeIf { engineId == DesktopEngineOption.WARP.name }
        warpCancellation?.let(warpFirstConnectCancellation::set)
        coroutineScope.future {
            try {
                if (engineId != DesktopEngineOption.BYEDPI.name && !routingPolicyValid) {
                    return@future failedBeforeStart("Исправьте ошибки правил маршрутизации перед подключением.").await()
                }
                engineSwitch.connect(engineId, switchSessions) {
                    if (warpCancellation?.get() == true) return@connect DesktopEngineStartOutcome.Cancelled
                    val warpProfileForAttempt = if (engineId == DesktopEngineOption.WARP.name) {
                        if (!warpRuntimeSupport.canConnect) {
                            return@connect DesktopEngineStartOutcome.Failed(
                                true,
                                warpRuntimeSupport.connectionUnavailableReason,
                            )
                        }
                        val selected = resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)
                        if (selected != null) {
                            selected
                        } else {
                            if (warpRegistrationJob?.isActive == true) {
                                return@connect DesktopEngineStartOutcome.Failed(
                                    true,
                                    "Регистрация WARP уже выполняется.",
                                )
                            }
                            withContext(Dispatchers.Main) {
                                warpRegistrationInProgress = true
                                warpRegistrationProgress = null
                                warpRegistrationCurrent = 0
                                warpRegistrationTotal = 0
                                warpProfileError = null
                            }
                            try {
                                supervisorScope {
                                    val registration = async {
                                        warpFirstConnect.resolve(
                                            selectedProfile = {
                                                resolveDesktopWarpProfile(warpProfiles, preferredWarpProfileId)
                                            },
                                            saveProfile = ::persistRegisteredWarpProfile,
                                        ) { progress ->
                                            warpRegistrationProgress = progress
                                            val parts = progress.split('/')
                                            warpRegistrationCurrent = parts.getOrNull(0)?.toIntOrNull() ?: 0
                                            warpRegistrationTotal = parts.getOrNull(1)?.toIntOrNull() ?: 0
                                        }
                                    }
                                    warpRegistrationJob = registration
                                    registration.await()
                                }
                            } catch (cancelled: CancellationException) {
                                if (warpRegistrationJob?.isCancelled == true) {
                                    return@connect DesktopEngineStartOutcome.Cancelled
                                }
                                throw cancelled
                            } catch (failure: Exception) {
                                recordDesktopFailure("WARP", "Profile registration failed", failure)
                                return@connect DesktopEngineStartOutcome.Failed(
                                    true,
                                    "Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль.",
                                )
                            } finally {
                                withContext(NonCancellable + Dispatchers.Main) {
                                    warpRegistrationInProgress = false
                                    warpRegistrationProgress = null
                                    warpRegistrationJob = null
                                    warpCooldownRemainingMs = warpAutoConfig.remainingCooldownMs()
                                }
                            }
                        }
                    } else {
                        null
                    }
                    val currentWarpProfile = if (engineId == DesktopEngineOption.WARP.name) {
                        val latest = resolveDesktopWarpProfile(
                            warpProfiles,
                            preferredWarpProfileId,
                        )
                        if (latest?.id != warpProfileForAttempt?.id) return@connect DesktopEngineStartOutcome.Cancelled
                        latest
                    } else {
                        null
                    }
                    if (warpCancellation?.get() == true) return@connect DesktopEngineStartOutcome.Cancelled
                    val expectedPolicyEngineId = DesktopEngineSessionVerifier.policyEngineIdForAttempt(
                        attemptedEngineId = engineId,
                        singboxUsesByeDpiChain = engineId == DesktopEngineOption.SINGBOX.name &&
                            userPreferences.desktopProxyChainEnabled,
                        byeDpiUsesSingboxChain = engineId == DesktopEngineOption.BYEDPI.name &&
                            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
                            shouldUseByeDpiSingboxChain(profile != null, userPreferences.desktopProxyChainEnabled),
                    )
                    val started = startIdleDesktopEngine(engineId, consentHandover, currentWarpProfile).await()
                    if (started != DesktopEngineStartOutcome.Started) return@connect started

                    val finalized = finalizeDesktopEngineStart(
                        startedOutcome = started,
                        advanceActiveSession = {
                            DesktopEngineSessionVerifier.markVerified(
                                attemptedEngineId = engineId,
                                activePolicyEngineId = policyRuntime.snapshot().engineId,
                                expectedPolicyEngineId = expectedPolicyEngineId,
                                markPolicyRuntime = policyRuntime::markVerified,
                                markWarp = warpConnection::markVerified,
                                markFptn = fptnConnection::markVerified,
                                markByeDpi = byeDpiRuntime::markVerified,
                                markUrNetwork = urNetworkConnection::markVerified,
                            )
                        },
                        disconnectSessions = {
                            val activePolicyEngineId = policyRuntime.snapshot().engineId
                            val ownerSessionNames = when (engineId) {
                                DesktopEngineOption.WARP.name -> listOf("POLICY", "WARP")
                                DesktopEngineOption.FPTN.name -> listOf("POLICY", "FPTN")
                                DesktopEngineOption.URNETWORK.name -> listOf("POLICY", "URNETWORK")
                                DesktopEngineOption.BYEDPI.name -> if (expectedPolicyEngineId != null) {
                                    listOf("POLICY")
                                } else {
                                    listOf("BYEDPI")
                                }
                                else -> listOf("POLICY")
                            }
                            DesktopEngineSessionVerifier.disconnectIfCurrentOwner(
                                attemptedEngineId = engineId,
                                activePolicyEngineId = activePolicyEngineId,
                                expectedPolicyEngineId = expectedPolicyEngineId,
                            ) {
                                val ownerSessions = ownerSessionNames.mapNotNull(switchSessionsByOwner::get)
                                engineSwitch.disconnectSessions(ownerSessions)
                            }
                        },
                        onSessionActive = {
                            lateinit var lookupJob: Job
                            lookupJob = coroutineScope.launch(start = CoroutineStart.LAZY) {
                                try {
                                    val metadata = desktopIpInfoProvider.fetch().getOrNull()
                                    withContext(Dispatchers.IO) {
                                        runCatching {
                                            desktopLogStore.append(
                                                if (metadata == null) {
                                                    DesktopLogStore.Level.WARN
                                                } else {
                                                    DesktopLogStore.Level.INFO
                                                },
                                                "Connection",
                                                if (metadata == null) {
                                                    "Connection IP metadata unavailable"
                                                } else {
                                                    "Connection IP metadata retrieved"
                                                },
                                            )
                                        }
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (desktopIpMetadataRequestGeneration.get() == metadataRequestGeneration) {
                                            desktopConnectionIpMetadata =
                                                DesktopConnectionIpMetadata(engineId, metadata)
                                        }
                                    }
                                } finally {
                                    desktopIpMetadataLookupJob.compareAndSet(lookupJob, null)
                                    desktopIpMetadataLookupEngineId.compareAndSet(engineId, null)
                                }
                            }
                            desktopIpMetadataLookupEngineId.set(engineId)
                            desktopIpMetadataLookupJob.set(lookupJob)
                            lookupJob.start()
                        },
                    )
                    if (finalized !is DesktopEngineStartOutcome.Started) {
                        val failure =
                            IllegalStateException("The active VPN session changed before startup was finalized")
                        withContext(Dispatchers.IO) {
                            runCatching {
                                desktopLogStore.appendFailure(
                                    "Connection",
                                    "Active VPN session verification failed",
                                    failure,
                                )
                            }
                        }
                        withContext(Dispatchers.Main) { desktopConnectionIpMetadata = null }
                        return@connect finalized
                    }
                    finalized
                }
            } finally {
                if (warpCancellation != null) warpFirstConnectCancellation.compareAndSet(warpCancellation, null)
            }
        }.whenComplete { result, _ ->
            val failedOutcome = result as? DesktopEngineStartOutcome.Failed
            if (!consentHandover && failedOutcome != null) {
                val activeConflict = desktopRouteConflictPrompt(engineId, failedOutcome)
                if (failedOutcome.cleanupComplete && activeConflict != null) {
                    SwingUtilities.invokeLater {
                        handoverPrompt = activeConflict
                        handoverRetryError = null
                        handoverRetryInProgress = false
                    }
                }
            }
        }
    }
    val startDesktopEngine: (String) -> CompletableFuture<DesktopEngineStartOutcome> = {
        startDesktopEngineAttempt(it, false)
    }
    val connectMasterDns: () -> Unit = {
        masterDnsError = null
        startDesktopEngine(DesktopEngineOption.MASTERDNS.name).whenComplete { result, failure ->
            SwingUtilities.invokeLater {
                masterDnsError = when {
                    failure != null -> failure.message ?: "Не удалось подключить MasterDNS."
                    result == DesktopEngineStartOutcome.Started || result == DesktopEngineStartOutcome.Cancelled -> null
                    result is DesktopEngineStartOutcome.Failed -> result.message
                    else -> "Не удалось подключить MasterDNS."
                }
                proxyConnectionSnapshot = policyRuntime.snapshot()
            }
        }
    }
    val connectByeDpi: () -> Unit = {
        byeDpiFailure = null
        val start = startDesktopEngine(DesktopEngineOption.BYEDPI.name)
        byeDpiOperationPending = true
        start.whenComplete { result, failure ->
            SwingUtilities.invokeLater {
                byeDpiOperationPending = false
                byeDpiState = if (proxyConnectionSnapshot.engineId == "byedpi-singbox") {
                    proxyConnectionSnapshot.state
                } else {
                    byeDpiRuntime.state
                }
                byeDpiFailure = when {
                    failure != null -> failure.message ?: "Не удалось безопасно запустить ByeDPI."
                    result is DesktopEngineStartOutcome.Started -> null
                    result == DesktopEngineStartOutcome.Cancelled -> null
                    result is DesktopEngineStartOutcome.Failed -> result.message
                    result == DesktopEngineStartOutcome.Rejected -> "Другое переключение уже выполняется."
                    else -> "Не удалось запустить ByeDPI."
                }
            }
        }
    }
    val connectFptn: () -> Unit = {
        startDesktopEngine(DesktopEngineOption.FPTN.name).whenComplete { result, failure ->
            SwingUtilities.invokeLater {
                fptnSnapshot = fptnConnection.snapshot()
                fptnImportError = when {
                    failure != null -> failure.message ?: "Не удалось безопасно подключить FPTN."
                    result is DesktopEngineStartOutcome.Started -> null
                    result == DesktopEngineStartOutcome.Cancelled -> null
                    result is DesktopEngineStartOutcome.Failed -> result.message
                    result == DesktopEngineStartOutcome.Rejected -> "Другое переключение уже выполняется."
                    else -> "Не удалось подключить FPTN."
                }
            }
        }
    }
    val connectDesktopEngine: () -> Unit = connectDesktopEngine@{
        if (!autoConnectPending) {
            val manualEngineId = userPreferences.manualEngineId
            val setupMessage = manualEngineId?.let(manualEngineSetupMessage)
            if (setupMessage != null) {
                profileError = setupMessage
                recordDesktopEvent(
                    DesktopLogStore.Level.WARN,
                    desktopEngineLogLabel(manualEngineId),
                    "connect_blocked reason=engine_not_configured engine=$manualEngineId",
                )
                return@connectDesktopEngine
            }
            if (manualEngineId == DesktopEngineOption.URNETWORK.name && !userPreferences.urNetworkTermsAccepted) {
                val accepted = JOptionPane.showConfirmDialog(
                    null,
                    "URnetwork использует отдельную учётную запись и сетевой runtime. Продолжая, вы принимаете условия URnetwork.",
                    "Условия URnetwork",
                    JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.INFORMATION_MESSAGE,
                ) == JOptionPane.OK_OPTION
                if (!accepted) return@connectDesktopEngine
                val updated = userPreferences.copy(urNetworkTermsAccepted = true)
                if (runCatching { preferencesStore.save(updated) }.isFailure) {
                    profileError = "Не удалось сохранить подтверждение условий URnetwork."
                    return@connectDesktopEngine
                }
                userPreferences = updated
            }
            val priority = manualEngineId?.let(::listOf) ?: userPreferences.engineAutoPriority
            autoConnectPending = true
            profileError = null
            autoConnectCoordinator.connect(
                priority = priority,
                eligible = { candidate ->
                    desktopEngineAvailable(candidate) &&
                        (candidate != DesktopEngineOption.URNETWORK.name || userPreferences.urNetworkTermsAccepted)
                },
                allowFallback = manualEngineId == null,
                start = startDesktopEngine,
                cancelEngine = { engineId ->
                    val cleanupCancelled = engineSwitch.cancelDuringCleanup()
                    val engineCancelled = when (engineId) {
                        DesktopEngineOption.WARP.name -> cancelWarpConnect()
                        DesktopEngineOption.FPTN.name ->
                            fptnConnection.cancelConnect() || policyRuntime.cancelConnect()
                        DesktopEngineOption.BYEDPI.name ->
                            policyRuntime.cancelConnect() || byeDpiRuntime.cancelConnect()
                        DesktopEngineOption.URNETWORK.name ->
                            policyRuntime.cancelConnect() || urNetworkConnection.cancelConnect()
                        DesktopEngineOption.SINGBOX.name ->
                            policyRuntime.cancelConnect() || connection.cancelConnect()
                        else -> policyRuntime.cancelConnect()
                    }
                    cleanupCancelled || engineCancelled
                },
            ).whenComplete { result, failure ->
                SwingUtilities.invokeLater {
                    autoConnectPending = false
                    profileError = when {
                        failure != null ->
                            "Не удалось получить безопасный результат подключения. " +
                                "Очистите текущий сеанс перед повтором."
                        result is DesktopAutoConnectCoordinator.Result.Connected -> null
                        result == DesktopAutoConnectCoordinator.Result.Cancelled -> null
                        result is DesktopAutoConnectCoordinator.Result.Exhausted ->
                            "Не удалось подключиться: ${result.lastFailure}"
                        result is DesktopAutoConnectCoordinator.Result.Blocked ->
                            result.message
                        result == DesktopAutoConnectCoordinator.Result.AlreadyRunning ->
                            "Auto-подключение уже выполняется."
                        else -> "Не удалось подключиться."
                    }
                    profileError?.let { message ->
                        recordDesktopEvent(DesktopLogStore.Level.WARN, desktopEngineLogLabel(manualEngineId), message)
                    }
                }
            }
        }
    }

    LaunchedEffect(settingsDestination) {
        if (settingsDestination == SettingsDestination.Logs) refreshDesktopLogs()
    }
    LaunchedEffect(Unit) {
        recordDesktopEvent(
            DesktopLogStore.Level.INFO,
            "Ozero",
            "Desktop запущен: ${System.getProperty("os.name")}, режим ${appMode.name}",
        )
    }

    OzeroDesktopTheme(userPreferences.colorMode) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = OzeroDesktopPalette.Bg0,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                if (selectedTab == DesktopTab.Home) {
                    OzeroDesktopBackground(
                        state = desktopHomeBackdropState(
                            connectionSnapshot,
                            warpConnectionSnapshot,
                            proxyConnectionSnapshot,
                            byeDpiState,
                        ),
                        content = {},
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(OzeroDesktopPalette.Bg1, OzeroDesktopPalette.Bg0),
                                ),
                            ),
                    )
                }
                Column(modifier = Modifier.fillMaxSize()) {
                    if (selectedTab != DesktopTab.Home) {
                        DesktopHeader(
                            title = settingsDestination?.title ?: if (selectedTab == DesktopTab.Servers) {
                                SettingsDestination.Singbox.title
                            } else {
                                selectedTab.screenTitle
                            },
                            onBack = {
                                if (selectedTab == DesktopTab.Settings && settingsDestination != null) {
                                    settingsDestination = null
                                    selectedTab = settingsSource
                                } else {
                                    selectedTab = DesktopTab.Home
                                }
                            },
                        )
                    }
                    when (selectedTab) {
                        DesktopTab.Home -> HomePage(
                            modifier = Modifier.weight(1f),
                            model = DesktopHomePageModel(
                                profileError = profileError,
                                session = DesktopHomePageSession(
                                    connection = DesktopHomePageConnection(
                                        snapshot = connectionSnapshot,
                                        activeProxyEndpoint = proxyConnectionSnapshot.activeProxyEndpoint,
                                        ipMetadata = desktopConnectionIpMetadata
                                            ?.takeIf { it.engineId.equals(activeEngineId, ignoreCase = true) },
                                    ),
                                    warpSnapshot = warpConnectionSnapshot,
                                    otherSession = DesktopHomeOtherSession(
                                        active = autoConnectPending ||
                                            urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED ||
                                            fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                            fptnSnapshot.operationPending ||
                                            byeDpiState != DesktopVpnController.State.STOPPED ||
                                            byeDpiOperationPending ||
                                            warpSessionBusy ||
                                            proxyConnectionSnapshot.operationPending ||
                                            proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED,
                                        label = if (autoConnectPending) {
                                            desktopEngineLogLabel(userPreferences.manualEngineId)
                                        } else if (urNetworkSnapshot.state !=
                                            UrnetworkDesktopConnection.State.STOPPED
                                        ) {
                                            "URnetwork"
                                        } else if (fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                            fptnSnapshot.operationPending
                                        ) {
                                            "FPTN"
                                        } else if (byeDpiState != DesktopVpnController.State.STOPPED ||
                                            byeDpiOperationPending
                                        ) {
                                            "ByeDPI"
                                        } else if (warpSessionBusy) {
                                            "WARP"
                                        } else if (proxyConnectionSnapshot.operationPending ||
                                            proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED
                                        ) {
                                            proxyConnectionSnapshot.engineId ?: "Proxy"
                                        } else {
                                            null
                                        },
                                        state = if (autoConnectPending) {
                                            DesktopVpnController.State.STARTING
                                        } else if (urNetworkSnapshot.state ==
                                            UrnetworkDesktopConnection.State.STARTING
                                        ) {
                                            DesktopVpnController.State.STARTING
                                        } else if (urNetworkSnapshot.state ==
                                            UrnetworkDesktopConnection.State.STOPPING
                                        ) {
                                            DesktopVpnController.State.STOPPING
                                        } else if (urNetworkSnapshot.state == UrnetworkDesktopConnection.State.FAILED) {
                                            DesktopVpnController.State.FAILED
                                        } else if (urNetworkSnapshot.state ==
                                            UrnetworkDesktopConnection.State.VERIFIED
                                        ) {
                                            DesktopVpnController.State.VERIFIED
                                        } else if (urNetworkSnapshot.state ==
                                            UrnetworkDesktopConnection.State.CONNECTED
                                        ) {
                                            DesktopVpnController.State.ACTIVE_UNVERIFIED
                                        } else if (fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                            fptnSnapshot.operationPending
                                        ) {
                                            fptnSnapshot.state
                                        } else if (byeDpiState != DesktopVpnController.State.STOPPED ||
                                            byeDpiOperationPending
                                        ) {
                                            byeDpiState
                                        } else if (proxyConnectionSnapshot.operationPending ||
                                            proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED
                                        ) {
                                            proxyConnectionSnapshot.state
                                        } else if (warpSessionBusy) {
                                            warpConnectionSnapshot.state.toVpnControllerState()
                                        } else {
                                            DesktopVpnController.State.STOPPED
                                        },
                                        operationPending = fptnSnapshot.operationPending ||
                                            byeDpiOperationPending ||
                                            warpConnectionSnapshot.operationPending ||
                                            proxyConnectionSnapshot.operationPending ||
                                            autoConnectPending ||
                                            urNetworkSnapshot.state in setOf(
                                                UrnetworkDesktopConnection.State.STARTING,
                                                UrnetworkDesktopConnection.State.STOPPING,
                                            ),
                                    ),
                                    liveTraffic = liveTraffic,
                                ),
                                controls = DesktopHomePageControls(
                                    appMode = appMode,
                                    manualEngineId = userPreferences.manualEngineId,
                                    engineAutoPriority = userPreferences.engineAutoPriority,
                                    supportedEngineIds = supportedEngineIds,
                                    selectedEngineAvailable =
                                    userPreferences.manualEngineId?.let(desktopEngineAvailable)
                                        ?: userPreferences.engineAutoPriority.any(desktopEngineAvailable),
                                    selectedEngineSupported = userPreferences.manualEngineId
                                        ?.let(desktopEngineSupported) == true,
                                    engineIdsNeedingConfiguration = engineIdsNeedingConfiguration,
                                    showSwitchEngine = activeEngineId != null &&
                                        !autoConnectPending &&
                                        userPreferences.manualEngineId?.let {
                                            it != activeEngineId && desktopEngineAvailable(it)
                                        } == true,
                                ),
                                autoConnectAtLaunch = autoConnectAtLaunch && !autoConnectStartupHandled,
                                showCancelConnect = autoConnectPending ||
                                    warpRegistrationInProgress ||
                                    (
                                        proxyConnectionSnapshot.operationPending &&
                                            !proxyConnectionSnapshot.disconnecting
                                        ) ||
                                    (connectionSnapshot.operationPending && !connectionSnapshot.disconnecting) ||
                                    (
                                        warpConnectionSnapshot.operationPending &&
                                            warpConnectionSnapshot.state == DesktopWarpConnection.State.STARTING
                                        ) ||
                                    (
                                        fptnSnapshot.operationPending &&
                                            fptnSnapshot.state == DesktopVpnController.State.STARTING
                                        ) ||
                                    (byeDpiOperationPending && byeDpiState == DesktopVpnController.State.STARTING) ||
                                    urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING,
                            ),
                            actions = DesktopHomePageActions(
                                onAutoConnectHandled = { autoConnectStartupHandled = true },
                                onAutoConnectUnavailable = {
                                    autoStartError =
                                        "Автоподключение не выполнено: настройте выбранный движок и его профиль."
                                },
                                onManualEngineSelect = { engineId ->
                                    val updatedPreferences = userPreferences.copy(manualEngineId = engineId)
                                    runCatching { preferencesStore.save(updatedPreferences) }
                                        .onSuccess {
                                            warpConnection.clearRecoverableFailure()
                                            profileError = null
                                            warpProfileError = null
                                            userPreferences = updatedPreferences
                                        }
                                        .onFailure {
                                            profileSaveError =
                                                "Не удалось сохранить выбранный движок в настройках ПК."
                                        }.isSuccess
                                },
                                onCancelConnect = {
                                    cancelDesktopIpMetadataLookup()
                                    val cancelled = when {
                                        autoConnectPending -> autoConnectCoordinator.cancel()
                                        engineSwitch.cancelDuringCleanup() -> true
                                        proxyConnectionSnapshot.operationPending &&
                                            !proxyConnectionSnapshot.disconnecting ->
                                            when (proxyConnectionSnapshot.engineId) {
                                                "warp" -> cancelWarpConnect()
                                                "fptn" -> fptnConnection.cancelConnect() ||
                                                    policyRuntime.cancelConnect()
                                                "byedpi-singbox" -> policyRuntime.cancelConnect()
                                                "urnetwork" ->
                                                    policyRuntime.cancelConnect() || urNetworkConnection.cancelConnect()
                                                else -> policyRuntime.cancelConnect() || connection.cancelConnect()
                                            }
                                        warpRegistrationInProgress -> cancelWarpConnect()
                                        warpConnectionSnapshot.operationPending -> warpConnection.cancelConnect()
                                        fptnSnapshot.operationPending -> fptnConnection.cancelConnect()
                                        byeDpiOperationPending ->
                                            policyRuntime.cancelConnect() || byeDpiRuntime.cancelConnect()
                                        urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING ->
                                            policyRuntime.cancelConnect() || urNetworkConnection.cancelConnect()
                                        connectionSnapshot.operationPending -> connection.cancelConnect()
                                        else -> false
                                    }
                                    if (!cancelled) {
                                        profileError =
                                            "Подключение уже завершилось; проверьте состояние соединения."
                                    }
                                },
                                onConnect = connectDesktopEngine,
                                onDisconnect = {
                                    cancelDesktopIpMetadataLookup()
                                    policyRuntime.disconnect()
                                },
                                onDisconnectOther = {
                                    cancelDesktopIpMetadataLookup()
                                    if (proxyConnectionSnapshot.engineId in setOf("urnetwork", "warp")) {
                                        policyRuntime.disconnect()
                                    } else if (proxyConnectionSnapshot.engineId == "fptn") {
                                        disconnectFptn()
                                    } else if (urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED) {
                                        coroutineScope.launch {
                                            runCatching {
                                                withContext(Dispatchers.IO) { urNetworkConnection.disconnect() }
                                            }.onFailure {
                                                profileError = it.message ?: "Не удалось отключить URnetwork."
                                            }
                                            urNetworkSnapshot = urNetworkConnection.snapshot()
                                        }
                                    } else if (fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                        fptnSnapshot.operationPending
                                    ) {
                                        disconnectFptn()
                                    } else if (byeDpiState != DesktopVpnController.State.STOPPED ||
                                        byeDpiOperationPending
                                    ) {
                                        disconnectByeDpi()
                                    } else if (proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                                        proxyConnectionSnapshot.operationPending
                                    ) {
                                        policyRuntime.disconnect()
                                    } else {
                                        warpConnection.disconnect()
                                    }
                                },
                                onOpenManualEngineSettings = { engineId ->
                                    val destination = when (engineId) {
                                        DesktopEngineOption.SINGBOX.name -> SettingsDestination.Singbox
                                        DesktopEngineOption.OPERA.name -> SettingsDestination.Opera
                                        DesktopEngineOption.MASQUE.name -> SettingsDestination.Masque
                                        DesktopEngineOption.MASTERDNS.name -> SettingsDestination.MasterDns
                                        DesktopEngineOption.FPTN.name -> SettingsDestination.Fptn
                                        else -> null
                                    }
                                    if (destination != null) {
                                        settingsSource = DesktopTab.Home
                                        settingsDestination = destination
                                        selectedTab = DesktopTab.Settings
                                    }
                                },
                            ),
                        )
                        DesktopTab.Servers -> DesktopServersScreen(
                            modifier = Modifier.weight(1f),
                            selectedServerId = selectedDesktopServerId,
                            savedServerId = savedDesktopServerId,
                            preferencesError = desktopServerSelectionError,
                            onServerSelect = {
                                selectedDesktopServerId = it
                                desktopServerSelectionError = null
                            },
                            onSaveSelection = saveDesktopServerSelection,
                            onClearSelection = clearDesktopServerSelection,
                        )
                        DesktopTab.SplitTunnel -> DesktopSplitTunnelScreen(
                            modifier = Modifier.weight(1f),
                            selectedMode = userPreferences.splitTunnelMode,
                            routingPolicy = routingPolicy,
                            routingMatchModes = routingMatchModes,
                            availableEngineIds = proxyConnectionSnapshot.liveEngineIds + configuredProxyEngineIds()
                                .filterNot {
                                    it == "singbox" &&
                                        "byedpi-singbox" in proxyConnectionSnapshot.liveEngineIds
                                },
                            routingPolicyError = routingPolicyError,
                            onRoutingPolicyChange = { editorPolicy ->
                                routingPolicy = editorPolicy
                                runCatching {
                                    val desktopPolicy = DesktopRoutingPolicyAdapter.fromEditor(
                                        editorPolicy,
                                        routingMatchModes,
                                    )
                                    routingPolicyStore.save(desktopPolicy)
                                    routingPolicyError = null
                                    routingPolicyValid = true
                                }.onFailure { failure ->
                                    routingPolicyValid = false
                                    routingPolicyError =
                                        failure.message ?: "Не удалось сохранить правила маршрутизации."
                                }
                            },
                            onRoutingMatchModesChange = { matchModes ->
                                routingMatchModes = matchModes
                                runCatching {
                                    routingPolicyStore.save(
                                        DesktopRoutingPolicyAdapter.fromEditor(routingPolicy, matchModes)
                                    )
                                    routingPolicyError = null
                                    routingPolicyValid = true
                                }.onFailure { failure ->
                                    routingPolicyValid = false
                                    routingPolicyError = failure.message ?: "Не удалось сохранить группы маршрутизации."
                                }
                            },
                            onImportRoutingPolicy = { json ->
                                runCatching {
                                    val imported = DesktopRoutingPolicyAdapter.parse(json)
                                    routingPolicyStore.save(imported)
                                    routingPolicy = DesktopRoutingPolicyAdapter.toEditor(imported)
                                    routingMatchModes = DesktopRoutingPolicyAdapter.matchModes(imported)
                                    routingPolicyError = null
                                    routingPolicyValid = true
                                }.onFailure { failure ->
                                    routingPolicyError =
                                        failure.message ?: "Не удалось импортировать правила маршрутизации."
                                }
                            },
                            onExportRoutingPolicy = { editorPolicy ->
                                runCatching {
                                    val json = ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson.toJson(
                                        DesktopRoutingPolicyAdapter.fromEditor(editorPolicy, routingMatchModes),
                                    )
                                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(json), null)
                                    routingPolicyError = "JSON политики скопирован в буфер обмена."
                                }.onFailure { failure ->
                                    routingPolicyError =
                                        failure.message ?: "Не удалось экспортировать правила маршрутизации."
                                }
                            },
                            error = splitTunnelError,
                            onModeChange = { mode ->
                                val updated = userPreferences.copy(splitTunnelMode = mode)
                                runCatching { preferencesStore.save(updated) }
                                    .onSuccess {
                                        userPreferences = updated
                                        splitTunnelError = null
                                    }
                                    .onFailure {
                                        splitTunnelError =
                                            "Не удалось сохранить режим раздельного туннелирования."
                                    }
                            },
                        )
                        DesktopTab.Settings -> if (settingsDestination == null) {
                            SettingsPage(
                                scrollState = settingsScrollState,
                                modifier = Modifier.weight(1f),
                                appearance = DesktopSettingsAppearance(
                                    appMode = appMode,
                                    onAppModeSelected = { selectedMode ->
                                        val updated = userPreferences.copy(appMode = selectedMode)
                                        runCatching { preferencesStore.save(updated) }
                                            .onSuccess {
                                                userPreferences = updated
                                                appMode = selectedMode
                                                profileSaveError = null
                                            }
                                            .onFailure {
                                                profileSaveError = "Не удалось сохранить режим интерфейса."
                                            }
                                    },
                                    colorMode = userPreferences.colorMode,
                                    colorModeSaveError = colorModeSaveError,
                                    onColorModeSelected = { mode ->
                                        val updated = userPreferences.copy(colorMode = mode)
                                        runCatching { preferencesStore.save(updated) }
                                            .onSuccess {
                                                userPreferences = updated
                                                colorModeSaveError = null
                                            }
                                            .onFailure {
                                                colorModeSaveError = "Не удалось сохранить тему оформления."
                                            }
                                    },
                                ),
                                manualEngineId = userPreferences.manualEngineId,
                                onManualEngineSelect = { engineId ->
                                    val updatedPreferences = userPreferences.copy(manualEngineId = engineId)
                                    runCatching { preferencesStore.save(updatedPreferences) }
                                        .onSuccess { userPreferences = updatedPreferences }
                                        .onFailure {
                                            profileSaveError =
                                                "Не удалось сохранить выбранный движок в настройках ПК."
                                        }
                                },
                                autoStartEnabled = userPreferences.autoConnect,
                                autoStartUnavailableReason = autoStartManager.availabilityError(),
                                autoStartError = autoStartError,
                                onAutoStartToggle = { enabled ->
                                    val previous = userPreferences
                                    runCatching {
                                        if (enabled) autoStartManager.enable() else autoStartManager.disable()
                                        val updated = previous.copy(autoConnect = enabled)
                                        preferencesStore.save(updated)
                                        updated
                                    }.onSuccess { updated ->
                                        userPreferences = updated
                                        autoStartError = null
                                    }.onFailure { failure ->
                                        runCatching {
                                            if (enabled) autoStartManager.disable() else autoStartManager.enable()
                                        }
                                        autoStartError =
                                            failure.message ?: "Не удалось сохранить настройку запуска при входе."
                                    }
                                },
                                networkSettings = DesktopNetworkSettings(
                                    dnsPresetId = userPreferences.dnsPresetId,
                                    ipv6 = DesktopIpv6Settings(
                                        enabled = userPreferences.ipv6Enabled,
                                        available = desktopIpv6Available(userPreferences.manualEngineId),
                                        onToggle = { enabled ->
                                            val updated = userPreferences.copy(ipv6Enabled = enabled)
                                            runCatching { preferencesStore.save(updated) }
                                                .onSuccess {
                                                    userPreferences = updated
                                                    profileSaveError = null
                                                }
                                                .onFailure { profileSaveError = "Не удалось сохранить настройку IPv6." }
                                        },
                                    ),
                                ),
                                preferencesError = profileSaveError,
                                onOpenServers = {
                                    selectedTab = DesktopTab.Servers
                                    settingsDestination = null
                                },
                                onOpenSplitTunnel = {
                                    selectedTab = DesktopTab.SplitTunnel
                                    settingsDestination = null
                                },
                                onNavigate = {
                                    settingsSource = DesktopTab.Settings
                                    settingsDestination = it
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.Singbox) {
                            SingboxProfileSettingsScreen(
                                modifier = Modifier.weight(1f),
                                profile = profile,
                                profileId = profileId,
                                savedProfileId = savedProfileId,
                                importError = profileError,
                                preferencesError = profileSaveError,
                                connectionSnapshot = connectionSnapshot,
                                subscriptions = subscriptionGroups,
                                subscriptionStoreAvailable = loadedSubscriptionGroups.isSuccess,
                                refreshingSubscriptionId = refreshingSubscriptionId,
                                subscriptionError = subscriptionError,
                                anotherSessionActive = warpSessionBusy ||
                                    byeDpiOperationPending ||
                                    byeDpiState != DesktopVpnController.State.STOPPED ||
                                    fptnSnapshot.operationPending ||
                                    fptnSnapshot.state != DesktopVpnController.State.STOPPED,
                                onAddSubscription = addSubscription,
                                onEditSubscription = editSubscription,
                                onRefreshSubscription = { id -> refreshSubscription(id, null) },
                                onRefreshAllSubscriptions = refreshAllSubscriptions,
                                onRemoveSubscription = removeSubscription,
                                onMoveSubscription = moveSubscription,
                                onAllowInsecureTlsRetry = allowInsecureTlsRetry,
                                onDisableInsecureTls = disableInsecureTls,
                                onToggleAutoUpdate = toggleSubscriptionAutoUpdate,
                                selectedSubscriptionProfileId = selectedSubscriptionProfileId,
                                chainProfileIds = userPreferences.singboxChainProfileIds,
                                onChainProfileToggle = { profileId, enabled ->
                                    val ids = if (enabled) {
                                        (userPreferences.singboxChainProfileIds + profileId).distinct()
                                    } else {
                                        userPreferences.singboxChainProfileIds.filterNot { it == profileId }
                                    }
                                    val updated = userPreferences.copy(singboxChainProfileIds = ids)
                                    runCatching { preferencesStore.save(updated) }
                                        .onSuccess {
                                            userPreferences = updated
                                            profileSaveError = null
                                        }
                                        .onFailure { profileSaveError = "Не удалось сохранить цепочку sing-box." }
                                },
                                sortSubscriptionProfilesByName = userPreferences.singboxSortByName,
                                onSubscriptionProfileSortChanged = setSubscriptionProfileSortByName,
                                onSelectSubscriptionProfile = selectSubscriptionProfile,
                                onSelectImportedProfile = { importedProfile ->
                                    profile = importedProfile
                                    profileError = null
                                    profileSaveError = null
                                    subscriptionError = null
                                },
                                onImport = importSingboxProfile,
                                onSaveSelection = saveSingboxProfileSelection,
                            )
                        } else if (settingsDestination == SettingsDestination.Dns) {
                            DesktopDnsSettingsScreen(
                                modifier = Modifier.weight(1f),
                                settings = desktopDnsSettings,
                                preferencesError = profileSaveError,
                            )
                        } else if (settingsDestination == SettingsDestination.Fptn) {
                            FptnDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                servers = fptnToken?.servers.orEmpty(),
                                selectedServer = selectedFptnServer,
                                sniEditorState = FptnSniEditorUiState(fptnSni, fptnSniDraft, fptnSniError),
                                sniEditorActions = FptnSniEditorUiActions(
                                    onChange = updateFptnSniDraft,
                                    onSave = saveFptnSni,
                                    onReset = resetFptnSni,
                                ),
                                state = fptnSnapshot.state,
                                operationPending = fptnSnapshot.operationPending,
                                failure = fptnSnapshot.errorMessage ?: fptnServerPreferenceError,
                                importError = fptnImportError,
                                onImport = importFptnToken,
                                onSelectServer = { selectedFptnServer = it },
                                onConnect = connectFptn,
                                onDisconnect = disconnectFptn,
                            )
                        } else if (settingsDestination == SettingsDestination.ByeDpi) {
                            val policyByeDpiSession = proxyConnectionSnapshot.engineId == "byedpi-singbox"
                            val byeDpiScreenState =
                                if (policyByeDpiSession) proxyConnectionSnapshot.state else byeDpiState
                            ByeDpiDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                available = byeDpiCapabilities.availableForFullTunnel,
                                unavailableReason = byeDpiCapabilities.reason,
                                state = byeDpiScreenState,
                                failure =
                                if (policyByeDpiSession) proxyConnectionSnapshot.errorMessage else byeDpiFailure,
                                operationPending = byeDpiOperationPending || proxyConnectionSnapshot.operationPending,
                                settings = byeDpiSettings,
                                settingsError = byeDpiSettingsError,
                                settingsEditable = byeDpiScreenState == DesktopVpnController.State.STOPPED &&
                                    !byeDpiOperationPending &&
                                    !proxyConnectionSnapshot.operationPending,
                                onSaveSettings = { candidate ->
                                    runCatching { byeDpiSettingsStore.save(candidate) }
                                        .onSuccess {
                                            byeDpiSettings = candidate
                                            byeDpiSettingsError = null
                                        }
                                        .onFailure {
                                            byeDpiSettingsError = it.message ?: "Не удалось сохранить параметры ByeDPI."
                                        }
                                },
                                onConnect = connectByeDpi,
                                onDisconnect = disconnectByeDpi,
                            )
                        } else if (settingsDestination == SettingsDestination.Warp) {
                            WarpProfileSettingsScreen(
                                modifier = Modifier.weight(1f),
                                profiles = warpProfiles,
                                selectedProfileId = selectedWarpProfileId,
                                importError = warpProfileError,
                                connectionSnapshot = warpConnectionSnapshot,
                                registrationInProgress = warpRegistrationInProgress,
                                registrationProgress = warpRegistrationProgress,
                                registrationCurrent = warpRegistrationCurrent,
                                registrationTotal = warpRegistrationTotal,
                                cooldownRemainingMs = warpCooldownRemainingMs,
                                onGenerate = generateWarpProfile,
                                onCancelGenerate = cancelWarpProfileGeneration,
                                onImport = importWarpProfile,
                                onConnect = {
                                    startDesktopEngine(DesktopEngineOption.WARP.name).whenComplete { result, failure ->
                                        SwingUtilities.invokeLater {
                                            warpConnectionSnapshot = warpConnection.snapshot()
                                            warpProfileError = when {
                                                failure != null ->
                                                    failure.message
                                                        ?: "Не удалось безопасно подключить WARP."
                                                result is DesktopEngineStartOutcome.Started -> null
                                                result == DesktopEngineStartOutcome.Cancelled -> null
                                                result is DesktopEngineStartOutcome.Failed -> result.message
                                                result == DesktopEngineStartOutcome.Rejected ->
                                                    "Другое переключение уже выполняется."
                                                else -> "Не удалось подключить WARP."
                                            }
                                        }
                                    }
                                },
                                onDisconnect = {
                                    cancelDesktopIpMetadataLookup()
                                    if (proxyConnectionSnapshot.engineId == "warp") {
                                        policyRuntime.disconnect()
                                    } else {
                                        warpConnection.disconnect()
                                    }
                                },
                                onCreateCopy = createWarpProfileCopy,
                                onSelect = saveWarpProfileSelection,
                                onRename = renameWarpProfile,
                                onEdit = editWarpProfile,
                                onDelete = deleteWarpProfile,
                            )
                        } else if (settingsDestination == SettingsDestination.AutoMode) {
                            DesktopAutoModeSettingsScreen(
                                modifier = Modifier.weight(1f),
                                priority = userPreferences.engineAutoPriority,
                                manualEngineId = userPreferences.manualEngineId,
                                proxyChainEnabled = userPreferences.desktopProxyChainEnabled,
                                onProxyChainEnabledChange = { enabled ->
                                    val updated = userPreferences.copy(desktopProxyChainEnabled = enabled)
                                    runCatching { preferencesStore.save(updated) }
                                        .onSuccess { userPreferences = updated }
                                        .onFailure { profileSaveError = "Не удалось сохранить настройку цепочки." }
                                },
                                onMove = { engineId, delta ->
                                    val current = userPreferences.engineAutoPriority
                                    val index = current.indexOf(engineId)
                                    val target = index + delta
                                    if (index >= 0 && target in current.indices) {
                                        val reordered = current.toMutableList().apply {
                                            add(target, removeAt(index))
                                        }
                                        val updatedPreferences = userPreferences.copy(engineAutoPriority = reordered)
                                        runCatching { preferencesStore.save(updatedPreferences) }
                                            .onSuccess { userPreferences = updatedPreferences }
                                            .onFailure {
                                                profileSaveError = "Не удалось сохранить порядок Auto-режима."
                                            }
                                    }
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.Opera) {
                            DesktopOperaSettingsScreen(
                                modifier = Modifier.weight(1f),
                                region = userPreferences.operaRegion,
                                selection = userPreferences.operaSelection,
                                serverAddress = userPreferences.operaServerAddress,
                                autoEnabled = DesktopEngineOption.OPERA.name in userPreferences.engineAutoPriority,
                                saveError = profileSaveError,
                                onAutoEnabledChange = { enabled ->
                                    val priority = if (enabled) {
                                        (userPreferences.engineAutoPriority + DesktopEngineOption.OPERA.name).distinct()
                                    } else {
                                        userPreferences.engineAutoPriority
                                            .filterNot { it == DesktopEngineOption.OPERA.name }
                                            .ifEmpty { DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY }
                                    }
                                    val updatedPreferences = userPreferences.copy(engineAutoPriority = priority)
                                    runCatching { preferencesStore.save(updatedPreferences) }
                                        .onSuccess { userPreferences = updatedPreferences }
                                        .onFailure { profileSaveError = "Не удалось сохранить Auto-приоритет Opera." }
                                },
                                onSave = { region, selection, address ->
                                    val updatedPreferences = userPreferences.copy(
                                        operaRegion = region,
                                        operaSelection = selection,
                                        operaServerAddress = address,
                                    )
                                    runCatching { preferencesStore.save(updatedPreferences) }
                                        .onSuccess {
                                            userPreferences = updatedPreferences
                                            profileSaveError = null
                                        }
                                        .onFailure { profileSaveError = "Не удалось сохранить настройки Opera Proxy." }
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.Masque) {
                            DesktopMasqueSettingsScreen(
                                modifier = Modifier.weight(1f),
                                registered = masqueSettings.profile != null,
                                transport = masqueSettings.transport,
                                autoEnabled = DesktopEngineOption.MASQUE.name in userPreferences.engineAutoPriority,
                                canClear = masqueSettings.profile != null || masqueError != null,
                                active = proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                                    proxyConnectionSnapshot.operationPending,
                                busy = masqueBusy,
                                error = masqueError,
                                onRegister = registerMasqueProfile,
                                onClear = clearMasqueProfile,
                                onTransport = saveMasqueTransport,
                                onAutoEnabled = setMasqueAutoEnabled,
                            )
                        } else if (settingsDestination == SettingsDestination.MasterDns) {
                            DesktopMasterDnsSettingsScreen(
                                modifier = Modifier.weight(1f),
                                configToml = masterDnsConfig.configToml,
                                resolvers = masterDnsConfig.resolvers,
                                autoEnabled = DesktopEngineOption.MASTERDNS.name in userPreferences.engineAutoPriority,
                                error = masterDnsError ?: proxyConnectionSnapshot.errorMessage
                                    .takeIf { masterDnsSessionActive },
                                state = masterDnsConnectionState,
                                operationPending = masterDnsOperationPending,
                                onSave = saveMasterDnsConfig,
                                onAutoEnabled = setMasterDnsAutoEnabled,
                                onConnect = connectMasterDns,
                                onDisconnect = disconnectMasterDns,
                            )
                        } else if (settingsDestination == SettingsDestination.Logs) {
                            DesktopLogsScreen(
                                modifier = Modifier.weight(1f),
                                entries = desktopLogEntries,
                                error = desktopLogError,
                                actionMessage = desktopLogActionMessage,
                                logLocation = desktopLogStore.location().toString(),
                                onRefresh = refreshDesktopLogs,
                                onClear = clearDesktopLogs,
                                onCopy = { text ->
                                    runCatching {
                                        Toolkit.getDefaultToolkit().systemClipboard
                                            .setContents(StringSelection(text), null)
                                    }.onSuccess {
                                        desktopLogActionMessage = "Журнал скопирован в буфер обмена."
                                    }.onFailure {
                                        desktopLogActionMessage = "Не удалось скопировать журнал."
                                    }
                                },
                                onExport = { text ->
                                    chooseDesktopLogExportFile()?.let { target ->
                                        runCatching { DesktopLogExport.write(target.toPath(), text) }
                                            .onSuccess { desktopLogActionMessage = "Файл журнала сохранён." }
                                            .onFailure {
                                                desktopLogActionMessage = "Не удалось сохранить файл журнала."
                                            }
                                    }
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.TrafficStats) {
                            DesktopTrafficStatsScreen(
                                modifier = Modifier.weight(1f),
                                sessions = desktopTrafficSessions,
                                liveEngineId = when {
                                    connectionSnapshot.state ==
                                        DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                                        connectionSnapshot.state == DesktopVpnController.State.VERIFIED -> "SINGBOX"
                                    warpConnectionSnapshot.state ==
                                        DesktopWarpConnection.State.ACTIVE_UNVERIFIED ||
                                        warpConnectionSnapshot.state == DesktopWarpConnection.State.VERIFIED -> "WARP"
                                    proxyConnectionSnapshot.state ==
                                        DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                                        proxyConnectionSnapshot.state == DesktopVpnController.State.VERIFIED ->
                                        proxyConnectionSnapshot.engineId ?: "PROXY"
                                    byeDpiState == DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                                        byeDpiState == DesktopVpnController.State.VERIFIED -> "BYEDPI"
                                    fptnSnapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED ||
                                        fptnSnapshot.state == DesktopVpnController.State.VERIFIED -> "FPTN"
                                    else -> null
                                },
                                liveWarpSnapshot = warpConnectionSnapshot,
                                error = desktopTrafficStatsError,
                                onDeleteSession = deleteDesktopTrafficSession,
                                onClearSessions = clearDesktopTrafficSessions,
                            )
                        } else if (settingsDestination == SettingsDestination.About) {
                            DesktopAboutScreen(modifier = Modifier.weight(1f))
                        } else if (settingsDestination == SettingsDestination.Urnetwork) {
                            UrnetworkDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                termsAccepted = userPreferences.urNetworkTermsAccepted,
                                connection = urNetworkSnapshot,
                                runtimeSupported = UrnetworkDesktopHostAdapter.isSupportedPlatform(),
                                onAcceptTerms = {
                                    val updated = userPreferences.copy(urNetworkTermsAccepted = true)
                                    runCatching { preferencesStore.save(updated) }
                                        .map {
                                            userPreferences = updated
                                            true
                                        }
                                        .getOrDefault(false)
                                },
                            )
                        } else if (settingsDestination == SettingsDestination.Backup) {
                            DesktopBackupScreen(
                                modifier = Modifier.weight(1f),
                                message = desktopBackupMessage,
                                busy = desktopBackupBusy,
                                onExport = exportDesktopBackup,
                                onImport = importDesktopBackup,
                            )
                        } else {
                            SettingsDestinationPage(
                                destination = requireNotNull(settingsDestination),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    if (selectedTab == DesktopTab.Home) {
                        DesktopDock(
                            mode = appMode,
                            selectedTab = selectedTab,
                            onSelected = {
                                val target = desktopNavigationTarget(it, userPreferences.manualEngineId)
                                settingsSource = selectedTab
                                selectedTab = target.first
                                settingsDestination = target.second
                            },
                        )
                        Spacer(modifier = Modifier.height(OzeroDesktopTokens.MainBottomSpacing))
                    }
                }
                handoverPrompt?.let { prompt ->
                    AlertDialog(
                        onDismissRequest = {
                            if (!handoverRetryInProgress) handoverPrompt = null
                        },
                        title = {
                            Text(desktopRouteConflictTitle(prompt))
                        },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(desktopRouteConflictInstructions(prompt))
                                handoverRetryError?.let {
                                    Text(it, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                enabled = !handoverRetryInProgress,
                                onClick = {
                                    handoverRetryInProgress = true
                                    handoverRetryError = null
                                    startDesktopEngineAttempt(prompt.engineId, true).whenComplete { result, failure ->
                                        SwingUtilities.invokeLater {
                                            handoverRetryInProgress = false
                                            when {
                                                result == DesktopEngineStartOutcome.Started -> {
                                                    handoverPrompt = null
                                                    handoverRetryError = null
                                                }
                                                failure != null ->
                                                    handoverRetryError =
                                                        failure.message ?: "Не удалось повторить подключение."
                                                result is DesktopEngineStartOutcome.Failed ->
                                                    handoverRetryError = result.message
                                                result == DesktopEngineStartOutcome.Cancelled ->
                                                    handoverRetryError = "Подключение отменено."
                                                else -> handoverRetryError = "Не удалось запустить выбранный движок."
                                            }
                                        }
                                    }
                                },
                            ) {
                                Text(if (handoverRetryInProgress) "Подключение…" else "Отключить и продолжить")
                            }
                        },
                        dismissButton = {
                            TextButton(
                                enabled = !handoverRetryInProgress,
                                onClick = { handoverPrompt = null },
                            ) { Text("Оставить как есть") }
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ByeDpiDesktopSettingsScreen(
    modifier: Modifier = Modifier,
    available: Boolean,
    unavailableReason: String,
    state: DesktopVpnController.State,
    failure: String?,
    operationPending: Boolean,
    settings: DesktopByeDpiSettings,
    settingsError: String?,
    settingsEditable: Boolean,
    onSaveSettings: (DesktopByeDpiSettings) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("ByeDPI", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(
            text = when (state) {
                DesktopVpnController.State.STOPPED -> "Отключено"
                DesktopVpnController.State.STARTING -> "Подключение…"
                DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Проверка подключения…"
                DesktopVpnController.State.VERIFIED -> "Подключено"
                DesktopVpnController.State.STOPPING -> "Отключение…"
                DesktopVpnController.State.FAILED -> "Ошибка соединения"
            },
            color = OzeroDesktopPalette.Aqua,
            style = MaterialTheme.typography.titleMedium,
        )
        if (!available) InfoCard(unavailableReason)
        failure?.takeIf(String::isNotBlank)?.let { InfoCard(it) }
        InfoCard(
            "ByeDPI запускается через системный туннель. " +
                "Цепочку с Sing-box можно включить в настройках Auto-режима.",
        )
        DesktopByeDpiSettingsEditor(
            settings = settings,
            error = settingsError,
            enabled = settingsEditable,
            onSave = onSaveSettings,
        )
        if (state == DesktopVpnController.State.STOPPED) {
            Button(
                onClick = onConnect,
                enabled = available && !operationPending,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(if (operationPending) "Подготовка…" else "Подключить ByeDPI")
            }
        } else {
            OutlinedButton(
                onClick = onDisconnect,
                enabled = !operationPending,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(if (operationPending) "Остановка…" else "Отключить ByeDPI")
            }
        }
    }
}

@Composable
private fun DesktopHeader(title: String, onBack: () -> Unit) {
    // Android TopAppBar: a back arrow and a single title.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier.semantics { contentDescription = "Назад" },
        ) {
            Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
        }
        Text(
            text = title,
            modifier = Modifier.padding(start = 12.dp),
            style = MaterialTheme.typography.titleLarge,
        )
    }
}

private fun chooseFptnTokenFile(): File? {
    val dialog = FileDialog(null as Frame?, "Импорт токена FPTN", FileDialog.LOAD)
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

private fun chooseSingboxProfileFile(): File? {
    val dialog = FileDialog(null as Frame?, "Импорт профиля sing-box", FileDialog.LOAD).apply {
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".json", ignoreCase = true) }
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

private fun chooseDesktopBackupFile(mode: Int): File? {
    val isExport = mode == FileDialog.SAVE
    val dialog = FileDialog(
        null as Frame?,
        if (isExport) "Экспорт настроек Ozero" else "Восстановление настроек Ozero",
        mode,
    ).apply {
        filenameFilter = FilenameFilter { _, name ->
            name.endsWith(".ozero-backup", ignoreCase = true) ||
                name.endsWith(".properties", ignoreCase = true)
        }
        if (isExport) file = "ozero-desktop.ozero-backup"
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

private fun chooseDesktopLogExportFile(): File? {
    val dialog = FileDialog(null as Frame?, "Экспорт журнала Ozero", FileDialog.SAVE).apply {
        file = "ozero.log"
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".log", ignoreCase = true) }
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

private fun chooseWarpProfileFile(): File? {
    val dialog = FileDialog(null as Frame?, "Импорт WARP .conf", FileDialog.LOAD).apply {
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".conf", ignoreCase = true) }
    }
    dialog.isVisible = true
    val selected = dialog.file ?: return null
    val directory = dialog.directory ?: return null
    return File(directory, selected)
}

private fun chooseDesktopBackupFile(save: Boolean): File? {
    val dialog = FileDialog(
        null as Frame?,
        if (save) "Сохранить резервную копию Ozero" else "Открыть резервную копию Ozero",
        if (save) FileDialog.SAVE else FileDialog.LOAD,
    ).apply {
        file = "ozero-backup.ozbk"
        filenameFilter = FilenameFilter { _, name -> name.endsWith(".ozbk", ignoreCase = true) }
    }
    dialog.isVisible = true
    val directory = dialog.directory ?: return null
    val name = dialog.file ?: return null
    return File(directory, name)
}

private fun requestDesktopBackupPassword(confirm: Boolean): CharArray? {
    val passwordField = JPasswordField(24)
    val confirmationField = if (confirm) JPasswordField(24) else null
    val panel = JPanel(GridLayout(if (confirm) 4 else 2, 1, 0, 4)).apply {
        add(JLabel(if (confirm) "Пароль (не менее 12 символов)" else "Пароль резервной копии"))
        add(passwordField)
        if (confirmationField != null) {
            add(JLabel("Повторите пароль"))
            add(confirmationField)
        }
    }
    val choice = JOptionPane.showConfirmDialog(
        null,
        panel,
        if (confirm) "Защитить резервную копию" else "Открыть резервную копию",
        JOptionPane.OK_CANCEL_OPTION,
        JOptionPane.PLAIN_MESSAGE,
    )
    val password = passwordField.password
    val confirmation = confirmationField?.password
    passwordField.text = ""
    confirmationField?.text = ""
    if (choice != JOptionPane.OK_OPTION) {
        Arrays.fill(password, '\u0000')
        confirmation?.let { Arrays.fill(it, '\u0000') }
        return null
    }
    if (password.size !in 12..1024 || (confirmation != null && !password.contentEquals(confirmation))) {
        Arrays.fill(password, '\u0000')
        confirmation?.let { Arrays.fill(it, '\u0000') }
        JOptionPane.showMessageDialog(
            null,
            if (confirmation == null) "Пароль должен содержать от 12 до 1024 символов." else "Пароли не совпадают.",
            "Не удалось проверить пароль",
            JOptionPane.ERROR_MESSAGE,
        )
        return null
    }
    confirmation?.let { Arrays.fill(it, '\u0000') }
    return password
}

private fun DesktopVpnController.State.trafficSessionPhase(): DesktopTrafficSessionPhase = when (this) {
    DesktopVpnController.State.ACTIVE_UNVERIFIED,
    DesktopVpnController.State.VERIFIED -> DesktopTrafficSessionPhase.ACTIVE
    DesktopVpnController.State.STOPPING -> DesktopTrafficSessionPhase.STOPPING
    DesktopVpnController.State.STOPPED -> DesktopTrafficSessionPhase.STOPPED
    DesktopVpnController.State.FAILED -> DesktopTrafficSessionPhase.FAILED
    DesktopVpnController.State.STARTING -> DesktopTrafficSessionPhase.STARTING
}

private const val CONNECTION_STATE_POLL_MS = 250L
private const val TRAFFIC_STATS_CHECKPOINT_MS = 15_000L
private const val SUBSCRIPTION_AUTO_UPDATE_TICK_MS = 60_000L
private const val WARP_COOLDOWN_POLL_MS = 1_000L
internal suspend fun finalizeDesktopEngineStart(
    startedOutcome: DesktopEngineStartOutcome,
    advanceActiveSession: () -> Boolean,
    disconnectSessions: suspend () -> Boolean,
    onSessionActive: suspend () -> Unit,
): DesktopEngineStartOutcome {
    if (startedOutcome != DesktopEngineStartOutcome.Started) return startedOutcome
    if (advanceActiveSession()) {
        onSessionActive()
        return startedOutcome
    }
    return DesktopEngineStartOutcome.Failed(
        cleanupComplete = disconnectSessions(),
        message = "Подключение было остановлено до завершения запуска. Проверьте журнал и повторите подключение.",
        errorCode = "SESSION_NOT_ACTIVE",
    )
}

private const val MAX_FPTN_TOKEN_BYTES = 2L * 1024 * 1024
private const val MAX_WARP_PROFILE_BYTES = 65_536
private const val MAX_DESKTOP_WARP_PROFILES = 50
private const val SINGBOX_ENGINE_ID = "singbox"
private const val GFVPN_ENGINE_ID = "gfvpn"
private const val WARP_ENGINE_ID = "warp"
private const val SINGBOX_PROFILE_ID_PREFIX = "sb-"
private const val WARP_PROFILE_ID_PREFIX = "warp-profile-"

private fun masterDnsResolverHost(value: String): String =
    if (value.count { it == ':' } == 1 && value.substringAfter(':').all(Char::isDigit)) {
        value.substringBefore(':')
    } else {
        value
    }

private fun SingboxDesktopProfile.desktopSelectionId(): String {
    val safeMetadata = buildString {
        append(socksHost)
        append(':')
        append(socksPort)
        append('\n')
        upstreamHosts.sorted().forEach { host ->
            append(host)
            append('\n')
        }
    }
    // Only a fingerprint of validated endpoint metadata is persisted, never the profile JSON or credentials.
    val digest = MessageDigest.getInstance("SHA-256").digest(safeMetadata.toByteArray(Charsets.UTF_8))
    val fingerprint = digest.take(24).joinToString(separator = "") { byte ->
        String.format(Locale.ROOT, "%02x", byte.toInt() and 0xff)
    }
    return SINGBOX_PROFILE_ID_PREFIX + fingerprint
}

private data class DesktopSettingsAppearance(
    val appMode: DesktopAppMode,
    val onAppModeSelected: (DesktopAppMode) -> Unit,
    val colorMode: DesktopColorMode,
    val colorModeSaveError: String?,
    val onColorModeSelected: (DesktopColorMode) -> Unit,
)

@Composable
private fun SettingsPage(
    modifier: Modifier = Modifier,
    scrollState: ScrollState,
    appearance: DesktopSettingsAppearance,
    manualEngineId: String?,
    onManualEngineSelect: (String?) -> Unit,
    autoStartEnabled: Boolean,
    autoStartUnavailableReason: String?,
    autoStartError: String?,
    onAutoStartToggle: (Boolean) -> Unit,
    networkSettings: DesktopNetworkSettings,
    preferencesError: String?,
    onOpenServers: () -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    // Mirrors app/.../ui/settings/SettingsScreen.kt: same section order, labels and row styles.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("desktop-settings-list")
            .verticalScroll(scrollState)
            .padding(vertical = 8.dp),
    ) {
        DesktopAppModeSection(appearance.appMode, appearance.onAppModeSelected)
        SettingsDivider()
        SettingsConnectionSection(
            appMode = appearance.appMode,
            manualEngineId = manualEngineId,
            onManualEngineSelect = onManualEngineSelect,
            onOpenServers = onOpenServers,
            onNavigate = onNavigate,
        )
        SettingsEngineDestinationsSection(onNavigate)
        SettingsNetworkAndAutoStartSection(
            networkSettings = networkSettings,
            autoStartEnabled = autoStartEnabled,
            autoStartUnavailableReason = autoStartUnavailableReason,
            autoStartError = autoStartError,
            onAutoStartToggle = onAutoStartToggle,
            onOpenSplitTunnel = onOpenSplitTunnel,
            onNavigate = onNavigate,
        )
        SettingsHistoryAndBackupSection(preferencesError, onNavigate)
        SettingsAppearanceSection(appearance)
        SettingsAboutSection(onNavigate)
    }
}

@Composable
private fun SettingsConnectionSection(
    appMode: DesktopAppMode,
    manualEngineId: String?,
    onManualEngineSelect: (String?) -> Unit,
    onOpenServers: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    val unavailableOnDesktop = "Недоступно в ПК-версии."
    SettingsSectionHeader("Подключение")
    SettingsSubsectionLabel("Режим трафика")
    Text(
        text = "TUN перехватывает трафик системы. Proxy запускает локальный SOCKS5 на этом устройстве; " +
            "после подключения адрес и порт появятся на главном экране для ручной настройки приложений. " +
            unavailableOnDesktop,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    SettingsRadioRow(selected = true, label = "TUN / VPN", enabled = false, onClick = {})
    SettingsRadioRow(selected = false, label = "Proxy / SOCKS", enabled = false, onClick = {})
    SettingsSubsectionLabel("Выбор движка")
    Text(
        text = "Авто — Ozero сам выберет лучший",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
    SettingsRadioRow(selected = manualEngineId == null, label = "Авто", onClick = { onManualEngineSelect(null) })
    DesktopEngineOption.entries.forEach { engine ->
        SettingsRadioRow(
            selected = manualEngineId == engine.name,
            label = engine.displayName,
            enabled = engine.name in DESKTOP_SELECTABLE_ENGINE_IDS,
            onClick = { onManualEngineSelect(engine.name) },
        )
    }
    SettingsNavRow("Серверы / Double-hop", "Выбор entry/exit пары и предпросмотр", onClick = onOpenServers)
    if (appMode == DesktopAppMode.EXPERT) {
        SettingsNavRow(
            "Auto-режим",
            "Порядок попыток подключения движков",
            onClick = { onNavigate(SettingsDestination.AutoMode) },
        )
    }
}

@Composable
private fun SettingsEngineDestinationsSection(onNavigate: (SettingsDestination) -> Unit) {
    SettingsDivider()
    SettingsNavRow(
        "ByeDPI args",
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Самостоятельный запуск или цепочка с Sing-box"
        } else {
            "Настройки обхода ТСПУ"
        },
        onClick = { onNavigate(SettingsDestination.ByeDpi) },
    )
    SettingsNavRow("URnetwork", "P2P mesh — exit-node", onClick = { onNavigate(SettingsDestination.Urnetwork) })
    SettingsNavRow("WARP", "Cloudflare WARP — авто-конфиг", onClick = { onNavigate(SettingsDestination.Warp) })
    SettingsNavRow(
        "WARP 2 (MASQUE)",
        "Сначала зарегистрируйте профиль Cloudflare WARP, затем подключитесь. " +
            "В режиме «Авто» приложение пробует HTTP/3, затем HTTP/2.",
        onClick = { onNavigate(SettingsDestination.Masque) },
    )
    SettingsNavRow(
        "MasterDNS",
        "DNS-туннель — экстренный fallback при недоступности обычных протоколов.",
        onClick = { onNavigate(SettingsDestination.MasterDns) },
    )
    SettingsNavRow(
        "FPTN",
        "SNI Reality туннель — обфускация TLS-handshake",
        onClick = { onNavigate(SettingsDestination.Fptn) },
    )
    SettingsNavRow(
        "Sing-box",
        "VLESS/VMess/Trojan — полный sing-box клиент",
        onClick = { onNavigate(SettingsDestination.Singbox) },
    )
    SettingsNavRow(
        "Telegram WSS",
        "Когда WSS доступен, Telegram использует WSS. Если WSS недоступен, Telegram работает через WARP, " +
            "как и остальной трафик.",
        onClick = { onNavigate(SettingsDestination.TelegramWss) },
    )
    SettingsNavRow(
        "Opera Proxy",
        "VPN и SOCKS5 через Opera. TCP и DNS через Cloudflare DoH; остальной UDP не поддерживается.",
        onClick = { onNavigate(SettingsDestination.Opera) },
    )
    SettingsNavRow(
        "gfVPN",
        "gfVPN пока недоступен в ПК-версии.",
        onClick = { onNavigate(SettingsDestination.GfVpn) },
    )
    SettingsDivider()
}

@Composable
private fun SettingsNetworkAndAutoStartSection(
    networkSettings: DesktopNetworkSettings,
    autoStartEnabled: Boolean,
    autoStartUnavailableReason: String?,
    autoStartError: String?,
    onAutoStartToggle: (Boolean) -> Unit,
    onOpenSplitTunnel: () -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SettingsSectionHeader("Сеть")
    SettingsSwitchRow(
        title = "IPv6",
        summary = desktopIpv6Summary(networkSettings.ipv6.available),
        checked = networkSettings.ipv6.enabled,
        enabled = networkSettings.ipv6.available,
        onCheckedChange = networkSettings.ipv6.onToggle,
    )
    DesktopDnsSettingsEntry(networkSettings.dnsPresetId) { onNavigate(SettingsDestination.Dns) }
    SettingsNavRow(
        "Раздельное туннелирование",
        "Выбор приложений и режим Split-tunnel",
        onClick = onOpenSplitTunnel,
    )
    SettingsDivider()
    SettingsSectionHeader("Безопасность")
    SettingsSwitchRow(
        title = "Автозапуск при загрузке",
        summary = autoStartError
            ?: autoStartUnavailableReason
            ?: "VPN включится автоматически после входа в систему",
        checked = autoStartEnabled,
        enabled = autoStartUnavailableReason == null,
        onCheckedChange = onAutoStartToggle,
    )
    DesktopKillSwitchInfo()
    SettingsDivider()
}

@Composable
private fun SettingsHistoryAndBackupSection(
    preferencesError: String?,
    onNavigate: (SettingsDestination) -> Unit,
) {
    SettingsNavRow(
        "Статистика трафика",
        "Сохранённые VPN-сессии со статистикой трафика",
        onClick = { onNavigate(SettingsDestination.TrafficStats) },
    )
    if (preferencesError != null) {
        Text(
            text = preferencesError,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    SettingsDivider()
    SettingsNavRow(
        "Экспорт / Импорт",
        "Сохранить или восстановить все настройки",
        onClick = { onNavigate(SettingsDestination.Backup) },
    )
    SettingsDivider()
}

@Composable
private fun SettingsAppearanceSection(
    appearance: DesktopSettingsAppearance,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DesktopColorModeSettingsScreen(
            selectedMode = appearance.colorMode,
            onModeSelected = appearance.onColorModeSelected,
        )
        appearance.colorModeSaveError?.let { InfoCard(it) }
    }
    SettingsDivider()
}

@Composable
private fun SettingsAboutSection(onNavigate: (SettingsDestination) -> Unit) {
    OutlinedButton(
        onClick = { onNavigate(SettingsDestination.Logs) },
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
    ) {
        Text("Логи")
    }
    SettingsDivider()
    SettingsSectionHeader("О приложении")
    SettingsNavRow("О приложении", "", onClick = { onNavigate(SettingsDestination.About) })
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
private fun SettingsSubsectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun SettingsRadioRow(selected: Boolean, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val alpha = if (enabled) 1f else 0.5f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(
            text = label,
            modifier = Modifier.padding(start = 12.dp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
        )
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val alpha = if (enabled) 1f else 0.5f
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.fillMaxWidth(0.78f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha * 0.6f),
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
internal fun SettingsNavRow(title: String, summary: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
    }
}

@Composable
private fun DesktopAppModeSection(
    currentMode: DesktopAppMode,
    onSelect: (DesktopAppMode) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup(),
    ) {
        Text(
            text = "Режим интерфейса",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
        DesktopAppMode.entries.forEach { mode ->
            val isSelected = currentMode == mode
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = isSelected,
                        onClick = { onSelect(mode) },
                        role = Role.RadioButton,
                    )
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = isSelected, onClick = null)
                Column(modifier = Modifier.padding(start = 12.dp)) {
                    Text(mode.title, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = mode.hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsDestinationPage(
    destination: SettingsDestination,
    modifier: Modifier = Modifier,
) {
    val message = when (destination) {
        SettingsDestination.GfVpn -> GfVpnDesktopRuntimeSupport.USER_NOTICE
        SettingsDestination.TelegramWss -> DESKTOP_TGWSS_BLOCKER_UI
        SettingsDestination.Urnetwork -> if (UrnetworkDesktopHostAdapter.isSupportedPlatform()) {
            "Встроенный URnetwork desktop host runtime доступен на Windows/Linux x64, но сквозная передача " +
                "трафика через удалённую инфраструктуру ещё не проверена. Доступность зависит от условий " +
                "сервиса и учётной записи; перед первым запуском подтвердите условия."
        } else {
            "Встроенный URnetwork desktop host runtime поддерживает только Windows/Linux x64; " +
                "на этой системе он недоступен."
        }
        SettingsDestination.AutoMode,
        SettingsDestination.ByeDpi,
        SettingsDestination.Dns,
        SettingsDestination.Fptn,
        SettingsDestination.Masque,
        SettingsDestination.MasterDns,
        SettingsDestination.Opera,
        SettingsDestination.Warp,
        SettingsDestination.Singbox,
        SettingsDestination.Logs,
        SettingsDestination.TrafficStats,
        SettingsDestination.Backup,
        SettingsDestination.About -> "Для этого раздела доступен отдельный экран настроек."
    }
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(destination.title, style = MaterialTheme.typography.titleMedium)
        InfoCard(message)
    }
}

@Composable
internal fun DesktopLogsScreen(
    modifier: Modifier = Modifier,
    entries: List<String>,
    error: String?,
    actionMessage: String?,
    logLocation: String,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onCopy: (String) -> Unit,
    onExport: (String) -> Unit,
) {
    var selectedComponent by remember { mutableStateOf(DesktopLogFilter.ALL) }
    var selectedLevel by remember { mutableStateOf(DesktopLogFilter.ALL) }
    var showClearConfirmation by remember { mutableStateOf(false) }
    val components = remember(entries) { DesktopLogFilter.components(entries) }
    if (selectedComponent !in components) selectedComponent = DesktopLogFilter.ALL
    val filteredEntries = remember(entries, selectedComponent, selectedLevel) {
        DesktopLogFilter.filter(entries, selectedComponent, selectedLevel)
    }
    val listState = rememberLazyListState()
    LaunchedEffect(filteredEntries.size) {
        if (filteredEntries.isNotEmpty()) listState.animateScrollToItem(filteredEntries.lastIndex)
    }
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("События VPN и ошибки подключения. Содержимое профилей не записывается.")
        Text("Файл: $logLocation", style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
        error?.let { InfoCard(it) }
        DesktopLogFilterRow(components, selectedComponent, onSelect = { selectedComponent = it })
        DesktopLogFilterRow(
            listOf(DesktopLogFilter.ALL, "INFO", "WARN", "ERROR"),
            selectedLevel,
            onSelect = { selectedLevel = it },
        )
        Card(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.Ink2),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            if (filteredEntries.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Нет событий для выбранных фильтров.", color = OzeroDesktopPalette.Text3)
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    itemsIndexed(filteredEntries, key = { index, item ->
                        "${item.timestamp}-$index-${item.component}"
                    }) { _, entry ->
                        DesktopLogEntryRow(
                            timestamp = entry.timestamp,
                            component = entry.component,
                            level = entry.level,
                            message = entry.message,
                        )
                    }
                }
            }
        }
        Text(
            "${filteredEntries.size} / ${entries.size}",
            color = OzeroDesktopPalette.Text3,
            fontSize = 11.sp,
        )
        OutlinedButton(onClick = onRefresh, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Обновить") }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    onCopy(DesktopLogExport.sanitize(filteredEntries.joinToString("\n") { it.source }))
                },
                enabled = filteredEntries.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) { Text("Копировать") }
            TextButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    val content = filteredEntries.joinToString(
                        separator = "\n",
                        postfix = "\n",
                    ) { it.source }
                    onExport(DesktopLogExport.sanitize(content))
                },
                enabled = filteredEntries.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) { Text("Экспорт .log") }
            TextButton(
                modifier = Modifier.weight(1f),
                onClick = { showClearConfirmation = true },
                enabled = entries.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) {
                Text("Очистить", color = OzeroDesktopPalette.StateDanger)
            }
        }
        actionMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2) }
    }
    if (showClearConfirmation) {
        AlertDialog(
            onDismissRequest = { showClearConfirmation = false },
            title = { Text("Очистить журнал?") },
            text = { Text("Все сохранённые записи журнала будут удалены.") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirmation = false
                    onClear()
                }) { Text("Очистить журнал") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmation = false }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun DesktopLogFilterRow(items: List<String>, selected: String, onSelect: (String) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items.forEach { item ->
            val shape = RoundedCornerShape(8.dp)
            val active = item == selected
            Box(
                modifier = Modifier
                    .clip(shape)
                    .background(if (active) OzeroDesktopPalette.StateConnected else Color.Transparent, shape)
                    .then(if (active) Modifier else Modifier.border(1.dp, OzeroDesktopPalette.GlassEdge, shape))
                    .clickable { onSelect(item) }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    item,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) OzeroDesktopPalette.Ink else OzeroDesktopPalette.Text2,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
internal fun DesktopBackupScreen(
    modifier: Modifier = Modifier,
    message: String?,
    busy: Boolean,
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Резервная копия настроек ПК", style = MaterialTheme.typography.titleMedium)
        InfoCard(
            "В копию входят настройки приложения, профили WARP, sing-box и MASQUE, токен FPTN, " +
                "настройки MasterDNS и ByeDPI, а также группы подписок с URL, профилями и учётными данными. " +
                "Журналы и история сеансов не включаются. Файл целиком, включая токен FPTN и учётные данные, " +
                "шифруется паролем. Восстановить пароль нельзя, " +
                "поэтому храните его отдельно от файла. Импорт заменяет сохранённые настройки, профили " +
                "и группы подписок данными из копии.",
        )
        OutlinedButton(onClick = onExport, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (busy) "Обработка резервной копии…" else "Экспортировать настройки в зашифрованную копию")
        }
        OutlinedButton(onClick = onImport, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("Импортировать настройки из зашифрованной копии")
        }
        message?.let { InfoCard(it) }
    }
}

@Composable
internal fun InfoCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopShellPalette.ShellPanel),
        border = BorderStroke(1.dp, OzeroDesktopShellPalette.ShellGlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(18.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

@Composable
private fun DesktopDock(
    mode: DesktopAppMode,
    selectedTab: DesktopTab,
    onSelected: (DesktopTab) -> Unit,
) {
    val adaptiveLabels = mode == DesktopAppMode.SIMPLE
    val verticalScale = if (adaptiveLabels) 1f else min(1f, 1.3f / LocalDensity.current.fontScale)
    val tabs = when (mode) {
        DesktopAppMode.SIMPLE -> listOf(DesktopTab.Home, DesktopTab.SplitTunnel, DesktopTab.Settings)
        DesktopAppMode.EXPERT -> DesktopTab.entries
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding)
            .clip(RoundedCornerShape(OzeroDesktopTokens.DockRadius))
            .background(
                Brush.linearGradient(
                    colors = listOf(OzeroDesktopPalette.GlassFillStrong, OzeroDesktopPalette.GlassFill),
                ),
            )
            .border(
                0.5.dp,
                OzeroDesktopPalette.GlassEdge,
                RoundedCornerShape(OzeroDesktopTokens.DockRadius),
            )
            .padding(
                horizontal = OzeroDesktopTokens.DockHorizontalPadding,
                vertical = OzeroDesktopTokens.DockVerticalPadding,
            ),
        horizontalArrangement = Arrangement.spacedBy(OzeroDesktopTokens.DockGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEach { tab ->
            val isSelected = selectedTab == tab
            val tint = if (isSelected) OzeroDesktopPalette.Text else OzeroDesktopPalette.Text2
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(OzeroDesktopTokens.DockButtonRadius))
                    .background(if (isSelected) OzeroDesktopPalette.GlassFillStrong else Color.Transparent)
                    .clickable { onSelected(tab) }
                    .semantics {
                        role = Role.Tab
                        selected = isSelected
                    }
                    .padding(
                        vertical = OzeroDesktopTokens.DockButtonVerticalPadding * verticalScale,
                        horizontal = if (adaptiveLabels) 4.dp else 0.dp,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    OzeroDesktopNavigationIcon(
                        icon = tab.icon,
                        tint = tint,
                        modifier = Modifier.size(OzeroDesktopTokens.DockIconSize * verticalScale),
                    )
                    Text(
                        text = if (mode == DesktopAppMode.SIMPLE) {
                            requireNotNull(tab.simpleDockTitle)
                        } else {
                            tab.expertDockTitle
                        },
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontSize = (if (adaptiveLabels) 10.5.sp else 10.sp) * verticalScale,
                            lineHeight = 16.sp * verticalScale,
                        ),
                        color = tint,
                        maxLines = if (adaptiveLabels) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
