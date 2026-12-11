package ru.ozero.desktop.engines.singbox

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class BundledSingboxProfileBoundaryMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `parse accepts exact byte limit and rejects one byte over`() {
        val base = profile()
        val exact = base + " ".repeat(MAX_PROFILE_BYTES - base.toByteArray(StandardCharsets.UTF_8).size)

        assertEquals(MAX_PROFILE_BYTES, exact.toByteArray(StandardCharsets.UTF_8).size)
        val parsed = SingboxDesktopProfile.parse(exact)
        assertEquals("127.0.0.1", parsed.socksHost)
        assertEquals(1080, parsed.socksPort)
        assertEquals(exact, parsed.sourceJson)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.parse("$exact ")
        }
        assertEquals("The sing-box JSON profile is too large.", failure.message)
    }

    @Test
    fun `parse applies the byte limit after UTF8 expansion of unknown profile text`() {
        val multibyteValue = "é".repeat(1_048_600)
        val source = profile().dropLast(1) + ",\"extension\":\"$multibyteValue\"}"

        assertTrue(source.length < MAX_PROFILE_BYTES)
        assertTrue(source.toByteArray(StandardCharsets.UTF_8).size > MAX_PROFILE_BYTES)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.parse(source)
        }
        assertEquals("The sing-box JSON profile is too large.", failure.message)
    }

    @Test
    fun `read accepts an exactly sized valid profile file`() {
        val base = profile()
        val exact = base + " ".repeat(MAX_PROFILE_BYTES - base.toByteArray(StandardCharsets.UTF_8).size)
        val path = directory.resolve("exact-limit.json")
        Files.write(path, exact.toByteArray(StandardCharsets.UTF_8))

        val parsed = SingboxDesktopProfile.read(path)

        assertEquals(exact, parsed.sourceJson)
        assertEquals(listOf("proxy.example"), parsed.upstreamHosts)
    }

    @Test
    fun `read rejects a file one byte over the profile limit`() {
        val base = profile()
        val overLimit = base + " ".repeat(MAX_PROFILE_BYTES + 1 - base.toByteArray(StandardCharsets.UTF_8).size)
        val path = directory.resolve("over-limit.json")
        Files.write(path, overLimit.toByteArray(StandardCharsets.UTF_8))

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.read(path)
        }
        assertEquals("The sing-box JSON profile is too large.", failure.message)
    }

    @Test
    fun `desktop profile only permits the exact IPv4 proxy listener`() {
        listOf("127.0.0.1", "localhost").forEach { listen ->
            val accepted = SingboxDesktopProfile.parse(profile(listen))
            assertEquals("127.0.0.1", accepted.socksHost)
        }

        listOf("127.0.0.2", "::1", "0.0.0.0").forEach { listen ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopProfile.parse(profile(listen))
            }
        }
    }

    private fun profile(listen: String = "127.0.0.1"): String =
        """
            {
              "inbounds": [{"type":"socks","listen":"$listen","listen_port":1080}],
              "outbounds": [{"type":"shadowsocks","server":"proxy.example","server_port":443}]
            }
        """.trimIndent()

    private companion object {
        const val MAX_PROFILE_BYTES = 2 * 1024 * 1024
    }
}
