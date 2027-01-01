package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RoutingGroupNameBoundaryTest {
    @Test
    fun `group names reject surrounding whitespace but preserve internal spaces`() {
        fun group(name: String) = RoutingGroup("group", name, false, RoutingGroupAction.Auto)
        assertEquals("Work VPN", group("Work VPN").name)
        for (name in listOf(" Work VPN", "Work VPN ", "\tWork VPN\n")) {
            assertFailsWith<IllegalArgumentException> { group(name) }
        }
    }
}
