package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

class DesktopRuleSetAccessBoundaryTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `URL authority and fetch budgets reject unsafe inputs before network access`() {
        val unsafe = listOf(
            "http://example.org/a.srs", "https://user@example.org/a.srs", "https://example.org/a.srs#fragment",
            "https://example.org:0/a.srs", "https://example.org:65536/a.srs", "https://example.org./a.srs",
            "https://127.0.0.1/a.srs", "https://[::1]/a.srs", "https://192.168.0.1/a.srs",
        )
        unsafe.forEach { assertFalse(isSafeRuleSetUri(URI(it)), it) }
        assertTrue(isSafeRuleSetUri(URI("HTTPS://example.org:443/a.srs?revision=1")))
        assertThrows(IllegalArgumentException::class.java) {
            RuleSetFetcher.Https.fetchWithTimeout("https://example.org/a.srs", 0, 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RuleSetFetcher.Https.fetchWithTimeout("https://example.org/a.srs", 10, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RuleSetFetcher.Https.fetchWithTimeout("https://example.org/a.srs", 10, 60_001)
        }
    }

    @Test
    fun `modified regional definitions never alias the installed country package`() {
        val original = RemoteRuleSet(
            "region-geoip-ca",
            "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/ca.srs",
            RuleSetKind.IP,
        )
        val installed = Files.createDirectories(root.resolve("installed"))
        val file = Files.writeString(installed.resolve("region-geoip-ca.srs"), "SRSinstalled")
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"),
            bundledDirectory = installed,
            fetcher = { _, _ -> error("must not fetch") },
            validatorFactory = { RuleSetValidator {} },
            resourceReader = { null },
        )
        assertEquals(file.toString(), store.remotePath(original))
        listOf(
            original.copy(id = "custom-ca"),
            original.copy(kind = RuleSetKind.DOMAIN),
            original.copy(url = original.url + "?revision=1"),
            original.copy(url = original.url.replace("ca.srs", "us.srs")),
            original.copy(url = original.url.replace("raw.githubusercontent.com", "example.org")),
        ).forEach { assertNull(store.remotePath(it), it.toString()) }
        Files.writeString(file, "not an SRS")
        assertNull(store.remotePath(original))
    }

    @Test
    fun `preparation refuses excess missing lists without fetching or writing state`() {
        val remotes = (1..9).map {
            RemoteRuleSet("custom-$it", "https://example.org/$it.srs", RuleSetKind.IP)
        }
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "g", "Group", true, RoutingGroupAction.Auto, RoutingGroupSources(remoteRuleSets = remotes),
                ),
            ),
        )
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"),
            bundledDirectory = null,
            fetcher = { _, _ -> error("must not fetch over the preparation limit") },
            validatorFactory = { RuleSetValidator {} },
            resourceReader = { null },
        )
        val failure = assertThrows(IOException::class.java) { store.prepare(config) }
        assertTrue(failure.message.orEmpty().contains("Too many missing"))
        assertTrue(Files.notExists(store.cacheDirectory))
    }

    @Test
    fun `invalid packaged bytes are not selected for a region`() {
        val remote = RemoteRuleSet(
            "region-geoip-ca",
            "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/ca.srs",
            RuleSetKind.IP,
        )
        for (bytes in listOf(byteArrayOf(), "SR".toByteArray(), "HTML".toByteArray())) {
            val store = DesktopRuleSetStore(
                root.resolve("ozero/rulesets"),
                bundledDirectory = null,
                resourceReader = { ByteArrayInputStream(bytes) },
            )
            assertNull(store.remotePath(remote))
        }
    }

    @Test
    fun `unreadable classpath resources are missing until validated downloads replace them`() {
        val entry = checkNotNull(RuleSetCatalog.find("geoip:ru"))
        val remote = RemoteRuleSet(
            "region-geoip-ca",
            "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/ca.srs",
            RuleSetKind.IP,
        )
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "selected", "Selected", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(ruleSets = listOf(entry.id), remoteRuleSets = listOf(remote)),
                ),
            ),
        )
        val fetched = mutableListOf<String>()
        var validated = 0
        val store = DesktopRuleSetStore(
            root.resolve("ozero/rulesets"),
            bundledDirectory = null,
            fetcher = { url, _ ->
                fetched += url
                "SRSdownload".toByteArray()
            },
            validatorFactory = { RuleSetValidator { validated++ } },
            resourceReader = {
                object : InputStream() {
                    override fun read(): Int = throw IOException("unreadable fixture")
                }
            },
        )
        assertNull(store.catalogPath(entry))
        assertNull(store.remotePath(remote))
        val status = store.status(config)
        assertEquals(RuleSetStatus.Source.MISSING, status.single { it.fileName == entry.cacheFileName }.source)
        assertEquals(RuleSetStatus.Source.MISSING, status.single { it.title == remote.url }.source)
        store.prepare(config)
        assertEquals(listOf(entry.url, remote.url), fetched)
        assertEquals(2, validated)
        assertEquals("SRSdownload", Files.readString(Path.of(checkNotNull(store.catalogPath(entry)))))
        assertEquals("SRSdownload", Files.readString(Path.of(checkNotNull(store.remotePath(remote)))))
    }
}
