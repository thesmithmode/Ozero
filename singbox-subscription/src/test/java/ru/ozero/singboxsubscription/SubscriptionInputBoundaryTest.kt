package ru.ozero.singboxsubscription

import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.parser.ClashYamlParser
import ru.ozero.singboxsubscription.parser.RawShareLinksParser
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SubscriptionInputBoundaryTest {
    @Test
    fun `refresh preserves supported profiles beyond unsupported entries`() = runBlocking {
        val unsupported = (0..2_000).map { index ->
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443?encryption=custom"
        }
        val valid = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?encryption=none#Valid"
        val parsed = RawShareLinksParser.parseSubscription(unsupported.joinToString("\n"))
        assertEquals(2_001, parsed.size)
        assertTrue(parsed.all { ConfigBuilder.supportDecision(it) !is BeanSupportDecision.Supported })
        var body = unsupported.plus(valid).joinToString("\n")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        val updater = RawUpdater(client, groups, profiles)
        assertEquals(1, updater.refresh(group).getOrThrow())
        assertEquals("Valid", profiles.profiles.single().name)
        body = "invalid subscription"
        assertTrue(updater.refresh(group).isFailure)
        assertEquals("Valid", profiles.profiles.single().name)
    }

    @Test
    fun `only complete http and https URLs with a host are accepted`() {
        assertTrue(isSupportedSubscriptionUrl("  HTTPS://edge.example/list  "))
        assertTrue(isSupportedSubscriptionUrl("http://[2001:db8::1]:8080/"))
        for (invalid in listOf("", "https://", "ftp://edge.example", "https://bad host/", "/relative")) {
            assertFalse(isSupportedSubscriptionUrl(invalid), invalid)
        }
    }

    @Test
    fun `a nested proxies key cannot promote a sequence to a Clash document`() {
        val yaml = """
            - name: embedded
              proxies:
                - {type: vless, server: edge.example, port: 443, uuid: id}
        """.trimIndent()
        assertTrue(ClashYamlParser.parse(yaml).isEmpty())
    }

    @Test
    fun `explicit encryption survives parsing and a missing cipher method preserves its options`() {
        val beans = ClashYamlParser.parse(
            """
            proxies:
              - {type: vless, server: edge.example, port: 443, uuid: id, encryption: custom}
              - {type: ss, server: edge.example, port: 443, password: pw, cipher: {mode: test}}
            """.trimIndent(),
        )
        assertEquals("custom", assertIs<VLESSBean>(beans.first()).encryption)
        assertEquals("mode=test", assertIs<ShadowsocksBean>(beans.last()).method)
    }

    @Test
    fun `blank Host headers preserve the transport host`() {
        val beans = RawShareLinksParser.parse(
            """
            {"outbounds":[{"type":"vless","server":"edge.example","server_port":443,"uuid":"id",
              "transport":{"type":"ws","host":"fallback.example","headers":{"Host":" ","host":" "}}}]}
            """.trimIndent(),
        )
        assertEquals("fallback.example", assertIs<VLESSBean>(beans.single()).host)
    }

    @Test
    fun `refresh decodes declared charset and persists only usable profiles in a mixed YAML subscription`() =
        runBlocking {
            val yaml = """
                proxies:
                  - {name: Café, type: vless, server: edge.example, port: 443, uuid: id}
                  - {type: ss, server: edge.example, port: 443, password: pw, plugin: unsupported}
                  - {type: vless, server: edge.example, port: 443, uuid: id2, network: "bad-_.!"}
                  - {type: vless, server: edge.example, port: 443, uuid: id3, encryption: custom}
            """.trimIndent()
            val contentType = "text/yaml; charset=ISO-8859-1".toMediaType()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(yaml.toByteArray(StandardCharsets.ISO_8859_1).toResponseBody(contentType))
                    .build()
            }.build()
            val group = SubscriptionGroup(id = 1, name = "Mixed", subscriptionUrl = "https://edge.example/list")
            val groups = FakeSubscriptionGroupDao().apply { insert(group) }
            val profiles = FakeProxyProfileDao()
            val updater = RawUpdater(client, groups, profiles)
            assertEquals(1, updater.refresh(group).getOrThrow())
            assertEquals("Café", profiles.profiles.single().name)
            assertEquals(1, groups.getById(group.id)?.lastServerCount)
        }

    @Test
    fun `a handshake failure without a message is not classified as a certificate error`() = runBlocking {
        val group = SubscriptionGroup(id = 1, name = "TLS", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val client = OkHttpClient.Builder().addInterceptor { throw SSLHandshakeException(null) }.build()
        val updater = RawUpdater(client, groups, FakeProxyProfileDao())
        assertTrue(updater.refresh(group).isFailure)
        assertEquals(SubscriptionRefreshErrorCode.NETWORK, groups.getById(group.id)?.lastRefreshErrorCode)
    }
}
