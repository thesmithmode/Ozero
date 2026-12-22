package ru.ozero.app.ui.splittunnel

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class AndroidRoutingPolicyTransferTest {
    private val group = RoutingGroup(
        id = "work",
        name = "Work",
        enabled = true,
        action = RoutingGroupAction.Auto,
        sources = RoutingGroupSources(processNames = listOf("com.example.work")),
    )

    @Test
    fun `shared format preserves group order and DNS`() {
        val config = RoutingConfig(
            groups = listOf(group, group.copy(id = "blocked", action = RoutingGroupAction.Block)),
            dnsProvider = DnsProvider.QUAD9,
        )
        assertEquals(
            RoutingImportResult.Accepted(config),
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(config), 29),
        )
    }

    @Test
    fun `desktop actions and selectors are rejected even in disabled groups`() {
        val invalidGroups = listOf(
            group.copy(action = RoutingGroupAction.engine("warp")),
            group.copy(sources = RoutingGroupSources(processPaths = listOf("/usr/bin/browser"))),
            group.copy(sources = RoutingGroupSources(userIds = listOf(1000))),
            group.copy(sources = RoutingGroupSources(processNames = listOf("browser.exe"))),
            group.copy(sources = RoutingGroupSources(processNames = listOf("browser"))),
        )
        for (invalid in invalidGroups) {
            val json = RoutingConfigCodec.toJson(RoutingConfig(groups = listOf(invalid.copy(enabled = false))))
            assertEquals(
                RoutingImportResult.Rejected(RoutingImportError.UNSUPPORTED),
                parseAndroidRoutingImport(json, 35),
            )
        }
        val finalEngine = RoutingConfig(finalAction = RoutingGroupAction.engine("warp"))
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.UNSUPPORTED),
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(finalEngine), 35),
        )
    }

    @Test
    fun `Android system package is accepted but executable names are rejected case insensitively`() {
        val system = RoutingConfig(
            groups = listOf(group.copy(sources = RoutingGroupSources(processNames = listOf("android")))),
        )
        assertEquals(
            RoutingImportResult.Accepted(system),
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(system), 29),
        )
        val executable = RoutingConfig(
            groups = listOf(group.copy(sources = RoutingGroupSources(processNames = listOf("browser.EXE")))),
        )
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.UNSUPPORTED),
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(executable), 29),
        )
    }

    @Test
    fun `package routing requires Android 10`() {
        val json = RoutingConfigCodec.toJson(RoutingConfig(groups = listOf(group)))
        assertEquals(RoutingImportResult.Rejected(RoutingImportError.UNSUPPORTED), parseAndroidRoutingImport(json, 28))
        val noPackages = RoutingConfig(
            groups = listOf(group.copy(sources = RoutingGroupSources(domains = listOf("example.com")))),
        )
        assertEquals(
            RoutingImportResult.Accepted(noPackages),
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(noPackages), 28),
        )
    }

    @Test
    fun `invalid and oversized inputs return fixed errors without input contents`() {
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.INVALID),
            parseAndroidRoutingImport("{secret-token", 35),
        )
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.TOO_LARGE),
            parseAndroidRoutingImport("a".repeat(RoutingConfigCodec.MAX_JSON_BYTES + 1), 35),
        )
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.TOO_LARGE),
            parseAndroidRoutingImport("я".repeat(RoutingConfigCodec.MAX_JSON_BYTES / 2 + 1), 35),
        )
    }

    @Test
    fun `import size boundary is measured in UTF-8 bytes`() {
        val limit = RoutingConfigCodec.MAX_JSON_BYTES
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.INVALID),
            parseAndroidRoutingImport(" ".repeat(limit), 35),
        )
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.TOO_LARGE),
            parseAndroidRoutingImport(" ".repeat(limit - 1) + "я", 35),
        )
    }

    @Test
    fun `confirmation cannot replace a changed policy or run during a session`() {
        val previous = RoutingConfig(groups = listOf(group))
        val changed = previous.copy(dnsProvider = DnsProvider.GOOGLE)
        assertTrue(canApplyRoutingImport(true, previous, previous))
        assertFalse(canApplyRoutingImport(false, previous, previous))
        assertFalse(canApplyRoutingImport(true, changed, previous))
        assertFalse(canApplyRoutingImport(true, previous, null))
        assertTrue(canApplyRoutingImport(true, null, null))
    }

    @Test
    fun `legacy and malformed imports never become a default policy`() {
        val original = RoutingConfigCodec.toJson(RoutingConfig(groups = listOf(group)))
        val invalid = listOf(
            JSONObject(original).put("version", 2),
            JSONObject(original).put("unknown", true),
            JSONObject(original).apply { remove("final") },
            JSONObject(original).apply { getJSONArray("groups").put(getJSONArray("groups").getJSONObject(0)) },
            JSONObject(original).apply { getJSONArray("groups").getJSONObject(0).put("enabled", 1) },
            JSONObject(original).apply {
                getJSONArray("groups").getJSONObject(0).getJSONObject("sources")
                    .getJSONArray("processNames").put(JSONObject())
            },
        )
        for (json in invalid) {
            assertEquals(
                RoutingImportResult.Rejected(RoutingImportError.INVALID),
                parseAndroidRoutingImport(json.toString(), 35),
            )
        }
    }

    @Test
    fun `legacy v3 imports without DNS preserve the engine resolver`() {
        val config = RoutingConfig(groups = listOf(group))
        val json = JSONObject(RoutingConfigCodec.toJson(config)).apply { remove("dnsProvider") }
        assertEquals(RoutingImportResult.Accepted(config), parseAndroidRoutingImport(json.toString(), 29))
    }
}
