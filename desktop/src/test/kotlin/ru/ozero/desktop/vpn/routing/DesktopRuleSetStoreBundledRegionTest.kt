package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind

class DesktopRuleSetStoreBundledRegionTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `cache directory must be an absolute ozero rulesets directory`() {
        assertThrows(IllegalArgumentException::class.java) { DesktopRuleSetStore(root.resolve("elsewhere")) }
        assertThrows(IllegalArgumentException::class.java) { DesktopRuleSetStore(Path.of("ozero/rulesets")) }
        assertEquals(Path.of("/usr/lib/ozero/rulesets"), DesktopRuleSetStore.defaultBundledDirectory("Linux"))
        assertNull(DesktopRuleSetStore.defaultBundledDirectory("Windows 11"))
    }

    @Test
    fun `a bundled classpath rule-set is extracted to the helper-approved cache`() {
        val entry = RuleSetCatalog.find("geoip:ru")!!
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"),
            bundledDirectory = null,
            fetcher = { _, _ -> error("not used") },
            validatorFactory = { RuleSetValidator {} },
            resourceReader = { path ->
                if (path == "/rulesets/${entry.fileName}") {
                    ByteArrayInputStream("SRSfixture test payload".toByteArray())
                } else {
                    null
                }
            },
        )

        val path = store.catalogPath(entry)

        assertTrue(Path.of(checkNotNull(path)).parent == store.cacheDirectory)
        assertTrue(Path.of(checkNotNull(path)).fileName.toString().startsWith("bundled-"))
        assertTrue(Files.readString(Path.of(checkNotNull(path))).startsWith("SRSfixture"))
        assertEquals(
            RuleSetStatus.Source.PACKAGE,
            store.status(RoutingConfig()).single { it.fileName == entry.fileName }.source,
        )
    }

    @Test
    fun `corrupt cache with stale digest cannot shadow the bundled classpath version`() {
        val entry = RuleSetCatalog.find("geoip:ru")!!
        val cache = root.resolve("ozero/rulesets")
        Files.createDirectories(cache)
        Files.writeString(cache.resolve(entry.fileName), "SRSstale user cache")
        Files.writeString(
            cache.resolve("state.json"),
            JSONObject().put(
                "files",
                JSONObject().put(entry.cacheFileName, JSONObject().put("sha256", "0".repeat(64))),
            ).toString(),
        )
        val store = DesktopRuleSetStore(
            cache,
            bundledDirectory = null,
            fetcher = { _, _ -> error("not used") },
            validatorFactory = { RuleSetValidator {} },
            resourceReader = { path ->
                if (path == "/rulesets/${entry.fileName}") {
                    ByteArrayInputStream("SRSfixture test payload".toByteArray())
                } else {
                    null
                }
            },
        )

        val path = store.catalogPath(entry)

        assertTrue(Path.of(checkNotNull(path)).fileName.toString().startsWith("bundled-"))
        assertTrue(Files.readString(Path.of(checkNotNull(path))).startsWith("SRSfixture"))
        assertEquals("SRSstale user cache", Files.readString(cache.resolve(entry.fileName)))
    }

    @Test
    fun `selected country GeoIP can be prepared from the exact packaged resource without network`() {
        val remote = RemoteRuleSet(
            "region-geoip-ca",
            "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/ca.srs",
            RuleSetKind.IP,
        )
        val bytes = "SRSbundled Canada GeoIP".toByteArray()
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "region-ca", "Canada", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(remoteRuleSets = listOf(remote)),
                ),
            ),
        )
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"),
            bundledDirectory = null,
            fetcher = { _, _ -> error("packaged resource should prevent a network request") },
            validatorFactory = { RuleSetValidator {} },
            resourceReader = { path ->
                if (path == "/rulesets/region-geoip-ca.srs") {
                    ByteArrayInputStream(bytes)
                } else {
                    null
                }
            },
        )

        store.prepare(config)

        val prepared = checkNotNull(store.remotePath(remote))
        assertTrue(Path.of(prepared).fileName.toString().startsWith("bundled-"))
        assertArrayEquals(bytes, Files.readAllBytes(Path.of(prepared)))
        assertEquals(
            RuleSetStatus.Source.PACKAGE,
            store.status(config).single { it.title == remote.url }.source,
        )
    }

    @Test
    fun `packaged country GeoIP does not satisfy a different remote id or URL`() {
        val packaged = RemoteRuleSet(
            "region-geoip-ca",
            "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/ca.srs",
            RuleSetKind.IP,
        )
        val differentId = packaged.copy(id = "custom-ca")
        val differentKind = packaged.copy(kind = RuleSetKind.DOMAIN)
        val differentUrl = packaged.copy(url = "https://rules.example/ca.srs")
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"),
            bundledDirectory = null,
            fetcher = { _, _ -> error("not used") },
            validatorFactory = { RuleSetValidator {} },
            resourceReader = { path ->
                if (path == "/rulesets/region-geoip-ca.srs") {
                    ByteArrayInputStream("SRSfixture".toByteArray())
                } else {
                    null
                }
            },
        )

        assertNull(store.remotePath(differentId))
        assertNull(store.remotePath(differentKind))
        assertNull(store.remotePath(differentUrl))
    }

    @Test
    fun `packaged China and Iran GeoSite rule-sets are available offline for exact definitions`() {
        val commit = "96515f9ae379c7d22e6a0c6d09ce1c744dc73968"
        val china = RemoteRuleSet(
            "region-geosite-cn",
            "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/$commit/geo/geosite/cn.srs",
            RuleSetKind.DOMAIN,
        )
        val iran = RemoteRuleSet(
            "region-geosite-ir",
            "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/$commit/geo/geosite/category-ir.srs",
            RuleSetKind.DOMAIN,
        )
        val resources = mapOf(
            "/rulesets/region-geosite-cn.srs" to "SRSchina domain rules".toByteArray(),
            "/rulesets/region-geosite-ir.srs" to "SRSiran domain rules".toByteArray(),
        )
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "regions", "Regions", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(remoteRuleSets = listOf(china, iran)),
                ),
            ),
        )
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"),
            bundledDirectory = null,
            fetcher = { _, _ -> error("verified package resources must work offline") },
            validatorFactory = { RuleSetValidator {} },
            resourceReader = { path -> resources[path]?.let { bytes -> ByteArrayInputStream(bytes) } },
        )

        store.prepare(config)

        val expectedFiles = listOf(
            china to resources.getValue("/rulesets/region-geosite-cn.srs"),
            iran to resources.getValue("/rulesets/region-geosite-ir.srs"),
        )
        for ((remote, expected) in expectedFiles) {
            val packaged = Path.of(checkNotNull(store.remotePath(remote)))
            assertTrue(packaged.fileName.toString().startsWith("bundled-"))
            assertArrayEquals(expected, Files.readAllBytes(packaged))
            assertEquals(
                RuleSetStatus.Source.PACKAGE,
                store.status(config).single { it.title == remote.url }.source,
            )
        }
        assertNull(store.remotePath(china.copy(id = "custom-cn")))
        assertNull(store.remotePath(iran.copy(kind = RuleSetKind.IP)))
        assertNull(store.remotePath(iran.copy(url = "https://rules.example/category-ir.srs")))
        assertNull(
            store.remotePath(
                china.copy(url = china.url.replace(commit, "0".repeat(commit.length))),
            ),
        )
    }
}
