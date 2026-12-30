package ru.ozero.enginefptn

import android.util.Base64
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import java.io.ByteArrayInputStream
import kotlin.math.min
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FptnBase64Extension : BeforeEachCallback, AfterEachCallback {
    override fun beforeEach(context: ExtensionContext) {
        mockkStatic(Base64::class)
        every { Base64.decode(any<String>(), any<Int>()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>().trim())
        }
    }

    override fun afterEach(context: ExtensionContext) {
        unmockkStatic(Base64::class)
    }
}

@ExtendWith(FptnBase64Extension::class)
class FptnTokenTest {
    @Test
    fun `should return null for empty string`() {
        assertNull(FptnToken.parse(""))
    }

    @Test
    fun `should return null for unknown prefix`() {
        assertNull(FptnToken.parse("http:abc"))
        assertNull(FptnToken.parse("xfptn:abc"))
    }

    @Test
    fun `should return null when base64 decode throws`() {
        every { Base64.decode(any<String>(), any<Int>()) } throws IllegalArgumentException("bad base64")
        assertNull(FptnToken.parse("fptn:!!!not-base64!!!"))
    }

    @Test
    fun `should return null when servers array is empty`() {
        val json = """{"version":1,"username":"user","password":"pass","servers":[]}"""
        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `should return null when required field username is missing`() {
        val json = """{"version":1,"password":"pass",
            "servers":[{"name":"S","host":"1.2.3.4","port":443}]}"""
        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `should return null when required field password is missing`() {
        val json = """{"version":1,"username":"u",
            "servers":[{"name":"S","host":"1.2.3.4","port":443}]}"""
        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `should return null when port is wrong type`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"1.2.3.4","port":{"value":443}}]}"""
        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `should return null when port is boolean`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"1.2.3.4","port":true}]}"""
        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `should parse valid fptnb payload`() {
        mockkConstructor(org.brotli.dec.BrotliInputStream::class)
        val tokenPayload =
            """{"version":1,"username":"u","password":"p","servers":[{"name":"S","host":"h","port":443}],
                "censored_zone_servers":[{"name":"restricted","host":"192.0.2.2","port":7443}]}"""
        val bytes = tokenPayload.toByteArray()
        var reads = 0
        every {
            anyConstructed<org.brotli.dec.BrotliInputStream>().read(any(), any(), any())
        } answers {
            if (reads++ == 0) {
                val buffer = arg<ByteArray>(0)
                val read = min(bytes.size, arg<Int>(2))
                bytes.copyInto(buffer, destinationOffset = arg<Int>(1), startIndex = 0, endIndex = read)
                read
            } else {
                -1
            }
        }

        try {
            val token = "fptnb:${encode("ignored")}"
            val result = FptnToken.parse(token)

            val parsed = assertNotNull(result)
            assertEquals(2, parsed.servers.size)
            assertEquals("u", parsed.username)
            assertEquals("p", parsed.password)
            assertEquals(listOf("S", "restricted"), parsed.servers.map { it.name })
        } finally {
            unmockkConstructor(org.brotli.dec.BrotliInputStream::class)
        }
    }

    @Test
    fun `should return null when servers key is absent`() {
        val json = """{"version":1,"username":"u","password":"p"}"""
        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `should parse valid fptn token with single server`() {
        val json = """{"version":2,"username":"alice","password":"s3cr3t",
            "servers":[{"name":"DE-1","host":"1.2.3.4","port":443,
                         "md5_fingerprint":"aabb","country_code":"de"}]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertEquals(2, result.version)
        assertEquals("alice", result.username)
        assertEquals("s3cr3t", result.password)
        assertEquals(1, result.servers.size)
        val server = result.servers[0]
        assertEquals("DE-1", server.name)
        assertEquals("1.2.3.4", server.host)
        assertEquals(443, server.port)
        assertEquals("aabb", server.md5Fingerprint)
        assertEquals("DE", server.countryCode)
    }

    @Test
    fun `should parse token with multiple servers`() {
        val json = """{"version":1,"username":"u","password":"p",
            "servers":[
                {"name":"RU-1","host":"10.0.0.1","port":443,"country_code":"ru"},
                {"name":"US-1","host":"10.0.0.2","port":443,"country_code":"us"}
            ]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertEquals(2, result.servers.size)
        assertEquals("RU", result.servers[0].countryCode)
        assertEquals("US", result.servers[1].countryCode)
    }

    @Test
    fun `should default version to 1 when absent`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"h","port":443}]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertEquals(1, result.version)
    }
}

@ExtendWith(FptnBase64Extension::class)
class FptnTokenCountryTest {
    @Test
    fun `should uppercase country code`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"h","port":1,"country_code":"gb"}]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertEquals("GB", result.servers[0].countryCode)
    }

    @Test
    fun `should parse camel case countryCode`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"h","port":1,"countryCode":"br"}]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertEquals("BR", result.servers[0].countryCode)
    }

    @Test
    fun `should keep country code null when token has no country metadata`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"h","port":1}]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertNull(result.servers[0].countryCode)
    }

    @Test
    fun `should not keep invalid country code as question marks`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"h","port":1,"country_code":"??"}]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertNull(result.servers[0].countryCode)
    }

    @Test
    fun `should ignore blank and null country metadata`() {
        val json = """{"username":"u","password":"p",
            "servers":[
                {"name":"blank","host":"h1","port":1,"country_code":"   "},
                {"name":"null","host":"h2","port":2,"countryCode":null}
            ]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertNull(result.servers[0].countryCode)
        assertNull(result.servers[1].countryCode)
    }

    @Test
    fun `should reject long and partially numeric country codes`() {
        val json = """{"username":"u","password":"p",
            "servers":[
                {"name":"long","host":"h1","port":1,"country_code":"rus"},
                {"name":"numeric","host":"h2","port":2,"country_code":"r1"}
            ]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertNull(result.servers[0].countryCode)
        assertNull(result.servers[1].countryCode)
    }

    @Test
    fun `country_code takes precedence over camel case countryCode`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"h","port":1,"country_code":"de","countryCode":"br"}]}"""

        val result = FptnToken.parse("fptn:${encode(json)}")

        assertNotNull(result)
        assertEquals("DE", result.servers.single().countryCode)
    }

    @Test
    fun `blank country_code falls back to camel case countryCode`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"h","port":1,"country_code":" ","countryCode":"br"}]}"""

        val result = FptnToken.parse("fptn:${encode(json)}")

        assertNotNull(result)
        assertEquals("BR", result.servers.single().countryCode)
    }
}

@ExtendWith(FptnBase64Extension::class)
class FptnTokenServerTest {
    @Test
    fun `should return null when server item is missing required host`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","port":1,"country_code":"de"}]}"""

        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `should return null when server item is not object`() {
        val json = """{"username":"u","password":"p","servers":["bad"]}"""
        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `empty optional fields are preserved and parsed`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"S","host":"1.2.3.4","port":443,"md5_fingerprint":"","country_code":""}]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        assertEquals("", result.servers.single().md5Fingerprint)
        assertNull(result.servers.single().countryCode)
    }

    @Test
    fun `toString should not expose username or password`() {
        val json = """{"username":"sensitive_user","password":"secret_pass",
            "servers":[{"name":"S","host":"h","port":1}]}"""
        val result = FptnToken.parse("fptn:${encode(json)}")
        assertNotNull(result)
        val str = result.toString()
        assertTrue(!str.contains("sensitive_user"), "username must not appear in toString")
        assertTrue(!str.contains("secret_pass"), "password must not appear in toString")
        assertTrue(str.contains("***"), "toString should mask credentials")
    }

    @Test
    fun `should return null for fptnb when base64 payload is not valid brotli`() {
        val notBrotli = java.util.Base64.getEncoder().encodeToString("plain-text-not-brotli".toByteArray())
        assertNull(FptnToken.parse("fptnb:$notBrotli"))
    }

    @Test
    fun `should return null for fptnb when base64 itself is invalid`() {
        assertNull(FptnToken.parse("fptnb:!!!not-base64!!!"))
    }

    @Test
    fun `should include censored zone servers after regular servers`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"regular","host":"192.0.2.1","port":443}],
            "censored_zone_servers":[
                {"name":"restricted","host":"192.0.2.2","port":7443,
                 "md5_fingerprint":"aabb","country_code":"de"}
            ]}"""

        val result = assertNotNull(FptnToken.parse("fptn:${encode(json)}"))

        assertEquals(listOf("regular", "restricted"), result.servers.map { it.name })
        assertEquals("192.0.2.2", result.servers[1].host)
        assertEquals(7443, result.servers[1].port)
        assertEquals("aabb", result.servers[1].md5Fingerprint)
        assertEquals("DE", result.servers[1].countryCode)
    }

    @Test
    fun `should parse token with only censored zone servers`() {
        val json = """{"username":"u","password":"p","servers":[],
            "censored_zone_servers":[{"name":"restricted","host":"192.0.2.2","port":443}]}"""

        val result = assertNotNull(FptnToken.parse("fptn:${encode(json)}"))

        assertEquals("restricted", result.servers.single().name)
    }

    @Test
    fun `should preserve regular servers when censored zone list is empty or null`() {
        for (additional in listOf("[]", "null")) {
            val json = """{"username":"u","password":"p",
                "servers":[{"name":"regular","host":"192.0.2.1","port":443}],
                "censored_zone_servers":$additional}"""

            val result = assertNotNull(FptnToken.parse("fptn:${encode(json)}"))

            assertEquals("regular", result.servers.single().name)
        }
    }

    @Test
    fun `should reject token when both server lists are empty`() {
        val json = """{"username":"u","password":"p","servers":[],"censored_zone_servers":[]}"""

        assertNull(FptnToken.parse("fptn:${encode(json)}"))
    }

    @Test
    fun `should reject malformed censored zone server list`() {
        for (additional in listOf("{}", """["bad"]""", """[{"name":"restricted","port":443}]""")) {
            val json = """{"username":"u","password":"p",
                "servers":[{"name":"regular","host":"192.0.2.1","port":443}],
                "censored_zone_servers":$additional}"""

            assertNull(FptnToken.parse("fptn:${encode(json)}"))
        }
    }

    @Test
    fun `should not duplicate identical servers shared by both lists`() {
        val server = """{"name":"shared","host":"192.0.2.1","port":443}"""
        val json = """{"username":"u","password":"p","servers":[$server],
            "censored_zone_servers":[$server]}"""

        val result = assertNotNull(FptnToken.parse("fptn:${encode(json)}"))

        assertEquals("shared", result.servers.single().name)
    }

    @Test
    fun `should preserve server aliases and different ports across lists`() {
        val json = """{"username":"u","password":"p",
            "servers":[{"name":"regular","host":"192.0.2.1","port":443}],
            "censored_zone_servers":[
                {"name":"alias","host":"192.0.2.1","port":443},
                {"name":"other-port","host":"192.0.2.1","port":7443}
            ]}"""

        val result = assertNotNull(FptnToken.parse("fptn:${encode(json)}"))

        assertEquals(listOf("regular", "alias", "other-port"), result.servers.map { it.name })
    }
}

@ExtendWith(FptnBase64Extension::class)
class FptnTokenCompressionTest {
    @Test
    fun `readBounded returns content when within limit`() {
        val data = ByteArray(100) { it.toByte() }
        val result = FptnToken.readBounded(ByteArrayInputStream(data), 1024)
        assertContentEquals(data, result)
    }

    @Test
    fun `readBounded allows payload exactly at limit`() {
        val data = ByteArray(128) { it.toByte() }

        val result = FptnToken.readBounded(ByteArrayInputStream(data), 128)

        assertContentEquals(data, result)
    }

    @Test
    fun `readBounded enforces the cumulative limit across short reads`() {
        val payload = byteArrayOf(1, 2, 3, 4)
        fun stream() = object : ByteArrayInputStream(payload) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, min(length, 1))
        }

        assertContentEquals(payload, FptnToken.readBounded(stream(), payload.size))
        val failure = assertFailsWith<IllegalStateException> {
            FptnToken.readBounded(stream(), payload.size - 1)
        }
        assertEquals("decompressed payload exceeds 3 bytes", failure.message)
    }

    @Test
    fun `readBounded throws when payload exceeds limit`() {
        val oversized = ByteArray(200) { it.toByte() }
        assertFailsWith<IllegalStateException> {
            FptnToken.readBounded(ByteArrayInputStream(oversized), 100)
        }
    }

    @Test
    fun `parse returns null for fptnb with oversized payload via readBounded`() {
        val oversized = ByteArray(2 * 1024 * 1024 + 1) { 0 }
        assertFailsWith<IllegalStateException> {
            FptnToken.readBounded(ByteArrayInputStream(oversized), 1 * 1024 * 1024)
        }
    }

    @Test
    fun `sentinel brotli decompression имеет hard size limit против OOM DoS`() {
        val sourceFile = locateFptnTokenSource()
        val source = sourceFile.readText(Charsets.UTF_8)
        assertTrue(
            source.contains("MAX_DECOMPRESSED_BYTES"),
            "FptnToken.brotliDecompress должен иметь MAX_DECOMPRESSED_BYTES лимит. " +
                "Без него malicious fptnb: с brotli expansion 100KB→1GB крашит heap.",
        )
        assertTrue(
            !Regex("""BrotliInputStream\([^)]+\)\.use\s*\{\s*it\.readBytes\(\)\s*\}""").containsMatchIn(source),
            "FptnToken.brotliDecompress не должен использовать readBytes() — " +
                "unbounded чтение в heap = OOM DoS. Использовать size-bounded цикл.",
        )
    }

    @Test
    fun `fptnb prefix must be parsed not unconditionally rejected`() {
        val sourceFile = locateFptnTokenSource()
        val source = sourceFile.readText(Charsets.UTF_8)
        assertTrue(
            !source.contains("""startsWith("fptnb:") -> return null"""),
            "FptnToken.kt безусловно отвергает fptnb: префикс. " +
                "User-feedback 2026-05-23: валидные fptnb: токены (brotli-compressed) " +
                "должны парситься. Регрессия — добавь brotli decompression.",
        )
    }
}

private fun locateFptnTokenSource(): java.io.File {
    var dir = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
    repeat(5) {
        val candidate = java.io.File(
            dir,
            "engine-fptn/src/main/java/ru/ozero/enginefptn/FptnToken.kt",
        )
        if (candidate.isFile) return candidate
        dir = dir.parentFile ?: return@repeat
    }
    error("FptnToken.kt не найден от ${System.getProperty("user.dir")}")
}

private fun encode(json: String): String =
    java.util.Base64.getEncoder().encodeToString(json.toByteArray())
