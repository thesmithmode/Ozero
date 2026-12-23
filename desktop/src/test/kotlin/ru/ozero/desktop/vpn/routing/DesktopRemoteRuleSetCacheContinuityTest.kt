package ru.ozero.desktop.vpn.routing

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind
import java.nio.file.Files
import java.nio.file.Path

class DesktopRemoteRuleSetCacheContinuityTest {
    @TempDir
    lateinit var root: Path

    private val remote = RemoteRuleSet("fixture", "https://example.invalid/list.srs", RuleSetKind.DOMAIN)
    private val config =
        RoutingConfig(
            groups =
            listOf(
                RoutingGroup(
                    "test", "Test", true, RoutingGroupAction.Block,
                    RoutingGroupSources(remoteRuleSets = listOf(remote)),
                ),
            ),
        )

    @Test
    fun `missing cache calculation excludes valid lists and restores a missing metadata digest only through refresh`() {
        val store =
            DesktopRuleSetStore(
                cacheDirectory = root.resolve("ozero/rulesets"),
                bundledDirectory = null,
                fetcher = { _, _ -> "SRSfixture".toByteArray() },
                validatorFactory = { RuleSetValidator {} },
            )
        assertEquals(listOf(remote), store.missingRemote(config))
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        assertTrue(store.missingRemote(config).isEmpty())
        val cache = store.cacheDirectory.resolve("state.json")
        val state = JSONObject(Files.readString(cache))
        val file = state.getJSONObject("files").getJSONObject("remote-fixture.srs")
        file.remove("sha256")
        Files.writeString(cache, state.toString())
        assertNull(store.remotePath(remote))
        assertEquals(listOf(remote), store.missingRemote(config))
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        assertTrue(store.missingRemote(config).isEmpty())
    }
}
