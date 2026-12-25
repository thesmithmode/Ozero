package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SingboxDesktopProfilePreflightTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `profile read normalizes loopback and reports upstream hosts`() {
        val path = tempDir.resolve("profile.json")
        Files.writeString(path, validProfile("localhost") + "\n")

        val profile = SingboxDesktopProfile.read(path)

        assertEquals("127.0.0.1", profile.socksHost)
        assertEquals(1080, profile.socksPort)
        assertEquals(listOf("proxy.example"), profile.upstreamHosts)
        assertTrue(profile.toString().contains("redacted"))
        assertFalse(profile.toString().contains("proxy.example"))
    }

    @Test
    fun `profile read rejects empty files and reports malformed UTF-8`() {
        val empty = tempDir.resolve("empty.json")
        Files.createFile(empty)
        assertThrows(IllegalArgumentException::class.java) { SingboxDesktopProfile.read(empty) }

        val malformed = tempDir.resolve("malformed.json")
        Files.write(malformed, byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.read(malformed)
        }

        assertEquals("The sing-box JSON profile must use UTF-8.", failure.message)
        assertTrue(failure.cause is java.nio.charset.CharacterCodingException)
    }

    @Test
    fun `directory selection fails before a sing-box stream is opened`() {
        val failure = assertThrows(IOException::class.java) { SingboxDesktopProfile.read(tempDir) }
        assertEquals("Not a regular sing-box profile file.", failure.message)
    }

    @Test
    fun `profile read bounds file size before parsing`() {
        val path = tempDir.resolve("oversized.json")
        Files.writeString(path, validProfile() + " ".repeat(2 * 1024 * 1024))

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.read(path)
        }

        assertEquals("The sing-box JSON profile is too large.", failure.message)
    }

    @Test
    fun `profile parse rejects empty oversized and non-loopback configurations`() {
        assertThrows(IllegalArgumentException::class.java) { SingboxDesktopProfile.parse(" \n ") }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.parse(validProfile() + " ".repeat(2 * 1024 * 1024))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.parse(validProfile("0.0.0.0"))
        }
    }

    private fun validProfile(listen: String = "127.0.0.1"): String = """
        {
          "inbounds": [{"type":"socks","listen":"$listen","listen_port":1080}],
          "outbounds": [{"type":"shadowsocks","server":"proxy.example","server_port":443}]
        }
    """.trimIndent()
}
