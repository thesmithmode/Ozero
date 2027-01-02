package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Path
import javax.imageio.ImageIO
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopHeader
import ru.ozero.desktop.DesktopTab
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.desktopScreenTitle
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.shared.routing.RoutingPolicyDefaults
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@OptIn(ExperimentalTestApi::class)
class DesktopRoutingNarrowLayoutTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `locked defaults keep one disabled provider selector with its saved choice`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Column {
                    RoutingPolicyDefaults(
                        config = RoutingConfig(dnsProvider = DnsProvider.GOOGLE),
                        engines = emptyList(),
                        directAllowed = true,
                        actionLabel = { it.kind.name },
                        privateLabel = "LAN",
                        onFinalAction = {},
                        onDnsProvider = { error("Disabled provider changed") },
                        onPrivateDirect = {},
                        enabled = false,
                        languageTag = "en",
                    )
                }
            }
        }
        onNodeWithText("DNS provider").assertExists()
        onNodeWithTag("routing_dns_provider_engine").assertIsNotEnabled()
        onNodeWithTag("routing_dns_provider_google").assertIsSelected().assertIsNotEnabled()
    }

    @Test
    fun `group actions leave room for names and opening editor scrolls into view`() = runComposeUiTest {
        val store = DesktopRoutingPolicyStore(root.resolve("policy.json"))
        val groups = (1..8).map {
            RoutingGroup(
                "group$it", "Длинное название группы $it", true, RoutingGroupAction.Direct,
                RoutingGroupSources(domains = listOf("example.org")),
            )
        }
        store.saveConfig(RoutingConfig(groups = groups))
        val state = DesktopRoutingEditorState(store, "Linux")
        var opened = 0
        val preset = ru.ozero.enginewarp.DnsPresets.ALL.first()
        val engines = mutableStateOf(emptyList<String>())
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                Surface(
                    modifier = Modifier.size(360.dp, 700.dp).testTag("routing_360_capture"),
                    color = OzeroDesktopPalette.Bg0,
                ) {
                    Column(Modifier.fillMaxSize()) {
                        DesktopHeader(desktopScreenTitle(DesktopTab.SplitTunnel, null), onBack = {})
                        DesktopRoutingScreen(
                            state, engines.value, DesktopRuleSetStore(root.resolve("ozero/rulesets")),
                            DesktopRoutingChecker { _, _ -> error("Unexpected check") },
                            { emptyList() }, DesktopSplitTunnelMode.ALL, {}, {},
                            modifier = Modifier.weight(1f),
                            dnsPresetId = preset.id,
                            onOpenDns = { opened++ },
                        )
                    }
                }
            }
        }
        captureDomainRules()
        runOnIdle { engines.value = listOf("warp") }
        onNodeWithText("Движок WARP").assertIsDisplayed()
        onNodeWithText("DNS для TUN").performScrollTo().performClick()
        assertEquals(1, opened)
        onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick().assertIsSelected()
        onNodeWithText("DNS для TUN").assertDoesNotExist()
        onNodeWithTag("routing_dns_provider_engine").performScrollTo().performClick().assertIsSelected()
        onNodeWithText("DNS для TUN").assertExists()
        onNodeWithTag("routing_preset_russia").performScrollTo()
        val previewTop = onNodeWithTag(DesktopRoutingScreenTags.CHECK_INPUT).getUnclippedBoundsInRoot().top
        val presetTop = onNodeWithTag("routing_preset_russia").getUnclippedBoundsInRoot().top
        assertTrue(previewTop < presetTop, "The rule preview must precede the presets")
        onNodeWithText(groups.first().name).performScrollTo()
        val name = onNodeWithText(groups.first().name).fetchSemanticsNode().boundsInRoot
        assertTrue(name.width > 100, "Group name needs usable width")
        val firstGroup = hasTestTag(DesktopRoutingScreenTags.GROUP + groups.first().id)
        val editFirst = onNode(hasText("Редактировать") and hasAnyAncestor(firstGroup))
        editFirst.performScrollTo().performClick()
        mainClock.advanceTimeBy(2_000)
        onNode(hasSetTextAction() and hasText(groups.first().name)).assertIsDisplayed()
        onNodeWithText("Значения одного типа", substring = true).assertDoesNotExist()
        onNodeWithText("Прямой DNS применяется", substring = true).assertDoesNotExist()
        onNodeWithTag("routing_dns_mode_auto").performScrollTo().assertIsSelected()
        onNodeWithTag("routing_dns_mode_direct").performScrollTo().performClick().assertIsSelected()
        onNodeWithTag("routing_dns_mode_tunnel").performScrollTo().performClick().assertIsSelected()
        editFirst.performScrollTo().performClick()
        mainClock.advanceTimeBy(2_000)
        onNode(hasSetTextAction() and hasText(groups.first().name)).assertIsDisplayed()
    }

    private fun ComposeUiTest.captureDomainRules() {
        onNodeWithText("Маршрутизация и DNS").assertIsDisplayed()
        onNodeWithText("Проверить правило").assertIsDisplayed()
        onNodeWithText("Движок WARP").assertDoesNotExist()
        onNodeWithText("Домен, например example.org").assertIsDisplayed()
        val viewport = onNodeWithTag("routing_360_capture").assertIsDisplayed()
        val viewportBounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, viewportBounds.right - viewportBounds.left)
        onNodeWithText("Проверка условий и порядка групп", substring = true).assertDoesNotExist()
        onNodeWithText("Маршрутизация").assertDoesNotExist()
        onNodeWithTag("routing_dns_provider_engine").assertIsSelected()
        onNodeWithText("DNS-провайдер").assertExists()
        val image = viewport.captureToImage()
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        assertTrue(pixels.any { it != pixels.first() }, "Blank routing viewport")
        val output = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB)
        output.setRGB(0, 0, image.width, image.height, pixels, 0, image.width)
        val directory = File("build/reports/ui-screens")
        directory.mkdirs()
        assertTrue(ImageIO.write(output, "png", directory.resolve("routing-360.png")))
    }

    @Test
    fun `preview identifies process inputs only for active process rules`() = runComposeUiTest {
        val store = DesktopRoutingPolicyStore(root.resolve("policy.json"))
        val state = DesktopRoutingEditorState(store, "Linux")
        val process = RoutingGroup(
            "app", "Приложение", true, RoutingGroupAction.Block,
            RoutingGroupSources(processNames = listOf("client")),
        )
        setContent {
            OzeroDesktopTheme(languageTag = "ru") {
                DesktopRoutingScreen(
                    state, emptyList(), DesktopRuleSetStore(root.resolve("ozero/rulesets")),
                    DesktopRoutingChecker { _, _ -> error("Unexpected check") },
                    { emptyList() }, DesktopSplitTunnelMode.ALL, {}, {},
                )
            }
        }
        val path = process.copy(sources = RoutingGroupSources(processPaths = listOf("/opt/client")))
        listOf(process, path).forEach { group ->
            runOnIdle { state.displayRestoredConfig(RoutingConfig(groups = listOf(group))) }
            onNodeWithText("Проверить домен или процесс").assertExists()
            onNodeWithText("Домен, имя процесса или путь").assertExists()
        }
        runOnIdle {
            state.displayRestoredConfig(RoutingConfig(groups = listOf(path.copy(enabled = false))))
        }
        onNodeWithText("Проверить правило").assertExists()
        onNodeWithText("Домен, например example.org").assertExists()
    }

    @Test
    fun `adding group reveals editor immediately`() = runComposeUiTest {
        val store = DesktopRoutingPolicyStore(root.resolve("policy.json"))
        val state = DesktopRoutingEditorState(store, "Linux")
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(450.dp, 700.dp)) {
                    DesktopRoutingScreen(
                        state, listOf("warp"), DesktopRuleSetStore(root.resolve("ozero/rulesets")),
                        DesktopRoutingChecker { _, _ -> error("Unexpected check") },
                        { emptyList() }, DesktopSplitTunnelMode.ALL, {}, {},
                    )
                }
            }
        }
        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
        mainClock.advanceTimeBy(2_000)
        onNode(hasSetTextAction() and hasText("Название группы")).assertIsDisplayed()
    }
}
