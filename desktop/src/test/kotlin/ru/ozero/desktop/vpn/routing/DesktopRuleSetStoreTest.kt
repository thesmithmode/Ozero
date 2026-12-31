package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.json.JSONObject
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
        DesktopRuleSetStore(root.resolve("ozero/rulesets"), bundled, fetcher, { RuleSetValidator {} }) { now }

    @Test
    fun `failed metadata publication never exposes an uncommitted remote version`() {
        var payload = "SRSold"
        val store = store({ _, _ -> payload.toByteArray() })
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        val original = checkNotNull(store.remotePath(remote))
        val unrelated = Files.writeString(store.cacheDirectory.resolve("remote-unrelated.srs"), "SRSother")
        val before = Files.newDirectoryStream(store.cacheDirectory, "remote-*.srs").use { it.toSet() }
        val state = store.cacheDirectory.resolve("state.json")
        val originalState = Files.readString(state)
        Files.delete(state)
        Files.createDirectory(state)
        val marker = Files.writeString(state.resolve("occupied"), "keep")
        try {
            payload = "SRSnew"
            assertThrows(IOException::class.java) { store.updateMissingRemote(listOf(remote)) }
            assertNull(store.remotePath(remote))
            assertEquals("SRSold", Files.readString(Path.of(original)))
            assertEquals("SRSother", Files.readString(unrelated))
            assertEquals(before, Files.newDirectoryStream(store.cacheDirectory, "remote-*.srs").use { it.toSet() })
        } finally {
            Files.delete(marker)
            Files.delete(state)
            Files.writeString(state, originalState)
        }
        assertEquals(original, store.remotePath(remote))
    }

    @Test
    fun `failed metadata publication preserves a remote version that already existed`() {
        var payload = "SRSold"
        val store = store({ _, _ -> payload.toByteArray() })
        store.updateMissingRemote(listOf(remote))
        val state = store.cacheDirectory.resolve("state.json")
        val originalState = Files.readString(state)
        payload = "SRSnew"
        store.updateMissingRemote(listOf(remote))
        val existing = Path.of(checkNotNull(store.remotePath(remote)))
        Files.writeString(state, originalState)
        Files.delete(state)
        Files.createDirectory(state)
        val marker = Files.writeString(state.resolve("occupied"), "keep")
        try {
            assertThrows(IOException::class.java) { store.updateMissingRemote(listOf(remote)) }
            assertEquals("SRSnew", Files.readString(existing))
        } finally {
            Files.delete(marker)
            Files.delete(state)
            Files.writeString(state, originalState)
        }
        assertEquals("SRSold", Files.readString(Path.of(checkNotNull(store.remotePath(remote)))))
    }

    @Test
    fun `failed catalog replacement preserves other successful updates`() {
        val entries = RuleSetCatalog.bundled.take(2)
        assertEquals(2, entries.size)
        val directory = root.resolve("ozero/rulesets")
        Files.createDirectories(directory)
        Files.writeString(directory.resolve(entries[0].cacheFileName), "SRSold")
        val store = DesktopRuleSetStore(
            directory, bundledDirectory = null, resourceReader = { null },
            fetcher = { _, _ -> "SRSnew".toByteArray() }, validatorFactory = { RuleSetValidator {} },
            ruleSetMove = { source, target ->
                if (target.fileName.toString() == entries[0].cacheFileName &&
                    source.fileName.toString().startsWith(".rule-set-") &&
                    !source.fileName.toString().startsWith(".rule-set-restore-")
                ) throw IOException("replacement refused")
                moveRuleSetFile(source, target)
            },
        )
        val report = store.update(RoutingConfig())
        assertTrue(report.failed.containsKey(entries[0].cacheFileName))
        assertTrue(report.updated.contains(entries[1].cacheFileName))
        assertEquals("SRSold", Files.readString(directory.resolve(entries[0].cacheFileName)))
        assertEquals("SRSnew", Files.readString(directory.resolve(entries[1].cacheFileName)))
    }

    @Test
    fun `failed remote replacement preserves other successful updates`() {
        fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val directory = root.resolve("ozero/rulesets")
        Files.createDirectories(directory)
        val name = DesktopRuleSetStore.remoteFileName(remote)
        val contentHash = hash("SRSnew")
        val blocked = directory.resolve("remote-${hash("$name:$contentHash")}.srs")
        Files.createDirectory(blocked)
        val other = remote.copy(id = "other", url = "https://example.com/other.srs")
        val store = DesktopRuleSetStore(
            directory, bundledDirectory = null, resourceReader = { null },
            fetcher = { _, _ -> "SRSnew".toByteArray() }, validatorFactory = { RuleSetValidator {} },
        )
        val report = store.updateMissingRemote(listOf(remote, other))
        assertTrue(report.failed.containsKey(name))
        assertTrue(report.updated.contains(DesktopRuleSetStore.remoteFileName(other)))
        assertTrue(Files.isDirectory(blocked))
        assertEquals("SRSnew", Files.readString(Path.of(checkNotNull(store.remotePath(other)))))
    }

    @Test
    fun `failed metadata publication rolls back catalog and remote updates together`() {
        val entry = RuleSetCatalog.bundled.first()
        val directory = root.resolve("ozero/rulesets")
        Files.createDirectories(directory)
        val catalog = Files.writeString(directory.resolve(entry.cacheFileName), "SRSold")
        val unrelated = Files.writeString(directory.resolve("remote-unrelated.srs"), "SRSother")
        val state = Files.createDirectory(directory.resolve("state.json"))
        Files.writeString(state.resolve("occupied"), "keep")
        val store = DesktopRuleSetStore(
            directory, bundledDirectory = null, resourceReader = { null },
            fetcher = { _, _ -> "SRSnew".toByteArray() }, validatorFactory = { RuleSetValidator {} },
        )
        assertThrows(IOException::class.java) { store.update(config) }
        assertEquals("SRSold", Files.readString(catalog))
        assertEquals("SRSother", Files.readString(unrelated))
        assertEquals(setOf(unrelated), Files.newDirectoryStream(directory, "remote-*.srs").use { it.toSet() })
    }

    @Test
    fun `malformed remote metadata cannot select a cached file`() {
        val store = store({ _, _ -> "SRSold".toByteArray() })
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        val original = checkNotNull(store.remotePath(remote))
        val state = store.cacheDirectory.resolve("state.json")
        val originalState = Files.readString(state)
        for (hash in listOf("", "../outside", "a".repeat(63), "A".repeat(64), "0".repeat(64))) {
            val modified = JSONObject(originalState)
            modified.getJSONObject("files").getJSONObject("remote-mine.srs").put("sha256", hash)
            Files.writeString(state, modified.toString())
            assertNull(store.remotePath(remote))
            assertEquals(listOf(remote), store.missingRemote(config))
        }
        Files.writeString(state, originalState)
        assertEquals(original, store.remotePath(remote))
    }

    @Test
    fun `tampered remote is unavailable until validated again and rejected refresh preserves published version`() {
        var payload = "SRSoriginal".toByteArray()
        var reject = false
        var validations = 0
        val store = DesktopRuleSetStore(
            cacheDirectory = root.resolve("ozero/rulesets"),
            bundledDirectory = null,
            fetcher = { _, _ -> payload },
            validatorFactory = {
                RuleSetValidator {
                    validations++
                    if (reject) throw IOException("invalid rules")
                }
            },
        )
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        val published = Path.of(checkNotNull(store.remotePath(remote)))
        assertNull(store.lastUpdate())
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        assertEquals(1, validations)

        payload = "SRSreplacement".toByteArray()
        reject = true
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isNotEmpty())
        assertEquals(published.toString(), store.remotePath(remote))
        assertEquals("SRSoriginal", Files.readString(published))

        Files.writeString(published, "SRStampered")
        assertNull(store.remotePath(remote))
        assertEquals(listOf(remote), store.missingRemote(config))
        reject = false
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        assertEquals("SRSreplacement", Files.readString(Path.of(checkNotNull(store.remotePath(remote)))))
        assertNull(store.lastUpdate())
    }

    @Test
    fun `scheduled refresh skips lists used only by disabled groups`() {
        val downloads = mutableListOf<String>()
        val store = store({ url, _ ->
            downloads += url
            "SRSdata".toByteArray()
        })
        val disabled = config.copy(groups = config.groups.map { it.copy(enabled = false) })

        store.update(disabled)

        assertFalse(downloads.contains(remote.url))
        assertFalse(downloads.contains(checkNotNull(RuleSetCatalog.find("karing:geosite:malware")).url))
        assertEquals(RuleSetCatalog.bundled.size, downloads.size)
        assertTrue(store.status(disabled).any { it.title == remote.url && it.source == RuleSetStatus.Source.MISSING })
    }

    @Test
    fun `partial refresh advances schedule while total failure and on demand updates do not`() {
        var failAll = false
        val store = store({ url, _ ->
            if (failAll || url != remote.url) throw IOException("offline")
            "SRSdata".toByteArray()
        })
        val partial = store.update(config)
        assertEquals(listOf("remote-mine.srs"), partial.updated)
        assertTrue(partial.failed.isNotEmpty())
        val published = checkNotNull(store.remotePath(remote))
        val scheduled = now
        assertEquals(scheduled, store.lastUpdate())
        now = scheduled.plus(Duration.ofHours(24)).minusNanos(1)
        assertFalse(store.isUpdateDue())
        now = now.plusNanos(1)
        assertTrue(store.isUpdateDue())

        failAll = true
        val failed = store.update(config)
        assertTrue(failed.updated.isEmpty())
        assertTrue(failed.failed.isNotEmpty())
        assertEquals(scheduled, store.lastUpdate())
        assertEquals(published, store.remotePath(remote))
        failAll = false
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        assertEquals(scheduled, store.lastUpdate())
        assertTrue(store.isUpdateDue())
    }

    @Test
    fun `full remote cache rejects refresh and preserves the previously published list`() {
        var payload = "SRSold".toByteArray()
        val store = DesktopRuleSetStore(
            cacheDirectory = root.resolve("ozero/rulesets"),
            fetcher = { _, _ -> payload },
            validatorFactory = { RuleSetValidator {} },
            remoteCacheLimit = 6,
        )
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        val original = checkNotNull(store.remotePath(remote))
        payload = "SRSnew".toByteArray()

        val result = store.updateMissingRemote(listOf(remote))

        assertTrue(result.failed.getValue("remote-mine.srs").contains("Кэш удалённых списков заполнен"))
        assertEquals(original, store.remotePath(remote))
        assertEquals("SRSold", Files.readString(Path.of(original)))
    }

    @Test
    fun `remote cache filename fits the Linux helper even for a maximum length ID`() {
        val store = store({ _, _ -> "SRSdata".toByteArray() })
        val longId = remote.copy(id = "a".repeat(128))
        assertTrue(store.updateMissingRemote(listOf(longId)).failed.isEmpty())
        val name = Path.of(checkNotNull(store.remotePath(longId))).fileName.toString()
        assertTrue(Regex("[A-Za-z0-9][A-Za-z0-9._!@-]{0,126}\\.srs").matches(name))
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
        assertTrue(Files.isRegularFile(Path.of(checkNotNull(store.remotePath(remote)))))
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
        val target = Path.of(checkNotNull(store.remotePath(remote)))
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
    fun `decoder rejection preserves the previous file and metadata and removes staging files`() {
        val initial = store({ _, _ -> "SRSold".toByteArray() })
        initial.updateMissingRemote(listOf(remote))
        val target = Path.of(checkNotNull(initial.remotePath(remote)))
        val state = initial.cacheDirectory.resolve("state.json")
        val oldState = Files.readString(state)
        var closed = false
        val rejecting = DesktopRuleSetStore(
            initial.cacheDirectory,
            bundledDirectory = null,
            fetcher = { _, _ -> "SRSbroken".toByteArray() },
            validatorFactory = {
                object : RuleSetValidator {
                    override fun validate(path: Path) {
                        assertEquals("SRSbroken", Files.readString(path))
                        assertFalse(path == target)
                        throw IOException("sing-box отклонил список правил")
                    }

                    override fun close() {
                        closed = true
                    }
                }
            },
            clock = { now },
        )
        val report = rejecting.updateMissingRemote(listOf(remote))
        assertTrue(report.updated.isEmpty())
        assertTrue(report.failed.containsKey("remote-mine.srs"))
        assertEquals("SRSold", Files.readString(target))
        assertEquals(oldState, Files.readString(state))
        assertTrue(closed)
        assertFalse(
            Files.list(initial.cacheDirectory).use { paths ->
                paths.anyMatch { it.fileName.toString().startsWith(".rule-set-") }
            },
        )
    }

    @Tag("native")
    @Test
    fun `native decoder accepts a compiled list and rejects a forged header before replacement`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(javaClass.getResource("/native/singbox/linux-x86_64/sing-box") != null)
        val compiled = root.resolve("valid.srs")
        BundledSingboxRuntime.extract().use { runtime ->
            val source = Files.writeString(
                root.resolve("valid.json"),
                """{"version":3,"rules":[{"domain_regex":["^example[.]org$"]}]}""",
            )
            val process = ProcessBuilder(
                runtime.executable.toString(), "rule-set", "compile", "--output",
                compiled.toString(), source.toString(),
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply { environment()["LD_LIBRARY_PATH"] = runtime.runtimeDirectory.toString() }
                .start()
            try {
                check(process.waitFor(30, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue())
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
        var bytes = Files.readAllBytes(compiled)
        val store = DesktopRuleSetStore(root.resolve("ozero/rulesets"), fetcher = { _, _ -> bytes })
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isEmpty())
        val target = Path.of(checkNotNull(store.remotePath(remote)))
        val previous = Files.readAllBytes(target)
        bytes = byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 0)
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.containsKey("remote-mine.srs"))
        assertTrue(previous.contentEquals(Files.readAllBytes(target)))
    }

    @Test
    fun `remote URL change hides old cache until the new URL downloads successfully`() {
        var fail = false
        var content = "SRS-old"
        val store = store({ _, _ ->
            if (fail) throw IOException("offline")
            content.toByteArray()
        })
        val oldRemote = remote
        val newRemote = remote.copy(url = "https://example.com/new.srs")
        fun configFor(item: RemoteRuleSet) = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "g", "G", true, RoutingGroupAction.Block,
                    RoutingGroupSources(remoteRuleSets = listOf(item))
                ),
            ),
        )

        store.update(configFor(oldRemote))
        val oldPath = store.remotePath(oldRemote)
        assertTrue(Files.isRegularFile(Path.of(checkNotNull(oldPath))))
        assertEquals(
            RuleSetStatus.Source.CACHE,
            store.status(configFor(oldRemote)).single { it.fileName == "remote-mine.srs" }.source,
        )

        fail = true
        val failed = store.update(configFor(newRemote))
        assertTrue(failed.failed.containsKey("remote-mine.srs"))
        assertNull(store.remotePath(newRemote))
        assertEquals(
            RuleSetStatus.Source.MISSING,
            store.status(configFor(newRemote)).single { it.fileName == "remote-mine.srs" }.source,
        )
        assertEquals(oldPath, store.remotePath(oldRemote))

        fail = false
        content = "SRS-new"
        store.update(configFor(newRemote))
        assertNull(store.remotePath(oldRemote))
        val newPath = checkNotNull(store.remotePath(newRemote))
        assertTrue(newPath != oldPath)
        val updatedStatus = store.status(configFor(newRemote)).single { it.fileName == "remote-mine.srs" }
        assertEquals(RuleSetStatus.Source.CACHE, updatedStatus.source)
        assertEquals("https://example.com/new.srs", updatedStatus.title)
        assertEquals("SRS-new", Files.readString(Path.of(newPath)))
        assertEquals("SRS-old", Files.readString(Path.of(checkNotNull(oldPath))))
    }

    @Test
    fun `legacy remote cache remains usable until a new version is published`() {
        var fail = false
        val store = store({ _, _ -> if (fail) throw IOException("offline") else "SRS-old".toByteArray() })
        store.updateMissingRemote(listOf(remote))
        val versioned = Path.of(checkNotNull(store.remotePath(remote)))
        val legacy = store.cacheDirectory.resolve("remote-mine.srs")
        Files.move(versioned, legacy)
        assertEquals(legacy.toString(), store.remotePath(remote))
        fail = true
        assertTrue(store.updateMissingRemote(listOf(remote)).failed.isNotEmpty())
        assertEquals(legacy.toString(), store.remotePath(remote))
        fail = false
        store.updateMissingRemote(listOf(remote))
        assertEquals(versioned.toString(), store.remotePath(remote))
        assertEquals("SRS-old", Files.readString(legacy))
    }

    @Test
    fun `an interrupted URL update keeps the prior cache and metadata consistent`() {
        var content = "SRS-old"
        val store = store({ _, _ -> content.toByteArray() })
        val oldRemote = remote
        val newRemote = remote.copy(url = "https://example.com/new.srs")
        store.updateMissingRemote(listOf(oldRemote))
        val oldPath = checkNotNull(store.remotePath(oldRemote))
        val state = store.cacheDirectory.resolve("state.json")
        val priorState = Files.readString(state)
        content = "SRS-new"
        store.updateMissingRemote(listOf(newRemote))
        Files.writeString(state, priorState)

        assertEquals(oldPath, store.remotePath(oldRemote))
        assertEquals("SRS-old", Files.readString(Path.of(oldPath)))
        assertNull(store.remotePath(newRemote))
    }

    @Test
    fun `remote cache is rejected when file replacement precedes metadata publication`() {
        val store = store({ _, _ -> "SRS-old".toByteArray() })
        store.update(config)
        val target = Path.of(checkNotNull(store.remotePath(remote)))
        Files.writeString(target, "SRS-new")

        assertNull(store.remotePath(remote))
        assertEquals(RuleSetStatus.Source.MISSING, store.status(config).last().source)

        store.updateMissingRemote(listOf(remote))
        assertEquals("SRS-old", Files.readString(Path.of(checkNotNull(store.remotePath(remote)))))
    }

    @Test
    fun `malformed state timestamps are ignored`() {
        val store = store({ _, _ -> "SRSdata".toByteArray() })
        store.update(config)
        val stateFile = store.cacheDirectory.resolve("state.json")
        val state = org.json.JSONObject(Files.readString(stateFile))
        state.put("lastUpdate", "not-a-timestamp")
        state.getJSONObject("files").getJSONObject("remote-mine.srs").put("updatedAt", "also-invalid")
        Files.writeString(stateFile, state.toString())

        assertNull(store.lastUpdate())
        assertTrue(store.isUpdateDue())
        val remoteStatus = store.status(config).single { it.fileName == "remote-mine.srs" }
        assertEquals(RuleSetStatus.Source.CACHE, remoteStatus.source)
        assertNull(remoteStatus.updatedAt)
    }

    @Test
    fun `unchanged downloads do not rewrite files and corrupt files are ignored`() {
        val store = store({ _, _ -> "SRSsame".toByteArray() })
        store.update(config)
        val target = Path.of(checkNotNull(store.remotePath(remote)))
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
        val store = store({ _, _ -> ByteArray(0) })
        val preset = RoutingPresets.russia()
        val disabled = store.wanted(preset).map { it.first }
        assertEquals(RuleSetCatalog.bundled.size, disabled.size)
        assertFalse("karing-geosite-malware.srs" in disabled)

        val enabled = preset.copy(
            groups = preset.groups.map {
                if (it.id == "ru-malware") it.copy(enabled = true) else it
            },
        )
        val wanted = store.wanted(enabled).map { it.first }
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

    @Test
    fun `https fetcher rejects URL forms that can target local services`() {
        listOf(
            "https://127.0.0.1/rules.srs",
            "https://[::1]/rules.srs",
            "https://user@example.com/rules.srs",
        ).forEach { url ->
            assertThrows(IllegalArgumentException::class.java) { RuleSetFetcher.Https.fetch(url, 10) }
        }
        assertTrue(isSafeRuleSetUri(URI("https://example.com:8443/rules.srs")))
        assertFalse(isSafeRuleSetUri(URI("https://100.64.0.1/rules.srs")))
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
