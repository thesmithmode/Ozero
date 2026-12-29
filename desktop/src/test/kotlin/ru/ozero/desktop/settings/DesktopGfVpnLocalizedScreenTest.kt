package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.gfvpn.GfVpnNode
import ru.ozero.desktop.engines.gfvpn.GfVpnProtocol
import ru.ozero.desktop.engines.gfvpn.GfVpnShareLinks
import ru.ozero.desktop.engines.gfvpn.GfVpnTcpLatencyProbe
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
internal class DesktopGfVpnLocalizedScreenTest {
    @Test
    fun `Spanish source cards and consent dialogs keep the selected language`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "es") {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopGfVpnSettingsScreen(
                        settings = GfVpnV2Settings(subscriptionUrls = listOf("https://example.org/list")),
                        nodes = emptyList(),
                        latencies = emptyMap(),
                        autoEnabled = false,
                        feedback = DesktopGfVpnScreenFeedback(),
                        state = DesktopVpnController.State.STOPPED,
                        actions = DesktopGfVpnActions(onLoadCyberportalPacks = {}),
                        advanced = true,
                    )
                }
            }
        }
        gfVpnText("Ver paquetes de Cyberportal").performClick()
        onNodeWithText("Cargar catálogo").assertExists()
        onNodeWithText("Cancelar").performClick()
        gfVpnText("Cargar lista de Pawdroid").performClick()
        onNodeWithText("¿Actualizar todas las fuentes de gfVPN?").assertExists()
        onNodeWithText("Actualizar todo").assertExists()
    }

    @Test
    fun `a pending connection can be cancelled in every supported language`() {
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            val start = desktopGfVpnPresentation(DesktopVpnController.State.STARTING, tag, canCancelStart = true)
            assertEquals(DesktopStrings.get("singbox_cancel", tag), start.label)
        }
    }

    @Test
    fun `selecting English changes the actual server screen and keeps the missing-profile gate`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopGfVpnSettingsScreen(
                        settings = GfVpnV2Settings(),
                        nodes = emptyList(),
                        latencies = emptyMap(),
                        autoEnabled = false,
                        feedback = DesktopGfVpnScreenFeedback(),
                        state = DesktopVpnController.State.STOPPED,
                        actions = DesktopGfVpnActions(),
                    )
                }
            }
        }
        gfVpnText("Server selection mode").assertExists()
        gfVpnText("Country or group").assertExists()
        gfVpnText("Add a server or subscription link.").assertExists()
        onNodeWithContentDescription("Advanced gfVPN settings").performClick()
        onNodeWithText("Connect gfVPN").assertDoesNotExist()
        gfVpnText("Server links (one per line)").assertExists()
        gfVpnText("Subscription URLs (one per line)").assertExists()
        gfVpnText("Save").assertIsNotEnabled()
        onNodeWithText("Подключить gfVPN").assertDoesNotExist()
    }

    @Test
    fun `same named WireGuard variants can be told apart and retain old selection`() = runComposeUiTest {
        val v6 = GfVpnNode(
            protocol = GfVpnProtocol.WIREGUARD,
            name = "WARP",
            host = "endpoint.invalid",
            port = 2408,
            secret = "test-only",
            publicKey = "fixture-peer",
            localAddresses = listOf("2001:db8::1/128"),
        )
        val v4 = v6.copy(localAddresses = listOf("192.0.2.20/32"))
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopGfVpnSettingsScreen(
                        settings = GfVpnV2Settings(selection = v6.legacyKey),
                        nodes = listOf(v6, v4),
                        latencies = emptyMap(),
                        autoEnabled = false,
                        feedback = DesktopGfVpnScreenFeedback(),
                        state = DesktopVpnController.State.STOPPED,
                        actions = DesktopGfVpnActions(),
                    )
                }
            }
        }
        gfVpnText("WARP · wireguard · 2001:db8::1/128").assertExists()
        gfVpnText("WARP · wireguard · 192.0.2.20/32").assertExists()
        gfVpnNodeTag(DESKTOP_GFVPN_NODE_TEST_TAG_PREFIX + v6.key).assertIsSelected()
    }

    @Test
    fun `every shipped language distinguishes confirmed traffic and failure without changing the action`() {
        val languages = DesktopStrings.SUPPORTED_TAGS.filter(String::isNotBlank)
        val (tcp, udp) = GfVpnShareLinks.parseAll(
            "trojan://test@localhost.invalid:443#Example\nhy2://test@localhost.invalid:443#Example",
        )
        val measured = mapOf(tcp.key to 42L, udp.key to GfVpnTcpLatencyProbe.UDP_UNMEASURED)
        val russian = DesktopGfVpnPresentation("Подключено; внешний трафик проверен", false, "Отключить gfVPN")
        for (language in languages) {
            val stopped = desktopGfVpnPresentation(DesktopVpnController.State.STOPPED, language)
            val verifying = desktopGfVpnPresentation(DesktopVpnController.State.ACTIVE_UNVERIFIED, language)
            val verified = desktopGfVpnPresentation(DesktopVpnController.State.VERIFIED, language)
            val failed = desktopGfVpnPresentation(DesktopVpnController.State.FAILED, language)
            assertEquals(true, stopped.connectAction)
            assertEquals(false, verifying.connectAction)
            assertEquals(false, verified.connectAction)
            assertEquals(false, failed.connectAction)
            assertNotEquals(verifying.status, verified.status, language)
            assertNotEquals(verified.status, failed.status, language)
            assertNotEquals(verified.label, failed.label, language)
            assertEquals(
                DesktopStrings.get("desktop_gfvpn_latency_ms", language, 42L),
                desktopGfVpnLatencyLabel(tcp, measured, language),
            )
            assertEquals("UDP", desktopGfVpnLatencyLabel(udp, measured, language))
            assertEquals(
                DesktopStrings.get("desktop_gfvpn_unreachable", language),
                desktopGfVpnLatencyLabel(tcp, mapOf(tcp.key to null), language),
            )
            assertNull(desktopGfVpnLatencyLabel(tcp, emptyMap(), language))
            if (language == "ru") assertEquals(russian, verified) else assertNotEquals(russian, verified, language)
            assertFalse(verified.status.isBlank())
        }
    }
}
