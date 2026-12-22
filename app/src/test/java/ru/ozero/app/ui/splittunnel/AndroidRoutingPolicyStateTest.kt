package ru.ozero.app.ui.splittunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class AndroidRoutingPolicyStateTest {
    private val group = RoutingGroup(
        id = "work",
        name = "Work",
        enabled = true,
        action = RoutingGroupAction.Auto,
        sources = RoutingGroupSources(processNames = listOf("com.example.work")),
    )

    @Test
    fun `missing policy uses engine DNS while malformed policy remains unreadable`() {
        val missing = decodeRoutingPolicy(null)
        assertTrue(missing.loaded)
        assertEquals(RoutingConfig(), missing.config)
        val invalid = decodeRoutingPolicy("{")
        assertTrue(invalid.loaded)
        assertNull(invalid.config)
        assertTrue(invalid.error != null)
    }

    @Test
    fun `saved policy preserves order and selected encrypted DNS`() {
        val config = RoutingConfig(
            groups = listOf(group, group.copy(id = "blocked", action = RoutingGroupAction.Block)),
            dnsProvider = DnsProvider.QUAD9,
        )
        assertEquals(config, decodeRoutingPolicy(RoutingConfigCodec.toJson(config)).config)
    }

    @Test
    fun `package selectors require Android 10 and valid package names`() {
        validateAndroidGroup(group, 29)
        assertThrows(IllegalArgumentException::class.java) { validateAndroidGroup(group, 28) }
        validateAndroidGroup(group.copy(sources = RoutingGroupSources(domains = listOf("example.com"))), 28)
        val invalid = group.copy(sources = RoutingGroupSources(processNames = listOf("bad/name")))
        assertThrows(IllegalArgumentException::class.java) { validateAndroidGroup(invalid, 29) }
    }

    @Test
    fun `desktop selectors and alternate engines cannot be saved on Android`() {
        val engine = group.copy(action = RoutingGroupAction.engine("warp"))
        val path = group.copy(sources = RoutingGroupSources(processPaths = listOf("/usr/bin/app")))
        val uid = group.copy(sources = RoutingGroupSources(userIds = listOf(1000)))
        for (invalid in listOf(engine, path, uid)) {
            assertThrows(IllegalArgumentException::class.java) { validateAndroidGroup(invalid, 35) }
        }
    }
}
