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
                russian = languageTag == "ru",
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
    russian: Boolean,
) {
    val uriHandler = LocalUriHandler.current
    var linkFailed by remember { mutableStateOf(false) }
    val checking = support.state == DesktopWarpRuntimeState.CHECKING
    val status = windowsServiceStatusText(support, problem, russian)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (russian) "Сетевая служба Windows" else "Windows network service") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(status)
                if (DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT in support.missingRequirements ||
                    DesktopWarpSupport.WINDOWS_SERVICE_CHECK_BUSY in support.missingRequirements
                ) {
                    Text(
                        text(
                            russian,
                            "Проверка не завершилась вовремя. Если она ещё выполняется, подождите перед повтором.",
                            "The check timed out. If it is still running, wait before trying again.",
                        ),
                    )
                }
                Spacer(Modifier.height(12.dp))
                if (!checking &&
                    support.platform == DesktopWarpPlatform.WINDOWS_X64 &&
                    DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE !in support.missingRequirements
                ) {
                    Text(text(russian, "Можно вернуться к подключению.", "You can return to your connection."))
                } else {
                    Text(windowsServiceInstructions(russian))
                }
                TextButton(
                    onClick = { linkFailed = runCatching { uriHandler.openUri(OZERO_RELEASES_URL) }.isFailure },
                ) {
                    Text(if (russian) "Официальные релизы Ozero" else "Official Ozero releases")
                }
                if (linkFailed) {
                    Text(
                        text(
                            russian,
                            "Не удалось открыть браузер. Скопируйте адрес:",
                            "Could not open the browser. Copy this address:",
                        ),
                    )
                    SelectionContainer { Text(OZERO_RELEASES_URL) }
                }
            }
        },
        confirmButton = {
            Button(onClick = onRetry, enabled = !checking && support.platform == DesktopWarpPlatform.WINDOWS_X64) {
                Text(if (russian) "Проверить снова" else "Check again")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (russian) "Закрыть" else "Close") } },
    )
}

private fun windowsServiceStatusText(
    support: DesktopWarpRuntimeSupport,
    problem: WindowsServiceProblem?,
    russian: Boolean,
): String = when {
    support.state == DesktopWarpRuntimeState.CHECKING ->
        text(russian, "Проверяем службу…", "Checking the service…")
    support.platform != DesktopWarpPlatform.WINDOWS_X64 ->
        text(russian, "Проверка службы для этой платформы недоступна.", "Service check unavailable on this platform.")
    DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE !in support.missingRequirements ->
        text(russian, "Служба отвечает на проверку Ozero.", "The service passed Ozero's health check.")
    problem == null -> text(russian, "Уточняем состояние службы…", "Checking the Windows service status…")
    problem == WindowsServiceProblem.MISSING ->
        text(russian, "Сетевая служба Ozero не установлена.", "The Ozero network service is not installed.")
    problem == WindowsServiceProblem.STOPPED ->
        text(russian, "Сетевая служба Ozero остановлена.", "The Ozero network service is stopped.")
    problem == WindowsServiceProblem.PAUSED ->
        text(russian, "Сетевая служба Ozero приостановлена.", "The Ozero network service is paused.")
    problem == WindowsServiceProblem.STARTING ->
        text(russian, "Служба меняет состояние. Подождите и повторите проверку.", "Wait and check the service again.")
    problem == WindowsServiceProblem.UNREACHABLE -> text(
        russian,
        "Служба запущена, но Ozero не удалось проверить соединение с ней.",
        "The service is running, but Ozero could not verify its connection.",
    )
    else -> text(russian, "Не удалось определить состояние службы Windows.", "The Windows service status is unknown.")
}

private fun windowsServiceInstructions(russian: Boolean): String = if (russian) {
    "Для VPN нужна установленная сетевая служба. В «Службах» Windows проверьте Ozero Network Broker. " +
        "Откройте официальные релизы Ozero и найдите сборку с подписанной службой. " +
        "Обычный установщик может её не содержать; если пакета нет, обратитесь к разработчику. " +
        "После установки или запуска службы вернитесь сюда и повторите проверку."
} else {
    "VPN requires the installed network service. Check Ozero Network Broker in Windows Services. " +
        "Visit the official Ozero releases and look for a build with the signed service. " +
        "The regular installer may not contain it; contact the developer if no suitable package is available. " +
        "After installing or starting the service, return here and check again."
}

private fun text(russian: Boolean, ru: String, en: String): String = if (russian) ru else en
