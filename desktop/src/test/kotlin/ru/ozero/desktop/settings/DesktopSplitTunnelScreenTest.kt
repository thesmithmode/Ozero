package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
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
import java.nio.file.Path
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.desktop.vpn.routing.RuleSetFetcher
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.SplitTunnelContentTags

@OptIn(ExperimentalTestApi::class)
class DesktopSplitTunnelScreenTest {
    @TempDir
    lateinit var root: Path

    private fun store() = DesktopRoutingPolicyStore(root.resolve("routing.json"))

    private fun ComposeUiTest.show(
        state: DesktopRoutingEditorState,
        mode: androidx.compose.runtime.MutableState<DesktopSplitTunnelMode> =
            mutableStateOf(DesktopSplitTunnelMode.ALL),
        error: String? = null,
        fontScale: Float = 1f,
    ) {
        val ruleSets = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"),
            null,
            RuleSetFetcher { _, _ -> "SRS".toByteArray() + ByteArray(64) },
            { ru.ozero.desktop.vpn.routing.RuleSetValidator {} },
        ) { Instant.parse("2026-12-14T10:00:00Z") }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = fontScale)) {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 560.dp)) {
                        DesktopRoutingScreen(
                            state = state,
                            availableEngineIds = listOf(
                                "singbox", "opera", "masque", "warp", "fptn", "urnetwork",
                                "byedpi-singbox", "custom-runtime", "warp",
                            ),
                            ruleSets = ruleSets,
                            checker = DesktopRoutingChecker { _, value ->
                                RoutingCheckResult(null, RoutingGroupAction.Auto, listOf(value))
                            },
                            runningProcesses = { emptyList() },
                            selectedMode = mode.value,
                            onModeChange = { mode.value = it },
                            onExport = {},
                            error = error,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `mode descriptions follow the selected mode in a narrow window`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        val mode = mutableStateOf(DesktopSplitTunnelMode.ALL)
        show(state, mode)
        val all = "Правила действуют для всех приложений. Если совпадений нет, используется маршрут по умолчанию."
        val lan = "Локальные и специальные адреса обходят туннель. " +
            "Для остальных действуют правила и маршрут по умолчанию."
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(all)
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "bypass_lan").performClick()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(lan)
        onAllNodesWithText(all).assertCountEquals(0)
        onAllNodesWithText(lan).assertCountEquals(1)
        assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, mode.value)
    }

    @Test
    fun `mouse wheel scrolls the complete routing page`() = runComposeUiTest {
        show(DesktopRoutingEditorState(store(), "Linux"))
        val scroll = onNodeWithTag(DESKTOP_SPLIT_TUNNEL_SCROLL_TAG)
        val initial = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, initial.value())
        scroll.performMouseInput {
            moveTo(center)
            repeat(100) { scroll(1f) }
        }
        val final = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(final.value() > 0f)
        assertEquals(final.maxValue(), final.value(), 0.1f)
        onNodeWithText("Сохранённые изменения правил применятся при следующем подключении.").assertExists()
    }

    @Test
    fun `errors remain accessible at increased font scale`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        state.showMessage("Policy failure")
        show(state, error = "Mode failure", fontScale = 1.8f)
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(
            "Правила действуют для всех приложений. Если совпадений нет, используется маршрут по умолчанию.",
        )
        onNodeWithText("Mode failure").assertExists()
        onNodeWithText("Policy failure").performScrollTo().assertExists()
        runOnIdle { state.showMessage(null) }
        onNodeWithText("Policy failure").assertDoesNotExist()
    }

    @Test
    fun `match modes round trip independently for each group`() = runComposeUiTest {
        val first = RoutingGroup(
            "browser", "Browser", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.com"), ports = listOf(443)),
        )
        val second = first.copy(id = "domains", name = "Domains", matchAll = true)
        store().saveConfig(RoutingConfig(groups = listOf(first, second)))
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        fun edit(id: String) {
            onNode(
                hasText("Изменить") and hasClickAction() and
                    hasAnyAncestor(hasTestTag(DesktopRoutingScreenTags.GROUP + id)),
            )
                .performScrollTo().performClick()
        }
        fun chip(label: String) = onNode(
            hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag(DesktopRoutingScreenTags.EDITOR)),
        )
        edit(first.id)
        chip("Любое условие").assertIsSelected()
        chip("Все типы условий").performScrollTo().performClick()
        chip("Все типы условий").assertIsSelected()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        assertTrue(store().loadConfig().groups[0].matchAll)
        assertTrue(store().loadConfig().groups[1].matchAll)
        edit(second.id)
        chip("Все типы условий").assertIsSelected()
        chip("Любое условие").performScrollTo().performClick()
        chip("Все типы условий").assertIsNotSelected()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        val saved = store().loadConfig().groups
        assertTrue(saved[0].matchAll)
        assertFalse(saved[1].matchAll)
        assertEquals(first.sources, saved[0].sources)
        assertEquals(second.sources, saved[1].sources)
    }

    @Test
    fun `engine choices have unique names and persist the selected id`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        onNodeWithTag(DesktopRoutingScreenTags.FINAL_ACTION + "engine_byedpi-singbox")
            .performScrollTo().performClick()
        assertEquals("byedpi-singbox", store().loadConfig().finalAction.engineId)
        onAllNodesWithText("Движок WARP").assertCountEquals(1)
    }

    @Test
    fun `invalid selector keeps the draft and leaves the saved group unchanged`() = runComposeUiTest {
        val group = RoutingGroup(
            "browser", "Browser", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.com"), ports = listOf(443)),
        )
        store().saveConfig(RoutingConfig(groups = listOf(group)))
        show(DesktopRoutingEditorState(store(), "Linux"))
        onNode(
            hasText("Изменить") and hasClickAction() and
                hasAnyAncestor(hasTestTag(DesktopRoutingScreenTags.GROUP + group.id)),
        )
            .performScrollTo().performClick()
        val domain = onNode(hasSetTextAction() and hasText("Домены (точное совпадение)"))
        val port = onNode(hasSetTextAction() and hasText("Порты (443 или 1000:2000)"))
        port.performScrollTo().performTextReplacement("100001")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        onNodeWithText("Проверьте порт. Допустимы значения от 1 до 65535.").assertExists()
        assertEquals(group, store().loadConfig().groups.single())
        domain.performScrollTo().performTextReplacement(" EXAMPLE.ORG. ")
        port.performScrollTo().performTextReplacement("443")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        val saved = store().loadConfig().groups.single()
        assertEquals(listOf("example.org"), saved.sources.domains)
        assertEquals(listOf(443), saved.sources.ports)
    }
}
