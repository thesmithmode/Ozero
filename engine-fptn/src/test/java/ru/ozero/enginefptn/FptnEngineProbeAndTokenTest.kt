package ru.ozero.enginefptn

import android.util.Base64
import io.mockk.every
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ProbeResult
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FptnEngineProbeAndTokenTest : FptnEngineTestFixture() {

    @Test
    fun `stop when not started does not throw`() = runTest {
        engine.stop()
    }

    @Test
    fun `stop is idempotent`() = runTest {
        engine.stop()
        engine.stop()
    }

    @Test
    fun `probe returns failure when store has no token`() = runTest {
        val result = engine.probe()
        assertIs<ProbeResult.Failure>(result)
    }

    @Test
    fun `probe returns failure when token is blank`() = runTest {
        store.inject { it.copy(token = "  ") }
        val result = engine.probe()
        assertIs<ProbeResult.Failure>(result)
    }

    @Test
    fun `probe returns failure when token is invalid`() = runTest {
        every { Base64.decode(any<String>(), any<Int>()) } throws IllegalArgumentException("bad")
        store.inject { it.copy(token = "fptn:garbage") }
        val result = engine.probe()
        assertIs<ProbeResult.Failure>(result)
    }

    @Test
    fun `probe rejects blank host and out of range port before opening socket`() = runTest {
        store.inject { it.copy(token = "fptn:${validTokenB64(host = "")}") }
        val blankHost = assertIs<ProbeResult.Failure>(engine.probe())
        assertEquals("FPTN server endpoint is invalid", blankHost.reason)

        store.inject { it.copy(token = "fptn:${validTokenB64(host = "proxy.example.com", port = 0)}") }
        val invalidPort = assertIs<ProbeResult.Failure>(engine.probe())
        assertEquals("FPTN server endpoint is invalid", invalidPort.reason)
    }

    @Test
    fun `probe returns success when token has valid servers`() = runTest {
        java.net.ServerSocket(0).use { listener ->
            store.inject {
                it.copy(token = "fptn:${validTokenB64(host = "127.0.0.1", port = listener.localPort)}")
            }
            val success = assertIs<ProbeResult.Success>(engine.probe())
            assertTrue(success.latencyMs >= 0L)
        }
        val closedPort = java.net.ServerSocket(0).use { it.localPort }
        store.inject { it.copy(token = "fptn:${validTokenB64(host = "127.0.0.1", port = closedPort)}") }
        val failure = assertIs<ProbeResult.Failure>(engine.probe())
        assertEquals("FPTN server unreachable", failure.reason)
    }

    @Test
    fun `FptnToken parses snake case country code and optional fields`() {
        val json = """{"version":2,"username":"u","password":"p",
            "servers":[{"name":"S1","host":"h.example","port":8443,"md5_fingerprint":"abc","country_code":" br "}]}"""
        val token = "fptn:${java.util.Base64.getEncoder().encodeToString(json.toByteArray())}"

        val parsed = assertNotNull(FptnToken.parse(token))

        assertEquals(2, parsed.version)
        assertEquals("u", parsed.username)
        assertEquals("p", parsed.password)
        val server = parsed.servers.single()
        assertEquals("S1", server.name)
        assertEquals("h.example", server.host)
        assertEquals(8443, server.port)
        assertEquals("abc", server.md5Fingerprint)
        assertEquals("BR", server.countryCode)
    }

    @Test
    fun `FptnToken rejects missing and malformed server payloads`() {
        val missingServers = java.util.Base64.getEncoder().encodeToString(
            """{"version":1,"username":"u","password":"p"}""".toByteArray(),
        )
        val badServer = java.util.Base64.getEncoder().encodeToString(
            """{"version":1,"username":"u","password":"p","servers":[{"name":"S1"}]}""".toByteArray(),
        )
        val invalidCountry = java.util.Base64.getEncoder().encodeToString(
            """{"version":1,"username":"u","password":"p",
                "servers":[{"name":"S1","host":"h","port":443,"countryCode":"USA"}]}""".toByteArray(),
        )

        assertNull(FptnToken.parse("fptn:$missingServers"))
        assertNull(FptnToken.parse("fptn:$badServer"))
        assertNull(FptnToken.parse("unknown:$missingServers"))
        assertNull(FptnToken.parse("fptnb:not-brotli"))
        val parsed = assertNotNull(FptnToken.parse("fptn:$invalidCountry"))
        assertNull(parsed.servers.single().countryCode)
    }

    @Test
    fun `FptnToken normalizes camel country code and rejects missing credentials`() {
        val camelCountry = tokenFromJson(
            """{"version":1,"username":"u","password":"p",
                "servers":[{"name":"S1","host":"h.example","port":443,"countryCode":" us "}]}""",
        )
        val missingUsername = tokenFromJson(
            """{"version":1,"password":"p",
                "servers":[{"name":"S1","host":"h.example","port":443}]}""",
        )
        val missingPassword = tokenFromJson(
            """{"version":1,"username":"u",
                "servers":[{"name":"S1","host":"h.example","port":443}]}""",
        )

        assertEquals("US", assertNotNull(FptnToken.parse("fptn:$camelCountry")).servers.single().countryCode)
        assertNull(FptnToken.parse("fptn:$missingUsername"))
        assertNull(FptnToken.parse("fptn:$missingPassword"))
    }
}
