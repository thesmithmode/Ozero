package ru.ozero.app.vpn.routing

import java.io.File
import java.util.concurrent.TimeUnit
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
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AndroidRuleSetStoreIsolationTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `expired deadline permits only an intact stale fallback`() = runTest {
        val stale = RemoteRuleSet("stale", "https://example.org/stale.srs", RuleSetKind.DOMAIN)
        val missing = stale.copy(id = "new", url = "https://example.org/new.srs")
        val groups = { sources: List<RemoteRuleSet> ->
            RoutingConfig(
                groups = listOf(
                    RoutingGroup(
                        "rules", "Rules", true, RoutingGroupAction.Block, RoutingGroupSources(remoteRuleSets = sources),
                    )
                )
            )
        }
        for (discardCached in listOf(false, true)) {
            var nanos = 0L
            var wall = 1_800_000_000_000L
            val path = File(directory, discardCached.toString())
            lateinit var cached: File
            val calls = mutableListOf<String>()
            val store = AndroidRuleSetStore(path, nowMillis = { wall }, nowNanos = { nanos }) { url, out, _ ->
                calls += url
                if (url == missing.url) {
                    // Remaining bootstrap budget is now exhausted, while another operation may have cleared the cache.
                    nanos += TimeUnit.MINUTES.toNanos(1)
                    if (discardCached) check(cached.delete())
                }
                out.writeBytes(testRuleSetBytes())
            }
            store.prepare(groups(listOf(stale)))
            cached = File(assertNotNull(store.remotePath(stale)))
            wall += AndroidRuleSetStore.REFRESH_INTERVAL_MS
            val policy = groups(listOf(stale, missing))
            if (discardCached) {
                assertFailsWith<IllegalStateException> { store.prepare(policy) }
                assertNull(store.remotePath(stale))
            } else {
                store.prepare(policy)
                assertEquals(cached.absolutePath, store.remotePath(stale))
            }
            assertNotNull(store.remotePath(missing))
            assertEquals(listOf(stale.url, missing.url), calls)
        }
    }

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
