package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

internal class StandaloneByeDpiPolicyAdmissionTest {
    @Test
    fun `legacy HEV rejects classifier and DNS requirements while marked policy identifies them`() {
        val default = RoutingConfig()
        val group = RoutingGroup(
            id = "test",
            name = "Test",
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(domains = listOf("example.com")),
        )
        val message = "Полный туннель ByeDPI требует DNS движка и изменения правил. " +
            "Чтобы сохранить правила, включите цепочку с профилем sing-box."
        listOf(
            default.copy(groups = listOf(group)),
            default.copy(finalAction = RoutingGroupAction.Direct),
            default.copy(dnsProvider = DnsProvider.CLOUDFLARE),
        ).forEach { config ->
            assertEquals(message, standaloneByeDpiPolicyFailure(config, false))
            assertTrue(requiresStandaloneByeDpiPolicy(config))
        }
        assertFalse(requiresStandaloneByeDpiPolicy(default))
        assertEquals(message, standaloneByeDpiPolicyFailure(default, false, customDns = true))
        assertEquals(
            "byedpi",
            DesktopEngineSessionVerifier.policyEngineIdForAttempt(
                "BYEDPI", standaloneByeDpiPolicySupported = true,
            )
        )
        assertNull(standaloneByeDpiPolicyFailure(default.copy(groups = listOf(group.copy(enabled = false))), false))
    }

    @Test
    fun `default Linux ByeDPI can use policy probe while no UDP keeps HEV compatibility`() {
        val default = RoutingConfig()
        assertTrue(preferStandaloneByeDpiPolicy(default, DesktopByeDpiSettings.DEFAULT_ARGS))
        assertTrue(preferStandaloneByeDpiPolicy(default, "-o1"))
        assertFalse(preferStandaloneByeDpiPolicy(default, "-U"))
        assertFalse(preferStandaloneByeDpiPolicy(default, "--no-udp"))
        assertFalse(preferStandaloneByeDpiPolicy(default, null))
        assertFalse(preferStandaloneByeDpiPolicy(default, "--daemon"))
        val custom = default.copy(finalAction = RoutingGroupAction.Direct)
        assertTrue(preferStandaloneByeDpiPolicy(custom, "-U"))
        assertTrue(checkNotNull(markedByeDpiPolicySetupFailure(custom, false, "-U")).contains("UDP"))
        assertTrue(preferStandaloneByeDpiPolicy(custom.copy(dnsProvider = DnsProvider.CLOUDFLARE), "-U"))
        assertNull(markedByeDpiPolicySetupFailure(custom.copy(dnsProvider = DnsProvider.CLOUDFLARE), false, "-U"))
    }

    @Test
    fun `marked policy rejects a disabled UDP resolver rather than reporting a working VPN`() {
        val settings = RoutingConfig(privateDirect = false)
        assertTrue(checkNotNull(markedByeDpiPolicySetupFailure(settings, false, "-U")).contains("UDP"))
        assertNull(markedByeDpiPolicySetupFailure(settings.copy(dnsProvider = DnsProvider.CLOUDFLARE), false, "-U"))
        assertTrue(checkNotNull(markedByeDpiPolicySetupFailure(settings, true, "-Kt,h")).contains("локальной"))
        assertNull(markedByeDpiPolicySetupFailure(settings, false, "-Kt,h"))
    }

    @Test
    fun `LAN bypass requires private direct routing`() {
        val config = RoutingConfig(privateDirect = false)
        assertNull(standaloneByeDpiPolicyFailure(config, false))
        assertEquals(
            "Обход локальной сети несовместим с запретом прямого доступа к ней.",
            standaloneByeDpiPolicyFailure(config, true),
        )
        assertNull(standaloneByeDpiPolicyFailure(config.copy(privateDirect = true), true))
    }
}
