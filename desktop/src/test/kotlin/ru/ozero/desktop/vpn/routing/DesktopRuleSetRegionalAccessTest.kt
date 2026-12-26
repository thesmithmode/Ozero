package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingRegionSelection
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind

class DesktopRuleSetRegionalAccessTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `all packaged lists and country selections resolve offline on both desktop layouts`() {
        val (packaged, countries) = readPackaged()
        assertEquals(250, countries.size)
        assertEquals(38, RuleSetCatalog.bundled.size)
        assertEquals(290, packaged.size)
        val installed = Files.createDirectories(root.resolve("installed"))
        packaged.forEach { (name, bytes) -> Files.write(installed.resolve(name), bytes) }
        for (linux in listOf(true, false)) verifyStore(packaged, countries, installed, linux)
    }

    private fun readPackaged(): Pair<Map<String, ByteArray>, List<String>> {
        val archive = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .map { it.resolve("desktop/rulesets/vendor/region-rule-sets.zip") }
            .first { Files.isRegularFile(it) }
        val packaged = mutableMapOf<String, ByteArray>()
        val countries = mutableListOf<String>()
        ZipFile(archive.toFile()).use { zip ->
            zip.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                val path = entry.name
                val name = when {
                    path.startsWith("ru/") -> path.removePrefix("ru/")
                    path.matches(Regex("geoip/[a-z]{2}\\.srs")) -> {
                        val code = path.substringAfter('/').removeSuffix(".srs")
                        countries += code
                        "region-geoip-$code.srs"
                    }
                    path == "geosite/cn.srs" -> "region-geosite-cn.srs"
                    path == "geosite/category-ir.srs" -> "region-geosite-ir.srs"
                    else -> null
                }
                if (name != null) packaged[name] = zip.getInputStream(entry).use { it.readBytes() }
            }
        }
        return packaged to countries
    }

    private fun verifyStore(
        packaged: Map<String, ByteArray>,
        countries: List<String>,
        installed: Path,
        linux: Boolean,
    ) {
        val store = DesktopRuleSetStore(
            cacheDirectory = root.resolve(if (linux) "linux/ozero/rulesets" else "windows/ozero/rulesets"),
            bundledDirectory = installed.takeIf { linux },
            fetcher = { _, _ -> error("packaged rule-sets must work without network") },
            validatorFactory = { RuleSetValidator {} },
            resourceReader = { path ->
                if (linux) null else packaged[path.removePrefix("/rulesets/")]?.let { ByteArrayInputStream(it) }
            },
        )
        RuleSetCatalog.bundled.forEach { entry ->
            val actual = Path.of(checkNotNull(store.catalogPath(entry)))
            assertArrayEquals(packaged.getValue(entry.fileName), Files.readAllBytes(actual), entry.id)
        }
        countries.forEach { country -> verifyRegion(store, packaged, country, linux) }
        assertTrue(store.status(RoutingConfig()).all { it.source == RuleSetStatus.Source.PACKAGE })
    }

    private fun verifyRegion(
        store: DesktopRuleSetStore,
        packaged: Map<String, ByteArray>,
        country: String,
        linux: Boolean,
    ) {
        val config = RoutingRegionSelection.select(RoutingConfig(), country, directAllowed = linux)
        val group = config.groups.single()
        assertEquals(country, RoutingRegionSelection.selectedCountry(config))
        assertEquals(if (linux) RoutingGroupAction.Direct else RoutingGroupAction.Auto, group.action)
        store.prepare(config)
        group.sources.ruleSets.forEach { id ->
            val entry = checkNotNull(RuleSetCatalog.find(id))
            val actual = Path.of(checkNotNull(store.catalogPath(entry)))
            assertArrayEquals(packaged.getValue(entry.fileName), Files.readAllBytes(actual), country)
        }
        group.sources.remoteRuleSets.forEach { remote ->
            val actual = Path.of(checkNotNull(store.remotePath(remote)))
            assertArrayEquals(packaged.getValue("${remote.id}.srs"), Files.readAllBytes(actual), country)
        }
        if (country == "ru") {
            val geoip = RemoteRuleSet(
                "region-geoip-ru",
                "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/ru.srs",
                RuleSetKind.IP,
            )
            val actual = Path.of(checkNotNull(store.remotePath(geoip)))
            assertArrayEquals(packaged.getValue("region-geoip-ru.srs"), Files.readAllBytes(actual))
        }
    }
}
