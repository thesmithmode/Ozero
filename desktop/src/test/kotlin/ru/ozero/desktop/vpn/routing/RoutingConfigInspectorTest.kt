package ru.ozero.desktop.vpn.routing

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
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
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind

class RoutingConfigInspectorTest {
    @TempDir
    lateinit var root: Path

    private fun group(
        id: String,
        action: RoutingGroupAction,
        sources: RoutingGroupSources,
        enabled: Boolean = true,
        matchAll: Boolean = false,
    ) =
        RoutingGroup(id, id, enabled, action, sources, matchAll = matchAll)

    private val remote = RemoteRuleSet("mine", "https://example.com/mine.srs", RuleSetKind.DOMAIN)
    private val remoteIp = RemoteRuleSet("ips", "https://example.com/ips.srs", RuleSetKind.IP)

    private val files = object : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry): String? = if (entry.id ==
            "geosite:telegram"
        ) {
            "/lists/telegram.srs"
        } else {
            null
        }
        override fun remotePath(remote: RemoteRuleSet): String? = if (remote.id ==
            "mine"
        ) {
            "/lists/mine.srs"
        } else {
            "/lists/ips.srs"
        }
    }

    @Test
    fun `required engines include the active engine, the final engine and enabled group engines only`() {
        val config = RoutingConfig(
            groups = listOf(
                group("a", RoutingGroupAction.engine("warp"), RoutingGroupSources(domains = listOf("a.example"))),
                group(
                    "b",
                    RoutingGroupAction.engine("fptn"),
                    RoutingGroupSources(domains = listOf("b.example")),
                    enabled = false,
                ),
                group("c", RoutingGroupAction.Direct, RoutingGroupSources(domains = listOf("c.example"))),
            ),
            finalAction = RoutingGroupAction.engine("masque"),
        )
        assertEquals(setOf("singbox", "masque", "warp"), RoutingConfigInspector.requiredEngineIds(config, "singbox"))
        assertEquals(setOf("singbox"), RoutingConfigInspector.requiredEngineIds(RoutingConfig(), "singbox"))
    }

    @Test
    fun `domain checks follow sing-box matcher semantics and group order`() {
        val asked = mutableListOf<Pair<String, String>>()
        val matcher = RuleSetDomainMatcher { path, domain ->
            asked += path to domain
            path == "/lists/telegram.srs" &&
                domain.endsWith("t.me")
        }
        val config = RoutingConfig(
            groups = listOf(
                group(
                    "off",
                    RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("example.com")),
                    enabled = false,
                ),
                group("exact", RoutingGroupAction.Block, RoutingGroupSources(domains = listOf("ads.example.com"))),
                group("suffix", RoutingGroupAction.Direct, RoutingGroupSources(domainSuffixes = listOf("yandex.ru"))),
                group(
                    "keyword",
                    RoutingGroupAction.engine("warp"),
                    RoutingGroupSources(domainKeywords = listOf("google")),
                ),
                group("regex", RoutingGroupAction.Auto, RoutingGroupSources(domainRegexes = listOf("^cdn[0-9]+\\."))),
                group(
                    "lists", RoutingGroupAction.engine("fptn"),
                    RoutingGroupSources(
                        ruleSets = listOf("geosite:telegram", "geoip:telegram", "geosite:youtube"),
                        remoteRuleSets = listOf(remote, remoteIp),
                    ),
                ),
                group("ip", RoutingGroupAction.Block, RoutingGroupSources(ipCidrs = listOf("10.0.0.0/8"))),
            ),
            finalAction = RoutingGroupAction.Direct,
        )
        fun check(domain: String) = RoutingConfigInspector.checkDomain(config, domain, files, matcher)

        assertEquals("exact", check("ADS.example.com.").group?.id)
        assertEquals("suffix", check("yandex.ru").group?.id)
        assertEquals("suffix", check("mail.yandex.ru").group?.id)
        assertEquals(RoutingGroupAction.engine("warp"), check("www.google.com").action)
        assertEquals("regex", check("cdn12.example.net").group?.id)
        val telegram = check("t.me")
        assertEquals("lists", telegram.group?.id)
        assertEquals(listOf("geosite:youtube"), telegram.missingRuleSets)
        assertTrue(asked.none { it.first == "/lists/ips.srs" }, "IP lists cannot match a domain")
        val fallback = check("xyandex.ru")
        assertNull(fallback.group)
        assertEquals(RoutingGroupAction.Direct, fallback.action)
        assertEquals(listOf("geosite:youtube"), fallback.missingRuleSets)
        assertThrows(IllegalArgumentException::class.java) { check("not a domain") }
    }

    @Test
    fun `AND groups need every selector kind to match and unchecked kinds never match`() {
        val both =
            group(
                "both",
                RoutingGroupAction.Block,
                RoutingGroupSources(domains = listOf("a.example"), domainSuffixes = listOf("example")),
                matchAll = true,
            )
        val withProcess =
            group(
                "proc",
                RoutingGroupAction.Block,
                RoutingGroupSources(domains = listOf("b.example"), processNames = listOf("curl")),
                matchAll = true,
            )
        val config = RoutingConfig(groups = listOf(withProcess, both))
        assertEquals(
            "both",
            RoutingConfigInspector.checkDomain(config, "a.example", files, RuleSetDomainMatcher.Unavailable).group?.id,
        )
        assertNull(
            RoutingConfigInspector.checkDomain(config, "b.example", files, RuleSetDomainMatcher.Unavailable).group,
        )
        val lists = group("lists", RoutingGroupAction.Block, RoutingGroupSources(ruleSets = listOf("geosite:telegram")))
        assertNull(
            RoutingConfigInspector.checkDomain(
                RoutingConfig(listOf(lists)),
                "t.me",
                files,
                RuleSetDomainMatcher.Unavailable,
            ).group,
        )
    }

    @Test
    fun `process checks match file names and absolute paths`() {
        val config = RoutingConfig(
            groups = listOf(
                group(
                    "names",
                    RoutingGroupAction.engine("warp"),
                    RoutingGroupSources(processNames = listOf("telegram-desktop", "Telegram.exe")),
                ),
                group(
                    "paths",
                    RoutingGroupAction.Direct,
                    RoutingGroupSources(processPaths = listOf("/usr/bin/curl", "C:\\Apps\\app.exe")),
                ),
                group(
                    "both",
                    RoutingGroupAction.Block,
                    RoutingGroupSources(processNames = listOf("wget"), processPaths = listOf("/opt/wget")),
                    matchAll = true,
                ),
            ),
            finalAction = RoutingGroupAction.Auto,
        )
        assertEquals("names", RoutingConfigInspector.checkProcess(config, "telegram-desktop").group?.id)
        assertEquals("names", RoutingConfigInspector.checkProcess(config, "/opt/Telegram/telegram-desktop").group?.id)
        assertEquals("names", RoutingConfigInspector.checkProcess(config, "C:\\Program Files\\Telegram.exe").group?.id)
        assertEquals("paths", RoutingConfigInspector.checkProcess(config, "/usr/bin/curl").group?.id)
        assertEquals("paths", RoutingConfigInspector.checkProcess(config, "C:\\Apps\\app.exe").group?.id)
        assertNull(RoutingConfigInspector.checkProcess(config, "curl").group, "a bare name never equals a full path")
        assertEquals("both", RoutingConfigInspector.checkProcess(config, "/opt/wget").group?.id)
        assertNull(RoutingConfigInspector.checkProcess(config, "wget").group)
        assertSame(RoutingGroupAction.Auto, RoutingConfigInspector.checkProcess(config, "firefox").action)
        assertThrows(IllegalArgumentException::class.java) { RoutingConfigInspector.checkProcess(config, "  ") }
    }

    @Test
    fun `process check keeps uncertainty from earlier selectors and AND OR conditions`() {
        val domain = group("domain", RoutingGroupAction.Direct, RoutingGroupSources(domains = listOf("a.example")))
        val process = group("process", RoutingGroupAction.Block, RoutingGroupSources(processNames = listOf("curl")))
        val config = RoutingConfig(groups = listOf(domain, process), privateDirect = false)
        assertEquals("domain", RoutingConfigInspector.checkProcess(config, "curl").uncertainGroup?.id)
        assertEquals(
            "process", RoutingConfigInspector.checkProcess(config.copy(groups = listOf(process)), "curl").group?.id,
        )
        val mixed = group(
            "mixed", RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("a.example"), processNames = listOf("curl")),
        )
        assertEquals(
            "mixed", RoutingConfigInspector.checkProcess(config.copy(groups = listOf(mixed)), "curl").group?.id,
        )
        val all = mixed.copy(matchAll = true)
        assertEquals(
            "mixed", RoutingConfigInspector.checkProcess(config.copy(groups = listOf(all)), "curl").uncertainGroup?.id,
        )
        assertNull(RoutingConfigInspector.checkProcess(config.copy(groups = listOf(all)), "wget").uncertainGroup)
        val paths = group("paths", RoutingGroupAction.Direct, RoutingGroupSources(processPaths = listOf("/bin/curl")))
        assertEquals(
            "paths",
            RoutingConfigInspector.checkProcess(config.copy(groups = listOf(paths)), "curl").uncertainGroup?.id,
        )
        assertNull(RoutingConfigInspector.checkProcess(config.copy(groups = listOf(paths)), "wget").uncertainGroup)
    }

    @Test
    fun `unavailable matcher never matches`() {
        assertFalse(RuleSetDomainMatcher.Unavailable.matches("/x.srs", "a.example"))
    }

    /** Live: compiles a rule-set with the bundled sing-box and asks the same binary whether domains match. */
    @Tag("native")
    @Test
    fun `bundled sing-box answers rule-set membership`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        assumeTrue(javaClass.getResource("/native/singbox/linux-x86_64/sing-box") != null)
        BundledSingboxRuntime.extract().use { runtime ->
            val source = root.resolve("list.json")
            Files.writeString(source, """{"version":3,"rules":[{"domain_suffix":["telegram.org"]}]}""")
            val compiled = root.resolve("list.srs")
            val compile = ProcessBuilder(
                runtime.executable.toString(),
                "rule-set",
                "compile",
                source.toString(),
                "-o",
                compiled.toString(),
            )
                .redirectErrorStream(true).start()
            val compileOutput = compile.inputStream.bufferedReader().readText()
            check(compile.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, compile.exitValue(), compileOutput)
            val matcher = SingboxRuleSetDomainMatcher(runtime.executable, runtime.runtimeDirectory)
            assertTrue(matcher.matches(compiled.toString(), "web.telegram.org"))
            assertFalse(matcher.matches(compiled.toString(), "example.com"))
            val broken = root.resolve("broken.srs")
            Files.writeString(broken, "not a rule-set")
            assertThrows(IllegalStateException::class.java) { matcher.matches(broken.toString(), "telegram.org") }
        }
    }
}
