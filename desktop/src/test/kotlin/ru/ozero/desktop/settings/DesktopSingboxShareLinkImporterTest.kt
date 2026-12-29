package ru.ozero.desktop.settings

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.runtimeJson

class DesktopSingboxShareLinkImporterTest {
    @Test
    fun `blank group name receives the same default as Android`() {
        val store = DesktopSubscriptionStore(
            java.nio.file.Files.createTempDirectory("manual-default").resolve("subscriptions.json"),
        )
        val groups = importDesktopManualSingboxGroup(store, emptyList(), "  ", vlessLink("one.example", "One"))
        assertEquals("Ozero-1", groups.single().name)
    }

    @Test
    fun `manual links are saved together as one local group and invalid input leaves it unchanged`() {
        val file = java.nio.file.Files.createTempDirectory("manual-group").resolve("subscriptions.json")
        val store = DesktopSubscriptionStore(file)
        val links = listOf(vlessLink("one.example", "One"), vlessLink("two.example", "Two")).joinToString("\n")
        val groups = importDesktopManualSingboxGroup(store, emptyList(), "Local", links)
        assertEquals(groups, store.load())
        val group = groups.single()
        assertTrue(group.local)
        assertFalse(group.autoUpdate)
        assertEquals(listOf("One", "Two"), group.profiles.map { it.name })
        assertThrows(DesktopSingboxShareImportException::class.java) {
            importDesktopManualSingboxGroup(store, groups, "Invalid", "not a link")
        }
        assertEquals(groups, store.load())
    }

    @Test
    fun androidRealityFieldsSurviveShareImportAndIpv4OnlyRuntimeConversion() {
        val publicKey = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"
        val link = "vless://00000000-0000-4000-8000-000000000000@192.0.2.7:443?type=tcp&security=reality" +
            "&sni=edge.example&fp=firefox&pbk=$publicKey&sid=00ab12&flow=xtls-rprx-vision#Example"
        val profile = DesktopSingboxShareLinkImporter.parse(link).profiles.single().profile
        val jsonProfile = DesktopSingboxShareLinkImporter.parse(profile.sourceJson).profiles.single().profile
        for (json in listOf(profile.runtimeJson(false), profile.runtimeJson(true), jsonProfile.runtimeJson(false))) {
            val outbounds = JSONObject(json).getJSONArray("outbounds")
            val outbound = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
                .single { it.optString("tag") == "proxy" }
            assertEquals("192.0.2.7", outbound.getString("server"))
            assertEquals("xtls-rprx-vision", outbound.getString("flow"))
            val tls = outbound.getJSONObject("tls")
            assertEquals("edge.example", tls.getString("server_name"))
            assertFalse(tls.optBoolean("insecure"))
            assertTrue(tls.getJSONObject("utls").getBoolean("enabled"))
            assertEquals("firefox", tls.getJSONObject("utls").getString("fingerprint"))
            val reality = tls.getJSONObject("reality")
            assertTrue(reality.getBoolean("enabled"))
            assertEquals(publicKey, reality.getString("public_key"))
            assertEquals("00ab12", reality.getString("short_id"))
        }
        assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse(link.replace("sid=00ab12", "sid=bad"))
        }
    }

    @Test
    fun `imports one supported VLESS link into a validated desktop SOCKS profile`() {
        val imported = DesktopSingboxShareLinkImporter.parse(vlessLink("edge.example", "Primary")).profiles

        assertEquals(1, imported.size)
        assertEquals("Primary", imported.single().name)
        assertEquals("127.0.0.1", imported.single().profile.socksHost)
        assertEquals(10_818, imported.single().profile.socksPort)
        assertEquals(listOf("edge.example"), imported.single().profile.upstreamHosts)
    }

    @Test
    fun `imports multiple server links for explicit selection`() {
        val imported = DesktopSingboxShareLinkImporter.parse(
            listOf(vlessLink("one.example", "One"), vlessLink("two.example", "Two")).joinToString("\n"),
        ).profiles

        assertEquals(listOf("One", "Two"), imported.map { it.name })
        assertEquals(listOf("one.example", "two.example"), imported.map { it.profile.upstreamHosts.single() })
    }

    @Test
    fun `imports VLESS VMess Trojan and Shadowsocks links through the shared parser`() {
        val vmessJson = """
            {"add":"vmess.example","port":"443","id":"00000000-0000-4000-8000-000000000000",
             "aid":"0","scy":"auto","net":"tcp","tls":"tls","ps":"VMess"}
        """.trimIndent()
        val vmess = "vmess://" + java.util.Base64.getEncoder()
            .encodeToString(vmessJson.toByteArray(Charsets.UTF_8))
        val links = listOf(
            vlessLink("vless.example", "VLESS"),
            vmess,
            "trojan://p@trojan.example:443#Trojan",
            "ss://YWVzLTI1Ni1nYzp4@ss.example:443#Shadowsocks",
        ).joinToString("\n")

        val imported = DesktopSingboxShareLinkImporter.parse(links).profiles

        assertEquals(listOf("VLESS", "VMess", "Trojan", "Shadowsocks"), imported.map { it.name })
        assertEquals(
            listOf("vless.example", "vmess.example", "trojan.example", "ss.example"),
            imported.map { it.profile.upstreamHosts.single() },
        )
    }

    @Test
    fun `accepts a base64 bundle using the existing share link parser`() {
        val raw = listOf(vlessLink("one.example", "One"), vlessLink("two.example", "Two")).joinToString("\n")
        val bundle = java.util.Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))

        assertEquals(2, DesktopSingboxShareLinkImporter.parse(bundle).profiles.size)
    }

    @Test
    fun `rejects empty and unsupported text with safe messages`() {
        val empty = assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse(" \n ")
        }
        val unsupported = assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse("not-a-share-link")
        }

        assertEquals("empty", empty.errorCode)
        assertEquals("unsupported", unsupported.errorCode)
        assertFalse(unsupported.message.orEmpty().contains("not-a-share-link"))
    }

    @Test
    fun `rejects input exceeding the byte limit before parsing`() {
        val tooLarge = assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse("x".repeat(256 * 1024 + 1))
        }

        assertEquals("too_large", tooLarge.errorCode)
    }

    @Test
    fun `rejects an oversized server list instead of silently truncating it`() {
        val links = (0..50).joinToString("\n") { index ->
            vlessLink("node$index.example", "Node$index")
        }

        val tooMany = assertThrows(DesktopSingboxShareImportException::class.java) {
            DesktopSingboxShareLinkImporter.parse(links)
        }

        assertEquals("too_many", tooMany.errorCode)
        assertTrue(tooMany.message.orEmpty().contains("50"))
    }

    @Test
    fun `rejects every VLESS insecure TLS alias and truthy value casing`() {
        val aliases = listOf(
            "allowInsecure",
            "allow-insecure",
            "allow_insecure",
            "insecure",
            "skip-cert-verify",
            "skipCertVerify",
            "skip_cert_verify",
        )
        val truthyValues = listOf("true", "TRUE", "yes", "YES", "1")

        aliases.forEach { alias ->
            truthyValues.forEach { value ->
                val link = vlessLink("edge.example", "Primary").replace("#Primary", "&$alias=$value#Primary")
                val failure = assertThrows(DesktopSingboxShareImportException::class.java) {
                    DesktopSingboxShareLinkImporter.parse(link)
                }
                assertEquals("insecure_tls", failure.errorCode, "$alias=$value")
                assertTrue(failure.message.orEmpty().contains("TLS"))
                assertFalse(failure.message.orEmpty().contains(alias))
            }
        }
    }

    @Test
    fun `rejects every VMess JSON insecure TLS alias and truthy value casing`() {
        val aliases = listOf(
            "allowInsecure",
            "allow-insecure",
            "allow_insecure",
            "insecure",
            "skip-cert-verify",
            "skipCertVerify",
            "skip_cert_verify",
        )
        val truthyValues = listOf("true", "TRUE", "yes", "YES", "1")

        aliases.forEach { alias ->
            truthyValues.forEach { value ->
                val link = vmessLink(alias, value)
                val failure = assertThrows(DesktopSingboxShareImportException::class.java) {
                    DesktopSingboxShareLinkImporter.parse(link)
                }
                assertEquals("insecure_tls", failure.errorCode, "$alias=$value")
                assertTrue(failure.message.orEmpty().contains("TLS"))
            }
        }
    }

    @Test
    fun `reports secure profile imports and unsupported server count`() {
        val supported = vlessLink("edge.example", "Imported")
        val unsupported = vlessLink("other.example", "Unsupported")
            .replace("sni=other.example", "sni=other.example&type=splithttp")

        val result = DesktopSingboxShareLinkImporter.parse("$supported\n$unsupported")

        assertEquals(1, result.profiles.size)
        assertEquals(1, result.skippedUnsupportedCount)
        assertEquals("Imported", result.profiles.single().name)
    }

    private fun vmessLink(alias: String, value: String): String {
        val json = """{"add":"edge.example","port":"443","id":"00000000-0000-4000-8000-000000000000",""" +
            """"tls":"tls","$alias":"$value"}"""
        return "vmess://" + java.util.Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    private fun vlessLink(host: String, name: String): String =
        "vless://00000000-0000-4000-8000-000000000000@$host:443?" +
            "encryption=none&security=tls&sni=$host#$name"

    @Test
    fun `exactly fifty supported servers retain source order and bounded labels`() {
        val names = (1..50).map { "node-$it-" + "x".repeat(256) }
        val text = names.mapIndexed { index, name -> vlessLink("node$index.example", name) }.joinToString("\n")
        val result = DesktopSingboxShareLinkImporter.parse(text)
        assertEquals(names.map { it.take(256) }, result.profiles.map { it.name })
        assertEquals(0, result.skippedUnsupportedCount)
    }

    @Test
    fun `unsupported only bundles and oversized unicode text return distinct safe errors`() {
        val unsupported = vlessLink("edge.example", "Ignored")
            .replace("sni=edge.example", "sni=edge.example&type=splithttp")
        val inputs = listOf(
            unsupported to "unsupported",
            "Я".repeat(128 * 1024 + 1) to "too_large",
        )
        inputs.forEach { (text, code) ->
            val failure = assertThrows(DesktopSingboxShareImportException::class.java) {
                DesktopSingboxShareLinkImporter.parse(text)
            }
            assertEquals(code, failure.errorCode)
            assertTrue(text !in failure.message.orEmpty())
        }
    }
}
