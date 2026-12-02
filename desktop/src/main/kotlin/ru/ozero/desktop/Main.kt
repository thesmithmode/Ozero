Warning: truncated output (original token count: 57162)
Total output lines: 4154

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import ru.ozero.desktop.engines.byedpi.startStandaloneByeDpi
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
import ru.ozero.desktop.settings.DesktopEngineOption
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
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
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
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopColorMode
import ru.ozero.desktop.settings.DesktopColorModeSettingsScreen
import ru.ozero.desktop.settings.DesktopPreferencesStore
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

internal enum class DesktopAppMode(
    val title: String,
    val hint: String,
) {
    SIMPLE("Простой", "Главная, разделение трафика и настройки."),
    EXPERT("Экспертный", "Добавляет пункт «Параметры» в нижнюю навигацию."),
}

private enum class SettingsDestination(val title: String) {
    AutoMode("Автоматический режим"),
    Language("Язык"),
    Appearance("Внешний вид"),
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
    DesktopApplicationExceptionLogging.installDefaultUncaughtExceptionHandler()
    if (args.contentEquals(arrayOf("--linux-package-smoke"))) {
        DesktopLinuxPackageSmoke.run(installedPackageSmoke = true)
        return
    }
    if (args.contentEquals(arrayOf("--windows-package-smoke"))) {
        DesktopWindowsPackageSmoke.run()
        return
    }
    if (args.contentEquals(arrayOf("--windows-network-service"))) {
        ru.ozero.desktop.vpn.windows.service.WindowsNetworkServiceHost.run()
        return
    }
    if (args.contentEquals(arrayOf("--windows-network-service-healthcheck"))) {
        ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient.shared.healthCheck()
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
    var routingPolicyValid by remember(routingPolicyStore) { mutableStateOf(loadedRoutingPolicy.isSuccess) }…47162 tokens truncated…sted, never the profile JSON or credentials.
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
        listOf(SettingsDestination.AutoMode, SettingsDestination.Language, SettingsDestination.Appearance)
            .forEach { destination ->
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
        colors = ButtonDefaults.buttonColors(
            containerColor = OzeroDesktopShellPalette.ShellPanel,
            contentColor = OzeroDesktopPalette.Text,
        ),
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
