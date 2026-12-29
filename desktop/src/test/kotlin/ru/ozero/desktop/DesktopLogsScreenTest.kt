package ru.ozero.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.settings.LocalDesktopLanguageTag
import ru.ozero.enginescore.RouteLogEvent
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RoutePath
import ru.ozero.enginescore.RouteLogs

@OptIn(ExperimentalTestApi::class)
class DesktopLogsScreenTest {
    @Test
    fun `existing Linux reason follows language changes in the log`() = runComposeUiTest {
        var language by mutableStateOf("ru")
        val reason = DesktopUiText.warpLinuxTunPrerequisite
        setContent {
            OzeroDesktopTheme {
                CompositionLocalProvider(LocalDesktopLanguageTag provides language) {
                    DesktopLogsScreen(
                        modifier = Modifier.size(700.dp, 700.dp),
                        entries = listOf("2026-12-08T10:00:00Z ERROR [Desktop] $reason"),
                        error = null, actionMessage = null, logLocation = "logs/app.log",
                        onRefresh = {}, onClear = {}, onCopy = {}, onExport = {},
                    )
                }
            }
        }
        onNodeWithText("Устройство Linux TUN недоступно.").assertIsDisplayed()
        runOnIdle { language = "en" }
        onNodeWithText("The Linux TUN device is unavailable.").assertIsDisplayed()
        runOnIdle { language = "ru" }
        onNodeWithText("Устройство Linux TUN недоступно.").assertIsDisplayed()
    }

    @Test
    fun `clearing routes removes them from subsequent copy`() = runComposeUiTest {
        RouteLogs.buffer.reset()
        RouteLogs.buffer.record(RouteNetwork.TCP, RoutePath.DIRECT)
        val copied = mutableListOf<String>()
        try {
            setContent {
                OzeroDesktopTheme {
                    DesktopLogsScreen(
                        modifier = Modifier.size(700.dp, 700.dp), entries = emptyList(),
                        error = null, actionMessage = null, logLocation = "logs/app.log",
                        onRefresh = {}, onClear = {}, onCopy = { copied += it }, onExport = {},
                    )
                }
            }
            onNodeWithText("#1 TCP DIRECT").assertIsDisplayed()
            onNodeWithTag("logs_clear_top").performClick()
            onNodeWithText("#1 TCP DIRECT").assertDoesNotExist()
            onNodeWithTag("logs_copy_menu").performClick()
            onNodeWithTag("logs_copy_level_INFO").performClick()
            runOnIdle { assertEquals("", copied.single()) }
        } finally {
            RouteLogs.buffer.reset()
        }
    }

    @Test
    fun `route only events are copied and exported at info but excluded at warn`() = runComposeUiTest {
        val routes = MutableStateFlow(
            listOf(
                RouteLogEvent(1, RouteNetwork.TCP, RoutePath.DIRECT, 0),
                RouteLogEvent(2, RouteNetwork.UDP, RoutePath.PROXY, 1),
            ),
        )
        val copied = mutableListOf<String>()
        val exported = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(700.dp, 700.dp), entries = emptyList(),
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {}, onCopy = { copied += it }, onExport = { exported += it },
                    routeEventFlow = routes,
                )
            }
        }
        onNodeWithTag("logs_copy_menu").performClick()
        onNodeWithTag("logs_copy_level_INFO").performClick()
        onNodeWithTag("logs_export_footer").performClick()
        onNodeWithTag("logs_share_level_INFO").performClick()
        onNodeWithTag("logs_copy_menu").performClick()
        onNodeWithTag("logs_copy_level_WARN").performClick()
        runOnIdle {
            assertTrue(copied[0].contains("#1 TCP DIRECT"))
            assertTrue(copied[0].indexOf("#1 TCP DIRECT") < copied[0].indexOf("#2 UDP PROXY"))
            assertEquals(copied[0] + "\n", exported.single())
            assertEquals("", copied[1])
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [320, 340, 460])
    fun `severity filters remain reachable in narrow windows`(width: Int) = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(width.dp, 640.dp),
                    entries = listOf(
                        "2026-12-08T10:00:00Z WARN [Desktop] retrying",
                        "2026-12-08T10:01:00Z ERROR [Desktop] failed",
                    ),
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {}, onCopy = {}, onExport = {},
                )
            }
        }
        onNodeWithTag("logs_filter_ERROR").assertIsDisplayed().performClick()
        onNodeWithText("retrying").assertDoesNotExist()
        onNodeWithText("failed").assertIsDisplayed()
        onNodeWithTag("logs_filter_WARN").assertIsDisplayed().performClick()
        onNodeWithText("retrying").assertIsDisplayed()
        onNodeWithText("failed").assertIsDisplayed()
    }

    @Test
    fun `severity filters scroll in an extra narrow window`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(120.dp, 640.dp),
                    entries = listOf(
                        "2026-12-08T10:00:00Z WARN [Desktop] retrying",
                        "2026-12-08T10:01:00Z ERROR [Desktop] failed",
                    ),
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {}, onCopy = {}, onExport = {},
                )
            }
        }
        onNodeWithTag("logs_filter_ERROR").performScrollTo().assertIsDisplayed().performClick()
        onNodeWithText("retrying").assertDoesNotExist()
        onNodeWithText("failed").assertExists()
    }

    @Test
    fun `component selection resets after refresh removes it`() = runComposeUiTest {
        var entries by mutableStateOf(
            listOf(
                "2026-12-08T10:00:00Z INFO [WARP] connected",
                "2026-12-08T10:01:00Z ERROR [Desktop] failed",
            ),
        )
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(700.dp, 700.dp), entries = entries,
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {}, onCopy = {}, onExport = {},
                )
            }
        }
        onNode(hasClickAction() and hasText("WARP")).performClick()
        onNodeWithText("connected").assertIsDisplayed()
        onNodeWithText("failed").assertDoesNotExist()
        runOnIdle { entries = listOf("2026-12-08T10:02:00Z WARN [Desktop] restarted") }
        onNodeWithText("restarted").assertIsDisplayed()
    }

    @Test
    fun `menus export severity across components and redact sensitive text`() = runComposeUiTest {
        val copied = mutableListOf<String>()
        val exported = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(700.dp, 700.dp),
                    entries = listOf(
                        "2026-12-08T10:00:00Z INFO [WARP] connected",
                        "2026-12-08T10:01:00Z ERROR [Desktop] token=never-display-this",
                        "2026-12-08T10:02:00Z ERROR [WARP] failed",
                    ),
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = {}, onCopy = { copied += it }, onExport = { exported += it },
                )
            }
        }
        onNode(hasClickAction() and hasText("Desktop")).performClick()
        onNodeWithTag("logs_copy_menu").performClick()
        onNodeWithTag("logs_copy_level_ERROR").performClick()
        onNodeWithTag("logs_export_footer").performClick()
        onNodeWithTag("logs_share_level_ERROR").performClick()
        runOnIdle {
            assertEquals(1, copied.size)
            assertTrue(copied.single().contains("failed"))
            assertFalse(copied.single().contains("connected"))
            assertFalse(copied.single().contains("never-display-this"))
            assertEquals(copied.single() + "\n", exported.single())
        }
    }

    @Test
    fun `clear acts immediately even on an empty log`() = runComposeUiTest {
        var clears = 0
        setContent {
            OzeroDesktopTheme {
                DesktopLogsScreen(
                    modifier = Modifier.size(700.dp, 700.dp), entries = emptyList(),
                    error = null, actionMessage = null, logLocation = "logs/app.log",
                    onRefresh = {}, onClear = { clears++ }, onCopy = {}, onExport = {},
                )
            }
        }
        onNodeWithTag("logs_clear_footer").performClick()
        onNodeWithText("Очистить журнал?").assertDoesNotExist()
        runOnIdle { assertEquals(1, clears) }
    }
}
