package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTunConfigBundledCheckTest {
    @Test
    fun `fakeip DNS server declares both ranges`() {
        val json = SingboxPolicyTunConfig.build(enginePolicy(), warpBridge())
        val fakeip = JSONObject(json).getJSONObject("dns").getJSONArray("servers").getJSONObject(0)

        assertEquals("fakeip", fakeip.getString("type"))
        assertEquals(SingboxPolicyTunConfig.FAKEIP_INET4_RANGE, fakeip.getString("inet4_range"))
        assertEquals(SingboxPolicyTunConfig.FAKEIP_INET6_RANGE, fakeip.getString("inet6_range"))
    }

    @Tag("native")
    @Test
    fun `bundled sing-box accepts the generated bridge policy configuration`() {
        assertBundledCheckAccepts(
            SingboxPolicyTunConfig.build(enginePolicy(), warpBridge()),
        )
    }

    @Tag("native")
    @Test
    fun `bundled sing-box accepts the generated SOCKS policy configuration`() {
        val json = SingboxPolicyTunConfig.build(enginePolicy(), socksTarget())
        val dns = JSONObject(json).getJSONObject("dns")
        val engineDns = dns.getJSONArray("servers").getJSONObject(1)

        assertEquals(SingboxPolicyTunConfig.ENGINE_DNS_TAG, dns.getString("final"))
        assertEquals("engine", engineDns.getString("detour"))
        assertEquals(
            SingboxPolicyTunConfig.ENGINE_DNS_TAG,
            JSONObject(json).getJSONObject("route").getString("default_domain_resolver"),
        )
        SingboxPolicyTunConfig.parse(json, socksTarget())
        assertBundledCheckAccepts(json)
    }

    @Tag("native")
    @Test
    fun `bundled sing-box checks generated modern subscription profiles`() {
        val links = listOf(
            "hy2://secret@hy.example:443?sni=cert.example&obfs=salamander&obfs-password=mask",
            "tuic://12345678-1234-1234-1234-123456789abc:secret@tuic.example:443?congestion_control=bbr",
            "anytls://secret@any.example:443?sni=cert.example",
        )
        for (link in links) {
            val bean = ru.ozero.singboxsubscription.parser.RawShareLinksParser.parse(link).single()
            assertBundledCheckAccepts(ru.ozero.singboxconfig.ConfigBuilder.buildSingboxConfig(bean))
        }
    }

    private fun assertBundledCheckAccepts(json: String) {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val missingRuntime = listOf(
            "/native/singbox/linux-x86_64/sing-box",
            "/native/singbox/linux-x86_64/libcronet.so",
        ).filter { javaClass.getResource(it) == null }
        val missingRuntimeMessage =
            "Не застейджен bundled sing-box runtime (${missingRuntime.joinToString()}); " +
                "запустите python desktop/scripts/native/singbox/stage.py --target linux-x86_64."
        if (missingRuntime.isNotEmpty()) {
            if (System.getenv("CI").equals("true", ignoreCase = true)) {
                assertTrue(missingRuntime.isEmpty(), missingRuntimeMessage)
            }
            assumeTrue(missingRuntime.isEmpty(), missingRuntimeMessage)
        }
        BundledSingboxRuntime.extract().use { runtime ->
            val config = Files.createTempFile(runtime.runtimeDirectory, "policy-", ".json")
            Files.writeString(config, json)
            val process = ProcessBuilder(runtime.executable.toString(), "check", "-c", config.toString())
                .directory(runtime.runtimeDirectory.toFile())
                .redirectErrorStream(true)
                .apply { environment()["LD_LIBRARY_PATH"] = runtime.runtimeDirectory.toString() }
                .start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor(30, TimeUnit.SECONDS)) { "sing-box check timed out" }

            assertEquals(0, process.exitValue(), output)
        }
    }

    private fun enginePolicy() = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())

    private fun socksTarget() = object : DesktopPolicyTunOutboundTarget {
        override val engineId = "opera"
        override val upstreamHosts = listOf("opera.example")
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24000
        override val parentHelperLeaseId: String? = null
        override fun outboundJson(): JSONObject = JSONObject()
            .put("type", "socks")
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)
    }

    private fun warpBridge() = DesktopPolicyTunBridgeTarget(
        engineId = "warp",
        interfaceName = "ozero5ac374258",
        upstreamHosts = listOf("162.159.192.1"),
        parentHelperLeaseId = "12345678-1234-4234-8234-123456789abc",
    )
}
