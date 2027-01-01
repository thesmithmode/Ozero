package ru.ozero.app.ui.splittunnel

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

class AndroidRoutingTransferRecoveryTest {
    @Test
    fun `unsupported second group rejects the whole import and corrected policy succeeds`() {
        val valid = RoutingGroup(
            id = "valid",
            name = "Valid",
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(domains = listOf("example.org")),
        )
        val unsupported = valid.copy(id = "desktop", sources = RoutingGroupSources(processPaths = listOf("/bin/app")))
        val mixed = RoutingConfig(groups = listOf(valid, unsupported))
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.UNSUPPORTED),
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(mixed), 35),
        )
        val corrected = mixed.copy(groups = listOf(valid))
        assertEquals(
            RoutingImportResult.Accepted(corrected),
            parseAndroidRoutingImport(RoutingConfigCodec.toJson(corrected), 35),
        )
    }

    @Test
    fun `malformed policy is invalid before unsupported action is considered`() {
        val unsupported = RoutingConfig(finalAction = RoutingGroupAction.engine("warp"))
        val json = JSONObject(RoutingConfigCodec.toJson(unsupported)).put("unexpected", true)
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.INVALID),
            parseAndroidRoutingImport(json.toString(), 35),
        )
        json.remove("unexpected")
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.UNSUPPORTED),
            parseAndroidRoutingImport(json.toString(), 35),
        )
    }

    @Test
    fun `valid policy at byte limit imports while one extra byte is rejected`() {
        val config = RoutingConfig()
        val json = RoutingConfigCodec.toJson(config)
        val atLimit = json + " ".repeat(RoutingConfigCodec.MAX_JSON_BYTES - json.toByteArray(Charsets.UTF_8).size)
        assertEquals(RoutingImportResult.Accepted(config), parseAndroidRoutingImport(atLimit, 35))
        assertEquals(
            RoutingImportResult.Rejected(RoutingImportError.TOO_LARGE),
            parseAndroidRoutingImport(atLimit + " ", 35),
        )
    }
}
