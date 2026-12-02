package ru.ozero.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.animation.core.animateFloat
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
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
import androidx.compose.ui.window.Window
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
import java.util.prefs.Preferences
import java.util.concurrent.CompletableFuture
import kotlin.math.min
import javax.swing.JPasswordField
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopSupport
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.settings.FptnDesktopSettingsScreen
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopSingboxChainConfig
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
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
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.settings.DesktopAboutScreen
import ru.ozero.desktop.settings.DesktopAutoModeSettingsScreen
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.settings.DesktopByeDpiSettingsEditor
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopEngineChipsRow
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.desktopEnabledManualEngineChipIds
import ru.ozero.desktop.settings.DESKTOP_TGWSS_BLOCKER_UI
import ru.ozero.desktop.settings.DesktopOperaSettingsScreen
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.DesktopMasqueSettingsScreen
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopMasterDnsConfig
import ru.ozero.desktop.settings.DesktopMasterDnsConfigStore
import ru.ozero.desktop.settings.DesktopMasterDnsSettingsScreen
import ru.ozero.desktop.settings.DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopLogExport
import ru.ozero.desktop.settings.DesktopLogFilter
import ru.ozero.desktop.settings.DesktopServersScreen
import ru.ozero.desktop.settings.DesktopSplitTunnelScreen
import ru.ozero.desktop.settings.DesktopRoutingPolicyAdapter
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopTrafficSessionObservation
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.settings.DesktopTrafficSessionRecorder
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopTrafficStatsScreen
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopUserPreferences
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
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime
import ru.ozero.enginewarp.WarpEditDraft

private enum class DesktopTab(
    val simpleDockTitle: String?,
    val expertDockTitle: String,
    val icon: OzeroDesktopNavigationIcon,
    val screenTitle: String,
) {
    Home("Главная", "Главная", OzeroDesktopNavigationIcon.Home, "Главная"),
    Servers(null, "Параметры", OzeroDesktopNavigationIcon.Servers, "Серверы"),
    SplitTunnel("Раздельное", "Туннелирование", OzeroDesktopNavigationIcon.SplitTunnel, "Разделение трафика"),
    Settings("Настройки", "Настройки", OzeroDesktopNavigationIcon.Settings, "Настройки"),
}

private enum class DesktopAppMode(
    val title: String,
    val hint: String,
) {
    SIMPLE("Простой", "Главная, разделение трафика и настройки."),
    EXPERT("Экспертный", "Добавляет пункт «Параметры» в нижнюю навигацию."),
}

private enum class SettingsDestination(val title: String) {
    AutoMode("Автоматический режим"),
    Language("Язык"),
    ByeDpi("ByeDPI"),
    Fptn("FPTN"),
    GfVpn("gfVPN"),
    Masque("MASQUE"),
    MasterDns("MasterDNS"),
    Opera("Opera"),
    TelegramWss("Telegram WSS"),
    Urnetwork("URnetwork"),
    Warp("WARP"),
    Singbox("sing-box"),
    Logs("Журнал"),
    TrafficStats("Статистика трафика"),
    Backup("Резервная копия"),
    About("О приложении"),
}

private fun startByeDpiSingboxChainWithOutcome(
    profile: SingboxDesktopProfile,
    connection: DesktopPolicyRuntime,
    bypassLan: Boolean,
    byeDpiConfigJson: String = "{\"socksPort\":0}",
    additionalTargetFactories: List<PolicyTunTargetFactory> = emptyList(),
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
                is DesktopProxyConnection.StartOutcome.Failed ->
                    DesktopEngineStartOutcome.Failed(result.cleanupComplete, result.message)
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
    if (args.contentEquals(arrayOf("--linux-package-smoke"))) {
        DesktopLinuxPackageSmoke.run()
        return
    }
    val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    launchDesktopUi(
        isWindows = isWindows,
        status = WindowsElevationGate.currentStatus(),
        showBlockedMessage = {
            JOptionPane.showMessageDialog(
                null,
                "Ozero cannot run elevated. Close this instance and launch normally, without Run as administrator. Windows VPN system changes are not yet isolated in a privileged service.",
                "Ozero",
                JOptionPane.WARNING_MESSAGE,
            )
        },
        launch = ::runDesktopApplication,
    )
}

private fun runDesktopApplication() = application {
    val connection = remember { SingboxDesktopConnection() }
    val warpConnection = remember { DesktopWarpConnection() }
    val proxyConnection = remember { DesktopProxyConnection() }
    val routingPolicyStore = remember { DesktopRoutingPolicyStore() }
    val policyRuntime = remember(routingPolicyStore) { DesktopPolicyRuntime(routingPolicyStore) }
    val byeDpiRuntime = remember { LinuxDesktopVpnRuntime() }
    val fptnConnection = remember { FptnDesktopConnection() }
    val urNetworkConnection = remember {
        val base = System.getenv("APPDATA")?.takeIf(String::isNotBlank)?.let { java.nio.file.Path.of(it) }
            ?: java.nio.file.Path.of(System.getProperty("user.home"), ".config")
        UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(base.resolve("Ozero").resolve("urnetwork"), "desktop-1"))
    }
    val trafficStatsStore = remember { DesktopTrafficStatsStore() }
    val autoConnectCoordinator = remember { DesktopAutoConnectCoordinator() }
    Window(
        onCloseRequest = {
            val policyStopped = policyRuntime.stopAndClose()
            val singboxStopped = policyStopped && connection.stopAndClose()
            val warpStopped = policyStopped && warpConnection.stopAndClose()
            val proxyStopped = policyStopped && proxyConnection.stopAndClose()
            val byeDpiStopped = policyStopped &&
                runCatching {
                    byeDpiRuntime.close()
                    true
                }.getOrDefault(false)
            val fptnStopped = policyStopped && fptnConnection.stopAndClose()
            val urNetworkStopped = policyStopped && urNetworkConnection.stopAndClose()
            val allEnginesStopped =
                policyStopped &&
                    singboxStopped &&
                    warpStopped &&
                    proxyStopped &&
                    byeDpiStopped &&
                    fptnStopped &&
                    urNetworkStopped
            val historyStopped = runCatching {
                trafficStatsStore.finishRunningSessions(failed = !allEnginesStopped)
                true
            }.getOrDefault(false)
            if (allEnginesStopped && historyStopped) {
                autoConnectCoordinator.close()
                exitApplication()
            }
        },
        title = "Ozero VPN",
        state = rememberWindowState(width = 460.dp, height = 800.dp),
    ) {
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
        )
    }
}

@Composable
private fun OzeroDesktopApp(
    connection: SingboxDesktopConnection,
    warpConnection: DesktopWarpConnection,
    byeDpiRuntime: LinuxDesktopVpnRuntime,
    fptnConnection: FptnDesktopConnection,
    desktopTrafficStatsStore: DesktopTrafficStatsStore,
    autoConnectCoordinator: DesktopAutoConnectCoordinator,
    urNetworkConnection: UrnetworkDesktopConnection,
    policyRuntime: DesktopPolicyRuntime,
    routingPolicyStore: DesktopRoutingPolicyStore,
) {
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
    var routingPolicyError by remember {
        mutableStateOf(if (loadedRoutingPolicy.isFailure) "Не удалось загрузить правила маршрутизации." else null)
    }
    var routingPolicyValid by remember(routingPolicyStore) { mutableStateOf(loadedRoutingPolicy.isSuccess) }
    var appMode by remember { mutableStateOf(loadDesktopAppMode()) }
    var settingsDestination by remember { mutableStateOf<SettingsDestination?>(null) }
    var profile by remember { mutableStateOf<SingboxDesktopProfile?>(null) }
    var profileError by remember { mutableStateOf<String?>(null) }
    val subscriptionStore = remember { DesktopSubscriptionStore() }
    val loadedSubscriptionGroups = remember(subscriptionStore) { runCatching { subscriptionStore.load() } }
    var subscriptionGroups by remember(subscriptionStore) {
        mutableStateOf(loadedSubscriptionGroups.getOrDefault(emptyList()))
    }
    var refreshingSubscriptionId by remember { mutableStateOf<String?>(null) }
    var subscriptionError by remember {
        mutableStateOf(if (loadedSubscriptionGroups.isFailure) "Не удалось загрузить подписки sing-box." else null)
    }
    val subscriptionClient = remember { DesktopSubscriptionClient() }
    val preferencesStore = remember { DesktopPreferencesStore() }
    val autoStartManager = remember { DesktopAutoStartManager() }
    var autoStartError by remember { mutableStateOf<String?>(null) }
    var userPreferences by remember(preferencesStore) {
        mutableStateOf(
            runCatching { preferencesStore.load() }
                .getOrDefault(DesktopUserPreferences()),
        )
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
    var selectedWarpProfileId by remember(warpProfileStore, savedWarpProfileId) {
        val savedProfile = loadedWarpProfiles.getOrNull()?.firstOrNull { it.id == savedWarpProfileId }
        mutableStateOf(savedProfile?.id ?: loadedWarpProfiles.getOrNull()?.firstOrNull()?.id)
    }
    var warpProfileError by remember {
        mutableStateOf(
            if (loadedWarpProfiles.isFailure) "Не удалось загрузить сохранённые WARP-профили." else null,
        )
    }
    val warpAutoConfig = remember { DesktopWarpAutoConfig() }
    var warpRegistrationInProgress by remember { mutableStateOf(false) }
    var warpRegistrationProgress by remember { mutableStateOf<String?>(null) }
    var warpRegistrationCurrent by remember { mutableStateOf(0) }
    var warpRegistrationTotal by remember { mutableStateOf(0) }
    var warpCooldownRemainingMs by remember { mutableStateOf(warpAutoConfig.remainingCooldownMs()) }
    var warpRegistrationJob by remember { mutableStateOf<Job?>(null) }
    var profileSaveError by remember { mutableStateOf<String?>(null) }
    var connectionSnapshot by remember { mutableStateOf(connection.snapshot()) }
    var warpConnectionSnapshot by remember { mutableStateOf(warpConnection.snapshot()) }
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
        mutableStateOf(loadedFptnToken.getOrNull()?.token?.servers?.firstOrNull())
    }
    var fptnSni by remember { mutableStateOf(DEFAULT_FPTN_SNI_DOMAIN) }
    var fptnImportError by remember {
        mutableStateOf(if (loadedFptnToken.isFailure) "Не удалось загрузить сохранённый FPTN-токен." else null)
    }
    val byeDpiCapabilities = remember { ByeDpiDesktopSupport.currentCapabilities() }
    val platformSupportedEngineIds = remember(byeDpiCapabilities) {
        setOfNotNull(
            DesktopEngineOption.BYEDPI.name.takeIf { byeDpiCapabilities.availableForFullTunnel },
            DesktopEngineOption.URNETWORK.name.takeIf { UrnetworkDesktopHostAdapter.isSupportedPlatform() },
        ).toSet()
    }
    val coroutineScope = rememberCoroutineScope()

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
    val desktopLogStore = remember { DesktopLogStore() }
    var desktopLogEntries by remember(desktopLogStore) {
        mutableStateOf(runCatching { desktopLogStore.readRecent() }.getOrDefault(emptyList()))
    }
    var desktopLogError by remember { mutableStateOf<String?>(null) }
    var desktopLogActionMessage by remember { mutableStateOf<String?>(null) }
    val desktopTrafficSessionRecorder = remember(desktopTrafficStatsStore) {
        DesktopTrafficSessionRecorder(desktopTrafficStatsStore)
    }
    val initialTrafficHistory = remember(desktopTrafficStatsStore) { runCatching { desktopTrafficStatsStore.load() } }
    var desktopTrafficSessions by remember(desktopTrafficStatsStore) {
        mutableStateOf(initialTrafficHistory.getOrDefault(emptyList()))
    }
    var desktopTrafficStatsError by remember {
        mutableStateOf(if (initialTrafficHistory.isFailure) "Не удалось загрузить историю статистики." else null)
    }
    var activeTrafficSessionId by remember { mutableStateOf<String?>(null) }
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
            } catch (_: Exception) {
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
            } catch (_: Exception) {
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
            } catch (_: Exception) {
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
            } catch (_: Exception) {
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
        } catch (_: Exception) {
            warpProfileError = "Профиль доступен в этом сеансе, но не удалось сохранить его на устройстве."
        }
    }
    val saveWarpProfileSelection: (String?) -> Unit = { id ->
        selectedWarpProfileId = id
        val updatedPreferences = userPreferences.copy(
            lastEngineId = WARP_ENGINE_ID,
            selectedServerId = id?.let { "$WARP_PROFILE_ID_PREFIX$it" },
        )
        try {
            preferencesStore.save(updatedPreferences)
            userPreferences = updatedPreferences
            warpProfileError = null
        } catch (_: Exception) {
            warpProfileError = "Не удалось сохранить выбранный WARP-профиль в настройках ПК."
        }
    }
    val generateWarpProfile: () -> Unit = {
        if (!warpRegistrationInProgress && warpCooldownRemainingMs == 0L) {
            warpRegistrationInProgress = true
            warpRegistrationProgress = null
            warpRegistrationCurrent = 0
            warpRegistrationTotal = 0
            warpProfileError = null
            warpRegistrationJob = coroutineScope.launch {
                try {
                    val result = warpAutoConfig.register { progress ->
                        warpRegistrationProgress = progress
                        val parts = progress.split('/')
                        warpRegistrationCurrent = parts.getOrNull(0)?.toIntOrNull() ?: 0
                        warpRegistrationTotal = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    }
                    result.fold(
                        onSuccess = { generated ->
                            val existing = warpProfiles.firstOrNull {
                                it.profile.runtimeConfig() == generated.profile.runtimeConfig()
                            }
                            if (existing != null) {
                                saveWarpProfileSelection(existing.id)
                                warpProfileError = null
                            } else if (warpProfiles.size >= MAX_DESKTOP_WARP_PROFILES) {
                                warpProfileError = "Достигнут лимит сохранённых WARP-профилей."
                            } else {
                                val slot = DesktopWarpProfileSlot(
                                    name = nextDesktopWarpProfileSlotName(warpProfiles),
                                    profile = generated.profile,
                                )
                                val nextProfiles = warpProfiles + slot
                                try {
                                    withContext(Dispatchers.IO) { warpProfileStore.save(nextProfiles) }
                                    warpProfiles = nextProfiles
                                    saveWarpProfileSelection(slot.id)
                                    warpProfileError = null
                                } catch (_: Exception) {
                                    warpProfileError = "Не удалось безопасно сохранить WARP-профиль на устройстве."
                                }
                            }
                        },
                        onFailure = {
                            warpProfileError =
                                "Не удалось получить WARP-конфигурацию. Источники недоступны или вернули неверный профиль."
                        },
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    warpProfileError = "Не удалось получить WARP-конфигурацию."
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
            } catch (_: Exception) {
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
            } catch (_: Exception) {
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
            } catch (_: Exception) {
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
        } catch (_: Exception) {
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
                } catch (_: Exception) {
                    warpProfileError = "Не удалось прочитать WARP .conf."
                }
            }
        }
    }
    val createWarpProfileCopy = {
        val selectedSlot = warpProfiles.firstOrNull { it.id == selectedWarpProfileId }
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
            warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
            warpConnectionSnapshot.operationPending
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
                        appMode = appMode.name,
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
            warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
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
                                selectedFptnServer = restoredFptnToken?.servers?.firstOrNull()
                                fptnImportError = null
                                masterDnsConfig = restoredMasterDnsConfig
                                masterDnsError = null
                                byeDpiSettings = backup.byeDpiSettings
                                byeDpiSettingsError = null
                                userPreferences = preferences
                                appMode = DesktopAppMode.valueOf(backup.appMode)
                                saveDesktopAppMode(appMode)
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
                                selectedWarpProfileId = selectedId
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
            val warpActive = nextWarpConnectionSnapshot.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED
            val warpSessionOpen = warpActive || nextWarpConnectionSnapshot.state == DesktopWarpConnection.State.STOPPING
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
                            ),
                            DesktopTrafficSessionObservation(
                                sourceId = "byedpi",
                                engineId = "BYEDPI",
                                phase = nextByeDpiState.trafficSessionPhase(),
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
                                    UrnetworkDesktopConnection.State.CONNECTED -> DesktopTrafficSessionPhase.ACTIVE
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
                        selectedFptnServer = storedToken.token.servers.firstOrNull()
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
    val disconnectFptn: () -> Unit = {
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
    val masterDnsAnotherSessionActive = connectionSnapshot.operationPending ||
        connectionSnapshot.state != DesktopVpnController.State.STOPPED ||
        fptnSnapshot.operationPending ||
        fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
        byeDpiOperationPending ||
        byeDpiState != DesktopVpnController.State.STOPPED ||
        warpConnectionSnapshot.operationPending ||
        warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
        (
            proxyConnectionSnapshot.operationPending ||
                proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED
            ) &&
        !masterDnsSessionActive
    val connectMasterDns: () -> Unit = {
        if (!routingPolicyValid) {
            masterDnsError = routingPolicyError ?: "Исправьте ошибки правил маршрутизации перед подключением."
        } else if (masterDnsConfig.configToml.isBlank() || masterDnsConfig.resolvers.isEmpty()) {
            selectedTab = DesktopTab.Settings
            settingsDestination = SettingsDestination.MasterDns
            masterDnsError = "Добавьте клиентский TOML и upstream resolvers."
        } else if (masterDnsAnotherSessionActive || masterDnsConnectionState != DesktopVpnController.State.STOPPED) {
            masterDnsError = "Сначала отключите другой VPN-сеанс."
        } else {
            masterDnsError = null
            runCatching {
                val upstreamHosts = masterDnsConfig.resolvers.map(::masterDnsResolverHost)
                val config = org.json.JSONObject()
                    .put("configToml", masterDnsConfig.configToml)
                    .put("resolvers", org.json.JSONArray(masterDnsConfig.resolvers))
                    .put("socksPort", java.net.ServerSocket(0).use { it.localPort })
                    .toString()
                val engine = DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.MASTER_DNS_ID)
                policyRuntime.connectWithOutcome(
                    engine,
                    config,
                    upstreamHosts,
                    bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                    routingEngineId = "masterdns",
                ).whenComplete { result, failure ->
                    SwingUtilities.invokeLater {
                        if (failure != null) {
                            masterDnsError = failure.message ?: "MasterDNS не удалось запустить сейчас."
                        } else {
                            when (result) {
                                DesktopProxyConnection.StartOutcome.Started -> masterDnsError = null
                                DesktopProxyConnection.StartOutcome.Cancelled -> masterDnsError = null
                                DesktopProxyConnection.StartOutcome.Rejected -> {
                                    runCatching { (engine as? AutoCloseable)?.close() }
                                    masterDnsError = "MasterDNS не удалось запустить сейчас."
                                }
                                is DesktopProxyConnection.StartOutcome.Failed -> masterDnsError = result.message
                                null -> masterDnsError = "MasterDNS не удалось запустить сейчас."
                            }
                        }
                        proxyConnectionSnapshot = policyRuntime.snapshot()
                    }
                }
            }.onFailure {
                masterDnsError = "MasterDNS недоступен в этом desktop-пакете."
            }
        }
    }
    val disconnectMasterDns: () -> Unit = { policyRuntime.disconnect() }
    val desktopEngineAvailable: (String) -> Boolean = { engineId ->
        when (engineId) {
            DesktopEngineOption.WARP.name -> warpProfiles.any { it.id == selectedWarpProfileId }
            DesktopEngineOption.BYEDPI.name -> byeDpiCapabilities.availableForFullTunnel && profile != null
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
    fun requiredPolicyEngineIds(activeEngineId: String): Set<String> {
        val policy = DesktopRoutingPolicyAdapter.fromEditor(routingPolicy)
        return buildSet {
            add(activeEngineId)
            if (policy.defaultAction == ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE) {
                policy.defaultEngineId?.let(::add)
            }
            policy.rules.filter { it.enabled && it.action == ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE }
                .mapNotNullTo(this) { it.engineId }
        }
    }

    fun configuredProxyEngineIds(): List<String> = buildList {
        if (profile != null) {
            add("singbox")
            if (byeDpiCapabilities.availableForFullTunnel) add("byedpi-singbox")
        }
        if (userPreferences.operaServerAddress != null) add("opera")
        if (masqueSettings.profile != null) add("masque")
        if (masterDnsConfig.configToml.isNotBlank() && masterDnsConfig.resolvers.isNotEmpty()) add("masterdns")
    }

    fun configuredProxyTargetFactories(
        requiredEngineIds: Set<String>,
        alreadyPreparedEngineIds: Set<String>,
    ): List<PolicyTunTargetFactory> {
        require(
            !("singbox" in requiredEngineIds && "byedpi-singbox" in requiredEngineIds) &&
                !("singbox" in requiredEngineIds && "byedpi-singbox" in alreadyPreparedEngineIds) &&
                !("byedpi-singbox" in requiredEngineIds && "singbox" in alreadyPreparedEngineIds)
        ) {
            "The standalone Sing-box profile and ByeDPI → Sing-box chain share a fixed local SOCKS port and cannot run together."
        }
        val needed = requiredEngineIds - alreadyPreparedEngineIds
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
                    .put("ipv6Enabled", false)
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
            if (masterDnsConfig.configToml.isNotBlank() &&
                masterDnsConfig.resolvers.isNotEmpty() &&
                "masterdns" in needed
            ) {
                val upstreamHosts = masterDnsConfig.resolvers.map(::masterDnsResolverHost)
                add(
                    PolicyTunTargetFactory("masterdns") {
                        val engine = DesktopProxyEngineFactory.create(DesktopProxyEngineFactory.MASTER_DNS_ID)
                        val config = org.json.JSONObject()
                            .put("configToml", masterDnsConfig.configToml)
                            .put("resolvers", org.json.JSONArray(masterDnsConfig.resolvers))
                            .put("socksPort", java.net.ServerSocket(0).use { it.localPort })
                            .toString()
                        PolicyTunTargetProxy.start(
                            engine,
                            config,
                            upstreamHosts,
                            "masterdns",
                        )
                    }
                )
            }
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
    ): CompletableFuture<DesktopEngineStartOutcome> {
        if (!routingPolicyValid) {
            runCatching { (engine as? AutoCloseable)?.close() }
            return CompletableFuture.completedFuture(
                DesktopEngineStartOutcome.Failed(true, "Исправьте ошибки правил маршрутизации перед подключением."),
            )
        }
        val additional = try {
            configuredProxyTargetFactories(requiredPolicyEngineIds(routingEngineId), setOf(routingEngineId))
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
                is DesktopProxyConnection.StartOutcome.Failed ->
                    DesktopEngineStartOutcome.Failed(result.cleanupComplete, result.message)
            }
        }
    }
    fun connectProxyEngine(
        engineId: String,
        config: String,
        upstreamHosts: List<String>,
        bypassLan: Boolean,
    ): CompletableFuture<DesktopEngineStartOutcome> {
        val engine = try {
            DesktopProxyEngineFactory.create(engineId)
        } catch (failure: Throwable) {
            return CompletableFuture.completedFuture(
                DesktopEngineStartOutcome.Failed(true, failure.message ?: "Движок недоступен в этом desktop-пакете."),
            )
        }
        return connectPolicyProxyEngine(engine, config, upstreamHosts, bypassLan, engineId.lowercase())
    }
    fun startPolicyTargets(
        targets: List<ru.ozero.desktop.engines.singbox.PolicyTunTarget>,
        bypassLan: Boolean,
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
                is DesktopProxyConnection.StartOutcome.Failed ->
                    DesktopEngineStartOutcome.Failed(result.cleanupComplete, result.message)
            }
        }
    }
    fun desktopSessionIsIdle(): Boolean =
        connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
            !connectionSnapshot.operationPending &&
            proxyConnectionSnapshot.state == DesktopVpnController.State.STOPPED &&
            !proxyConnectionSnapshot.operationPending &&
            warpConnectionSnapshot.state == DesktopWarpConnection.State.STOPPED &&
            !warpConnectionSnapshot.operationPending &&
            fptnSnapshot.state == DesktopVpnController.State.STOPPED &&
            !fptnSnapshot.operationPending &&
            byeDpiState == DesktopVpnController.State.STOPPED &&
            !byeDpiOperationPending &&
            urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STOPPED
    val startDesktopEngine: (String) -> CompletableFuture<DesktopEngineStartOutcome> = { engineId ->
        if (!routingPolicyValid) {
            failedBeforeStart("Исправьте ошибки правил маршрутизации перед подключением.")
        } else if (!desktopSessionIsIdle()) {
            CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
        } else {
            when (engineId) {
                DesktopEngineOption.URNETWORK.name -> {
                    CompletableFuture.supplyAsync<CompletableFuture<DesktopEngineStartOutcome>> {
                        val anotherSessionActive = connectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                            connectionSnapshot.operationPending ||
                            warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
                            warpConnectionSnapshot.operationPending ||
                            proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                            proxyConnectionSnapshot.operationPending ||
                            fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                            fptnSnapshot.operationPending ||
                            byeDpiState != DesktopVpnController.State.STOPPED ||
                            byeDpiOperationPending
                        if (anotherSessionActive) {
                            CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
                        } else if (!userPreferences.urNetworkTermsAccepted) {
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
                    val slot = warpProfiles.firstOrNull { it.id == selectedWarpProfileId }
                    if (slot == null) {
                        failedBeforeStart("Импортируйте профиль WARP перед подключением.")
                    } else {
                        warpConnection.connectEgressOnly(
                            slot.profile,
                            slot.name,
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
                                            owner = AutoCloseable { warpConnection.disconnect() },
                                            isAlive = {
                                                warpConnection.snapshot().state ==
                                                    DesktopWarpConnection.State.ACTIVE_UNVERIFIED
                                            },
                                        )
                                        startPolicyTargets(
                                            listOf(policyTarget),
                                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                        )
                                    }
                                }
                                DesktopWarpConnection.StartupAttemptResult.Cancelled ->
                                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Cancelled)
                                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete ->
                                    CompletableFuture.completedFuture(
                                        DesktopEngineStartOutcome.Failed(true, "Не удалось запустить WARP."),
                                    )
                                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending ->
                                    CompletableFuture.completedFuture(
                                        DesktopEngineStartOutcome.Failed(
                                            false,
                                            "Не удалось очистить WARP route lease.",
                                        ),
                                    )
                                DesktopWarpConnection.StartupAttemptResult.NotStarted ->
                                    CompletableFuture.completedFuture(DesktopEngineStartOutcome.Rejected)
                            }
                        }
                    }
                }
                DesktopEngineOption.BYEDPI.name -> {
                    val singboxProfile = profile
                    if (!byeDpiCapabilities.availableForFullTunnel) {
                        failedBeforeStart(byeDpiCapabilities.reason)
                    } else if (singboxProfile == null) {
                        failedBeforeStart(
                            "Импортируйте профиль Sing-box: ByeDPI работает как защищённая цепочка " +
                                "ByeDPI → Sing-box.",
                        )
                    } else {
                        runCatching { byeDpiSettings.runtimeConfig() }.fold(
                            onSuccess = { byeDpiConfig ->
                                runCatching {
                                    configuredProxyTargetFactories(
                                        requiredPolicyEngineIds("byedpi-singbox"),
                                        setOf("byedpi-singbox", "singbox"),
                                    )
                                }.fold(
                                    onSuccess = { additionalTargets ->
                                        startByeDpiSingboxChainWithOutcome(
                                            singboxProfile,
                                            policyRuntime,
                                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                                            byeDpiConfig,
                                            additionalTargets,
                                        )
                                    },
                                    onFailure = {
                                        failedBeforeStart(it.message ?: "Правила требуют недоступный target.")
                                    },
                                )
                            },
                            onFailure = { failedBeforeStart("Параметры ByeDPI некорректны.") },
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
                        val config = masqueSettings.engineConfigJson()
                        connectProxyEngine(
                            DesktopProxyEngineFactory.MASQUE_ID,
                            config,
                            upstreamHosts,
                            userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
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
                        )
                    }
                }
                else -> failedBeforeStart("Для этого движка на ПК ещё не подключён runtime.")
            }
        }
    }
    val connectByeDpi: () -> Unit = {
        byeDpiFailure = null
        val start = startDesktopEngine(DesktopEngineOption.BYEDPI.name)
        // startDesktopEngine checks desktopSessionIsIdle synchronously, so set
        // this UI-only flag only after it has accepted/rejected the operation.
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
                    failure != null -> failure.message ?: "Не удалось безопасно запустить ByeDPI → Sing-box."
                    result is DesktopEngineStartOutcome.Started -> null
                    result == DesktopEngineStartOutcome.Cancelled -> null
                    result is DesktopEngineStartOutcome.Failed -> result.message
                    result == DesktopEngineStartOutcome.Rejected -> "Сначала отключите другой VPN-сеанс."
                    else -> "Не удалось запустить ByeDPI → Sing-box."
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
                    result == DesktopEngineStartOutcome.Rejected -> "Сначала отключите другой VPN-сеанс."
                    else -> "Не удалось подключить FPTN."
                }
            }
        }
    }
    val connectDesktopEngine: () -> Unit = connectDesktopEngine@{
        if (!autoConnectPending) {
            val manualEngineId = userPreferences.manualEngineId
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
                    when (engineId) {
                        DesktopEngineOption.WARP.name ->
                            warpConnection.cancelConnect() || policyRuntime.cancelConnect()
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
                            "Auto остановлен на ${result.engineId}: ${result.message} Сначала завершите очистку."
                        result == DesktopAutoConnectCoordinator.Result.AlreadyRunning ->
                            "Auto-подключение уже выполняется."
                        else -> "Не удалось подключиться."
                    }
                }
            }
        }
    }

    OzeroDesktopTheme {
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
                                } else {
                                    selectedTab = DesktopTab.Home
                                }
                            },
                        )
                    }
                    when (selectedTab) {
                        DesktopTab.Home -> HomePage(
                            modifier = Modifier.weight(1f),
                            profileLoaded = profile != null,
                            profileError = profileError,
                            connectionSnapshot = connectionSnapshot,
                            warpSnapshot = warpConnectionSnapshot,
                            warpProfileName = warpProfiles.firstOrNull { it.id == selectedWarpProfileId }?.name,
                            appMode = appMode,
                            manualEngineId = userPreferences.manualEngineId,
                            engineAutoPriority = userPreferences.engineAutoPriority,
                            platformSupportedEngineIds = platformSupportedEngineIds,
                            operaConfigured = userPreferences.operaServerAddress != null,
                            masqueConfigured = masqueSettings.profile != null,
                            masterDnsConfigured = masterDnsConfig.configToml.isNotBlank() &&
                                masterDnsConfig.resolvers.isNotEmpty(),
                            selectedEngineAvailable = userPreferences.manualEngineId?.let(desktopEngineAvailable)
                                ?: userPreferences.engineAutoPriority.any(desktopEngineAvailable),
                            autoConnectAtLaunch = autoConnectAtLaunch && !autoConnectStartupHandled,
                            onAutoConnectHandled = { autoConnectStartupHandled = true },
                            onAutoConnectUnavailable = {
                                autoStartError =
                                    "Автоподключение не выполнено: настройте выбранный движок и его профиль."
                            },
                            showCancelConnect = autoConnectPending ||
                                (proxyConnectionSnapshot.operationPending && !proxyConnectionSnapshot.disconnecting) ||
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
                            onCancelConnect = {
                                val cancelled = when {
                                    autoConnectPending -> autoConnectCoordinator.cancel()
                                    proxyConnectionSnapshot.operationPending &&
                                        !proxyConnectionSnapshot.disconnecting ->
                                        when (proxyConnectionSnapshot.engineId) {
                                            "warp" -> warpConnection.cancelConnect() || policyRuntime.cancelConnect()
                                            "fptn" -> fptnConnection.cancelConnect() || policyRuntime.cancelConnect()
                                            "byedpi-singbox" -> policyRuntime.cancelConnect()
                                            "urnetwork" ->
                                                policyRuntime.cancelConnect() || urNetworkConnection.cancelConnect()
                                            else -> policyRuntime.cancelConnect() || connection.cancelConnect()
                                        }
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
                                    profileError = "Подключение уже завершилось; проверьте состояние соединения."
                                }
                            },
                            onManualEngineSelect = { engineId ->
                                val updatedPreferences = userPreferences.copy(manualEngineId = engineId)
                                runCatching { preferencesStore.save(updatedPreferences) }
                                    .onSuccess { userPreferences = updatedPreferences }
                                    .onFailure {
                                        profileSaveError =
                                            "Не удалось сохранить выбранный движок в настройках ПК."
                                    }
                            },
                            onConnectWarp = {
                                if (!autoConnectPending &&
                                    !connectionSnapshot.operationPending &&
                                    connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
                                    !fptnSnapshot.operationPending &&
                                    fptnSnapshot.state == DesktopVpnController.State.STOPPED &&
                                    !byeDpiOperationPending &&
                                    byeDpiState == DesktopVpnController.State.STOPPED &&
                                    !proxyConnectionSnapshot.operationPending &&
                                    proxyConnectionSnapshot.state == DesktopVpnController.State.STOPPED &&
                                    !warpConnectionSnapshot.operationPending &&
                                    warpConnectionSnapshot.state == DesktopWarpConnection.State.STOPPED
                                ) {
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
                                                    "Сначала отключите другой VPN-сеанс."
                                                else -> "Не удалось подключить WARP."
                                            }
                                        }
                                    }
                                } else {
                                    warpProfileError = "Сначала отключите другой VPN-сеанс."
                                }
                            },
                            onDisconnectWarp = {
                                if (proxyConnectionSnapshot.engineId == "warp") {
                                    policyRuntime.disconnect()
                                } else {
                                    warpConnection.disconnect()
                                }
                            },
                            onOpenWarpSettings = {
                                selectedTab = DesktopTab.Settings
                                settingsDestination = SettingsDestination.Warp
                            },
                            otherSessionActive = autoConnectPending ||
                                urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED ||
                                fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                fptnSnapshot.operationPending ||
                                byeDpiState != DesktopVpnController.State.STOPPED ||
                                byeDpiOperationPending ||
                                warpConnectionSnapshot.operationPending ||
                                warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
                                proxyConnectionSnapshot.operationPending ||
                                proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED,
                            otherSessionLabel = if (autoConnectPending) {
                                "Auto"
                            } else if (urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED) {
                                "URnetwork"
                            } else if (fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                fptnSnapshot.operationPending
                            ) {
                                "FPTN"
                            } else if (byeDpiState != DesktopVpnController.State.STOPPED || byeDpiOperationPending) {
                                "ByeDPI"
                            } else if (warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
                                warpConnectionSnapshot.operationPending
                            ) {
                                "WARP"
                            } else if (proxyConnectionSnapshot.operationPending ||
                                proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED
                            ) {
                                proxyConnectionSnapshot.engineId ?: "Proxy"
                            } else {
                                null
                            },
                            otherSessionState = if (autoConnectPending) {
                                DesktopVpnController.State.STARTING
                            } else if (urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING) {
                                DesktopVpnController.State.STARTING
                            } else if (urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STOPPING) {
                                DesktopVpnController.State.STOPPING
                            } else if (urNetworkSnapshot.state == UrnetworkDesktopConnection.State.FAILED) {
                                DesktopVpnController.State.FAILED
                            } else if (urNetworkSnapshot.state == UrnetworkDesktopConnection.State.CONNECTED) {
                                DesktopVpnController.State.ACTIVE_UNVERIFIED
                            } else if (fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                fptnSnapshot.operationPending
                            ) {
                                fptnSnapshot.state
                            } else if (byeDpiState != DesktopVpnController.State.STOPPED || byeDpiOperationPending) {
                                byeDpiState
                            } else if (proxyConnectionSnapshot.operationPending ||
                                proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED
                            ) {
                                proxyConnectionSnapshot.state
                            } else {
                                warpConnectionSnapshot.state.toVpnControllerState()
                            },
                            otherSessionOperationPending = fptnSnapshot.operationPending ||
                                byeDpiOperationPending ||
                                warpConnectionSnapshot.operationPending ||
                                proxyConnectionSnapshot.operationPending ||
                                autoConnectPending ||
                                urNetworkSnapshot.state in setOf(
                                    UrnetworkDesktopConnection.State.STARTING,
                                    UrnetworkDesktopConnection.State.STOPPING,
                                ),
                            onImport = importSingboxProfile,
                            onConnect = connectDesktopEngine,
                            onDisconnect = { policyRuntime.disconnect() },
                            onDisconnectOther = {
                                if (proxyConnectionSnapshot.engineId in setOf("urnetwork", "warp")) {
                                    policyRuntime.disconnect()
                                } else if (proxyConnectionSnapshot.engineId == "fptn") {
                                    disconnectFptn()
                                } else if (urNetworkSnapshot.state != UrnetworkDesktopConnection.State.STOPPED) {
                                    coroutineScope.launch {
                                        runCatching { withContext(Dispatchers.IO) { urNetworkConnection.disconnect() } }
                                            .onFailure {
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
                            availableEngineIds = proxyConnectionSnapshot.liveEngineIds + configuredProxyEngineIds()
                                .filterNot {
                                    it == "singbox" &&
                                        "byedpi-singbox" in proxyConnectionSnapshot.liveEngineIds
                                },
                            routingPolicyError = routingPolicyError,
                            onRoutingPolicyChange = { editorPolicy ->
                                routingPolicy = editorPolicy
                                runCatching {
                                    val desktopPolicy = DesktopRoutingPolicyAdapter.fromEditor(editorPolicy)
                                    routingPolicyStore.save(desktopPolicy)
                                    routingPolicyError = null
                                    routingPolicyValid = true
                                }.onFailure { failure ->
                                    routingPolicyValid = false
                                    routingPolicyError =
                                        failure.message ?: "Не удалось сохранить правила маршрутизации."
                                }
                            },
                            onImportRoutingPolicy = { json ->
                                runCatching {
                                    val imported = DesktopRoutingPolicyAdapter.parse(json)
                                    routingPolicyStore.save(imported)
                                    routingPolicy = DesktopRoutingPolicyAdapter.toEditor(imported)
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
                                        DesktopRoutingPolicyAdapter.fromEditor(editorPolicy),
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
                                modifier = Modifier.weight(1f),
                                appMode = appMode,
                                onAppModeSelected = { selectedMode ->
                                    appMode = selectedMode
                                    saveDesktopAppMode(selectedMode)
                                },
                                onNavigate = { settingsDestination = it },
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
                                anotherSessionActive = warpConnectionSnapshot.operationPending ||
                                    warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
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
                        } else if (settingsDestination == SettingsDestination.Fptn) {
                            FptnDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                servers = fptnToken?.servers.orEmpty(),
                                selectedServer = selectedFptnServer,
                                sni = fptnSni,
                                state = fptnSnapshot.state,
                                operationPending = fptnSnapshot.operationPending,
                                anotherSessionActive = connectionSnapshot.operationPending ||
                                    connectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                                    warpConnectionSnapshot.operationPending ||
                                    warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
                                    proxyConnectionSnapshot.operationPending ||
                                    proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                                    byeDpiOperationPending ||
                                    byeDpiState != DesktopVpnController.State.STOPPED,
                                failure = fptnSnapshot.errorMessage,
                                importError = fptnImportError,
                                onImport = importFptnToken,
                                onSelectServer = { selectedFptnServer = it },
                                onSniChange = { fptnSni = it },
                                onConnect = connectFptn,
                                onDisconnect = disconnectFptn,
                            )
                        } else if (settingsDestination == SettingsDestination.ByeDpi) {
                            val policyByeDpiSession = proxyConnectionSnapshot.engineId == "byedpi-singbox"
                            val byeDpiScreenState =
                                if (policyByeDpiSession) proxyConnectionSnapshot.state else byeDpiState
                            ByeDpiDesktopSettingsScreen(
                                modifier = Modifier.weight(1f),
                                available = byeDpiCapabilities.availableForFullTunnel && profile != null,
                                unavailableReason = if (profile == null) {
                                    "Импортируйте профиль Sing-box для защищённой цепочки ByeDPI → Sing-box."
                                } else {
                                    byeDpiCapabilities.reason
                                },
                                anotherSessionActive = connectionSnapshot.operationPending ||
                                    connectionSnapshot.state != DesktopVpnController.State.STOPPED ||
                                    fptnSnapshot.operationPending ||
                                    fptnSnapshot.state != DesktopVpnController.State.STOPPED ||
                                    warpConnectionSnapshot.operationPending ||
                                    warpConnectionSnapshot.state != DesktopWarpConnection.State.STOPPED ||
                                    proxyConnectionSnapshot.operationPending ||
                                    proxyConnectionSnapshot.state != DesktopVpnController.State.STOPPED,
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
                                                    "Сначала отключите другой VPN-сеанс."
                                                else -> "Не удалось подключить WARP."
                                            }
                                        }
                                    }
                                },
                                onDisconnect = {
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
                                autoStartAtLogin = userPreferences.autoConnect,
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
                                anotherSessionActive = masterDnsAnotherSessionActive,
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
                                        DesktopVpnController.State.ACTIVE_UNVERIFIED -> "SINGBOX"
                                    warpConnectionSnapshot.state ==
                                        DesktopWarpConnection.State.ACTIVE_UNVERIFIED -> "WARP"
                                    proxyConnectionSnapshot.state ==
                                        DesktopVpnController.State.ACTIVE_UNVERIFIED ->
                                        proxyConnectionSnapshot.engineId ?: "PROXY"
                                    byeDpiState == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "BYEDPI"
                                    fptnSnapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "FPTN"
                                    else -> null
                                },
                                liveWarpSnapshot = warpConnectionSnapshot,
                                error = desktopTrafficStatsError,
                                onDeleteSession = deleteDesktopTrafficSession,
                                onClearSessions = clearDesktopTrafficSessions,
                            )
                        } else if (settingsDestination == SettingsDestination.About) {
                            DesktopAboutScreen(modifier = Modifier.weight(1f))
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
                                selectedTab = it
                                settingsDestination = null
                            },
                        )
                        Spacer(modifier = Modifier.height(OzeroDesktopTokens.MainBottomSpacing))
                    }
                }
            }
        }
    }
}

@Composable
private fun ByeDpiDesktopSettingsScreen(
    modifier: Modifier = Modifier,
    available: Boolean,
    unavailableReason: String,
    anotherSessionActive: Boolean,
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
                DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Подключено"
                DesktopVpnController.State.STOPPING -> "Отключение…"
                DesktopVpnController.State.FAILED -> "Ошибка соединения"
            },
            color = OzeroDesktopPalette.Aqua,
            style = MaterialTheme.typography.titleMedium,
        )
        if (!available) InfoCard(unavailableReason)
        if (anotherSessionActive && state == DesktopVpnController.State.STOPPED) {
            InfoCard("Сначала отключите другой VPN-сеанс.")
        }
        failure?.takeIf(String::isNotBlank)?.let { InfoCard(it) }
        InfoCard("ByeDPI запускается через системный туннель и маршрутизирует весь трафик устройства.")
        DesktopByeDpiSettingsEditor(
            settings = settings,
            error = settingsError,
            enabled = settingsEditable,
            onSave = onSaveSettings,
        )
        if (state == DesktopVpnController.State.STOPPED) {
            Button(
                onClick = onConnect,
                enabled = available && !anotherSessionActive && !operationPending,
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
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onBack,
            modifier = Modifier.size(40.dp).semantics { contentDescription = "Назад" },
            contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = OzeroDesktopPalette.Text),
        ) {
            Text("‹", fontSize = 30.sp, lineHeight = 30.sp)
        }
        Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
            Text(
                text = "Ozero",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
        Text(
            text = "PC · PREVIEW",
            style = MaterialTheme.typography.labelSmall,
            color = OzeroDesktopPalette.Aqua,
        )
    }
}

@Composable
private fun HomePage(
    modifier: Modifier = Modifier,
    profileLoaded: Boolean,
    profileError: String?,
    connectionSnapshot: SingboxDesktopConnection.Snapshot,
    warpSnapshot: DesktopWarpConnection.Snapshot,
    warpProfileName: String?,
    appMode: DesktopAppMode,
    manualEngineId: String?,
    engineAutoPriority: List<String>,
    platformSupportedEngineIds: Set<String>,
    selectedEngineAvailable: Boolean,
    autoConnectAtLaunch: Boolean,
    onAutoConnectHandled: () -> Unit,
    onAutoConnectUnavailable: () -> Unit,
    operaConfigured: Boolean,
    masqueConfigured: Boolean,
    masterDnsConfigured: Boolean,
    onManualEngineSelect: (String?) -> Unit,
    onConnectWarp: () -> Unit,
    onDisconnectWarp: () -> Unit,
    onOpenWarpSettings: () -> Unit,
    otherSessionActive: Boolean,
    otherSessionLabel: String?,
    otherSessionState: DesktopVpnController.State,
    otherSessionOperationPending: Boolean,
    showCancelConnect: Boolean,
    onCancelConnect: () -> Unit,
    onImport: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onDisconnectOther: () -> Unit,
) {
    val latestEngineAvailability by rememberUpdatedState(selectedEngineAvailable)
    val latestOnConnect by rememberUpdatedState(onConnect)
    LaunchedEffect(autoConnectAtLaunch) {
        if (!autoConnectAtLaunch) return@LaunchedEffect
        repeat(40) {
            if (latestEngineAvailability) {
                onAutoConnectHandled()
                latestOnConnect()
                return@LaunchedEffect
            }
            delay(250)
        }
        onAutoConnectHandled()
        onAutoConnectUnavailable()
    }
    val idle = connectionSnapshot.state == DesktopVpnController.State.STOPPED
    val operationPending = connectionSnapshot.operationPending
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val compact = maxWidth < 360.dp || maxHeight < 720.dp || LocalDensity.current.fontScale > 1f
        val powerDiscEnabled = !operationPending &&
            !otherSessionOperationPending &&
            (otherSessionActive || (selectedEngineAvailable && idle) || !idle)
        val powerDiscState = if (!otherSessionActive) {
            connectionSnapshot.powerDiscState()
        } else {
            when (otherSessionState) {
                DesktopVpnController.State.ACTIVE_UNVERIFIED -> DesktopPowerDiscState.Connected
                DesktopVpnController.State.STOPPED -> DesktopPowerDiscState.Off
                else -> DesktopPowerDiscState.Connecting
            }
        }
        if (compact) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HomeDesktopConnectionStatus(
                    connectionSnapshot,
                    otherSessionLabel,
                    otherSessionState,
                    otherSessionOperationPending,
                )
                DesktopPowerDisc(
                    state = powerDiscState,
                    enabled = powerDiscEnabled,
                    willDisconnect = !idle || otherSessionActive,
                    onClick = {
                        if (otherSessionActive && idle) {
                            onDisconnectOther()
                        } else if (idle) {
                            onConnect()
                        } else {
                            onDisconnect()
                        }
                    },
                    diameter = 204.dp,
                )
                HomeConnectionControls(
                    profileLoaded = profileLoaded,
                    profileError = profileError,
                    connectionError = connectionSnapshot.errorMessage,
                    importEnabled = idle && !operationPending,
                    onImport = onImport,
                    warpProfileName = warpProfileName,
                    warpSnapshot = warpSnapshot,
                    onConnectWarp = onConnectWarp,
                    onDisconnectWarp = onDisconnectWarp,
                    onOpenWarpSettings = onOpenWarpSettings,
                    appMode = appMode,
                    manualEngineId = manualEngineId,
                    engineAutoPriority = engineAutoPriority,
                    platformSupportedEngineIds = platformSupportedEngineIds,
                    operaConfigured = operaConfigured,
                    masqueConfigured = masqueConfigured,
                    masterDnsConfigured = masterDnsConfigured,
                    onManualEngineSelect = onManualEngineSelect,
                    showCancelConnect = showCancelConnect,
                    onCancelConnect = onCancelConnect,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = OzeroDesktopTokens.MainHorizontalPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(OzeroDesktopTokens.MainTopSpacing))
                HomeDesktopConnectionStatus(
                    connectionSnapshot,
                    otherSessionLabel,
                    otherSessionState,
                    otherSessionOperationPending,
                )
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    DesktopPowerDisc(
                        state = powerDiscState,
                        enabled = powerDiscEnabled,
                        willDisconnect = !idle || otherSessionActive,
                        onClick = {
                            if (otherSessionActive && idle) {
                                onDisconnectOther()
                            } else if (idle) {
                                onConnect()
                            } else {
                                onDisconnect()
                            }
                        },
                        diameter = OzeroDesktopTokens.PowerDiscDiameter,
                    )
                }
                HomeConnectionControls(
                    profileLoaded = profileLoaded,
                    profileError = profileError,
                    connectionError = connectionSnapshot.errorMessage,
                    importEnabled = idle && !operationPending,
                    onImport = onImport,
                    warpProfileName = warpProfileName,
                    warpSnapshot = warpSnapshot,
                    onConnectWarp = onConnectWarp,
                    onDisconnectWarp = onDisconnectWarp,
                    onOpenWarpSettings = onOpenWarpSettings,
                    appMode = appMode,
                    manualEngineId = manualEngineId,
                    engineAutoPriority = engineAutoPriority,
                    platformSupportedEngineIds = platformSupportedEngineIds,
                    operaConfigured = operaConfigured,
                    masqueConfigured = masqueConfigured,
                    masterDnsConfigured = masterDnsConfigured,
                    onManualEngineSelect = onManualEngineSelect,
                    showCancelConnect = showCancelConnect,
                    onCancelConnect = onCancelConnect,
                )
            }
        }
    }
}

@Composable
private fun HomeDesktopConnectionStatus(
    snapshot: SingboxDesktopConnection.Snapshot,
    otherSessionLabel: String?,
    otherSessionState: DesktopVpnController.State,
    otherSessionOperationPending: Boolean,
) {
    if (otherSessionLabel == null) {
        DesktopConnectionStatus(snapshot)
        return
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = when {
                otherSessionOperationPending -> "Подключение…"
                otherSessionState == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Подключено"
                otherSessionState == DesktopVpnController.State.FAILED -> "Ошибка соединения"
                otherSessionState == DesktopVpnController.State.STOPPING -> "Отключение…"
                else -> "Подключение…"
            },
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
            color = if (otherSessionState == DesktopVpnController.State.FAILED) {
                OzeroDesktopPalette.StateDanger
            } else {
                OzeroDesktopPalette.Text
            },
        )
        Text(
            text = otherSessionLabel,
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text3,
        )
    }
}

@Composable
private fun DesktopConnectionStatus(snapshot: SingboxDesktopConnection.Snapshot) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = connectionStatusText(snapshot),
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
            color = if (snapshot.state == DesktopVpnController.State.FAILED) {
                OzeroDesktopPalette.StateDanger
            } else {
                OzeroDesktopPalette.Text
            },
        )
        if (snapshot.state != DesktopVpnController.State.STOPPED || snapshot.operationPending) {
            Text(
                text = if (snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED) {
                    "sing-box · трафик не проверен"
                } else {
                    "sing-box"
                },
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text3,
            )
        }
    }
}

@Composable
private fun DesktopPowerDisc(
    state: DesktopPowerDiscState,
    enabled: Boolean,
    willDisconnect: Boolean,
    onClick: () -> Unit,
    diameter: androidx.compose.ui.unit.Dp,
) {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "desktop-power-disc")
    val breathScale by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (state == DesktopPowerDiscState.Off) 1.06f else 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(
                durationMillis = 3_600,
                easing = androidx.compose.animation.core.LinearEasing,
            ),
            repeatMode = androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = "desktop-power-breath",
    )
    val haloPulse by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (state == DesktopPowerDiscState.Connecting) 1.04f else 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(
                durationMillis = 2_200,
                easing = androidx.compose.animation.core.LinearEasing,
            ),
            repeatMode = androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = "desktop-power-halo",
    )
    val haloColor = when (state) {
        DesktopPowerDiscState.Off -> Color.Transparent
        DesktopPowerDiscState.Connecting -> OzeroDesktopPalette.StateConnecting.copy(alpha = 0.5f)
        DesktopPowerDiscState.Connected -> OzeroDesktopPalette.StateConnected.copy(alpha = 0.55f)
    }
    val edgeColor = when (state) {
        DesktopPowerDiscState.Off -> OzeroDesktopPalette.GlassEdge
        DesktopPowerDiscState.Connecting -> OzeroDesktopPalette.StateConnecting.copy(alpha = 0.4f)
        DesktopPowerDiscState.Connected -> OzeroDesktopPalette.StateConnected.copy(alpha = 0.45f)
    }

    Box(
        modifier = Modifier.size(diameter),
        contentAlignment = Alignment.Center,
    ) {
        if (state != DesktopPowerDiscState.Off) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .scale(haloPulse)
                    .clip(CircleShape)
                    .background(Brush.radialGradient(colors = listOf(haloColor, Color.Transparent))),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .scale(if (state == DesktopPowerDiscState.Off) breathScale else 1f)
                .padding(OzeroDesktopTokens.PowerDiscInset)
                .fillMaxSize()
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.18f),
                            Color.White.copy(alpha = 0.04f),
                            Color.Black.copy(alpha = 0.25f),
                        ),
                        radius = diameter.value * 1.2f,
                    ),
                )
                .background(Brush.linearGradient(colors = listOf(edgeColor, Color.Transparent)))
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    contentDescription = if (willDisconnect) "Отключить VPN" else "Подключить VPN"
                    role = Role.Button
                },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                bitmap = OzeroDesktopLogo.bitmap,
                contentDescription = null,
                modifier = Modifier.size((diameter.value * 0.46f).toInt().dp),
                contentScale = ContentScale.Fit,
            )
        }
    }
}

@Composable
private fun HomeConnectionControls(
    profileLoaded: Boolean,
    profileError: String?,
    connectionError: String?,
    importEnabled: Boolean,
    onImport: () -> Unit,
    warpProfileName: String?,
    warpSnapshot: DesktopWarpConnection.Snapshot,
    onConnectWarp: () -> Unit,
    onDisconnectWarp: () -> Unit,
    onOpenWarpSettings: () -> Unit,
    appMode: DesktopAppMode,
    manualEngineId: String?,
    engineAutoPriority: List<String>,
    platformSupportedEngineIds: Set<String>,
    operaConfigured: Boolean,
    masqueConfigured: Boolean,
    masterDnsConfigured: Boolean,
    onManualEngineSelect: (String?) -> Unit,
    showCancelConnect: Boolean,
    onCancelConnect: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (appMode == DesktopAppMode.EXPERT) {
            DesktopEngineChipsRow(
                selectedEngineId = manualEngineId,
                engineOrder = engineAutoPriority + listOf("OPERA", "URNETWORK", "TGWSS"),
                enabledEngineIds = desktopEnabledManualEngineChipIds(
                    engineAutoPriority = engineAutoPriority,
                    configuredEngineIds = setOfNotNull(
                        DesktopEngineOption.OPERA.name.takeIf { operaConfigured },
                        DesktopEngineOption.MASQUE.name.takeIf { masqueConfigured },
                        DesktopEngineOption.MASTERDNS.name.takeIf { masterDnsConfigured },
                    ).toSet(),
                    platformSupportedEngineIds = platformSupportedEngineIds,
                ),
                onSelect = onManualEngineSelect,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = DESKTOP_TGWSS_BLOCKER_UI,
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
        OutlinedButton(
            onClick = onImport,
            enabled = importEnabled,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = OzeroDesktopPalette.Text),
            border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
        ) {
            Text(if (profileLoaded) "Выбрать другой JSON-профиль" else "Импортировать JSON-профиль")
        }
        Text(
            text = if (profileLoaded) {
                "Профиль sing-box загружен и хранится только в памяти."
            } else {
                "Выберите sing-box JSON с SOCKS-входом на 127.0.0.1."
            },
            style = MaterialTheme.typography.bodySmall,
            color = OzeroDesktopPalette.Text2,
        )
        profileError?.let { InfoCard(it) }
        connectionError?.let { InfoCard(it) }
        if (showCancelConnect) {
            OutlinedButton(
                onClick = onCancelConnect,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = OzeroDesktopPalette.Text),
                border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
            ) {
                Text("Отменить подключение")
            }
        }
        if (warpProfileName == null) {
            OutlinedButton(
                onClick = onOpenWarpSettings,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = OzeroDesktopPalette.Text),
                border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
            ) {
                Text("Настроить WARP")
            }
        } else {
            OutlinedButton(
                onClick = if (warpSnapshot.state == DesktopWarpConnection.State.STOPPED) {
                    onConnectWarp
                } else {
                    onDisconnectWarp
                },
                enabled = !warpSnapshot.operationPending,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = OzeroDesktopPalette.Text),
                border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
            ) {
                Text(
                    when {
                        warpSnapshot.operationPending -> "WARP · обработка…"
                        warpSnapshot.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED ->
                            "Отключить WARP · $warpProfileName"
                        warpSnapshot.state == DesktopWarpConnection.State.FAILED ->
                            "WARP требует очистки"
                        else -> "Подключить WARP · $warpProfileName"
                    },
                )
            }
            warpSnapshot.errorMessage?.let { InfoCard(it) }
        }
    }
}

private enum class DesktopPowerDiscState { Off, Connecting, Connected }

private fun desktopHomeBackdropState(
    singbox: SingboxDesktopConnection.Snapshot,
    warp: DesktopWarpConnection.Snapshot,
    proxy: DesktopProxyConnection.Snapshot,
    byeDpi: DesktopVpnController.State,
): OzeroDesktopBackdropState = when {
    byeDpi == DesktopVpnController.State.ACTIVE_UNVERIFIED ||
        warp.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED ||
        proxy.state == DesktopVpnController.State.ACTIVE_UNVERIFIED ||
        singbox.state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> OzeroDesktopBackdropState.Connected
    byeDpi != DesktopVpnController.State.STOPPED ||
        warp.state != DesktopWarpConnection.State.STOPPED ||
        proxy.state != DesktopVpnController.State.STOPPED ||
        proxy.operationPending ||
        singbox.state != DesktopVpnController.State.STOPPED ||
        singbox.operationPending ||
        warp.operationPending -> OzeroDesktopBackdropState.Connecting
    else -> OzeroDesktopBackdropState.Off
}

private fun DesktopWarpConnection.State.toVpnControllerState(): DesktopVpnController.State = when (this) {
    DesktopWarpConnection.State.STOPPED -> DesktopVpnController.State.STOPPED
    DesktopWarpConnection.State.STARTING -> DesktopVpnController.State.STARTING
    DesktopWarpConnection.State.ACTIVE_UNVERIFIED -> DesktopVpnController.State.ACTIVE_UNVERIFIED
    DesktopWarpConnection.State.STOPPING -> DesktopVpnController.State.STOPPING
    DesktopWarpConnection.State.FAILED -> DesktopVpnController.State.FAILED
}

private fun SingboxDesktopConnection.Snapshot.powerDiscState(): DesktopPowerDiscState = when {
    state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> DesktopPowerDiscState.Connected
    state == DesktopVpnController.State.STARTING || disconnecting || state == DesktopVpnController.State.STOPPING ->
        DesktopPowerDiscState.Connecting
    else -> DesktopPowerDiscState.Off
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

private fun connectionStatusText(snapshot: SingboxDesktopConnection.Snapshot): String = when {
    snapshot.disconnecting -> "Отключение…"
    snapshot.operationPending -> "Подключение…"
    snapshot.state == DesktopVpnController.State.STOPPED -> "Отключено"
    snapshot.state == DesktopVpnController.State.STARTING -> "Подключение…"
    snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Подключено"
    snapshot.state == DesktopVpnController.State.STOPPING -> "Отключение…"
    snapshot.state == DesktopVpnController.State.FAILED -> "Ошибка"
    else -> "Отключено"
}

private fun DesktopVpnController.State.trafficSessionPhase(): DesktopTrafficSessionPhase = when (this) {
    DesktopVpnController.State.ACTIVE_UNVERIFIED -> DesktopTrafficSessionPhase.ACTIVE
    DesktopVpnController.State.STOPPING -> DesktopTrafficSessionPhase.STOPPING
    DesktopVpnController.State.STOPPED -> DesktopTrafficSessionPhase.STOPPED
    DesktopVpnController.State.FAILED -> DesktopTrafficSessionPhase.FAILED
    DesktopVpnController.State.STARTING -> DesktopTrafficSessionPhase.STARTING
}

private const val CONNECTION_STATE_POLL_MS = 250L
private const val TRAFFIC_STATS_CHECKPOINT_MS = 15_000L
private const val SUBSCRIPTION_AUTO_UPDATE_TICK_MS = 60_000L
private const val WARP_COOLDOWN_POLL_MS = 1_000L
private const val MAX_FPTN_TOKEN_BYTES = 2L * 1024 * 1024
private const val DEFAULT_FPTN_SNI_DOMAIN = "ads.x5.ru"
private const val MAX_WARP_PROFILE_BYTES = 65_536
private const val MAX_DESKTOP_WARP_PROFILES = 50
private const val DESKTOP_APP_MODE_PREFERENCE = "app_mode"
private const val DESKTOP_PREFERENCES_NODE = "ru/ozero/desktop"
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

private fun loadDesktopAppMode(): DesktopAppMode = runCatching {
    val savedMode = Preferences.userRoot()
        .node(DESKTOP_PREFERENCES_NODE)
        .get(DESKTOP_APP_MODE_PREFERENCE, DesktopAppMode.SIMPLE.name)
    DesktopAppMode.valueOf(savedMode)
}.getOrDefault(DesktopAppMode.SIMPLE)

private fun saveDesktopAppMode(mode: DesktopAppMode) {
    runCatching {
        Preferences.userRoot()
            .node(DESKTOP_PREFERENCES_NODE)
            .put(DESKTOP_APP_MODE_PREFERENCE, mode.name)
    }
}

@Composable
private fun SettingsPage(
    modifier: Modifier = Modifier,
    appMode: DesktopAppMode,
    onAppModeSelected: (DesktopAppMode) -> Unit,
    onNavigate: (SettingsDestination) -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        DesktopAppModeSection(currentMode = appMode, onSelect = onAppModeSelected)
        Text("Общие", color = OzeroDesktopPalette.Aqua, style = MaterialTheme.typography.titleSmall)
        listOf(SettingsDestination.AutoMode, SettingsDestination.Language).forEach { destination ->
            SettingsMenuItem(destination, onNavigate)
        }
        Text("Настройки движков", color = OzeroDesktopPalette.Aqua, style = MaterialTheme.typography.titleSmall)
        listOf(
            SettingsDestination.ByeDpi,
            SettingsDestination.Fptn,
            SettingsDestination.GfVpn,
            SettingsDestination.Masque,
            SettingsDestination.MasterDns,
            SettingsDestination.Opera,
            SettingsDestination.TelegramWss,
            SettingsDestination.Urnetwork,
            SettingsDestination.Warp,
            SettingsDestination.Singbox,
        ).forEach { destination -> SettingsMenuItem(destination, onNavigate) }
        Text("Данные и диагностика", color = OzeroDesktopPalette.Aqua, style = MaterialTheme.typography.titleSmall)
        listOf(
            SettingsDestination.Logs,
            SettingsDestination.TrafficStats,
            SettingsDestination.Backup,
            SettingsDestination.About,
        ).forEach { destination -> SettingsMenuItem(destination, onNavigate) }
        InfoCard(
            "Для безопасной маршрутизации Opera Proxy закрепите сервер в его настройках. " +
                "Доступность остальных движков зависит от их desktop runtime и конфигурации.",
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
private fun SettingsMenuItem(
    destination: SettingsDestination,
    onNavigate: (SettingsDestination) -> Unit,
) {
    Button(
        onClick = { onNavigate(destination) },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = OzeroDesktopShellPalette.Panel),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(destination.title)
            Text("›", color = OzeroDesktopPalette.Text2)
        }
    }
}

@Composable
private fun SettingsDestinationPage(
    destination: SettingsDestination,
    modifier: Modifier = Modifier,
) {
    val message = when (destination) {
        SettingsDestination.Language ->
            "Интерфейс desktop-версии пока доступен только на русском. Полный выбор языка появится после переноса " +
                "локализации на Windows и Linux."
        SettingsDestination.GfVpn ->
            "gfVPN пока недоступен для подключения в desktop: поставляемый runtime поддерживает только Android, " +
                "а Windows/Linux host API для туннеля отсутствует. Каталог серверов можно просмотреть, " +
                "но выбор не запускает VPN."
        SettingsDestination.TelegramWss -> DESKTOP_TGWSS_BLOCKER_UI
        SettingsDestination.Urnetwork -> if (UrnetworkDesktopHostAdapter.isSupportedPlatform()) {
            "Встроенный URnetwork desktop host runtime доступен на Windows/Linux x64, но сквозная передача " +
                "трафика через удалённую инфраструктуру ещё не проверена. Доступность зависит от условий " +
                "сервиса и учётной записи; перед первым запуском подтвердите условия."
        } else {
            "Встроенный URnetwork desktop host runtime поддерживает только Windows/Linux x64; " +
                "на этой системе он недоступен."
        }
        else ->
            "Экран «${destination.title}» найден в структуре Android-приложения, но его логика и системные действия " +
                "ещё не перенесены в ПК-версию."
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
private fun DesktopLogsScreen(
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
            colors = CardDefaults.cardColors(containerColor = Color(0xFF04091A)),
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
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                            Text(
                                entry.timestamp,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = OzeroDesktopPalette.Text3,
                            )
                            Text(
                                entry.component.take(12),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = OzeroDesktopPalette.Violet,
                            )
                            Text(
                                entry.level.name,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = when (entry.level) {
                                    DesktopLogStore.Level.ERROR -> OzeroDesktopPalette.StateDanger
                                    DesktopLogStore.Level.WARN -> OzeroDesktopPalette.Amber
                                    DesktopLogStore.Level.INFO -> OzeroDesktopPalette.Aqua
                                },
                            )
                            Text(
                                entry.message,
                                modifier = Modifier.weight(1f),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = OzeroDesktopPalette.Text,
                                maxLines = 3,
                            )
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onRefresh) { Text("Обновить") }
            Text(
                "${filteredEntries.size} / ${entries.size}",
                modifier = Modifier.weight(1f),
                color = OzeroDesktopPalette.Text3,
                fontSize = 11.sp,
            )
            TextButton(onClick = {
                onCopy(DesktopLogExport.sanitize(filteredEntries.joinToString("\n") { it.source }))
            }, enabled = filteredEntries.isNotEmpty()) { Text("Копировать") }
            TextButton(onClick = {
                onExport(DesktopLogExport.sanitize(filteredEntries.joinToString("\n", postfix = "\n") { it.source }))
            }, enabled = filteredEntries.isNotEmpty()) { Text("Экспорт") }
            TextButton(onClick = onClear, enabled = entries.isNotEmpty()) {
                Text("Очистить", color = OzeroDesktopPalette.StateDanger)
            }
        }
        actionMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2) }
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
private fun DesktopBackupScreen(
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
        Text("Зашифрованная резервная копия", style = MaterialTheme.typography.titleMedium)
        InfoCard(
            "Копия включает настройки, профили VPN и группы подписок с URL и учётными данными. " +
                "Всё содержимое шифруется паролем. Пароль нельзя восстановить; храните его отдельно от файла.",
        )
        OutlinedButton(onClick = onExport, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(if (busy) "Обработка резервной копии…" else "Создать зашифрованную копию")
        }
        OutlinedButton(onClick = onImport, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text("Восстановить из копии")
        }
        message?.let { InfoCard(it) }
    }
}

@Composable
private fun InfoCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopShellPalette.Panel),
        border = BorderStroke(1.dp, OzeroDesktopShellPalette.GlassEdge),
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
                    colors = listOf(Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = 0.03f)),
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
                    .background(if (isSelected) Color.White.copy(alpha = 0.10f) else Color.Transparent)
                    .clickable { onSelected(tab) }
                    .semantics {
                        role = Role.Tab
                        selected = isSelected
                    }
                    .padding(
                        vertical = OzeroDesktopTokens.DockButtonVerticalPadding * verticalScale,
                        horizontal = 4.dp,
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
                            fontSize = 10.5.sp * verticalScale,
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
