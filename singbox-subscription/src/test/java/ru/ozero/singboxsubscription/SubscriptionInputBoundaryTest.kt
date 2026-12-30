package ru.ozero.singboxsubscription

import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.entity.SubscriptionGroup
import ru.ozero.singboxsubscription.parser.ClashYamlParser
import ru.ozero.singboxsubscription.parser.RawShareLinksParser
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SubscriptionInputBoundaryTest {
    @Test
    fun `refresh retains references changed after the initial snapshot`() = runBlocking {
        fun link(n: Int) =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$n.example:443?encryption=none"
        val original = (0..2).map(::link)
        val expanded = (3..2002).map(::link) + original
        val responses = ArrayDeque(listOf(original, expanded, expanded))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(responses.removeFirst().joinToString("\n").toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        var pin: Long? = null
        var changeReferences = false
        val updater = RawUpdater(
            client, groups, profiles,
            pinnedProfileId = { pin },
            withPinnedProfile = { block ->
                if (changeReferences) {
                    changeReferences = false
                    pin = profiles.profiles[1].id
                    profiles.chainIds.add(profiles.profiles[2].id)
                }
                block(pin)
            },
        )
        updater.refresh(group).getOrThrow()
        val ids = profiles.profiles.map { it.id }
        pin = ids[0]
        changeReferences = true
        updater.refresh(group).getOrThrow()
        assertEquals(2_000, profiles.profiles.size)
        assertTrue(profiles.profiles.any { it.id == ids[1] && it.protocolType == RawUpdater.PROTOCOL_VLESS })
        assertTrue(profiles.profiles.any { it.id == ids[2] && it.protocolType == RawUpdater.PROTOCOL_VLESS })
    }

    @Test
    fun `refresh finds rotated pin and returning chain member beyond the limit`() = runBlocking {
        fun link(n: Int) =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$n.example:443?encryption=none"
        val pin = link(0)
        val member = link(1)
        val prefix = (2..2001).map(::link)
        val rotated = "$pin&type=ws"
        val responses = ArrayDeque(listOf(listOf(pin, member), prefix + rotated, prefix + rotated + member))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(responses.removeFirst().joinToString("\n").toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        var pinId = 0L
        val updater = RawUpdater(client, groups, profiles, pinnedProfileId = { pinId })
        updater.refresh(group).getOrThrow()
        pinId = profiles.profiles[0].id
        val memberId = profiles.profiles[1].id
        profiles.chainIds.add(memberId)
        updater.refresh(group).getOrThrow()
        assertTrue(profiles.profiles.any { it.id == pinId })
        assertEquals(-1, profiles.profiles.single { it.id == memberId }.protocolType)
        updater.refresh(group).getOrThrow()
        assertEquals(RawUpdater.PROTOCOL_VLESS, profiles.profiles.single { it.id == memberId }.protocolType)
        assertTrue(profiles.profiles.any { it.id == pinId })
        assertEquals(2_000, profiles.profiles.size)
    }

    @Test
    fun `refresh retains referenced servers beyond the working limit without restoring removed servers`() = runBlocking {
        fun link(n: Int) =
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$n.example:443?encryption=none"
        val original = (0..2).map(::link)
        val expanded = (3..2002).map(::link) + original
        val responses = ArrayDeque(listOf(original, expanded, expanded, expanded.dropLast(3)))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(responses.removeFirst().joinToString("\n").toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        var pin = 0L
        val updater = RawUpdater(client, groups, profiles, pinnedProfileId = { pin })
        updater.refresh(group).getOrThrow()
        val ids = profiles.profiles.map { it.id }
        pin = ids[0]
        profiles.chainIds.add(ids[1])
        updater.refresh(group).getOrThrow()
        fun hosts() = profiles.profiles.sortedBy { it.userOrder }.mapNotNull {
            PersistedProfileRecovery.recoverIdentity(it.beanBlob, it.protocolType)?.serverAddress
        }
        assertTrue(ids[0] in profiles.profiles.map { it.id })
        assertTrue(ids[1] in profiles.profiles.map { it.id })
        assertFalse(ids[2] in profiles.profiles.map { it.id })
        val expected = (3..2000).map { "node$it.example" } + listOf("node0.example", "node1.example")
        assertEquals(2_000, profiles.profiles.size)
        assertEquals(expected, hosts())
        updater.refresh(group).getOrThrow()
        assertTrue(ids[0] in profiles.profiles.map { it.id })
        assertTrue(ids[1] in profiles.profiles.map { it.id })
        assertEquals(expected, hosts())
        updater.refresh(group).getOrThrow()
        assertFalse(ids[0] in profiles.profiles.map { it.id })
        assertFalse("node0.example" in hosts())
        assertFalse("node1.example" in hosts())
        assertEquals(-1, profiles.profiles.single { it.id == ids[1] }.protocolType)
    }

    @Test
    fun `cancellation during confirmation preserves the working profiles`() = runBlocking {
        val links = ('a'..'c').map { node ->
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$node.example:443?encryption=none"
        }
        val confirmationStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val headers = mutableListOf<String?>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            headers.add(chain.request().header("Cache-Control"))
            val requestIndex = headers.size
            if (requestIndex == 3) {
                confirmationStarted.complete(Unit)
                release.await()
            }
            val body = if (requestIndex == 1) links else links.take(2)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.joinToString("\n").toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        val updater = RawUpdater(client, groups, profiles)
        assertEquals(3, updater.refresh(group).getOrThrow())
        val originalIds = profiles.profiles.map { it.id }
        val refresh = async { updater.refresh(group) }
        try {
            withTimeout(5_000) { confirmationStarted.await() }
            refresh.cancel()
        } finally {
            release.countDown()
        }
        assertFailsWith<CancellationException> { refresh.await() }
        assertEquals(listOf(null, null, "no-cache"), headers)
        assertEquals(originalIds, profiles.profiles.map { it.id })
    }

    @Test
    fun `confirmation rejects changed packet encoding`() = runBlocking {
        fun snapshot(nodes: String, encoding: String): String = nodes.map { node ->
            """{"type":"vless","server":"node$node.example","server_port":443,""" +
                """"uuid":"aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa","packet_encoding":"$encoding"}"""
        }.joinToString(",", "{\"outbounds\":[", "]}")
        val responses = ArrayDeque(listOf(snapshot("abc", "none"), snapshot("ab", "none"), snapshot("ab", "xudp")))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(responses.removeFirst().toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        val updater = RawUpdater(client, groups, profiles)
        assertEquals(3, updater.refresh(group).getOrThrow())
        assertTrue(updater.refresh(group).isFailure)
        assertEquals(3, profiles.profiles.size)
        assertTrue(responses.isEmpty())
    }

    @Test
    fun `expired subscription clears profiles even with empty or unsupported response`() = runBlocking {
        val valid = "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node.example:443?encryption=none"
        val unsupported = valid.replace("encryption=none", "encryption=custom")
        for (body in listOf("", unsupported, "x".repeat(16 * 1024 * 1024 + 1))) {
            val responses = ArrayDeque(listOf(valid, body))
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val response = responses.removeFirst()
                val builder = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(response.toResponseBody())
                if (responses.isEmpty()) builder.header("Subscription-Userinfo", "expire=1")
                builder.build()
            }.build()
            val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
            val groups = FakeSubscriptionGroupDao().apply { insert(group) }
            val profiles = FakeProxyProfileDao()
            val reconciliationSizes = mutableListOf<Int>()
            val updater = RawUpdater(client, groups, profiles, reconcileCommittedSelections = {
                reconciliationSizes.add(profiles.profiles.size)
            })
            assertEquals(1, updater.refresh(group).getOrThrow())
            assertEquals(listOf(0, 1), reconciliationSizes)
            assertEquals(0, updater.refresh(group).getOrThrow())
            assertTrue(profiles.profiles.isEmpty())
            assertEquals(1L, groups.getById(group.id)?.expiryDate)
            assertEquals(listOf(0, 1, 1, 0), reconciliationSizes)
        }
    }

    @Test
    fun `confirmation rejects changed runtime settings with the same stable ids`() = runBlocking {
        val links = ('a'..'c').map { node ->
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$node.example:443" +
                "?encryption=none&security=tls&sni=old.example"
        }
        val prefix = links.take(2).map { it.replace("old.example", "first.example") }
        val changed = prefix.map { it.replace("first.example", "second.example") }
        val responses = ArrayDeque(listOf(links, prefix, changed))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = responses.removeFirst().joinToString("\n")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        val updater = RawUpdater(client, groups, profiles)
        assertEquals(3, updater.refresh(group).getOrThrow())
        assertTrue(updater.refresh(group).isFailure)
        assertEquals(3, profiles.profiles.size)
        assertTrue(responses.isEmpty())
    }

    @Test
    fun `short prefix with changed runtime settings still requires confirmation`() = runBlocking {
        val links = ('a'..'c').map { node ->
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$node.example:443" +
                "?encryption=none&security=tls&sni=old.example"
        }
        val prefix = links.take(2).map { it.replace("old.example", "new.example") }
        val responses = ArrayDeque(listOf(links, prefix, prefix.take(1)))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = responses.removeFirst().joinToString("\n")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        val updater = RawUpdater(client, groups, profiles)
        assertEquals(3, updater.refresh(group).getOrThrow())
        assertTrue(updater.refresh(group).isFailure)
        assertEquals(3, profiles.profiles.size)
        assertTrue(responses.isEmpty())
    }

    @Test
    fun `duplicate entries do not disable confirmation of a short prefix`() = runBlocking {
        val links = ('a'..'c').map { node ->
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$node.example:443?encryption=none"
        }
        val responses = ArrayDeque(
            listOf(listOf(links[0], links[0], links[1], links[2]), links.take(2), links.take(1)),
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = responses.removeFirst().joinToString("\n")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        val updater = RawUpdater(client, groups, profiles)
        assertEquals(3, updater.refresh(group).getOrThrow())
        assertEquals(listOf(0, 2, 3), profiles.profiles.map { it.userOrder })
        assertTrue(updater.refresh(group).isFailure)
        assertEquals(3, profiles.profiles.size)
        assertTrue(responses.isEmpty())
    }

    @Test
    fun `expiration in confirmation takes precedence over a differing snapshot`() = runBlocking {
        val links = (0 until 3).map { index ->
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443?encryption=none"
        }
        val responses = ArrayDeque(listOf(links, links.take(2), links.take(1)))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = responses.removeFirst().joinToString("\n")
            val builder = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody())
            if (responses.isEmpty()) builder.header("Subscription-Userinfo", "expire=1")
            builder.build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val updater = RawUpdater(client, groups, FakeProxyProfileDao())
        assertEquals(3, updater.refresh(group).getOrThrow())
        assertEquals(0, updater.refresh(group).getOrThrow())
        assertTrue(responses.isEmpty())
    }

    @Test
    fun `short prefix requires a matching independent response before replacement`() = runBlocking {
        val links = (0 until 772).map { index ->
            "vless://aaaaaaaa-1111-1111-1111-aaaaaaaaaaaa@node$index.example:443?encryption=none#Node$index"
        }
        val responses = ArrayDeque(
            listOf(links, links.take(12), links.take(11), links.take(12), links.take(12), links.take(12)),
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = responses.removeFirst().joinToString("\n")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val group = SubscriptionGroup(id = 1, name = "Test", subscriptionUrl = "https://edge.example/list")
        val groups = FakeSubscriptionGroupDao().apply { insert(group) }
        val profiles = FakeProxyProfileDao()
        val updater = RawUpdater(client, groups, profiles)
        assertEquals(772, updater.refresh(group).getOrThrow())
        assertTrue(updater.refresh(group).isFailure)
        assertEquals(772, profiles.profiles.size)
        assertEquals(12, updater.refresh(group).getOrThrow())
        assertEquals(12, profiles.profiles.size)
        assertEquals(12, updater.refresh(group).getOrThrow())
        assertEquals(12, profiles.profiles.size)
        assertTrue(responses.isEmpty())
    }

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
