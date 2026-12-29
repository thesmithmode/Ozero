package ru.ozero.app.ui.splittunnel

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

class AndroidRoutingImportNestedFieldsTest {
    private val config = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                "group", "Group", true, RoutingGroupAction.Block,
                RoutingGroupSources(
                    remoteRuleSets = listOf(RemoteRuleSet("remote", "https://example.org/a.srs", RuleSetKind.DOMAIN)),
                ),
            ),
        ),
    )

    @Test
    fun `remote rule set survives export and Android import`() {
        assertEquals(
            RoutingImportResult.Accepted(config),
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(config), 35),
        )
    }

    @Test
    fun `invalid nested action and remote fields reject the entire import`() {
        val changes = listOf<(JSONObject) -> Unit>(
            { it.getJSONObject("final").put("kind", "UNKNOWN") },
            { it.getJSONObject("final").put("engineId", "unexpected") },
            { it.getJSONObject("final").put("kind", "ENGINE") },
            { it.getJSONObject("final").put("kind", "ENGINE").put("engineId", "masterdns") },
            { it.getJSONArray("groups").getJSONObject(0).getJSONObject("sources").remove("domains") },
            {
                it.getJSONArray("groups").getJSONObject(0).getJSONObject("sources").put("ports", JSONArray().put("443"))
            },
            {
                it.getJSONArray("groups").getJSONObject(0).getJSONObject("sources")
                    .put("networks", JSONArray().put("UNKNOWN"))
            },
            { it.remote().put("kind", "UNKNOWN") },
            { it.remote().put("url", 12) },
            { it.remote().put("extra", true) },
        )
        for (change in changes) {
            val json = JSONObject(RoutingConfigCodec.toJson(config))
            change(json)
            assertEquals(
                RoutingImportResult.Rejected(RoutingImportError.INVALID),
                parseAndroidRoutingImport(json.toString(), 35),
            )
        }
    }

    private fun JSONObject.remote(): JSONObject = getJSONArray("groups").getJSONObject(0)
        .getJSONObject("sources").getJSONArray("remoteRuleSets").getJSONObject(0)
}
