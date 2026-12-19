package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.shared.routingui.RoutingPolicyActionKind
import ru.ozero.shared.routingui.RoutingPolicyModel
import ru.ozero.shared.routingui.RoutingPolicyRuleModel
import ru.ozero.shared.routingui.SplitTunnelContentTags

@OptIn(ExperimentalTestApi::class)
class DesktopSplitTunnelScreenTest {
    @Test
    fun `mode descriptions remain visible in a narrow desktop window`() = runComposeUiTest {
        val allDescription = "Правила действуют для всех приложений. " +
            "Если совпадений нет, используется маршрут по умолчанию."
        val bypassLanDescription =
            "Локальные и специальные адреса обходят туннель. " +
                "Для остальных действуют правила и маршрут по умолчанию."
        val selectedMode = mutableStateOf(DesktopSplitTunnelMode.ALL)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 560.dp)) {
                    DesktopSplitTunnelScreen(
                        selectedMode = selectedMode.value,
                        onModeChange = { selectedMode.value = it },
                        routingPolicy = RoutingPolicyModel(),
                        routingMatchModes = emptyMap(),
                        availableEngineIds = listOf("warp"),
                        routingPolicyError = null,
                        onRoutingPolicyChange = {},
                        onRoutingMatchModesChange = {},
                        onImportRoutingPolicy = {},
                        onExportRoutingPolicy = {},
                    )
                }
            }
        }

        onNodeWithText("Режимы разделения трафика").assertDoesNotExist()
        val mode = onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "bypass_lan")
        val description = onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION)
        assertTrue(mode.fetchSemanticsNode().boundsInRoot.bottom <= description.fetchSemanticsNode().boundsInRoot.top)
        onNodeWithText("Движок").assertIsDisplayed()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertExists()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(allDescription)
        onAllNodesWithText(allDescription).assertCountEquals(1)
        onAllNodesWithText(bypassLanDescription).assertCountEquals(0)
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "bypass_lan").performClick()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertExists()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(bypassLanDescription)
        onAllNodesWithText(allDescription).assertCountEquals(0)
        onAllNodesWithText(bypassLanDescription).assertCountEquals(1)
        onNodeWithText("Группы маршрутизации").assertExists()
        onNodeWithText("Движок: Активный движок").performScrollTo().performClick()
        onNodeWithText("Активный движок").assertExists()
    }

    @Test
    fun `mouse wheel scrolls the complete split tunnel page`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 560.dp)) {
                    DesktopSplitTunnelScreen(
                        selectedMode = DesktopSplitTunnelMode.ALL,
                        onModeChange = {},
                        routingPolicy = RoutingPolicyModel(),
                        routingMatchModes = emptyMap(),
                        availableEngineIds = listOf("warp"),
                        routingPolicyError = null,
                        onRoutingPolicyChange = {},
                        onRoutingMatchModesChange = {},
                        onImportRoutingPolicy = {},
                        onExportRoutingPolicy = {},
                    )
                }
            }
        }

        onNodeWithText("Сохранённые изменения правил применятся при следующем подключении.")
            .assertIsNotDisplayed()
        val scrollTag = onNodeWithTag(DESKTOP_SPLIT_TUNNEL_SCROLL_TAG)
        val initialScroll = scrollTag.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, initialScroll.value())
        scrollTag.performMouseInput {
            moveTo(center)
            repeat(100) { scroll(1f) }
        }

        val finalScroll = onNodeWithTag(DESKTOP_SPLIT_TUNNEL_SCROLL_TAG)
            .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(finalScroll.value() > 0f)
        assertEquals(finalScroll.maxValue(), finalScroll.value(), 0.1f)
        onNodeWithText("Сохранённые изменения правил применятся при следующем подключении.")
            .assertExists()
    }

    @Test
    fun `mode description and errors remain readable at increased font scale`() = runComposeUiTest {
        val modeError = "Не удалось применить настройки маршрутизации"
        val screenError = "Проверьте конфигурацию сети"
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 1.8f)) {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 560.dp)) {
                        DesktopSplitTunnelScreen(
                            selectedMode = DesktopSplitTunnelMode.ALL,
                            onModeChange = {},
                            routingPolicy = RoutingPolicyModel(),
                            routingMatchModes = emptyMap(),
                            availableEngineIds = listOf("warp"),
                            routingPolicyError = modeError,
                            onRoutingPolicyChange = {},
                            onRoutingMatchModesChange = {},
                            onImportRoutingPolicy = {},
                            onExportRoutingPolicy = {},
                            error = screenError,
                        )
                    }
                }
            }
        }

        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(
            "Правила действуют для всех приложений. " +
                "Если совпадений нет, используется маршрут по умолчанию.",
        )
        onNodeWithText(modeError).assertExists()
        onNodeWithText(screenError).assertExists()
        onNodeWithText("Группы маршрутизации").assertExists()
        val scrollTag = onNodeWithTag(DESKTOP_SPLIT_TUNNEL_SCROLL_TAG)
        val initialScroll = scrollTag.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, initialScroll.value())
        scrollTag.performMouseInput {
            moveTo(center)
            repeat(100) { scroll(1f) }
        }
        val finalScroll = onNodeWithTag(DESKTOP_SPLIT_TUNNEL_SCROLL_TAG)
            .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(finalScroll.value() > 0f)
        assertEquals(finalScroll.maxValue(), finalScroll.value(), 0.1f)
        onNodeWithText("Движок").performScrollTo().assertIsDisplayed()
        onNodeWithText("Группы маршрутизации").performScrollTo().assertExists()
    }

    @Test
    fun `match mode changes update only the selected routing groups`() = runComposeUiTest {
        val policy = RoutingPolicyModel(
            rules = listOf(
                RoutingPolicyRuleModel(id = "browser", priority = 2, processNames = listOf("browser.exe")),
                RoutingPolicyRuleModel(id = "domains", priority = 1, domains = listOf("example.com")),
            ),
        )
        val matchModes = mutableStateOf(
            mapOf(
                "browser" to DesktopRoutingMatchMode.ANY,
                "domains" to DesktopRoutingMatchMode.ALL,
            ),
        )
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 1000.dp)) {
                    DesktopSplitTunnelScreen(
                        selectedMode = DesktopSplitTunnelMode.ALL,
                        onModeChange = {},
                        routingPolicy = policy,
                        routingMatchModes = matchModes.value,
                        availableEngineIds = listOf("warp"),
                        routingPolicyError = null,
                        onRoutingPolicyChange = {},
                        onRoutingMatchModesChange = { matchModes.value = it },
                        onImportRoutingPolicy = {},
                        onExportRoutingPolicy = {},
                    )
                }
            }
        }

        onNodeWithText("browser:").performScrollTo()
        onAllNodesWithText("AND").assertCountEquals(2)
        onAllNodesWithText("OR").assertCountEquals(2)
        onAllNodesWithText("AND")[0].performClick()
        onAllNodesWithText("OR")[1].performClick()

        assertEquals(
            mapOf(
                "browser" to DesktopRoutingMatchMode.ALL,
                "domains" to DesktopRoutingMatchMode.ANY,
            ),
            matchModes.value,
        )
    }

    @Test
    fun `routing engine choices show desktop names and keep ids unique`() = runComposeUiTest {
        val policy = mutableStateOf(RoutingPolicyModel())
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(900.dp, 1200.dp)) {
                    DesktopSplitTunnelScreen(
                        selectedMode = DesktopSplitTunnelMode.ALL,
                        onModeChange = {},
                        routingPolicy = policy.value,
                        routingMatchModes = emptyMap(),
                        availableEngineIds = listOf(
                            "singbox", "opera", "masque", "masterdns", "warp", "fptn", "urnetwork",
                            "byedpi-singbox", "custom-runtime", "warp",
                        ),
                        routingPolicyError = null,
                        onRoutingPolicyChange = { policy.value = it },
                        onRoutingMatchModesChange = {},
                        onImportRoutingPolicy = {},
                        onExportRoutingPolicy = {},
                    )
                }
            }
        }

        onNodeWithText("Движок: Активный движок").performScrollTo().performClick()
        listOf(
            "Sing-box", "Opera", "MASQUE", "MasterDNS", "WARP", "FPTN", "URnetwork",
            "ByeDPI → Sing-box", "custom-runtime",
        ).forEach { label -> onNodeWithText(label).assertExists() }
        onAllNodesWithText("WARP").assertCountEquals(1)
        onNodeWithText("ByeDPI → Sing-box").performClick()

        assertEquals("byedpi-singbox", policy.value.defaultAction.engineId)
        onNodeWithText("Движок: ByeDPI → Sing-box").assertExists()
    }

    @Test
    fun `rule editor preserves valid selectors while drafts are invalid and accepts bounded priority`() =
        runComposeUiTest {
            val policy = mutableStateOf(
                RoutingPolicyModel(
                    rules = listOf(
                        RoutingPolicyRuleModel(
                            id = "browser",
                            priority = 5,
                            domains = listOf("example.com"),
                        ),
                    ),
                ),
            )
            var policyChanges = 0
            setContent {
                OzeroDesktopTheme {
                    Box(Modifier.size(700.dp, 1100.dp)) {
                        DesktopSplitTunnelScreen(
                            selectedMode = DesktopSplitTunnelMode.ALL,
                            onModeChange = {},
                            routingPolicy = policy.value,
                            routingMatchModes = emptyMap(),
                            availableEngineIds = listOf("warp"),
                            routingPolicyError = null,
                            onRoutingPolicyChange = {
                                policyChanges++
                                policy.value = it
                            },
                            onRoutingMatchModesChange = {},
                            onImportRoutingPolicy = {},
                            onExportRoutingPolicy = {},
                        )
                    }
                }
            }

            onNodeWithText("Домены, по одному в строке").performScrollTo()
            onNode(hasSetTextAction() and hasText("example.com")).performTextReplacement("")
            assertEquals(listOf("example.com"), policy.value.rules.single().domains)
            assertEquals(0, policyChanges)

            onNodeWithText("Домены, по одному в строке").performTextReplacement(" EXAMPLE.ORG. ")
            assertEquals(listOf("example.org"), policy.value.rules.single().domains)
            assertEquals(1, policyChanges)

            onNode(hasSetTextAction() and hasText("5")).performTextReplacement("100001")
            assertEquals(5, policy.value.rules.single().priority)
            onNode(hasSetTextAction() and hasText("100001")).performTextReplacement("100000")
            assertEquals(100_000, policy.value.rules.single().priority)
            assertEquals(2, policyChanges)

            onAllNodesWithText("Блокировать")[0].performScrollTo().performClick()
            assertEquals(RoutingPolicyActionKind.BLOCK, policy.value.defaultAction.kind)
            onAllNodesWithText("Движок")[0].performClick()
            assertEquals(RoutingPolicyActionKind.ENGINE, policy.value.defaultAction.kind)
        }
}
