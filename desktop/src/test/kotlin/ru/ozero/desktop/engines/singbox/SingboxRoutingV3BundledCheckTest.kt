package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.AvailableRoutingRuleSetFiles
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind

/**
 * Generated v3 configs must be accepted by the real bundled sing-box (`check`), with real binary
 * rule-sets compiled by the same binary, for both a helper Bridge target and a loopback SOCKS engine.
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class SingboxRoutingV3BundledCheckTest {
    @Tag("native")
    @Test
    fun `bundled sing-box accepts the Windows Direct classifier configuration`() {
        withRuntime { executable, directory ->
            val target = PolicyTunTargetProxy.start(
                engine = object : DesktopProxyEngine {
                    override val id = "singbox"
                    override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 9) {}
                },
                configJson = "{}",
                upstreamHosts = listOf("8.8.8.8"),
            )
            val credentials = SocksCredentials("fixture-user", "fixture-password")
            lateinit var config: String
            try {
                withRoutingHost("Windows 11") {
                    val policy = RoutingConfig(
                        groups = listOf(
                            RoutingGroup(
                                "direct-ci", "Direct", true, RoutingGroupAction.Direct,
                                RoutingGroupSources(domains = listOf("github.com")), dnsMode = RoutingDnsMode.DIRECT,
                            ),
                        ),
                        privateDirect = false,
                    )
                    val source = SingboxPolicyTunConfig.build(
                        policy, target, ipv6Enabled = false, directDnsAddress = "1.1.1.1", allowWindowsDirect = true,
                    )
                    val parsed = SingboxPolicyTunConfig.parse(
                        source, target, ipv6Enabled = false, allowWindowsDirect = true,
                    )
                    config = parsed.windowsHevSourceJson(
                        22000, credentials, WindowsDirectSocksEndpoint(22001, credentials),
                    )
                }
                assertCheck(executable, directory, config)
            } finally {
                target.close()
            }
        }
    }

    @Test
    fun `v3 build requires every enabled rule-set`() = withRoutingHost("Linux") {
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.build(RoutingPresets.russia(), socksTarget())
        }
        val json = SingboxPolicyTunConfig.build(
            RoutingPresets.russia(), socksTarget(), ruleSetFiles = AvailableRoutingRuleSetFiles,
            probeHosts = listOf("ipapi.co"),
        )
        val root = JSONObject(json)
        assertTrue(root.getJSONObject("route").has("rule_set"))
        assertTrue(root.getJSONObject("dns").getBoolean("reverse_mapping"))
        assertEquals(2, root.getJSONObject("dns").getJSONArray("servers").length())
        val direct = (0 until root.getJSONArray("outbounds").length()).map {
            root.getJSONArray("outbounds").getJSONObject(it)
        }.single { it.getString("tag") == "direct" }
        assertFalse(direct.has("domain_resolver"))
        assertEquals("direct", root.getJSONObject("route").getString("final"))
        SingboxPolicyTunConfig.parse(json, socksTarget())
    }

    @Test
    fun `Windows kill switch rejects v3 Direct routing`() = withRoutingHost("Windows 11") {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.build(
                RoutingConfig(finalAction = RoutingGroupAction.Direct),
                socksTarget(),
                ruleSetFiles = AvailableRoutingRuleSetFiles,
            )
        }
        assertTrue(failure.message.orEmpty().contains("Direct routing is unavailable on Windows"))
    }

    @Test
    fun `full tunnel v3 build has no direct DNS`() {
        val json = SingboxPolicyTunConfig.build(RoutingPresets.fullTunnel(), warpBridge())
        val root = JSONObject(json)
        assertEquals(2, root.getJSONObject("dns").getJSONArray("servers").length())
        assertTrue(root.getJSONObject("dns").getBoolean("reverse_mapping"))
        assertEquals("engine", root.getJSONObject("route").getString("final"))
        SingboxPolicyTunConfig.parse(json, warpBridge())
    }

    @Tag("native")
    @Test
    fun `bundled sing-box accepts the russia preset with every catalog list for bridge and SOCKS targets`() {
        withRuntime { executable, directory ->
            val files = compileRuleSets(executable, directory)
            val everything = RoutingConfig(
                groups =
                RoutingPresets.russia().groups.map { if (it.sources.isEmpty()) it else it.copy(enabled = true) } +
                    RoutingGroup(
                        "catalog", "Весь каталог", true, RoutingGroupAction.Direct,
                        RoutingGroupSources(
                            ruleSets = RuleSetCatalog.entries.map(RuleSetEntry::id),
                            remoteRuleSets = listOf(
                                RemoteRuleSet("custom", "https://example.com/c.srs", RuleSetKind.DOMAIN),
                            ),
                            domainKeywords = listOf("kw"), domainRegexes = listOf("^ads\\."), ports = listOf(443),
                            portRanges = listOf(
                                "1000:2000",
                            ),
                            networks = listOf(RoutingNetwork.UDP), protocols = listOf("quic"),
                            processPaths = listOf("/usr/bin/curl"), userIds = listOf(1000),
                        ),
                    ),
                finalAction = RoutingGroupAction.Direct,
            )
            for (target in listOf(warpBridge(), socksTarget())) {
                for (config in listOf(
                    RoutingPresets.russia(), everything, RoutingPresets.fullTunnel(),
                    RoutingPresets.russia().copy(dnsProvider = DnsProvider.CLOUDFLARE),
                )) {
                    val json = SingboxPolicyTunConfig.build(
                        config,
                        target,
                        ruleSetFiles = files,
                        probeHosts = listOf("ipapi.co", "ifconfig.co"),
                    )
                    SingboxPolicyTunConfig.parse(json, target)
                    assertCheck(executable, directory, json)
                    assertHelperAccepts(executable, directory, json)
                }
            }
        }
    }

    private fun compileRuleSets(executable: Path, directory: Path): RoutingRuleSetFiles {
        val sets = directory.resolve("ozero/rulesets")
        Files.createDirectories(sets)
        fun compile(name: String, ip: Boolean): String {
            val source = sets.resolve("$name.json")
            val rule = if (ip) """{"ip_cidr":["203.0.113.0/24"]}""" else """{"domain_suffix":["example.net"]}"""
            Files.writeString(source, """{"version":3,"rules":[$rule]}""")
            val output = sets.resolve(name)
            run(executable, directory, "rule-set", "compile", "--output", output.toString(), source.toString())
            return output.toString()
        }
        val catalog = RuleSetCatalog.entries.associate { it.id to compile(it.cacheFileName, it.kind == RuleSetKind.IP) }
        val remoteFile = compile("remote-custom.srs", false)
        return object : RoutingRuleSetFiles {
            override fun catalogPath(entry: RuleSetEntry) = catalog[entry.id]
            override fun remotePath(remote: RemoteRuleSet) = if (remote.id == "custom") remoteFile else null
        }
    }

    /** The root helper must accept exactly what the desktop generates, including its cached rule-sets. */
    private fun assertHelperAccepts(executable: Path, directory: Path, json: String) {
        val helper = Path.of("linux/ozero-net-helper").toAbsolutePath()
        assumeTrue(Files.isRegularFile(helper))
        val config = Files.createTempFile(directory, "helper-v3-", ".json")
        Files.writeString(config, json)
        val program = """
            import importlib.machinery, importlib.util, os, subprocess, sys
            loader = importlib.machinery.SourceFileLoader("helper", sys.argv[1])
            spec = importlib.util.spec_from_loader(loader.name, loader)
            helper = importlib.util.module_from_spec(spec)
            loader.exec_module(helper)
            text = open(sys.argv[2], encoding="utf-8").read()
            request = helper.validate_singbox_run_request({"version": helper.PLAN_VERSION, "mode": "singbox-run", "config": text})
            rewritten, fds = helper.materialize_singbox_rule_sets(request["config"], os.getuid())
            try:
                with open(sys.argv[2], "w", encoding="utf-8") as out:
                    out.write(rewritten)
                subprocess.run([sys.argv[3], "check", "-c", sys.argv[2]], check=True, pass_fds=fds, timeout=20)
            finally:
                for fd in fds:
                    os.close(fd)
        """.trimIndent()
        val command = listOf("python3", "-c", program, helper.toString(), config.toString(), executable.toString())
        val process = ProcessBuilder(command)
            .directory(directory.toFile())
            .apply { environment()["LD_LIBRARY_PATH"] = directory.toString() }
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS)) { "helper validation timed out" }
        assertEquals(0, process.exitValue(), output)
    }

    private fun assertCheck(executable: Path, directory: Path, json: String) {
        val config = Files.createTempFile(directory, "policy-v3-", ".json")
        Files.writeString(config, json)
        run(executable, directory, "check", "-c", config.toString())
    }

    private fun run(executable: Path, directory: Path, vararg args: String) {
        val process = ProcessBuilder(listOf(executable.toString()) + args)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .apply { environment()["LD_LIBRARY_PATH"] = directory.toString() }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS)) { "sing-box timed out" }
        assertEquals(0, process.exitValue(), output)
    }

    private fun withRuntime(block: (Path, Path) -> Unit) {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val missing = listOf("/native/singbox/linux-x86_64/sing-box", "/native/singbox/linux-x86_64/libcronet.so")
            .filter { javaClass.getResource(it) == null }
        if (System.getenv("CI").equals("true", ignoreCase = true)) {
            assertTrue(missing.isEmpty(), "Не застейджен bundled sing-box runtime: $missing")
        }
        assumeTrue(missing.isEmpty(), "Не застейджен bundled sing-box runtime: $missing")
        BundledSingboxRuntime.extract().use { runtime -> block(runtime.executable, runtime.runtimeDirectory) }
    }

    private fun socksTarget() = object : DesktopPolicyTunOutboundTarget {
        override val engineId = "opera"
        override val upstreamHosts = listOf("opera.example")
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24000
        override val parentHelperLeaseId: String? = null
        override fun outboundJson(): JSONObject = JSONObject()
            .put("type", "socks").put("tag", "engine").put("server", host).put("server_port", port)
    }

    private fun warpBridge() = DesktopPolicyTunBridgeTarget(
        engineId = "warp",
        interfaceName = "ozero5ac374258",
        upstreamHosts = listOf("162.159.192.1"),
        parentHelperLeaseId = "12345678-1234-4234-8234-123456789abc",
    )
}
