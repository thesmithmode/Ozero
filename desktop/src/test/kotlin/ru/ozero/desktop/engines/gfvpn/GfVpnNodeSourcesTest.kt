package ru.ozero.desktop.engines.gfvpn

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnNodeSourcesTest {
    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val linkA = "vless://$uuid@a.example:443?security=tls#A"
    private val linkB = "trojan://pw@b.example:443#B"
    private val servers = mutableListOf<HttpServer>()

    @AfterEach
    fun stop() = servers.forEach { it.stop(0) }

    private fun serve(status: Int, body: String, seen: MutableList<Map<String, String>> = mutableListOf()): String {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            seen += mapOf(
                "query" to exchange.requestURI.rawQuery.orEmpty(),
                "apikey" to exchange.requestHeaders.getFirst("apikey").orEmpty(),
                "auth" to exchange.requestHeaders.getFirst("Authorization").orEmpty(),
                "ua" to exchange.requestHeaders.getFirst("User-Agent").orEmpty(),
            )
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:" + server.address.port + "/sub?x=1"
    }

    @Test
    fun subscriptionOverRealHttpReturnsBase64Nodes() {
        val seen = CopyOnWriteArrayList<Map<String, String>>()
        val url = serve(200, Base64.getEncoder().encodeToString("$linkA\n$linkB".toByteArray()), seen)
        val nodes = GfVpnSubscriptionSource().fetch(url)
        assertEquals(listOf("A", "B"), nodes.map { it.name })
        assertTrue(seen.single()["ua"]!!.contains("v2rayNG"))
        assertThrows(IOException::class.java) { GfVpnSubscriptionSource().fetch(serve(200, "nothing here")) }
        assertThrows(IOException::class.java) { GfVpnSubscriptionSource().fetch(serve(404, "")) }
        assertThrows(IOException::class.java) {
            GfVpnSubscriptionSource(GfVpnHttpClient(maxBytes = 10)).fetch(serve(200, linkA))
        }
    }

    @Test
    fun cyberportalCatalogueAcceptsOnlyFixedPublicPackUrlsAndPublicNodesAreFiltered() {
        val seen = mutableListOf<URI>()
        val packBody = JSONObject().put("success", true).put(
            "items",
            JSONArray()
                .put(
                    JSONObject().put("id", "CP-002").put("label", "TLS pack")
                        .put("url", "https://warp-gen.cyb-portal.org/CP-002"),
                )
                .put(
                    JSONObject().put("id", "CP-003").put("name", "Mixed pack")
                        .put("url", "https://warp-gen.cyb-portal.org/CP-003"),
                ),
        ).toString()
        val catalogue = GfVpnCyberportalCatalog(
            GfVpnHttpGet { uri, _ ->
                seen += uri
                packBody
            },
        )
        val packs = catalogue.fetch()
        assertEquals(listOf("CP-002", "CP-003"), packs.map { it.id })
        assertEquals("Mixed pack", packs.last().label)
        assertEquals(listOf(URI(GfVpnPublicSource.CYBERPORTAL_CATALOG_URL)), seen)
        assertFalse(packs.toString().contains("https://warp-gen"))

        val invalid = packBody.replace(
            "https://warp-gen.cyb-portal.org/CP-002",
            "https://127.0.0.1/CP-002",
        )
        assertThrows(IOException::class.java) { GfVpnCyberportalCatalog().parse(invalid) }
        val duplicate = packBody.replace("CP-003", "CP-002")
        assertThrows(IOException::class.java) { GfVpnCyberportalCatalog().parse(duplicate) }

        val sourceUrl = packs.first().url
        val source = GfVpnSubscriptionSource { uri, _ ->
            assertEquals(sourceUrl, uri.toString())
            "$linkA\n${linkA.replace("security=tls", "security=tls&allowInsecure=1")}"
        }
        assertEquals(listOf("A"), source.fetch(sourceUrl).map { it.name })
    }

    @Test
    fun sourceUrlsMustBeHttpsOrLoopbackHttp() {
        assertEquals("https", GfVpnSources.requireHttpUri(" https://sub.example/x ").scheme)
        assertEquals("localhost", GfVpnSources.requireHttpUri("http://localhost:1/x").host)
        listOf("http://sub.example/x", "ftp://sub.example", "https://user@sub.example/", "not a url", "https:///x")
            .forEach { assertThrows(IllegalArgumentException::class.java) { GfVpnSources.requireHttpUri(it) } }
    }

    @Test
    fun backendSpecParsingAndEncoding() {
        val spec = GfVpnBackendSpec.parse(" https://api.example/get_config ; front.example ; KEY ", " anon ")
        assertEquals("https://api.example/get_config", spec.url)
        assertEquals("front.example", spec.front)
        assertEquals("KEY", spec.publicKey)
        assertEquals("anon", spec.apiKey)
        assertTrue(spec.enabled)
        assertEquals("https://api.example/get_config;front.example;KEY", spec.encode())
        assertFalse(spec.toString().contains("anon"))
        assertFalse(spec.toString().contains("KEY"))
        assertFalse(GfVpnBackendSpec.parse("").enabled)
        assertThrows(IllegalArgumentException::class.java) { GfVpnBackendSpec.parse("a;b;c;d") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnBackendSource().fetch(GfVpnBackendSpec("")) }
    }

    @Test
    fun backendSendsKeyAndCountryAndAcceptsSignedResponses() {
        val generator = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val rawPublic = generator.public.encoded.takeLast(32).toByteArray()
        val publicKey = Base64.getEncoder().encodeToString(rawPublic)
        val signature = Signature.getInstance("Ed25519").run {
            initSign(generator.private)
            update("$linkA\n$linkB".toByteArray())
            Base64.getEncoder().encodeToString(sign())
        }
        val body = JSONObject()
            .put("nodes", JSONArray().put(JSONObject().put("link", linkA).put("country", "fi")).put(linkB).put(7))
            .put("signature", signature)
            .toString()
        val seen = CopyOnWriteArrayList<Map<String, String>>()
        val url = serve(200, body, seen)
        val nodes = GfVpnBackendSource().fetch(GfVpnBackendSpec(url, publicKey = publicKey, apiKey = "anon"), "FI")
        assertEquals(listOf("FI", null), nodes.map { it.countryCode })
        assertEquals("x=1&country=FI", seen.single()["query"])
        assertEquals("anon", seen.single()["apikey"])
        assertEquals("Bearer anon", seen.single()["auth"])
        val tampered = JSONObject(body).put("signature", Base64.getEncoder().encodeToString(ByteArray(64))).toString()
        assertThrows(IOException::class.java) {
            GfVpnBackendSource().fetch(GfVpnBackendSpec(serve(200, tampered), publicKey = publicKey))
        }
        val unsignedJson = JSONObject().put("nodes", JSONArray().put(linkA)).toString()
        assertThrows(IOException::class.java) {
            GfVpnBackendSource().parseResponse(unsignedJson, publicKey)
        }
        assertThrows(IOException::class.java) { GfVpnBackendSource().parseResponse(linkA, publicKey) }
        assertFalse(GfVpnBackendSource.verifyEd25519("short", "m", signature))
    }

    @Test
    fun backendAcceptsUnsignedFormsWhenNoKeyIsConfigured() {
        val source = GfVpnBackendSource()
        assertEquals(2, source.parseResponse(JSONArray(listOf(linkA, linkB, linkA)).toString(), "").size)
        assertEquals(2, source.parseResponse("$linkA\n$linkB", "").size)
        assertEquals(1, source.parseResponse(JSONObject().put("nodes", JSONArray().put(linkA)).toString(), "").size)
        val skipped = JSONObject().put("nodes", JSONArray().put(JSONObject().put("link", "")).put("ss://x")).toString()
        assertTrue(source.parseResponse(skipped, "").isEmpty())
        listOf("{bad", "[bad", "{\"other\":1}").forEach { body ->
            assertThrows(IOException::class.java) { source.parseResponse(body, "") }
        }
    }

    @Test
    fun backendFallsBackToFrontHostWhenPrimaryFails() {
        val requested = CopyOnWriteArrayList<URI>()
        val http = GfVpnHttpGet { uri, _ ->
            requested += uri
            if (uri.host == "primary.example") throw IOException("blocked")
            linkA
        }
        val spec = GfVpnBackendSpec("https://primary.example/cfg", front = "front.example")
        val nodes = GfVpnBackendSource(http).fetch(spec)
        assertEquals(1, nodes.size)
        assertEquals(listOf("primary.example", "front.example"), requested.map { it.host })
        assertEquals("/cfg", requested[1].path)
        assertThrows(IOException::class.java) {
            GfVpnBackendSource(http).fetch(GfVpnBackendSpec("https://primary.example/cfg"), country = "bad")
        }
    }

    @Test
    fun mirrorPreservesEscapedPathAndQueryWhenAppendingCountry() {
        val requested = mutableListOf<URI>()
        val source = GfVpnBackendSource { uri, _ ->
            requested += uri
            if (requested.size == 1) throw IOException("offline")
            JSONArray().put(JSONObject().put("link", linkA)).toString()
        }
        val url = "https://primary.example:8443/a%2Fb?key=one%26two%3Dthree"
        val nodes = source.fetch(GfVpnBackendSpec(url, front = "mirror.example"), "DE")
        assertEquals(linkA, nodes.single().link)
        assertEquals(URI(url.replace("primary", "mirror") + "&country=DE"), requested.last())
    }

    @Test
    fun loopbackFallbackCannotSendCredentialsOverRemoteHttp() {
        val requested = mutableListOf<URI>()
        val source = GfVpnBackendSource { uri, _ ->
            requested += uri
            throw IOException("offline")
        }
        val spec = GfVpnBackendSpec("http://localhost/cfg", front = "mirror.example", apiKey = "fixture")
        assertThrows(IllegalArgumentException::class.java) { source.fetch(spec) }
        assertEquals(listOf(URI(spec.url)), requested)
    }

    @Test
    fun incorrectKeyLengthsAreRejected() {
        val source = GfVpnBackendSource()
        for (size in listOf(31, 33)) {
            val key = Base64.getEncoder().encodeToString(ByteArray(size))
            val body = JSONObject().put("nodes", JSONArray().put(linkA)).put("signature", "AAAA")
            assertThrows(IOException::class.java) { source.parseResponse(body.toString(), key) }
        }
    }

    @Test
    fun interruptedHttpRequestIsReportedAsIoFailure() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        port.use { server ->
            Thread.currentThread().interrupt()
            val failure = runCatching {
                GfVpnHttpClient().get(URI("http://127.0.0.1:" + server.localPort + "/"), emptyMap())
            }.exceptionOrNull()
            Thread.interrupted()
            assertTrue(failure is IOException, failure.toString())
        }
    }
}
