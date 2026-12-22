package ru.ozero.app.vpn.routing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
import java.nio.file.Files
import java.util.zip.DeflaterOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal fun testDefaultRuleBytes(): ByteArray = byteArrayOf(0, 1, 1, 3, 116, 99, 112, 0xff.toByte(), 0)

internal fun testRuleSetBytes(
    version: Int = 1,
    payload: ByteArray = byteArrayOf(1) + testDefaultRuleBytes(),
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
        file.writeBytes(testRuleSetBytes(version = 4, payload = byteArrayOf(1, 1, 0, 1) + testDefaultRuleBytes() + byteArrayOf(0)))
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

    @Test
    fun `failed refresh keeps the last good version for every failure kind`() = runTest {
        var now = 1_800_000_000_000L
        var response = testRuleSetBytes()
        var offline = false
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { _, file, _ ->
            if (offline) error("unavailable")
            file.writeBytes(response)
        }
        store.prepare(config)
        val cached = File(assertNotNull(store.remotePath(remote)))
        val original = cached.readBytes()
        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
        val failures = listOf(
            testRuleSetBytes(5),
            testRuleSetBytes(4, byteArrayOf(2, 0, 0xff.toByte(), 0, 0, 23)),
            testRuleSetBytes(4).dropLast(1).toByteArray(),
        )
        for (invalid in failures) {
            response = invalid
            store.prepare(config)
            assertContentEquals(original, cached.readBytes())
            assertEquals(cached.absolutePath, store.remotePath(remote))
            assertEquals(1, directory.listFiles()?.size)
        }
        offline = true
        store.prepare(config)
        assertContentEquals(original, cached.readBytes())
    }

    @Test
    fun `a partially downloaded group never prepares successfully and retries only missing sets`() = runTest {
        val second = remote.copy(id = "second", url = "https://example.org/second.srs")
        val group = config.groups.single()
        val policy = config.copy(groups = listOf(group.copy(sources = RoutingGroupSources(
            remoteRuleSets = listOf(remote, second),
        ))))
        var failSecond = true
        val downloads = mutableListOf<String>()
        val store = AndroidRuleSetStore(directory) { url, file, _ ->
            downloads += url
            file.writeBytes(if (url == second.url && failSecond) testRuleSetBytes(0) else testRuleSetBytes())
        }
        assertFailsWith<IllegalStateException> { store.prepare(policy) }
        assertNotNull(store.remotePath(remote))
        assertEquals(null, store.remotePath(second))
        assertEquals(listOf(remote.url, second.url), downloads)
        assertEquals(1, directory.listFiles()?.size)
        failSecond = false
        store.prepare(policy)
        assertNotNull(store.remotePath(second))
        assertEquals(listOf(remote.url, second.url, second.url), downloads)
        assertEquals(2, directory.listFiles()?.size)
    }

    @Test
    fun `cancellation after download cannot publish over the previous cache`() = runTest {
        var now = 1_800_000_000_000L
        var cancel = false
        lateinit var downloadJob: Job
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { _, file, _ ->
            file.writeBytes(testRuleSetBytes(if (cancel) 2 else 1))
            if (cancel) downloadJob.cancel()
        }
        store.prepare(config)
        val cached = File(assertNotNull(store.remotePath(remote)))
        val original = cached.readBytes()
        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
        cancel = true
        downloadJob = launch { store.prepare(config) }
        downloadJob.join()
        assertTrue(downloadJob.isCancelled)
        assertContentEquals(original, cached.readBytes())
        assertEquals(1, directory.listFiles()?.size)
    }

    @Test
    fun `rejects linked cache entries without modifying their targets`() = runTest {
        val cache = File(directory, "cache")
        val target = File(directory, "outside.srs")
        target.writeBytes(testRuleSetBytes(2))
        val targetBytes = target.readBytes()
        var fail = false
        val store = AndroidRuleSetStore(cache) { _, file, _ ->
            if (fail) error("unavailable")
            file.writeBytes(testRuleSetBytes())
        }
        store.prepare(config)
        val cached = File(assertNotNull(store.remotePath(remote)))
        Files.delete(cached.toPath())
        Files.createSymbolicLink(cached.toPath(), target.toPath())
        assertEquals(null, store.remotePath(remote))
        fail = true
        assertFailsWith<IllegalStateException> { store.prepare(config) }
        assertTrue(Files.isSymbolicLink(cached.toPath()))
        assertContentEquals(targetBytes, target.readBytes())
        fail = false
        store.prepare(config)
        assertFalse(Files.isSymbolicLink(cached.toPath()))
        assertNotNull(store.remotePath(remote))
        assertContentEquals(targetBytes, target.readBytes())
    }

    @Test
    fun `rejects linked cache directory before fetching`() = runTest {
        val outside = File(directory, "outside").also { it.mkdir() }
        val cache = File(directory, "cache")
        Files.createSymbolicLink(cache.toPath(), outside.toPath())
        var downloads = 0
        val store = AndroidRuleSetStore(cache) { _, file, _ ->
            downloads++
            file.writeBytes(testRuleSetBytes())
        }
        assertFailsWith<IllegalStateException> { store.prepare(config) }
        assertEquals(0, downloads)
        assertEquals(null, store.remotePath(remote))
        assertEquals(0, outside.listFiles()?.size)
    }

    @Test
    fun `revalidates replacements with unchanged size and timestamp`() = runTest {
        val store = AndroidRuleSetStore(directory) { _, file, _ -> file.writeBytes(testRuleSetBytes()) }
        store.prepare(config)
        val cached = File(assertNotNull(store.remotePath(remote)))
        val modified = cached.lastModified()
        val corrupted = cached.readBytes().also { it[0] = 0 }
        cached.writeBytes(corrupted)
        assertTrue(cached.setLastModified(modified))
        assertEquals(null, store.remotePath(remote))
    }
}
