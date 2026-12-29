package ru.ozero.app.vpn.routing

import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AndroidRuleSetStoreIsolationTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `refreshing one stale URL leaves a different fresh URL untouched`() = runTest {
        val first = RemoteRuleSet("first", "https://example.org/first.srs", RuleSetKind.DOMAIN)
        val second = RemoteRuleSet("second", "https://example.org/second.srs", RuleSetKind.DOMAIN)
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "rules", "Rules", true, RoutingGroupAction.Block,
                    RoutingGroupSources(remoteRuleSets = listOf(first, second)),
                ),
            ),
        )
        var now = 1_800_000_000_000L
        val requests = mutableListOf<String>()
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { url, output, _ ->
            requests += url
            output.writeBytes(testRuleSetBytes(if (requests.size > 2) 2 else 1))
        }
        assertNull(store.remotePath(first))
        store.prepare(config)
        val firstFile = File(assertNotNull(store.remotePath(first)))
        val secondFile = File(assertNotNull(store.remotePath(second)))
        val secondBytes = secondFile.readBytes()
        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
        check(secondFile.setLastModified(now))
        store.prepare(config)
        assertEquals(listOf(first.url, second.url, first.url), requests)
        assertContentEquals(testRuleSetBytes(2), firstFile.readBytes())
        assertContentEquals(secondBytes, secondFile.readBytes())
        assertEquals(secondFile.absolutePath, store.remotePath(second))
    }
}
