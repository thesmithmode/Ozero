package ru.ozero.app.vpn.routing

import kotlinx.coroutines.CancellationException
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.DeflaterOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal fun testRuleSetBytes(
    version: Int = 1,
    payload: ByteArray = byteArrayOf(1, 0, 0xff.toByte(), 0),
): ByteArray {
    val result = ByteArrayOutputStream()
    result.write(byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), version.toByte()))
    DeflaterOutputStream(result).use { it.write(payload) }
    return result.toByteArray()
}

class AndroidRuleSetStoreTest {
    @TempDir
    lateinit var directory: File

    private val remote = RemoteRuleSet("example", "https://example.org/rules.srs", RuleSetKind.DOMAIN)
    private val config = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                "rules",
                "Rules",
                true,
                RoutingGroupAction.Block,
                RoutingGroupSources(remoteRuleSets = listOf(remote)),
            ),
        ),
    )

    @Test
    fun `validates supported versions and complete compressed data`() {
        val file = File(directory, "candidate")
        for (version in 1..4) {
            file.writeBytes(testRuleSetBytes(version))
            assertTrue(isValidRuleSet(file))
        }
        for (version in listOf(0, 5, 255)) {
            file.writeBytes(testRuleSetBytes(version))
            assertFalse(isValidRuleSet(file))
        }
        val good = testRuleSetBytes()
        val checksum = good.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val invalid = listOf(
            good.copyOf(4),
            good.copyOf(good.size - 1),
            good + byteArrayOf(0),
            checksum,
            testRuleSetBytes(payload = byteArrayOf(0)),
            testRuleSetBytes(payload = byteArrayOf(1, 2, 0xff.toByte(), 0)),
            testRuleSetBytes(payload = byteArrayOf(1, 0)),
            testRuleSetBytes(payload = byteArrayOf(0x80.toByte())),
        )
        for (bytes in invalid) {
            file.writeBytes(bytes)
            assertFalse(isValidRuleSet(file))
        }
    }

    @Test
    fun `refreshes stale cache atomically and keeps last good on failure`() = runTest {
        var now = 1_800_000_000_000L
        var downloads = 0
        var response = testRuleSetBytes()
        var unavailable = false
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { _, file, _ ->
            downloads++
            if (unavailable) error("network unavailable")
            file.writeBytes(response)
        }
        store.prepare(config)
        val file = File(assertNotNull(store.remotePath(remote)))
        val original = file.readBytes()
        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS - 1
        store.prepare(config)
        assertEquals(1, downloads)

        now++
        unavailable = true
        store.prepare(config)
        assertEquals(2, downloads)
        assertContentEquals(original, file.readBytes())

        unavailable = false
        response = byteArrayOf(1, 2, 3)
        store.prepare(config)
        assertEquals(3, downloads)
        assertContentEquals(original, file.readBytes())

        response = testRuleSetBytes(version = 2)
        store.prepare(config)
        assertEquals(4, downloads)
        assertContentEquals(response, file.readBytes())
        store.prepare(config)
        assertEquals(4, downloads)
        assertEquals(1, directory.listFiles()?.size)
    }

    @Test
    fun `invalid initial download fails and cancellation is not treated as offline`() = runTest {
        val invalid = AndroidRuleSetStore(directory) { _, file, _ -> file.writeBytes(byteArrayOf(1)) }
        assertFailsWith<IllegalStateException> { invalid.prepare(config) }
        assertEquals(null, invalid.remotePath(remote))

        var now = 1_800_000_000_000L
        var cancel = false
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { _, file, _ ->
            if (cancel) throw CancellationException("cancelled")
            file.writeBytes(testRuleSetBytes())
        }
        store.prepare(config)
        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
        cancel = true
        assertFailsWith<CancellationException> { store.prepare(config) }
        assertNotNull(store.remotePath(remote))
    }

    @Test
    fun `rejects malformed headers counts and truncated rule records`() {
        val file = File(directory, "candidate")
        assertFalse(isValidRuleSet(file))
        val valid = testRuleSetBytes()
        val badMagic = valid.copyOf().also { it[1] = 'X'.code.toByte() }
        val invalid = listOf(
            badMagic,
            testRuleSetBytes(payload = byteArrayOf()),
            testRuleSetBytes(payload = byteArrayOf(0x80.toByte(), 0)),
            testRuleSetBytes(payload = byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f)),
            testRuleSetBytes(
                payload = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0),
            ),
            testRuleSetBytes(payload = byteArrayOf(2, 0, 0xff.toByte(), 0)),
            testRuleSetBytes(payload = byteArrayOf(1, 0xff.toByte(), 0, 0)),
        )
        for (bytes in invalid) {
            file.writeBytes(bytes)
            assertFalse(isValidRuleSet(file))
        }
        file.writeBytes(testRuleSetBytes(version = 4, payload = byteArrayOf(1, 1, 0xff.toByte(), 0)))
        assertTrue(isValidRuleSet(file))
    }

    @Test
    fun `disabled groups never download and duplicate URLs share a cache entry`() = runTest {
        val catalog = checkNotNull(RuleSetCatalog.find("geoip:telegram"))
        val sameUrl = RemoteRuleSet("alias", catalog.url, RuleSetKind.IP)
        val group = config.groups.single()
        val policy = config.copy(
            groups = listOf(
                group.copy(enabled = false),
                group.copy(id = "catalog", sources = RoutingGroupSources(ruleSets = listOf(catalog.id))),
                group.copy(id = "alias", sources = RoutingGroupSources(remoteRuleSets = listOf(sameUrl))),
            ),
        )
        val downloads = mutableListOf<String>()
        val store = AndroidRuleSetStore(directory) { url, file, _ ->
            downloads += url
            file.writeBytes(testRuleSetBytes())
        }
        store.prepare(policy)
        assertEquals(listOf(catalog.url), downloads)
        assertEquals(store.catalogPath(catalog), store.remotePath(sameUrl))
        assertEquals(null, store.remotePath(remote))
    }

    @Test
    fun `corrupted cache is never used when replacement fails`() = runTest {
        var fail = false
        val store = AndroidRuleSetStore(directory) { _, file, _ ->
            if (fail) error("unavailable")
            file.writeBytes(testRuleSetBytes())
        }
        store.prepare(config)
        val file = File(assertNotNull(store.remotePath(remote)))
        file.writeBytes(byteArrayOf(1, 2, 3))
        fail = true
        assertEquals(null, store.remotePath(remote))
        assertFailsWith<IllegalStateException> { store.prepare(config) }
        assertEquals(null, store.remotePath(remote))
        assertEquals(1, directory.listFiles()?.size)
    }
}
