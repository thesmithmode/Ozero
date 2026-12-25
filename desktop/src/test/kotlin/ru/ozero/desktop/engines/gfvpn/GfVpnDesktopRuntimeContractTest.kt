package ru.ozero.desktop.engines.gfvpn

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials

class GfVpnDesktopRuntimeContractTest {
    private val credentials = SocksCredentials("ozero", "secret-value")

    @Test
    fun `legacy bind retry needs the exact requested loopback endpoint`() {
        assertTrue(isLegacyGfVpnBindFailure("LOCAL_BIND", "127.0.0.1:12345 bind failed", 12345))
        assertFalse(isLegacyGfVpnBindFailure("LOCAL_BIND", "127.0.0.1:123456 bind failed", 12345))
        assertFalse(isLegacyGfVpnBindFailure("LOCAL_BIND", "127.0.0.1:12345evil bind failed", 12345))
        assertFalse(isLegacyGfVpnBindFailure("LOCAL_BIND", "1127.0.0.1:12345 bind failed", 12345))
        assertFalse(isLegacyGfVpnBindFailure("LOCAL_BIND", "127.0.0.2:12345 bind failed", 12345))
        assertFalse(isLegacyGfVpnBindFailure("UNKNOWN", "127.0.0.1:12345 bind failed", 12345))
    }

    @Test
    fun `request line carries session, SOCKS credentials and effective options`() {
        val options = GfVpnDesktopOptions(serverSelection = "whitelist-ru", transport = "VKT", rotation = "true")
        val json = JSONObject(
            GfVpnDesktopRuntimeContract.requestLine("/tmp/work", "RU", "client-12345", 40_000, credentials, options),
        )

        assertEquals(1, json.getInt("version"))
        assertEquals("/tmp/work", json.getString("workDir"))
        assertEquals("RU", json.getString("country"))
        assertEquals("client-12345", json.getString("clientId"))
        val socks = json.getJSONObject("socks")
        assertEquals("127.0.0.1", socks.getString("host"))
        assertEquals(40_000, socks.getInt("port"))
        assertEquals("ozero", socks.getString("username"))
        assertEquals("secret-value", socks.getString("password"))
        val sent = json.getJSONObject("options")
        assertEquals("whitelist-ru", sent.getString("serverSelection"))
        assertEquals("", sent.getString("transport"))
        assertEquals("", sent.getString("rotation"))
        assertEquals(0, sent.getInt("simultaneousConnections"))
        assertEquals(0, sent.getInt("maxConcurrentAttempts"))
        assertTrue(sent.getBoolean("autoUpdate"))
        assertTrue(sent.getBoolean("cachedNodes"))
        assertFalse(sent.getBoolean("bypassLocalServices"))
    }

    @Test
    fun `request line rejects invalid session values`() {
        val options = GfVpnDesktopOptions.DEFAULT
        fun request(workDir: String = "/w", country: String = "RU", id: String = "client-12345", port: Int = 1) =
            GfVpnDesktopRuntimeContract.requestLine(workDir, country, id, port, credentials, options)

        assertThrows(IllegalArgumentException::class.java) { request(workDir = " ") }
        assertThrows(IllegalArgumentException::class.java) { request(country = "ru") }
        assertThrows(IllegalArgumentException::class.java) { request(country = "RUS") }
        assertThrows(IllegalArgumentException::class.java) { request(id = "short") }
        assertThrows(IllegalArgumentException::class.java) { request(id = "client id with spaces") }
        assertThrows(IllegalArgumentException::class.java) { request(port = 0) }
        assertThrows(IllegalArgumentException::class.java) { request(port = 65_536) }
        assertEquals(65_535, JSONObject(request(port = 65_535)).getJSONObject("socks").getInt("port"))
    }

    @Test
    fun `ready event requires valid upstream hosts`() {
        assertEquals(
            GfVpnDesktopRuntimeEvent.Ready(listOf("203.0.113.1", "edge.example", "2001:db8::1")),
            GfVpnDesktopRuntimeContract.parseEvent(
                """{"event":"ready","upstreamHosts":["203.0.113.1","edge.example","2001:db8::1","edge.example"]}""",
            ),
        )
        listOf(
            """{"event":"ready"}""",
            """{"event":"ready","upstreamHosts":"edge.example"}""",
            """{"event":"ready","upstreamHosts":[]}""",
            """{"event":"ready","upstreamHosts":[1]}""",
            """{"event":"ready","upstreamHosts":["bad host"]}""",
            """{"event":"ready","upstreamHosts":[""]}""",
            JSONObject().put("event", "ready").put("upstreamHosts", (0..128).map { "10.0.0.$it" }).toString(),
        ).forEach { line ->
            assertTrue(GfVpnDesktopRuntimeContract.parseEvent(line) is GfVpnDesktopRuntimeEvent.Invalid, line)
        }
        val maximum = JSONObject().put("event", "ready").put("upstreamHosts", (1..128).map { "h$it.example" })
        val ready = GfVpnDesktopRuntimeContract.parseEvent(maximum.toString()) as GfVpnDesktopRuntimeEvent.Ready
        assertEquals(128, ready.upstreamHosts.size)
    }

    @Test
    fun `captcha must stay on loopback`() {
        assertEquals(
            GfVpnDesktopRuntimeEvent.Captcha("http://127.0.0.1:9000/verify?x=1"),
            GfVpnDesktopRuntimeContract.parseEvent("""{"event":"captcha","url":"http://127.0.0.1:9000/verify?x=1"}"""),
        )
        assertEquals(
            GfVpnDesktopRuntimeEvent.Captcha("https://LOCALHOST/"),
            GfVpnDesktopRuntimeContract.parseEvent("""{"event":"captcha","url":"https://LOCALHOST/"}"""),
        )
        listOf(
            "https://captcha.example/",
            "ftp://127.0.0.1/",
            "http://user@127.0.0.1/",
            "http://[::1/",
            "",
            "127.0.0.1:9000",
        ).forEach { url ->
            assertTrue(
                GfVpnDesktopRuntimeContract.parseEvent(JSONObject().put("event", "captcha").put("url", url).toString())
                    is GfVpnDesktopRuntimeEvent.Invalid,
                url,
            )
            assertFalse(GfVpnDesktopRuntimeContract.isLoopbackHttpUrl(url), url)
        }
    }

    @Test
    fun `status, error and foreign output are bounded or ignored`() {
        val long = "x".repeat(2_000)
        val status = GfVpnDesktopRuntimeContract.parseEvent(
            JSONObject().put("event", "status").put("message", long).toString(),
        ) as GfVpnDesktopRuntimeEvent.Status
        assertEquals(512, status.message.length)
        val failure = GfVpnDesktopRuntimeContract.parseEvent(
            JSONObject().put("event", "error").put("code", "C".repeat(100)).put("message", long).toString(),
        ) as GfVpnDesktopRuntimeEvent.Failure
        assertEquals(64, failure.code.length)
        assertEquals(512, failure.message.length)
        assertEquals(
            GfVpnDesktopRuntimeEvent.Failure("", ""),
            GfVpnDesktopRuntimeContract.parseEvent("""{"event":"error"}"""),
        )
        listOf(
            "plain log line",
            "[1,2]",
            """{"event":"unknown"}""",
            """{"message":"no event"}""",
            JSONObject()
                .put("event", "status")
                .put("message", "y".repeat(GfVpnDesktopRuntimeContract.MAX_LINE_LENGTH))
                .toString(),
        ).forEach { line ->
            assertEquals(GfVpnDesktopRuntimeEvent.Ignored, GfVpnDesktopRuntimeContract.parseEvent(line))
        }
    }
}
