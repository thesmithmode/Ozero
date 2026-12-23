package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.allowsProbe
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingPresets

class PolicyProbeRoutingTest {
    private val active = "masque"
    private val a = PROBE_HOSTS.first()
    private val b = PROBE_HOSTS.last()
    private fun group(id: String, action: RoutingGroupAction, sources: RoutingGroupSources) =
        RoutingGroup(id, id, true, action, sources)
    private fun allowed(config: RoutingConfig) = PROBE_HOSTS.filter {
        publicHealthProbePolicy(config, active).allowsProbe(it, active)
    }

    @Test
    fun `an explicit direct blocked or foreign route cannot supply a successful current engine check`() {
        for (action in listOf(RoutingGroupAction.Direct, RoutingGroupAction.Block, RoutingGroupAction.engine("warp"))) {
            val config = RoutingConfig(
                groups = listOf(group("first", action, RoutingGroupSources(domains = listOf(a)))),
                finalAction = RoutingGroupAction.Auto,
            )
            assertEquals(PROBE_HOSTS - a, allowed(config))
            val mine = group("mine", RoutingGroupAction.engine(active), RoutingGroupSources(domains = listOf(a)))
            val explicit = config.copy(
                groups = listOf(mine),
                finalAction = action.takeUnless { it == RoutingGroupAction.Direct } ?: RoutingGroupAction.Block,
            )
            assertEquals(listOf(a), allowed(explicit))
        }
    }

    @Test
    fun `first match wins and a possible SRS direct match is not assumed harmless`() {
        val first = group("first", RoutingGroupAction.Auto, RoutingGroupSources(domains = listOf(b)))
        val unknown = group("unknown", RoutingGroupAction.Direct, RoutingGroupSources(ipCidrs = listOf("192.0.2.0/24")))
        assertEquals(listOf(b), allowed(RoutingConfig(groups = listOf(first, unknown))))
        assertEquals(emptyList<String>(), allowed(RoutingConfig(groups = listOf(unknown, first))))
        assertEquals(PROBE_HOSTS, allowed(RoutingPresets.russia()))
        assertEquals(PROBE_HOSTS, allowed(RoutingConfig(finalAction = RoutingGroupAction.Direct)))
        assertEquals(emptyList<String>(), allowed(RoutingConfig(finalAction = RoutingGroupAction.Block)))
    }
}
