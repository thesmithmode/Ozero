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

class AndroidRuleSetRefreshRecordMatrixTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `invalid record refresh preserves the published file and a later valid update replaces it`() = runTest {
        val catalog = checkNotNull(RuleSetCatalog.find("geoip:telegram"))
        val remote = RemoteRuleSet("remote", "https://example.org/records.srs", RuleSetKind.DOMAIN)
        val cases = listOf(
            "truncated port list" to item(0, bytes(2, 0, 1)),
            "truncated string" to item(1, bytes(1, 127, 97)),
            "unknown ip set version" to item(5, bytes(2)),
            "reversed port range" to item(10, bytes(1, 3, 50, 58, 49)),
            "invalid interface prefix" to item(21, bytes(1, 0, 1, 16) + ByteArray(16) + bytes(129)),
            "invalid address prefix" to item(22, bytes(1, 4, 127, 0, 0, 0, 33)),
            "invalid second rule" to (bytes(2) + testDefaultRuleBytes() + bytes(2)),
            "invalid nested rule" to bytes(1, 1, 0, 2) + testDefaultRuleBytes() + bytes(1, 0, 0),
        )
        for (useCatalog in listOf(false, true)) {
            val sources = if (useCatalog) {
                RoutingGroupSources(ruleSets = listOf(catalog.id))
            } else {
                RoutingGroupSources(remoteRuleSets = listOf(remote))
            }
            val config = RoutingConfig(
                groups = listOf(RoutingGroup("rules", "Rules", true, RoutingGroupAction.Block, sources)),
            )
            var now = 1_800_000_000_000L
            var response = testRuleSetBytes()
            var requests = 0
            val cacheDir = File(directory, useCatalog.toString())
            val store = AndroidRuleSetStore(cacheDir, nowMillis = { now }) { _, output, _ ->
                requests++
                output.writeBytes(response)
            }
            fun publishedPath(): String? = if (useCatalog) store.catalogPath(catalog) else store.remotePath(remote)
            store.prepare(config)
            val published = File(assertNotNull(publishedPath()))
            var expected = response
            for ((index, case) in cases.withIndex()) {
                val (name, invalidPayload) = case
                now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
                response = testRuleSetBytes(4, invalidPayload)
                store.prepare(config)
                assertEquals(published.absolutePath, publishedPath(), name)
                assertContentEquals(expected, published.readBytes(), name)
                assertEquals(1, cacheDir.listFiles()?.size, name)

                response = testRuleSetBytes(if (index % 2 == 0) 2 else 1)
                store.prepare(config)
                assertEquals(published.absolutePath, publishedPath(), name)
                assertContentEquals(response, published.readBytes(), name)
                expected = response
                store.prepare(config)
                assertEquals(3 + 2 * index, requests, name)
            }
        }
    }

    private fun item(id: Int, data: ByteArray): ByteArray = bytes(1, 0, id) + data + bytes(255, 0)

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
