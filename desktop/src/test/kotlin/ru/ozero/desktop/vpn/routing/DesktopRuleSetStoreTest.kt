package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind

class DesktopRuleSetStoreTest {
    @TempDir
    lateinit var root: Path

    private var now = Instant.parse("2026-12-14T10:00:00Z")
    private val remote = RemoteRuleSet("mine", "https://example.com/mine.srs", RuleSetKind.DOMAIN)
    private val config = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                "g", "G", true, RoutingGroupAction.Block,
                RoutingGroupSources(
                    ruleSets = listOf("karing:geosite:malware"),
                    remoteRuleSets = listOf(
                        remote,
                        remote.copy(url = "https://example.com/dup.srs").let {
                            it
                        }
                    ).distinctBy { it.id }
                )
            ),
        ),
    )

    private fun store(fetcher: RuleSetFetcher, bundled: Path? = null) =
        DesktopRuleSetStore(root.resolve("ozero/rulesets"), bundled, fetcher) { now }

    @Test
    fun `cache directory must be an absolute ozero rulesets directory`() {
        assertThrows(IllegalArgumentException::class.java) { DesktopRuleSetStore(root.resolve("elsewhere")) }
        assertThrows(IllegalArgumentException::class.java) { DesktopRuleSetStore(Path.of("ozero/rulesets")) }
        assertEquals(Path.of("/usr/lib/ozero/rulesets"), DesktopRuleSetStore.defaultBundledDirectory("Linux"))
        assertNull(DesktopRuleSetStore.defaultBundledDirectory("Windows 11"))
    }

    @Test
    fun `packaged lists are used until a refresh succeeds and cached lists win afterwards`() {
        val bundled = Files.createDirectories(root.resolve("pkg"))
        val telegram = RuleSetCatalog.find("geosite:telegram")!!
        Files.write(bundled.resolve(telegram.fileName), "SRSpackaged".toByteArray())
        val downloads = mutableListOf<String>()
        val store =
            store({ url, _ ->
                downloads += url
                "SRSfresh-${url.substringAfterLast('/')}".toByteArray()
            }, bundled)
        assertEquals(bundled.resolve(telegram.fileName).toString(), store.catalogPath(telegram))
        assertNull(store.catalogPath(RuleSetCatalog.find("karing:geosite:malware")!!))
        assertNull(store.remotePath(remote))
        assertTrue(store.isUpdateDue())
        assertNull(store.lastUpdate())
        assertEquals(
            RuleSetStatus.Source.PACKAGE,
            store.status(config).first {
                it.fileName == telegram.fileName
            }.source
        )

        val report = store.update(config)
        assertTrue(report.failed.isEmpty(), report.failed.toString())
        assertEquals(RuleSetCatalog.bundled.size + 2, report.updated.size)
        assertTrue(downloads.contains("https://example.com/mine.srs"))
        assertTrue(downloads.contains(RuleSetCatalog.find("karing:geosite:malware")!!.url))
        assertEquals(store.cacheDirectory.resolve(telegram.cacheFileName).toString(), store.catalogPath(telegram))
        assertEquals(store.cacheDirectory.resolve("remote-mine.srs").toString(), store.remotePath(remote))
        assertEquals(now, store.lastUpdate())
        assertFalse(store.isUpdateDue())
        now = now.plus(Duration.ofHours(25))
        assertTrue(store.isUpdateDue())
        val status = store.status(config).first { it.fileName == telegram.cacheFileName }
        assertEquals(RuleSetStatus.Source.CACHE, status.source)
        assertEquals(64, status.sha256!!.length)
        assertEquals("SRSfresh-geosite-telegram.srs".length.toLong(), status.sizeBytes)
        assertEquals(Instant.parse("2026-12-14T10:00:00Z"), status.updatedAt)
        assertEquals("https://example.com/mine.srs", store.status(config).last().title)
    }

    @Test
    fun `failed or invalid downloads keep the previous version`() {
        var mode = "ok"
        val store = store({ url, max ->
            when (mode) {
                "ok" -> "SRSv1".toByteArray()
                "io" -> throw IOException("offline")
                "html" -> "<html>".toByteArray()
                "huge" -> ByteArray(max + 1) { 'S'.code.toByte() }
                else -> throw IllegalArgumentException("bad url $url")
            }
        })
        store.update(config)
        val target = store.cacheDirectory.resolve("remote-mine.srs")
        for (failure in listOf("io", "html", "huge", "arg")) {
            mode = failure
            val report = store.update(config)
            assertTrue(report.updated.isEmpty(), failure)
            assertTrue(report.failed.containsKey("remote-mine.srs"), failure)
            assertEquals("SRSv1", Files.readString(target), failure)
            assertEquals(target.toString(), store.remotePath(remote))
        }
        mode = "html"
        assertEquals("файл не является списком правил sing-box", store.update(config).failed["remote-mine.srs"])
    }

    @Test
    fun `unchanged downloads do not rewrite files and corrupt files are ignored`() {
        val store = store({ _, _ -> "SRSsame".toByteArray() })
        store.update(config)
        val target = store.cacheDirectory.resolve("remote-mine.srs")
        val before = Files.getLastModifiedTime(target)
        Thread.sleep(20)
        store.update(config)
        assertEquals(before, Files.getLastModifiedTime(target))
        Files.writeString(target, "XX")
        assertNull(store.remotePath(remote))
        assertEquals(RuleSetStatus.Source.MISSING, store.status(config).last().source)
        store.update(config)
        assertEquals("SRSsame", Files.readString(target))
        Files.writeString(store.cacheDirectory.resolve("state.json"), "{broken")
        assertNull(store.lastUpdate())
    }

    @Test
    fun `wanted covers packaged lists and lists used by the config only`() {
        val wanted = store({ _, _ -> ByteArray(0) }).wanted(RoutingPresets.russia()).map { it.first }
        assertEquals(RuleSetCatalog.bundled.size + 5, wanted.size, "packaged + five Karing malware lists")
        assertTrue("karing-geosite-malware.srs" in wanted)
        assertFalse("geosite-ru-blocked-all.srs" in wanted)
        assertTrue(DesktopRuleSetStore.isRuleSet("SRS".toByteArray()))
        assertFalse(DesktopRuleSetStore.isRuleSet("SR".toByteArray()))
    }

    @Test
    fun `https fetcher refuses plain http`() {
        assertThrows(IllegalArgumentException::class.java) {
            RuleSetFetcher.Https.fetch("http://example.com/a.srs", 10)
        }
    }

    /** Live: the real list from runetfreedom downloads, passes the checks and matches telegram.org in sing-box. */
    @Tag("native")
    @Test
    fun `live refresh of the Telegram list matches telegram org in the bundled sing-box`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(javaClass.getResource("/native/singbox/linux-x86_64/sing-box") != null)
        val telegram = RuleSetCatalog.find("geosite:telegram")!!
        val bytes = try {
            RuleSetFetcher.Https.fetch(telegram.url, DesktopRuleSetStore.MAX_BYTES)
        } catch (offline: IOException) {
            assumeTrue(System.getenv("CI") == null, "network unavailable: ${offline.message}")
            throw offline
        }
        assertTrue(DesktopRuleSetStore.isRuleSet(bytes))
        val store = store({ url, max -> if (url == telegram.url) bytes else RuleSetFetcher.Https.fetch(url, max) })
        val path = Path.of(
            store.catalogPath(telegram) ?: run {
                store.update(RoutingConfig())
                store.catalogPath(telegram)!!
            }
        )
        BundledSingboxRuntime.extract().use { runtime ->
            val process = ProcessBuilder(
                runtime.executable.toString(),
                "rule-set",
                "match",
                "-f",
                "binary",
                path.toString(),
                "telegram.org",
            )
                .redirectErrorStream(true)
                .apply { environment()["LD_LIBRARY_PATH"] = runtime.runtimeDirectory.toString() }
                .start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), output)
            assertTrue(output.contains("match", ignoreCase = true), output)
        }
    }
}
