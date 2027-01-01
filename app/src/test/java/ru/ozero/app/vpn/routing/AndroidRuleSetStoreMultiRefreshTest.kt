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
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class AndroidRuleSetStoreMultiRefreshTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `partial stale refresh preserves each failed file and retries only those files`() = runTest {
        val catalog = checkNotNull(RuleSetCatalog.find("geoip:telegram"))
        val first = RemoteRuleSet("first", "https://example.org/first.srs", RuleSetKind.DOMAIN)
        val second = first.copy(id = "second", url = "https://example.org/second.srs")
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "rules", "Rules", true, RoutingGroupAction.Block,
                    RoutingGroupSources(ruleSets = listOf(catalog.id), remoteRuleSets = listOf(first, second)),
                ),
            ),
        )
        var now = 1_800_000_000_000L
        var phase = 0
        val calls = mutableListOf<String>()
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { url, output, _ ->
            calls += url
            when {
                phase == 1 && url == first.url -> output.writeBytes(byteArrayOf(1, 2, 3))
                phase == 1 && url == second.url -> error("unavailable")
                else -> output.writeBytes(testRuleSetBytes(if (phase == 0) 1 else 2))
            }
        }
        store.prepare(config)
        val catalogFile = File(assertNotNull(store.catalogPath(catalog)))
        val firstFile = File(assertNotNull(store.remotePath(first)))
        val secondFile = File(assertNotNull(store.remotePath(second)))
        val old = testRuleSetBytes(1)
        val updated = testRuleSetBytes(2)
        assertContentEquals(old, catalogFile.readBytes())
        assertContentEquals(old, firstFile.readBytes())
        assertContentEquals(old, secondFile.readBytes())

        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
        phase = 1
        calls.clear()
        store.prepare(config)
        assertEquals(listOf(catalog.url, first.url, second.url), calls)
        assertContentEquals(updated, catalogFile.readBytes())
        assertContentEquals(old, firstFile.readBytes())
        assertContentEquals(old, secondFile.readBytes())
        assertEquals(firstFile.absolutePath, store.remotePath(first))
        assertEquals(secondFile.absolutePath, store.remotePath(second))
        assertEquals(3, directory.listFiles()!!.size)

        phase = 2
        calls.clear()
        store.prepare(config)
        assertEquals(listOf(first.url, second.url), calls)
        assertContentEquals(updated, catalogFile.readBytes())
        assertContentEquals(updated, firstFile.readBytes())
        assertContentEquals(updated, secondFile.readBytes())
        assertEquals(3, directory.listFiles()!!.size)
    }
}
