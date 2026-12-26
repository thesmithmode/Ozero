package ru.ozero.app.vpn.routing

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.commondns.DohResolver
import ru.ozero.commondns.DohResult
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.Socket
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.zip.DeflaterOutputStream
import javax.net.SocketFactory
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
        file.writeBytes(
            testRuleSetBytes(
                version = 4,
                payload = byteArrayOf(1, 1, 0, 1) + testDefaultRuleBytes() + byteArrayOf(0),
            ),
        )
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
    fun `catalog lookup rejects corruption and recovers only after valid replacement`() = runTest {
        val catalog = checkNotNull(RuleSetCatalog.find("geoip:telegram"))
        val alias = RemoteRuleSet("alias", catalog.url, RuleSetKind.IP)
        val group = config.groups.single().copy(sources = RoutingGroupSources(ruleSets = listOf(catalog.id)))
        val policy = config.copy(groups = listOf(group))
        var good = true
        val store = AndroidRuleSetStore(directory) { _, output, _ ->
            output.writeBytes(if (good) testRuleSetBytes() else byteArrayOf(1, 2, 3))
        }
        assertEquals(null, store.catalogPath(catalog))
        store.prepare(policy)
        val cached = File(assertNotNull(store.catalogPath(catalog)))
        assertEquals(cached.absolutePath, store.remotePath(alias))
        cached.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(null, store.catalogPath(catalog))
        assertEquals(null, store.remotePath(alias))
        good = false
        assertFailsWith<IllegalStateException> { store.prepare(policy) }
        assertEquals(null, store.catalogPath(catalog))
        good = true
        store.prepare(policy)
        assertNotNull(store.catalogPath(catalog))
        assertEquals(store.catalogPath(catalog), store.remotePath(alias))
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
        val policy = config.copy(
            groups = listOf(
                group.copy(
                    sources = RoutingGroupSources(remoteRuleSets = listOf(remote, second)),
                ),
            ),
        )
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
    fun `missing sets are required before refreshing stale cached sets`() = runTest {
        var now = 1_800_000_000_000L
        val second = remote.copy(id = "second", url = "https://example.org/second.srs")
        val calls = mutableListOf<String>()
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { url, file, _ ->
            calls += url
            if (url == second.url) error("unavailable")
            file.writeBytes(testRuleSetBytes())
        }
        store.prepare(config)
        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
        val group = config.groups.single().copy(
            sources = RoutingGroupSources(remoteRuleSets = listOf(remote, second)),
        )
        assertFailsWith<IllegalStateException> { store.prepare(config.copy(groups = listOf(group))) }
        assertEquals(listOf(remote.url, second.url), calls)
        assertNotNull(store.remotePath(remote))
        assertEquals(null, store.remotePath(second))
    }

    @Test
    fun `expired bootstrap still permits a valid stale file but never starts a missing download`() = runTest {
        var elapsed = 0L
        var now = 1_800_000_000_000L
        val fetched = mutableListOf<String>()
        val store = AndroidRuleSetStore(
            directory,
            nowMillis = { now },
            nowNanos = { elapsed },
        ) { url, file, timeout ->
            fetched += url
            assertEquals(30_000L, timeout)
            file.writeBytes(testRuleSetBytes())
            elapsed += 61_000_000_000L
        }
        store.prepare(config)
        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
        val required = remote.copy(id = "second", url = "https://example.org/second.srs")
        val third = remote.copy(id = "third", url = "https://example.org/third.srs")
        val fourth = remote.copy(id = "fourth", url = "https://example.org/fourth.srs")
        val group = config.groups.single()
        val mixed = group.copy(sources = RoutingGroupSources(remoteRuleSets = listOf(remote, required)))
        store.prepare(config.copy(groups = listOf(mixed)))
        assertEquals(listOf(remote.url, required.url), fetched)
        assertNotNull(store.remotePath(remote))
        assertNotNull(store.remotePath(required))

        val missing = group.copy(sources = RoutingGroupSources(remoteRuleSets = listOf(third, fourth)))
        assertFailsWith<IllegalStateException> { store.prepare(config.copy(groups = listOf(missing))) }
        assertEquals(listOf(remote.url, required.url, third.url), fetched)
        assertNotNull(store.remotePath(third))
        assertEquals(null, store.remotePath(fourth))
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

    @Test
    fun `missing directory is created but a regular file cannot hold the cache`() = runTest {
        val cache = File(directory, "new-cache")
        val store = AndroidRuleSetStore(cache) { _, file, _ -> file.writeBytes(testRuleSetBytes()) }
        store.prepare(config)
        assertNotNull(store.remotePath(remote))

        val blocked = File(directory, "not-a-directory").also { it.writeText("keep") }
        var fetched = false
        val failing = AndroidRuleSetStore(blocked) { _, _, _ -> fetched = true }
        assertFailsWith<IllegalStateException> { failing.prepare(config) }
        assertFalse(fetched)
        assertEquals("keep", blocked.readText())
    }

    @Test
    fun `future timestamps trigger refresh and failed download removes temporary files`() = runTest {
        var now = 1_800_000_000_000L
        var fail = false
        var count = 0
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { _, file, _ ->
            count++
            file.writeBytes(testRuleSetBytes())
            if (fail) error("failed after writing")
        }
        store.prepare(config)
        val cached = File(assertNotNull(store.remotePath(remote)))
        val original = cached.readBytes()
        now--
        fail = true
        store.prepare(config)
        assertEquals(2, count)
        assertContentEquals(original, cached.readBytes())
        assertEquals(listOf(cached.name), directory.listFiles()!!.map(File::getName))
    }

    @Test
    fun `failed optional refresh cannot use a cache corrupted during download`() = runTest {
        var now = 1_800_000_000_000L
        var cached: File? = null
        val store = AndroidRuleSetStore(directory, nowMillis = { now }) { _, temporary, _ ->
            cached?.let {
                it.writeBytes(byteArrayOf(1, 2, 3))
                error("download failed")
            }
            temporary.writeBytes(testRuleSetBytes())
        }
        store.prepare(config)
        val cacheFile = File(assertNotNull(store.remotePath(remote)))
        cached = cacheFile
        now += AndroidRuleSetStore.REFRESH_INTERVAL_MS
        assertFailsWith<IllegalStateException> { store.prepare(config) }
        assertEquals(null, store.remotePath(remote))
        assertEquals(listOf(cacheFile.name), directory.listFiles()!!.map(File::getName))
    }

    @Test
    fun `a cache entry with zero timestamp is refreshed`() = runTest {
        var downloads = 0
        val store = AndroidRuleSetStore(directory, nowMillis = { 1_800_000_000_000L }) { _, temporary, _ ->
            downloads++
            temporary.writeBytes(testRuleSetBytes())
        }
        store.prepare(config)
        val cached = File(assertNotNull(store.remotePath(remote)))
        assertTrue(cached.setLastModified(0))
        store.prepare(config)
        assertEquals(2, downloads)
    }

    @Test
    fun `failure while timestamping a new download removes the temporary file`() = runTest {
        val store = AndroidRuleSetStore(
            directory,
            nowMillis = { throw SecurityException("clock denied") },
            fetch = { _, temporary, _ -> temporary.writeBytes(testRuleSetBytes()) },
        )
        assertFailsWith<IllegalStateException> { store.prepare(config) }
        assertEquals(null, store.remotePath(remote))
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun `directory replaced by a link during download cannot publish`() = runTest {
        val cache = File(directory, "cache")
        val displaced = File(directory, "displaced")
        val outside = File(directory, "outside").also { it.mkdir() }
        val store = AndroidRuleSetStore(cache) { _, temporary, _ ->
            temporary.writeBytes(testRuleSetBytes())
            assertTrue(cache.renameTo(displaced))
            Files.createSymbolicLink(cache.toPath(), outside.toPath())
        }
        assertFailsWith<IllegalStateException> { store.prepare(config) }
        assertEquals(null, store.remotePath(remote))
        assertTrue(outside.listFiles()!!.isEmpty())
        // The temporary path is no longer reachable through the replaced directory.
        assertTrue(displaced.listFiles()!!.none { it.extension == "srs" })
    }

    @Test
    fun `missing catalog identifier fails before fetching`() = runTest {
        var fetched = false
        val store = AndroidRuleSetStore(directory) { _, _, _ -> fetched = true }
        assertFailsWith<IllegalArgumentException> {
            val sources = RoutingGroupSources(ruleSets = listOf("missing-rule-set"))
            val group = config.groups.single().copy(sources = sources)
            store.prepare(config.copy(groups = listOf(group)))
        }
        assertFalse(fetched)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun `failed publish preserves existing destination and removes the temporary file`() = runTest {
        val store = AndroidRuleSetStore(directory) { _, file, _ ->
            file.writeBytes(testRuleSetBytes())
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(remote.url.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            File(directory, "$hash.srs").mkdir()
        }
        assertFailsWith<IllegalStateException> { store.prepare(config) }
        val entries = directory.listFiles()!!
        assertEquals(1, entries.size)
        assertTrue(entries.single().isDirectory)
        assertEquals(null, store.remotePath(remote))
    }

    @Test
    fun `streaming download enforces its limit before writing excess bytes`() {
        fun input(size: Int): InputStream = object : InputStream() {
            var remaining = size

            override fun read(): Int {
                if (remaining == 0) return -1
                remaining--
                return 0
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0) return -1
                val count = minOf(remaining, length)
                buffer.fill(0, offset, offset + count)
                remaining -= count
                return count
            }
        }
        var written = 0
        val output = object : OutputStream() {
            override fun write(value: Int) {
                written++
            }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                written += length
            }
        }
        copyRuleSet(input(AndroidRuleSetStore.MAX_RULE_SET_BYTES), output)
        assertEquals(AndroidRuleSetStore.MAX_RULE_SET_BYTES, written)
        written = 0
        assertFailsWith<IllegalStateException> {
            copyRuleSet(input(AndroidRuleSetStore.MAX_RULE_SET_BYTES + 1), output)
        }
        assertEquals(AndroidRuleSetStore.MAX_RULE_SET_BYTES, written)
    }

    @Test
    fun `download refuses unencrypted URLs before creating a destination`() {
        val destination = File(directory, "download.srs")
        for (url in listOf("http://example.org/rules", "file:///tmp/rules", "HTTPS://example.org/rules")) {
            assertFailsWith<IllegalArgumentException> { downloadRuleSet(url, destination, 1000) }
            assertFalse(destination.exists())
        }
    }

    @Test
    fun `resolver accepts numeric answers and fails closed on invalid or missing addresses`() {
        val owner = Class.forName("ru.ozero.app.vpn.routing.AndroidRuleSetStoreKt")
        fun dns(name: String): Dns = owner.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(null) as Dns
        }
        val bootstrap = dns("bootstrapDns")
        assertEquals(listOf("1.1.1.1", "1.0.0.1"), bootstrap.lookup("cloudflare-dns.com").map { it.hostAddress })
        assertFailsWith<UnknownHostException> { bootstrap.lookup("example.org") }

        mockkConstructor(DohResolver::class)
        try {
            var ipv4: DohResult = DohResult.Ok(
                listOf("192.0.2.1", "::1", "1.2.3", "256.1.2.3", "-1.2.3.4", "x.2.3.4"),
            )
            var ipv6: DohResult = DohResult.Failure("missing")
            coEvery { anyConstructed<DohResolver>().resolve(any()) } answers { ipv4 }
            coEvery { anyConstructed<DohResolver>().resolveAAAA(any()) } answers { ipv6 }
            val resolver = dns("ruleSetDns")
            val addresses = resolver.lookup("example.org")
            assertEquals(2, addresses.size)
            assertEquals("192.0.2.1", addresses.first().hostAddress)
            assertTrue(addresses.last().isLoopbackAddress)
            ipv4 = DohResult.Failure("no A")
            ipv6 = DohResult.Ok(listOf("2001:db8::1"))
            assertTrue(resolver.lookup("example.org").single() is Inet6Address)
            ipv6 = DohResult.Ok(listOf("1.2.3", "256.1.2.3", "2001:db8::invalid"))
            assertFailsWith<UnknownHostException> { resolver.lookup("example.org") }
            ipv6 = DohResult.Failure("no AAAA")
            assertFailsWith<UnknownHostException> { resolver.lookup("example.org") }
        } finally {
            unmockkConstructor(DohResolver::class)
        }
    }

    @Test
    fun `socket factory refuses unprotected sockets and hostnames`() {
        val factory = Class.forName("ru.ozero.app.vpn.routing.RuleSetSocketFactory")
            .getDeclaredField("INSTANCE").let {
                it.isAccessible = true
                it.get(null) as SocketFactory
            }
        mockkObject(VpnSocketProtectorHolder)
        try {
            every { VpnSocketProtectorHolder.isBound() } returns false
            factory.createSocket().use { assertFalse(it.isClosed) }
            every { VpnSocketProtectorHolder.isBound() } returns true
            var attempted: Socket? = null
            every { VpnSocketProtectorHolder.protectSocket(any()) } answers {
                attempted = firstArg()
                false
            }
            assertFailsWith<java.io.IOException> { factory.createSocket() }
            assertTrue(assertNotNull(attempted).isClosed)
            every { VpnSocketProtectorHolder.protectSocket(any()) } returns true
            factory.createSocket().use { assertFalse(it.isClosed) }
            assertFailsWith<java.io.IOException> { factory.createSocket("example.org", 443) }
        } finally {
            unmockkObject(VpnSocketProtectorHolder)
        }
    }

    @Test
    fun `download checks response and size before publishing bytes`() {
        val client = mockk<OkHttpClient>()
        val call = mockk<Call>()
        val request = Request.Builder().url("https://example.org/rules.srs").build()
        fun response(code: Int, body: ResponseBody?): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body)
            .build()
        every { client.newCall(any()) } returns call
        every { call.timeout() } returns Timeout()
        val destination = File(directory, "download.srs")
        every { call.execute() } answers { response(503, "unavailable".toResponseBody()) }
        assertFailsWith<IllegalStateException> { downloadRuleSet(request.url.toString(), destination, 1000, client) }
        assertFalse(destination.exists())

        every { call.execute() } answers { response(200, null) }
        assertFailsWith<IllegalStateException> { downloadRuleSet(request.url.toString(), destination, 1000, client) }
        assertFalse(destination.exists())

        val oversized = mockk<ResponseBody>(relaxed = true)
        every { oversized.contentLength() } returns AndroidRuleSetStore.MAX_RULE_SET_BYTES.toLong() + 1
        every { call.execute() } answers { response(200, oversized) }
        assertFailsWith<IllegalStateException> { downloadRuleSet(request.url.toString(), destination, 1000, client) }
        assertFalse(destination.exists())

        val bytes = testRuleSetBytes()
        every { call.execute() } answers { response(200, bytes.toResponseBody()) }
        downloadRuleSet(request.url.toString(), destination, 1000, client)
        assertContentEquals(bytes, destination.readBytes())
    }
}
