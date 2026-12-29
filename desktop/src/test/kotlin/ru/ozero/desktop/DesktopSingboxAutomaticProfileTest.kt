package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.singbox.DesktopSingboxAutomaticCatalog
import ru.ozero.desktop.engines.singbox.createDesktopSingboxAutomaticPlan
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupArchive
import ru.ozero.desktop.settings.DesktopBackupData
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.VLESSBean

internal fun autoSubscription(vararg hosts: String, order: Int = 0): DesktopSubscriptionGroup =
    autoSubscription(hosts.asList(), order)

private fun autoSubscription(hosts: List<String>, order: Int = 0): DesktopSubscriptionGroup {
    val id = DesktopSubscriptionStore.newGroupId()
    val profiles = hosts.map { host ->
        val bean = VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = host
            serverPort = 443
            type = "tcp"
            security = "none"
        }
        val json = ConfigBuilder.buildProfileChainProxyConfig(bean, emptyList(), 10818, ipv6Enabled = false)
        DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(id, json), host, json)
    }
    return DesktopSubscriptionGroup(
        id, "Source $order", "https://source.example/list/$order",
        autoUpdate = false, userOrder = order, serverCount = profiles.size, profiles = profiles,
    )
}

internal class DesktopSingboxAutomaticProfileTest {
    @Test
    fun `group policy filters excluded countries before building URLTest`() {
        val first = autoSubscription("first.example", "second.example")
        val selected = first.copy(
            profiles = listOf(
                first.profiles[0].copy(name = "🇩🇪 Germany"),
                first.profiles[1].copy(name = "🇫🇷 France"),
            ),
        )
        val other = autoSubscription("third.example")
        val plan = createDesktopSingboxAutomaticPlan(
            listOf(other, selected), emptyList(), false, selected.id, setOf("DE"),
        )
        assertEquals(1, plan.candidateCount)
        val outbounds = JSONObject(plan.profile.sourceJson).getJSONArray("outbounds")
        assertEquals("second.example", outbounds.getJSONObject(1).getString("server"))
        assertThrows(IllegalArgumentException::class.java) {
            createDesktopSingboxAutomaticPlan(listOf(other), emptyList(), false, selected.id, emptySet())
        }
    }

    @Test
    fun `global auto excludes countries only in their configured group and invalidates cache`() {
        val firstBase = autoSubscription((1..51).map { "excluded$it.example" }, order = 0)
        val secondBase = autoSubscription("allowed.example", order = 1)
        val first = firstBase.copy(profiles = firstBase.profiles.map { it.copy(name = "DE-01") })
        val second = secondBase.copy(profiles = secondBase.profiles.map { it.copy(name = "DE-02") })
        val groups = listOf(first, second)
        val catalog = DesktopSingboxAutomaticCatalog()
        assertEquals(50, catalog.plan(groups, emptyList(), false).getOrThrow().candidateCount)
        val plan = catalog.plan(
            groups, emptyList(), false, excludedCountriesByGroup = mapOf(first.id to setOf("DE")),
        ).getOrThrow()
        assertEquals(1, plan.candidateCount)
        val outbounds = JSONObject(plan.profile.sourceJson).getJSONArray("outbounds")
        assertEquals("allowed.example", outbounds.getJSONObject(1).getString("server"))
    }

    @Test
    fun `uses the same URLTest as Android with deduplication and ordered wrappers`() {
        val group = autoSubscription("first.example", "second.example", "third.example")
        val duplicate = autoSubscription("first.example", "third.example", "fourth.example", order = 1)
        val wrappers = group.profiles.take(2).map { it.id }
        val plan = createDesktopSingboxAutomaticPlan(listOf(duplicate, group), wrappers, false)
        val outbounds = JSONObject(plan.profile.sourceJson).getJSONArray("outbounds")
        val selector = outbounds.getJSONObject(0)
        assertEquals(2, plan.candidateCount)
        assertEquals("urltest", selector.getString("type"))
        assertEquals("proxy", selector.getString("tag"))
        assertEquals("https://www.gstatic.com/generate_204", selector.getString("url"))
        assertEquals("3m", selector.getString("interval"))
        assertEquals(50, selector.getInt("tolerance"))
        assertTrue(selector.getBoolean("interrupt_exist_connections"))
        assertEquals("30m", selector.getString("idle_timeout"))
        assertEquals(listOf("proxy-0", "proxy-1"), selector.getJSONArray("outbounds").toList())
        assertEquals("first.example", outbounds.getJSONObject(1).getString("server"))
        assertFalse(outbounds.getJSONObject(1).has("detour"))
        assertEquals("ozero-chain-0", outbounds.getJSONObject(2).getString("detour"))
        assertEquals("third.example", outbounds.getJSONObject(3).getString("server"))
        assertEquals("ozero-chain-1", outbounds.getJSONObject(3).getString("detour"))
        assertEquals("fourth.example", outbounds.getJSONObject(4).getString("server"))
        assertEquals("ozero-chain-1", outbounds.getJSONObject(4).getString("detour"))
        assertEquals("direct", outbounds.getJSONObject(5).getString("type"))
        assertEquals("proxy", JSONObject(plan.profile.sourceJson).getJSONObject("route").getString("final"))
        val repeatedWrapper = listOf(group.profiles[0].id, group.profiles[0].id)
        assertThrows(IllegalArgumentException::class.java) {
            createDesktopSingboxAutomaticPlan(listOf(group), repeatedWrapper, false)
        }
        val sameNodeDifferentSource = listOf(group.profiles[0].id, duplicate.profiles[0].id)
        assertThrows(IllegalArgumentException::class.java) {
            createDesktopSingboxAutomaticPlan(listOf(group, duplicate), sameNodeDifferentSource, false)
        }
    }

    @Test
    fun `corrupt protocol entries do not poison an otherwise usable automatic pool`() {
        val group = autoSubscription("healthy.example", "cached.example")
        fun altered(type: String, fields: Map<String, Any>) = alteredProtocol(group.profiles[1], type, fields)
        val key256 = Base64.getEncoder().encodeToString(ByteArray(32))
        val valid = listOf(
            altered("vless", mapOf("uuid" to "named-id", "flow" to "xtls-rprx-vision", "packet_encoding" to "xudp")),
            altered("vmess", mapOf("uuid" to "named-id", "security" to "auto", "alter_id" to 0)),
            altered("vmess", mapOf("uuid" to "named-id", "security" to "auto", "packet_encoding" to "packetaddr")),
            altered("vmess", mapOf("uuid" to "named-id", "security" to "none", "alter_id" to 65535)),
            altered("trojan", mapOf("password" to "synthetic")),
            altered("shadowsocks", mapOf("method" to "aes-128-gcm", "password" to "synthetic")),
            altered(
                "shadowsocks",
                mapOf("method" to "2022-blake3-aes-128-gcm", "password" to "AAAAAAAAAAAAAAAAAAAAAA=="),
            ),
            altered(
                "shadowsocks",
                mapOf("method" to "2022-blake3-aes-256-gcm", "password" to "$key256:$key256"),
            ),
            altered(
                "shadowsocks",
                mapOf("method" to "2022-blake3-chacha20-poly1305", "password" to key256),
            ),
            altered(
                "shadowsocks",
                mapOf("method" to "2022-blake3-aes-256-gcm", "password" to key256.chunked(8).joinToString("\r\n")),
            ),
        )
        val invalid = listOf(
            altered("vless", mapOf("uuid" to 123)),
            altered("vless", mapOf("uuid" to "named-id", "flow" to "bad-flow")),
            altered("vless", mapOf("uuid" to "named-id", "packet_encoding" to "bogus")),
            altered("vmess", mapOf("uuid" to "named-id", "security" to "bogus")),
            altered("vmess", mapOf("uuid" to "named-id", "security" to "aes-128-ctr")),
            altered("vmess", mapOf("uuid" to "named-id", "alter_id" to "0")),
            altered("vmess", mapOf("uuid" to "named-id", "alter_id" to -1)),
            altered("vmess", mapOf("uuid" to "named-id", "alter_id" to 65536)),
            altered("vmess", mapOf("uuid" to "named-id", "alter_id" to 1.5)),
            altered("vmess", mapOf("uuid" to "named-id", "security" to 1)),
            altered("vless", mapOf("uuid" to "named-id", "flow" to 1)),
            altered("vless", mapOf("uuid" to "named-id", "packet_encoding" to JSONObject.NULL)),
            altered("trojan", mapOf("password" to false)),
            altered("trojan", mapOf("password" to " ")),
            altered("shadowsocks", mapOf("password" to "synthetic")),
            altered("shadowsocks", mapOf("method" to 7, "password" to "synthetic")),
            altered(
                "shadowsocks",
                mapOf("method" to "2022-blake3-chacha20-poly1305", "password" to "$key256:$key256"),
            ),
            altered(
                "shadowsocks",
                mapOf("method" to "2022-blake3-aes-256-gcm", "password" to key256.trimEnd('=')),
            ),
            altered(
                "shadowsocks",
                mapOf("method" to "2022-blake3-aes-256-gcm", "password" to key256.dropLast(4) + "!!!!"),
            ),
            altered("shadowsocks", mapOf("method" to "no-such-method", "password" to "synthetic")),
            altered("shadowsocks", mapOf("method" to "2022-blake3-aes-128-gcm", "password" to "synthetic")),
            altered(
                "shadowsocks",
                mapOf("method" to "2022-blake3-aes-256-gcm", "password" to "AAAAAAAAAAAAAAAAAAAAAA=="),
            ),
        )
        assertProtocolCandidates(group, valid, invalid)
    }

    private fun alteredProtocol(
        original: DesktopSubscriptionProfile,
        type: String,
        fields: Map<String, Any>,
    ): DesktopSubscriptionProfile {
        val root = JSONObject(original.profileJson)
        val outbound = root.getJSONArray("outbounds").getJSONObject(0)
        outbound.keys().asSequence().toList().filterNot {
            it in setOf("tag", "server", "server_port")
        }.forEach(outbound::remove)
        outbound.put("type", type)
        fields.forEach { (key, value) -> outbound.put(key, value) }
        return original.copy(profileJson = root.toString())
    }

    private fun assertProtocolCandidates(
        group: DesktopSubscriptionGroup,
        valid: List<DesktopSubscriptionProfile>,
        invalid: List<DesktopSubscriptionProfile>,
    ) {
        val healthy = group.profiles[0]
        for (candidate in valid) {
            val catalog = listOf(group.copy(profiles = listOf(healthy, candidate)))
            assertEquals(2, createDesktopSingboxAutomaticPlan(catalog, emptyList(), false).candidateCount)
        }
        for (candidate in invalid) {
            val catalog = listOf(group.copy(profiles = listOf(healthy, candidate)))
            val recovered = createDesktopSingboxAutomaticPlan(catalog, emptyList(), false)
            assertEquals(listOf("healthy.example"), recovered.profile.upstreamHosts)
            assertEquals(1, recovered.candidateCount)
            assertThrows(IllegalArgumentException::class.java) {
                createDesktopSingboxAutomaticPlan(catalog, listOf(candidate.id), false)
            }
        }
    }

    @Test
    fun `cached TLS rejects native initialization failures and retains allowed profiles`() {
        val group = autoSubscription("healthy.example", "cached.example")
        val original = group.profiles[1]
        fun catalog(tls: JSONObject): List<DesktopSubscriptionGroup> {
            val root = JSONObject(original.profileJson)
            root.getJSONArray("outbounds").getJSONObject(0).put("tls", tls)
            return listOf(
                group.copy(profiles = listOf(group.profiles[0], original.copy(profileJson = root.toString()))),
            )
        }
        fun tls() = JSONObject().put("enabled", true).put("server_name", "cached.example")
        fun utls(fingerprint: String = "chrome", enabled: Boolean = true) =
            JSONObject().put("enabled", enabled).put("fingerprint", fingerprint)
        fun reality(key: String = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId: String = "abcd") =
            JSONObject().put("enabled", true).put("public_key", key).put("short_id", shortId)
        val certificate = """
            -----BEGIN CERTIFICATE-----
            MIIBmDCCAT+gAwIBAgIUL8pK8MdOxfHNHs2OuJk/jXTdPV4wCgYIKoZIzj0EAwIw
            IjEgMB4GA1UEAwwXT3plcm8gU3ludGhldGljIEZpeHR1cmUwHhcNMjYxMjI0MDMy
            ODIwWhcNMjcxMjI0MDMyODIwWjAiMSAwHgYDVQQDDBdPemVybyBTeW50aGV0aWMg
            Rml4dHVyZTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABApqUN6ToFwo2qDgxYH6
            r8ydxp9wQ8k+f3yvo/SWAyAz/wrAKE6Ms1JvtAGln+tbqd7VBj9MMQKUtWUNN0sp
            oo+jUzBRMB0GA1UdDgQWBBRZSphGqi9g0Zt7CP1WNrjvY9ZcgDAfBgNVHSMEGDAW
            gBRZSphGqi9g0Zt7CP1WNrjvY9ZcgDAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49
            BAMCA0cAMEQCICwGoDQgDBjalqpFEUYgviAaeLdebfP3IJw/cDo4zNynAiBOMILg
            q4wIXFXrxCr8yxDmeixPkflPq9Y/mK/AnQw0iQ==
            -----END CERTIFICATE-----
        """.trimIndent()
        val valid = listOf(
            tls().put("utls", utls("chrome_psk")),
            tls().put("disable_sni", true).put("utls", utls()),
            tls().put("utls", utls("bogus", enabled = false)),
            tls().put("utls", utls()).put("reality", reality(shortId = "")),
            tls().put("utls", utls()).put("reality", reality(shortId = "01aAbBcCdDeEfF")),
            tls().put("utls", utls()).put(
                "reality",
                reality(key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".chunked(8).joinToString("\r\n")),
            ),
            tls().put("utls", JSONObject().put("enabled", true)),
            tls().put("alpn", JSONArray().put("h2").put("http/1.1")).put("insecure", false),
            tls().put("reality", JSONObject().put("enabled", false).put("public_key", "unused")),
            tls().put("certificate", certificate),
            tls().put("certificate", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n" + certificate),
            tls().put("certificate", ""),
            JSONObject().put("enabled", false).put("reality", reality(key = "bogus")),
        )
        val invalid = listOf(
            tls().put("utls", utls("bogus")),
            tls().put("reality", reality()),
            tls().put("disable_sni", true).put("utls", utls()).put("reality", reality()),
            tls().put("utls", utls()).put("reality", reality(key = "bogus")),
            tls().put("utls", utls()).put("reality", reality(key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")),
            tls().put("utls", utls()).put("reality", reality(shortId = "bogus")),
            tls().put("utls", utls()).put("reality", reality(shortId = "00gG")),
            tls().put("utls", utls()).put("reality", reality(shortId = "ab".repeat(9))),
            tls().put("utls", utls()).put("reality", reality(key = "AAAA")),
            tls().put("certificate", "not-a-certificate"),
            tls().put("certificate", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----"),
        )
        for (option in valid) {
            assertEquals(2, createDesktopSingboxAutomaticPlan(catalog(option), emptyList(), false).candidateCount)
        }
        for (option in invalid) {
            val groups = catalog(option)
            val plan = createDesktopSingboxAutomaticPlan(groups, emptyList(), false)
            assertEquals(listOf("healthy.example"), plan.profile.upstreamHosts)
            assertEquals(1, plan.candidateCount)
            assertThrows(IllegalArgumentException::class.java) {
                createDesktopSingboxAutomaticPlan(groups, listOf(original.id), false)
            }
        }
    }

    @Test
    fun `cached TLS wire types and nested allowlists cannot poison the healthy pool`() {
        val group = autoSubscription("healthy.example", "cached.example")
        val original = group.profiles[1]
        val invalid = listOf(
            JSONObject().put("enabled", "true"),
            JSONObject().put("enabled", false).put("insecure", "false"),
            JSONObject().put("enabled", true).put("disable_sni", 1),
            JSONObject().put("enabled", true).put("server_name", 7),
            JSONObject().put("enabled", true).put("certificate", JSONArray().put("synthetic")),
            JSONObject().put("enabled", true).put("alpn", "h2"),
            JSONObject().put("enabled", true).put("alpn", JSONArray().put("h2").put(7)),
            JSONObject().put("enabled", true).put("utls", true),
            JSONObject().put("enabled", true).put("utls", JSONObject().put("enabled", "true")),
            JSONObject().put("enabled", true).put("utls", JSONObject().put("enabled", true).put("fingerprint", 7)),
            JSONObject().put("enabled", true).put("utls", JSONObject().put("enabled", false).put("unknown", "value")),
            JSONObject().put("enabled", true).put("reality", "value"),
            JSONObject().put("enabled", false).put("reality", JSONObject().put("enabled", false).put("public_key", 7)),
        )
        for (tls in invalid) {
            val root = JSONObject(original.profileJson)
            root.getJSONArray("outbounds").getJSONObject(0).put("tls", tls)
            assertRejectedCachedCandidate(group, root)
        }
    }

    @Test
    fun `cached imports require one canonical proxy and direct outbound with a native integer port`() {
        val group = autoSubscription("healthy.example", "cached.example")
        fun root() = JSONObject(group.profiles[1].profileJson)
        fun mutateProxy(key: String, value: Any): JSONObject = root().apply {
            getJSONArray("outbounds").getJSONObject(0).put(key, value)
        }
        val invalid = listOf(
            root().apply { remove("route") },
            root().apply { getJSONObject("route").put("final", "direct") },
            root().apply { getJSONArray("outbounds").put(JSONObject().put("type", "direct").put("tag", "extra")) },
            root().apply { getJSONArray("outbounds").getJSONObject(1).put("tag", "renamed") },
            root().apply { getJSONArray("outbounds").getJSONObject(1).put("type", "block") },
            mutateProxy("tag", "renamed"),
            mutateProxy("type", "socks"),
            mutateProxy("server_port", "443"),
            mutateProxy("server_port", 0),
            mutateProxy("server_port", 65536),
            mutateProxy("server_port", 1.5),
        )
        invalid.forEach { assertRejectedCachedCandidate(group, it) }
        for (port in listOf(1, 65535)) {
            val cached = group.profiles[1].copy(profileJson = mutateProxy("server_port", port).toString())
            val catalog = listOf(group.copy(profiles = listOf(group.profiles[0], cached)))
            val plan = createDesktopSingboxAutomaticPlan(catalog, emptyList(), false)
            assertEquals(2, plan.candidateCount)
            val outbound = JSONObject(plan.profile.sourceJson).getJSONArray("outbounds").getJSONObject(2)
            assertEquals(port, outbound.getInt("server_port"))
        }
    }

    private fun assertRejectedCachedCandidate(group: DesktopSubscriptionGroup, root: JSONObject) {
        val original = group.profiles[1]
        val cached = original.copy(profileJson = root.toString())
        val catalog = listOf(group.copy(profiles = listOf(group.profiles[0], cached)))
        val plan = createDesktopSingboxAutomaticPlan(catalog, emptyList(), false)
        assertEquals(listOf("healthy.example"), plan.profile.upstreamHosts)
        assertEquals(1, plan.candidateCount)
        assertTrue(runCatching { createDesktopSingboxAutomaticPlan(catalog, listOf(original.id), false) }.isFailure)
    }

    @Test
    fun `cached HTTP transports reject precisely malformed native percent escapes and preserve healthy candidates`() {
        val group = autoSubscription("healthy.example", "cached.example")
        val original = group.profiles[1]
        fun catalog(transport: JSONObject): List<DesktopSubscriptionGroup> {
            val root = JSONObject(original.profileJson)
            root.getJSONArray("outbounds").getJSONObject(0).put("transport", transport)
            val cached = original.copy(profileJson = root.toString())
            return listOf(group.copy(profiles = listOf(group.profiles[0], cached)))
        }
        for (type in listOf("ws", "http", "httpupgrade")) {
            for (path in listOf("", "relative", "/hello%20world?q=%2F#%ff", "//x", "/%FF")) {
                val transport = JSONObject().put("type", type).put("path", path)
                val plan = createDesktopSingboxAutomaticPlan(catalog(transport), emptyList(), false)
                assertEquals(2, plan.candidateCount)
            }
            for (path in listOf("/%ZZ", "/okay?q=%", "/okay#%2", "/x%3Fy?z=%2G", "/%%20")) {
                val groups = catalog(JSONObject().put("type", type).put("path", path))
                val result = createDesktopSingboxAutomaticPlan(groups, emptyList(), false)
                assertEquals(listOf("healthy.example"), result.profile.upstreamHosts)
                assertEquals(1, result.candidateCount)
                assertThrows(IllegalArgumentException::class.java) {
                    createDesktopSingboxAutomaticPlan(groups, listOf(original.id), false)
                }
            }
        }
        val valid = listOf(
            JSONObject().put("type", "ws").put("path", "/ws").put("headers", JSONObject().put("Host", "edge.example"))
                .put("max_early_data", 2048).put("early_data_header_name", "Sec-WebSocket-Protocol"),
            JSONObject().put("type", "grpc").put("service_name", "service"),
            JSONObject().put("type", "http").put("host", JSONArray().put("edge.example")),
            JSONObject().put("type", "httpupgrade").put("host", "edge.example"),
        )
        val invalid = listOf(
            JSONObject().put("type", "unknown"),
            JSONObject().put("type", "ws").put("path", 7),
            JSONObject().put("type", "ws").put("max_early_data", -1),
            JSONObject().put("type", "ws").put("max_early_data", 1.5),
            JSONObject().put("type", "ws").put("max_early_data", "2048"),
            JSONObject().put("type", "ws").put("headers", JSONArray().put("edge.example")),
            JSONObject().put("type", "ws").put("headers", JSONObject().put("Authorization", "secret")),
            JSONObject().put("type", "ws").put("headers", JSONObject().put("Host", JSONArray().put("edge.example"))),
            JSONObject().put("type", "http").put("host", 1),
            JSONObject().put("type", "http").put("host", JSONArray().put(1)),
            JSONObject().put("type", "httpupgrade").put("host", JSONArray().put("edge.example")),
            JSONObject().put("type", "grpc").put("service_name", 4),
            JSONObject().put("type", "grpc").put("detour", "direct"),
        )
        valid.forEach {
            assertEquals(2, createDesktopSingboxAutomaticPlan(catalog(it), emptyList(), false).candidateCount)
        }
        invalid.forEach {
            assertEquals(1, createDesktopSingboxAutomaticPlan(catalog(it), emptyList(), false).candidateCount)
        }
    }

    @Test
    fun `oversized optional profiles cannot poison Auto and explicit wrappers remain mandatory`() {
        val group =
            autoSubscription("huge.example", "healthy.example", "large1.example", "large2.example", "small.example")
        fun withPath(profile: DesktopSubscriptionProfile, path: String): DesktopSubscriptionProfile {
            val root = JSONObject(profile.profileJson)
            val transport = JSONObject().put("type", "ws").put("path", path)
            root.getJSONArray("outbounds").getJSONObject(0).put("transport", transport)
            return profile.copy(profileJson = root.toString())
        }
        val huge = withPath(group.profiles[0], "/" + "я".repeat(300_000))
        val large1 = withPath(group.profiles[2], "/" + "a".repeat(300_000))
        val large2 = withPath(group.profiles[3], "/" + "a".repeat(300_000))
        val groups = listOf(group.copy(profiles = listOf(huge, group.profiles[1], large1, large2, group.profiles[4])))
        val result = createDesktopSingboxAutomaticPlan(groups, emptyList(), false)
        assertEquals(listOf("healthy.example", "large1.example", "small.example"), result.profile.upstreamHosts)
        assertEquals(3, result.candidateCount)
        assertTrue(result.profile.sourceJson.toByteArray(Charsets.UTF_8).size <= 512 * 1024)
        val selector = JSONObject(result.profile.sourceJson).getJSONArray("outbounds").getJSONObject(0)
        assertEquals(listOf("proxy-0", "proxy-1", "proxy-2"), selector.getJSONArray("outbounds").toList())
        assertThrows(IllegalArgumentException::class.java) {
            createDesktopSingboxAutomaticPlan(groups, listOf(huge.id), false)
        }
        val wrapped = createDesktopSingboxAutomaticPlan(groups, listOf(large1.id), false)
        assertEquals(listOf("large1.example", "healthy.example", "small.example"), wrapped.profile.upstreamHosts)
        assertEquals(2, wrapped.candidateCount)
        assertTrue(wrapped.profile.sourceJson.toByteArray(Charsets.UTF_8).size <= 512 * 1024)
    }

    @Test
    fun `bounded cache changes when data or IP family changes and rejects unapproved outbounds`() {
        val group = autoSubscription(listOf("2001:db8::1") + (1..49).map { "node$it.example" })
        val cache = DesktopSingboxAutomaticCatalog()
        val groups = listOf(group, autoSubscription("node50.example", order = 1))
        val first = cache.plan(groups, emptyList(), false).getOrThrow()
        assertEquals(50, first.candidateCount)
        assertFalse(first.profile.upstreamHosts.any { it.contains(':') })
        assertSame(first, cache.plan(groups, emptyList(), false).getOrThrow())
        val ipv6 = cache.plan(groups, emptyList(), true).getOrThrow()
        assertTrue("2001:db8:0:0:0:0:0:1" in ipv6.profile.upstreamHosts)
        assertFalse("node50.example" in ipv6.profile.upstreamHosts)
        val original = group.profiles[1]
        val root = JSONObject(original.profileJson)
        root.getJSONArray("outbounds").getJSONObject(0).put("detour", "direct")
        val invalid = original.copy(profileJson = root.toString())
        val modified = listOf(group.copy(profiles = listOf(invalid, group.profiles[2])))
        val recovered = cache.plan(modified, emptyList(), false).getOrThrow()
        assertEquals(1, recovered.candidateCount)
        assertEquals(listOf("node2.example"), recovered.profile.upstreamHosts)
        assertTrue(cache.plan(modified, listOf(invalid.id), false).isFailure)
        assertTrue(cache.plan(modified, listOf("unavailable"), false).isFailure)
        val altered = JSONObject(original.profileJson)
        altered.getJSONArray("outbounds").getJSONObject(0).put(
            "tls", JSONObject().put("enabled", true).put("certificate_path", "/not-a-real-certificate.pem"),
        )
        val unsafeTls = original.copy(profileJson = altered.toString())
        assertTrue(cache.plan(listOf(group.copy(profiles = listOf(unsafeTls))), emptyList(), false).isFailure)
        assertTrue(cache.plan(emptyList(), emptyList(), false).isFailure)
    }
}

internal class MainSingboxAutomaticSelectionTest : MainDesktopActionFixture() {
    @Test
    fun `Auto remains configured through other engine selection subscription replacement and manual choice`() {
        val group = autoSubscription("first.example", "second.example")
        val replacement = autoSubscription("new.example")
        with(desktop) {
            subscriptionStore.save(listOf(group))
            subscriptionGroups = listOf(group)
            selectAutomaticSingbox()
            assertTrue(singboxAutomaticSelected)
            assertTrue(singboxConfiguredForStart)
            assertNull(profile)
            assertEquals("sb-auto", preferencesStore.load().singboxSelectionId)
            assertTrue(preferencesStore.load().singboxAutoSelect)
            assertEquals(2, singboxAutomaticPlan.getOrThrow().candidateCount)
            userPreferences = userPreferences.copy(lastEngineId = "warp", selectedServerId = "warp-profile-other")
            preferencesStore.save(userPreferences)
            userPreferences = preferencesStore.load()
            assertTrue(singboxAutomaticSelected)
            assertEquals("sb-auto", savedProfileId)
            assertEquals(
                listOf("first.example", "second.example"),
                resolveConfiguredSingbox(requireChainConfig = false).getOrThrow().upstreamHosts,
            )
            subscriptionStore.save(listOf(replacement))
            subscriptionGroups = listOf(replacement)
            assertEquals(listOf("new.example"), resolveConfiguredSingbox().getOrThrow().upstreamHosts)
            changeSingboxChainMember(replacement.profiles.single().id, true)
            assertTrue(userPreferences.singboxChainProfileIds.isEmpty())
            subscriptionGroups = emptyList()
            assertFalse(singboxConfiguredForStart)
            assertTrue(singboxAutomaticSelected)
            assertTrue(resolveConfiguredSingbox().isFailure)
            subscriptionGroups = listOf(replacement)
            selectSubscriptionProfile(replacement.profiles.single())
            assertFalse(singboxAutomaticSelected)
            assertTrue(singboxConfiguredForStart)
            assertFalse(preferencesStore.load().singboxAutoSelect)
            assertEquals("sb-" + replacement.profiles.single().id, savedProfileId)
        }
    }

    @Test
    fun `nonsecret and encrypted backups retain independent Auto selection but omit it from noncore exports`() {
        val preferencesStore = DesktopPreferencesStore(home.resolve("preferences"))
        val configured = DesktopUserPreferences(
            lastEngineId = "warp",
            selectedServerId = "warp-profile-other",
            singboxAutoSelect = true,
        )
        preferencesStore.save(configured)
        assertEquals(configured, preferencesStore.load())
        val path = home.resolve("backup.properties")
        preferencesStore.exportBackup(path)
        assertEquals(configured, preferencesStore.importBackup(path))
        val password = "test-password".toCharArray()
        val backup = DesktopBackupData(
            configured, emptyList(),
            subscriptionGroups = listOf(autoSubscription("node.example")),
            categories = setOf(BackupCategory.CORE),
        )
        val archive = DesktopBackupArchive.encrypt(backup, password)
        assertEquals(14, archive[4].toInt())
        val restored = DesktopBackupArchive.decrypt(archive, password)
        assertEquals(configured, restored.preferences)
        assertEquals(backup.subscriptionGroups, restored.subscriptionGroups)
        assertEquals(setOf(BackupCategory.CORE), restored.categories)
        assertNull(restored.localSingboxProfileJson)
        val excluded = backup.copy(categories = setOf(BackupCategory.MASQUE))
        val partial = DesktopBackupArchive.decrypt(DesktopBackupArchive.encrypt(excluded, password), password)
        assertFalse(partial.preferences.singboxAutoSelect)
        assertTrue(partial.subscriptionGroups.isEmpty())
        val combined = backup.copy(
            categories = setOf(BackupCategory.CORE, BackupCategory.GFVPN),
            routingConfig = RoutingPresets.fullTunnel(),
            gfVpnSettings = GfVpnV2Settings(manualLinks = "test-link"),
        )
        val combinedRestored = DesktopBackupArchive.decrypt(DesktopBackupArchive.encrypt(combined, password), password)
        assertEquals(combined.preferences, combinedRestored.preferences)
        assertEquals(combined.routingConfig, combinedRestored.routingConfig)
        assertEquals(combined.gfVpnSettings, combinedRestored.gfVpnSettings)

        val original = Files.readString(path)
        Files.writeString(path, original.replace("schemaVersion=4", "schemaVersion=3"))
        assertThrows(IOException::class.java) { preferencesStore.importBackup(path) }
        Files.writeString(path, original.replace("singboxAutoSelect=true", "singboxAutoSelect=invalid"))
        assertThrows(IOException::class.java) { preferencesStore.importBackup(path) }
        assertEquals(configured, preferencesStore.load())
    }

    @Test
    fun `actual restore preserves Auto without a stale concrete profile even when a different engine was selected`() {
        val group = autoSubscription("saved.example")
        val configured = DesktopUserPreferences(lastEngineId = "warp", singboxAutoSelect = true)
        val backup = DesktopBackupData(configured, emptyList(), subscriptionGroups = listOf(group))
        with(desktop) {
            subscriptionStore.save(listOf(group))
            subscriptionGroups = listOf(group)
            selectSubscriptionProfile(group.profiles.single())
            assertFalse(userPreferences.singboxAutoSelect)
            val restored = restoreDesktopBackup(backup, setOf(BackupCategory.CORE), onboardingImport = false)
            applyDesktopRestore(restored)
            assertTrue(preferencesStore.load().singboxAutoSelect)
            assertNull(profile)
            assertTrue(singboxConfiguredForStart)
            assertEquals(listOf("saved.example"), resolveConfiguredSingbox().getOrThrow().upstreamHosts)
        }
    }
}
