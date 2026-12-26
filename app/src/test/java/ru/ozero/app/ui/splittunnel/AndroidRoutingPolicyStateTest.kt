package ru.ozero.app.ui.splittunnel

import org.json.JSONObject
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
import ru.ozero.shared.routingui.RoutingRegionSelection

class AndroidRoutingPolicyStateTest {
    private val group = RoutingGroup(
        id = "work",
        name = "Work",
        enabled = true,
        action = RoutingGroupAction.Auto,
        sources = RoutingGroupSources(processNames = listOf("com.example.work")),
    )

    @Test
    fun regionChangeReusesIdenticalRemoteListsAndIgnoresUserIdsWithNonCountrySuffixes() {
        val region = RoutingRegionSelection.select(RoutingConfig(), "CA", directAllowed = true).groups.single()
        val custom = region.copy(id = "region-auto-work", name = "Work")
        val original = RoutingConfig(groups = listOf(custom))
        assertNull(RoutingRegionSelection.selectedCountry(original))
        assertThrows(IllegalArgumentException::class.java) {
            RoutingRegionSelection.prepare(original, "CAN", directAllowed = true)
        }
        val result = RoutingRegionSelection.prepare(original, "ca", directAllowed = true)
        assertNull(result.error)
        assertEquals(listOf(custom, region), result.config.groups)
        assertEquals("ca", RoutingRegionSelection.selectedCountry(result.config))
        assertEquals(original, RoutingRegionSelection.select(result.config, null, directAllowed = false))
    }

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

    @Test
    fun `old corrupt and partially valid policies remain unreadable until reset`() {
        val original = RoutingConfigCodec.toJson(RoutingConfig(groups = listOf(group)))
        val old = JSONObject(original).put("version", 2).toString()
        val unknownField = JSONObject(original).put("futureSetting", true).toString()
        val missingField = JSONObject(original).apply { remove("privateDirect") }.toString()
        val wrongType = JSONObject(original).apply {
            getJSONArray("groups").getJSONObject(0).put("enabled", "true")
        }.toString()
        val removedEngine = JSONObject(original).apply {
            getJSONObject("final").put("kind", "ENGINE").put("engineId", "masterdns")
        }.toString()
        for (json in listOf("", "{", old, unknownField, missingField, wrongType, removedEngine)) {
            val state = decodeRoutingPolicy(json)
            assertTrue(state.loaded)
            assertNull(state.config)
            assertTrue(state.error != null)
        }
    }

    @Test
    fun `legacy v3 DNS omission retains engine behavior and group order`() {
        val config = RoutingConfig(groups = listOf(group, group.copy(id = "blocked")))
        val json = JSONObject(RoutingConfigCodec.toJson(config)).apply { remove("dnsProvider") }.toString()
        val state = decodeRoutingPolicy(json)
        assertEquals(config, state.config)
        assertNull(state.error)
    }
}
