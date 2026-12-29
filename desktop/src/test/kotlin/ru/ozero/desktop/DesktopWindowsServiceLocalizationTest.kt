package ru.ozero.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport
import ru.ozero.desktop.settings.DesktopStrings

@OptIn(ExperimentalTestApi::class)
class DesktopWindowsServiceLocalizationTest {
    private val statuses = mapOf(
        null to "desktop_windows_service_status_inspecting",
        WindowsServiceProblem.MISSING to "desktop_windows_service_status_missing",
        WindowsServiceProblem.STOPPED to "desktop_windows_service_status_stopped",
        WindowsServiceProblem.PAUSED to "desktop_windows_service_status_paused",
        WindowsServiceProblem.STARTING to "desktop_windows_service_status_starting",
        WindowsServiceProblem.UNREACHABLE to "desktop_windows_service_status_unreachable",
        WindowsServiceProblem.UNKNOWN to "desktop_windows_service_status_unknown",
    )

    @Test
    fun `service dialog renders each localized status and guidance`() = runComposeUiTest {
        val language = mutableStateOf("ru")
        val problem = mutableStateOf<WindowsServiceProblem?>(null)
        val support = mutableStateOf(
            DesktopWarpRuntimeSupport(
                state = DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY,
                platform = DesktopWarpPlatform.WINDOWS_X64,
                missingRequirements = listOf(
                    DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE,
                    DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT,
                ),
                connectionUnavailableReason = "",
            ),
        )
        setContent {
            CompositionLocalProvider(
                LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) {
                        error("No browser")
                    }
                },
            ) {
                OzeroDesktopTheme(languageTag = language.value) {
                    WindowsNetworkServiceHelpDialog(support.value, problem.value, {}, {})
                }
            }
        }
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            runOnIdle { language.value = tag }
            listOf(
                "desktop_windows_service_title",
                "desktop_windows_service_timeout",
                "desktop_windows_service_instructions",
                "desktop_windows_service_releases",
                "desktop_windows_service_retry",
                "warp_info_close",
            ).forEach { key ->
                onNodeWithText(DesktopStrings.getExact(key, tag)).assertExists()
            }
            onNodeWithText(DesktopStrings.getExact("desktop_windows_service_releases", tag))
                .performScrollTo().performClick()
            onNodeWithText(DesktopStrings.getExact("desktop_windows_service_browser_failed", tag)).assertExists()
            onNodeWithText(OZERO_RELEASES_URL).assertExists()
            statuses.forEach { (state, key) ->
                runOnIdle { problem.value = state }
                onNodeWithText(DesktopStrings.getExact(key, tag)).assertExists()
            }
            runOnIdle { support.value = support.value.copy(state = DesktopWarpRuntimeState.CHECKING) }
            onNodeWithText(DesktopStrings.getExact("desktop_windows_service_status_checking", tag)).assertExists()
            runOnIdle {
                support.value = support.value.copy(
                    state = DesktopWarpRuntimeState.CONNECT_READY,
                    missingRequirements = emptyList(),
                )
            }
            onNodeWithText(DesktopStrings.getExact("desktop_windows_service_status_ready", tag)).assertExists()
            onNodeWithText(DesktopStrings.getExact("desktop_windows_service_return", tag)).assertExists()
            runOnIdle { support.value = support.value.copy(platform = DesktopWarpPlatform.LINUX_X64) }
            onNodeWithText(DesktopStrings.getExact("desktop_windows_service_status_platform", tag)).assertExists()
            runOnIdle {
                support.value = support.value.copy(
                    platform = DesktopWarpPlatform.WINDOWS_X64,
                    state = DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY,
                    missingRequirements = listOf(
                        DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE,
                        DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT,
                    ),
                )
            }
        }
    }
}
