package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

internal class StandaloneByeDpiPolicyAdmissionTest {
    @Test
    fun `standalone policy rejects classifier and DNS requirements`() {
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
        ).forEach { config -> assertEquals(message, standaloneByeDpiPolicyFailure(config, false)) }
        assertNull(standaloneByeDpiPolicyFailure(default.copy(groups = listOf(group.copy(enabled = false))), false))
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
