package ru.ozero.desktop

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import com.sun.jna.Pointer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.desktop.settings.DesktopAboutScreen
import ru.ozero.desktop.vpn.windows.service.WindowsBrokerServiceStatus
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

@OptIn(ExperimentalTestApi::class)
class DesktopWindowsServiceHelpTest {
    private fun support(serviceUnavailable: Boolean) = DesktopWarpRuntimeSupport(
        state = if (serviceUnavailable) {
            DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY
        } else {
            DesktopWarpRuntimeState.CONNECT_READY
        },
        platform = DesktopWarpPlatform.WINDOWS_X64,
        missingRequirements = if (serviceUnavailable) {
            listOf(DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE)
        } else {
            emptyList()
        },
        connectionUnavailableReason = "",
    )

    @Test
    fun `missing service help opens the official releases and retries the existing health check`() = runComposeUiTest {
        var runtime by mutableStateOf(support(true))
        var retryCount = 0
        var opened = ""
        setContent {
            CompositionLocalProvider(
                LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) {
                        opened = uri
                    }
                }
            ) {
                WindowsNetworkServiceHelpHost(
                    support = runtime,
                    languageTag = "ru",
                    isWindows = true,
                    inspect = { WindowsServiceProblem.MISSING },
                    onRetry = {
                        retryCount++
                        runtime = support(false)
                    },
                ) {
                    val open = LocalWindowsNetworkServiceHelp.current
                    TextButton(onClick = open) { Text("Помощь по службе") }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithText("Сетевая служба Ozero не установлена.").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Сетевая служба Ozero не установлена.").assertIsDisplayed()
        onNodeWithText("Официальные релизы Ozero").performScrollTo().performClick()
        assertEquals(OZERO_RELEASES_URL, opened)
        onNodeWithText("Проверить снова").performClick()
        assertEquals(1, retryCount)
        onNodeWithText("Служба отвечает на проверку Ozero.").assertIsDisplayed()
        onNodeWithText("Закрыть").performClick()
        onNodeWithText("Помощь по службе").performClick()
        onNodeWithText("Служба отвечает на проверку Ozero.").assertIsDisplayed()
    }

    @Test
    fun `timeout guidance preserves the separately observed service status`() = runComposeUiTest {
        val timedOut = support(true).copy(
            missingRequirements = listOf(
                DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE,
                DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT,
            ),
        )
        setContent {
            OzeroDesktopTheme {
                WindowsNetworkServiceHelpDialog(
                    support = timedOut,
                    problem = WindowsServiceProblem.STOPPED,
                    onRetry = {},
                    onDismiss = {},
                    russian = true,
                )
            }
        }
        onNodeWithText("Сетевая служба Ozero остановлена.").assertExists()
        onNodeWithText("Проверка не завершилась вовремя.", substring = true).assertExists()
    }

    @Test
    fun `release address remains selectable if the browser cannot open`() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(
                LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) {
                        error("No browser")
                    }
                }
            ) {
                OzeroDesktopTheme {
                    WindowsNetworkServiceHelpDialog(
                        support = support(true),
                        problem = WindowsServiceProblem.MISSING,
                        onRetry = {},
                        onDismiss = {},
                        russian = true,
                    )
                }
            }
        }
        onNodeWithText("Официальные релизы Ozero").performScrollTo().performClick()
        onNodeWithText("Не удалось открыть браузер. Скопируйте адрес:").assertExists()
        onNodeWithText(OZERO_RELEASES_URL).assertExists()
    }

    @Test
    fun `Windows help appears automatically on a service failure without a manual About entry`() = runComposeUiTest {
        var runtime by mutableStateOf(support(false))
        setContent {
            WindowsNetworkServiceHelpHost(
                support = runtime,
                languageTag = "ru",
                isWindows = true,
                inspect = { WindowsServiceProblem.MISSING },
                onRetry = { runtime = support(false) },
            ) {
                OzeroDesktopTheme { DesktopAboutScreen() }
            }
        }
        onNodeWithText("Сетевая служба Windows").assertDoesNotExist()
        runOnIdle { runtime = support(true) }
        onNodeWithText("Сетевая служба Windows").assertIsDisplayed()
        onNodeWithText("Проверить снова").performClick()
        onNodeWithText("Служба отвечает на проверку Ozero.").assertIsDisplayed()
        onNodeWithText("Закрыть").performClick()
        onNodeWithText("Сетевая служба Windows").assertDoesNotExist()
        onNodeWithText("Telegram-канал Ozero").assertIsDisplayed()
    }

    @Test
    fun `SCM inspection distinguishes missing stopped paused and an unverifiable running service`() {
        val cases = mapOf(
            1 to WindowsServiceProblem.STOPPED,
            2 to WindowsServiceProblem.STARTING,
            4 to WindowsServiceProblem.UNREACHABLE,
            7 to WindowsServiceProblem.PAUSED,
            99 to WindowsServiceProblem.UNKNOWN,
        )
        for ((state, expected) in cases) {
            val api = FakeStatusApi(state)
            assertEquals(expected, inspectWindowsServiceProblem(api))
            assertEquals(2, api.closed)
        }
        val missing = FakeStatusApi(0, "Could not query installed network service (Win32 error 1060)")
        assertEquals(WindowsServiceProblem.MISSING, inspectWindowsServiceProblem(missing))
        assertEquals(1, missing.closed)
        val denied = FakeStatusApi(0, "Could not query installed network service (Win32 error 5)")
        assertEquals(WindowsServiceProblem.UNKNOWN, inspectWindowsServiceProblem(denied))
        assertEquals(1, denied.closed)
    }

    @Test
    fun `a stuck SCM check is bounded and cannot create more diagnostic workers`() {
        val calls = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = WindowsServiceDiagnosticWorker(
            timeoutMillis = 1_000,
            query = {
                calls.incrementAndGet()
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                WindowsServiceProblem.STOPPED
            },
        )
        try {
            assertEquals(WindowsServiceProblem.UNKNOWN, worker.inspect())
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertEquals(WindowsServiceProblem.UNKNOWN, worker.inspect())
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
        }
    }

    private class FakeStatusApi(
        private val state: Int,
        private val failure: String? = null,
    ) : WindowsNetworkBrokerClient.Api() {
        var closed = 0
        override fun openServiceManager(onStage: (String) -> Unit): Pointer = Pointer(0x11)
        override fun openBrokerService(manager: Pointer?, onStage: (String) -> Unit): Pointer {
            failure?.let { throw IllegalStateException(it) }
            return Pointer(0x22)
        }
        override fun queryBrokerStatus(service: Pointer?, onStage: (String) -> Unit): WindowsBrokerServiceStatus =
            WindowsBrokerServiceStatus().apply { currentState = state }
        override fun closeServiceHandle(handle: Pointer) {
            closed++
        }
    }
}
