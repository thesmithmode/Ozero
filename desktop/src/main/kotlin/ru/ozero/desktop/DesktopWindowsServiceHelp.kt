package ru.ozero.desktop

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.sun.jna.Pointer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

internal const val OZERO_RELEASES_URL = "https://github.com/thesmithmode/Ozero/releases"

internal val LocalWindowsNetworkServiceHelp = staticCompositionLocalOf<() -> Unit> { {} }

/** SCM is consulted only after the existing authenticated health check has failed. */
internal enum class WindowsServiceProblem { MISSING, STOPPED, PAUSED, STARTING, UNREACHABLE, UNKNOWN }

internal data class WindowsServiceHelpOverrides(
    val isWindows: Boolean,
    val inspect: () -> WindowsServiceProblem,
)

internal fun inspectWindowsServiceProblem(
    api: WindowsNetworkBrokerClient.Api = WindowsNetworkBrokerClient.Api(),
): WindowsServiceProblem {
    var manager: Pointer? = null
    var service: Pointer? = null
    try {
        manager = api.openServiceManager { }
        try {
            service = api.openBrokerService(manager) { }
        } catch (failure: IllegalStateException) {
            return if (failure.message?.contains("(Win32 error 1060)") == true) {
                WindowsServiceProblem.MISSING
            } else {
                WindowsServiceProblem.UNKNOWN
            }
        }
        return when (api.queryBrokerStatus(service) { }.currentState) {
            1 -> WindowsServiceProblem.STOPPED
            2, 3, 5, 6 -> WindowsServiceProblem.STARTING
            7 -> WindowsServiceProblem.PAUSED
            4 -> WindowsServiceProblem.UNREACHABLE
            else -> WindowsServiceProblem.UNKNOWN
        }
    } catch (_: Exception) {
        return WindowsServiceProblem.UNKNOWN
    } catch (_: LinkageError) {
        return WindowsServiceProblem.UNKNOWN
    } finally {
        service?.let { runCatching { api.closeServiceHandle(it) } }
        manager?.let { runCatching { api.closeServiceHandle(it) } }
    }
}

/** Keep a stuck native SCM call off the UI thread and allow at most one outstanding call. */
internal class WindowsServiceDiagnosticWorker(
    private val query: () -> WindowsServiceProblem = { inspectWindowsServiceProblem() },
    private val timeoutMillis: Long = 4_000,
) {
    private val active = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-windows-service-diagnostic").apply { isDaemon = true }
    }

    fun inspect(): WindowsServiceProblem {
        if (!active.compareAndSet(false, true)) return WindowsServiceProblem.UNKNOWN
        val future = try {
            executor.submit<WindowsServiceProblem> {
                try {
                    query()
                } finally {
                    active.set(false)
                }
            }
        } catch (_: Exception) {
            active.set(false)
            return WindowsServiceProblem.UNKNOWN
        }
        return try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            WindowsServiceProblem.UNKNOWN
        } catch (_: Exception) {
            WindowsServiceProblem.UNKNOWN
        }
    }
}

private val windowsServiceDiagnosticWorker = WindowsServiceDiagnosticWorker()

@Composable
internal fun WindowsNetworkServiceHelpHost(
    support: DesktopWarpRuntimeSupport,
    languageTag: String,
    onRetry: () -> Unit,
    isWindows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
    autoNotify: Boolean = true,
    inspect: () -> WindowsServiceProblem = windowsServiceDiagnosticWorker::inspect,
    overrides: WindowsServiceHelpOverrides? = null,
    content: @Composable () -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    var automaticallyShown by remember { mutableStateOf(false) }
    val unavailable = support.platform == DesktopWarpPlatform.WINDOWS_X64 &&
        DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE in support.missingRequirements
    val helpIsWindows = overrides?.isWindows ?: isWindows
    val shouldNotify = helpIsWindows && autoNotify && unavailable
    LaunchedEffect(shouldNotify) {
        if (shouldNotify && !automaticallyShown) {
            automaticallyShown = true
            visible = true
        }
    }
    CompositionLocalProvider(LocalWindowsNetworkServiceHelp provides { visible = true }) {
        content()
    }
    if (helpIsWindows && visible) {
        val problem by produceState<WindowsServiceProblem?>(null, unavailable, support.state) {
            value = if (unavailable) withContext(Dispatchers.IO) { (overrides?.inspect ?: inspect)() } else null
        }
        OzeroDesktopTheme(languageTag = languageTag) {
            WindowsNetworkServiceHelpDialog(
                support = support,
                problem = problem,
                onRetry = onRetry,
                onDismiss = { visible = false },
            )
        }
    }
}

@Composable
internal fun WindowsNetworkServiceHelpDialog(
    support: DesktopWarpRuntimeSupport,
    problem: WindowsServiceProblem?,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    var linkFailed by remember { mutableStateOf(false) }
    val checking = support.state == DesktopWarpRuntimeState.CHECKING
    val status = windowsServiceStatusText(support, problem)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(desktopString("desktop_windows_service_title")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(status)
                if (DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT in support.missingRequirements ||
                    DesktopWarpSupport.WINDOWS_SERVICE_CHECK_BUSY in support.missingRequirements
                ) {
                    Text(
                        desktopString("desktop_windows_service_timeout"),
                    )
                }
                Spacer(Modifier.height(12.dp))
                if (!checking &&
                    support.platform == DesktopWarpPlatform.WINDOWS_X64 &&
                    DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE !in support.missingRequirements
                ) {
                    Text(desktopString("desktop_windows_service_return"))
                } else {
                    Text(desktopString("desktop_windows_service_instructions"))
                }
                TextButton(
                    onClick = { linkFailed = runCatching { uriHandler.openUri(OZERO_RELEASES_URL) }.isFailure },
                ) {
                    Text(desktopString("desktop_windows_service_releases"))
                }
                if (linkFailed) {
                    Text(
                        desktopString("desktop_windows_service_browser_failed"),
                    )
                    SelectionContainer { Text(OZERO_RELEASES_URL) }
                }
            }
        },
        confirmButton = {
            Button(onClick = onRetry, enabled = !checking && support.platform == DesktopWarpPlatform.WINDOWS_X64) {
                Text(desktopString("desktop_windows_service_retry"))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(desktopString("warp_info_close")) } },
    )
}

@Composable
private fun windowsServiceStatusText(
    support: DesktopWarpRuntimeSupport,
    problem: WindowsServiceProblem?,
): String = when {
    support.state == DesktopWarpRuntimeState.CHECKING ->
        desktopString("desktop_windows_service_status_checking")
    support.platform != DesktopWarpPlatform.WINDOWS_X64 ->
        desktopString("desktop_windows_service_status_platform")
    DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE !in support.missingRequirements ->
        desktopString("desktop_windows_service_status_ready")
    problem == null -> desktopString("desktop_windows_service_status_inspecting")
    problem == WindowsServiceProblem.MISSING ->
        desktopString("desktop_windows_service_status_missing")
    problem == WindowsServiceProblem.STOPPED ->
        desktopString("desktop_windows_service_status_stopped")
    problem == WindowsServiceProblem.PAUSED ->
        desktopString("desktop_windows_service_status_paused")
    problem == WindowsServiceProblem.STARTING ->
        desktopString("desktop_windows_service_status_starting")
    problem == WindowsServiceProblem.UNREACHABLE -> desktopString("desktop_windows_service_status_unreachable")
    else -> desktopString("desktop_windows_service_status_unknown")
}
