package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

class DesktopSingboxProfileExportTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `encoded modern profiles preserve protocol settings through export and reload`() {
        val links = listOf(
            "hy2://password@hy.example:443?sni=cert.example#HY",
            "tuic://12345678-1234-1234-1234-123456789abc:password@tuic.example:443?congestion_control=bbr#TUIC",
            "anytls://password@any.example:443?sni=cert.example#AnyTLS",
        ).joinToString("\n")
        val encoded = Base64.getEncoder().encodeToString(links.toByteArray(Charsets.UTF_8))
        val profiles = DesktopSingboxShareLinkImporter.parse(encoded).profiles
        assertEquals(listOf("HY", "TUIC", "AnyTLS"), profiles.map { it.name })
        val outbounds = profiles.mapIndexed { index, imported ->
            val target = temp.resolve("profile-$index.json")
            DesktopSingboxProfileExport().write(target, imported.profile.sourceJson)
            val restored = SingboxDesktopProfile.parse(Files.readString(target))
            JSONObject(restored.sourceJson).getJSONArray("outbounds").getJSONObject(0)
        }
        assertEquals(listOf("hysteria2", "tuic", "anytls"), outbounds.map { it.getString("type") })
        assertEquals("cert.example", outbounds[0].getJSONObject("tls").getString("server_name"))
        assertEquals("bbr", outbounds[1].getString("congestion_control"))
        assertEquals("cert.example", outbounds[2].getJSONObject("tls").getString("server_name"))
        assertEquals(listOf("password", "password", "password"), outbounds.map { it.getString("password") })
    }

    @Test
    fun `exports a validated profile verbatim with private permissions`() {
        val target = temp.resolve("profile.json")

        DesktopSingboxProfileExport().write(target, PROFILE_JSON)

        assertEquals(PROFILE_JSON, Files.readString(target))
        val permissions = runCatching { Files.getPosixFilePermissions(target) }.getOrNull() ?: return
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            permissions,
        )
    }

    @Test
    fun `rejects invalid profiles without replacing existing export`() {
        val target = temp.resolve("profile.json")
        Files.writeString(target, "previous profile")

        assertThrows(IOException::class.java) {
            DesktopSingboxProfileExport().write(target, "{\"outbounds\":[]}")
        }

        assertEquals("previous profile", Files.readString(target))
    }

    @Test
    fun `preserves the prior file and removes temporary data when atomic replacement fails`() {
        val target = temp.resolve("profile.json")
        Files.writeString(target, "previous profile")
        val exporter = DesktopSingboxProfileExport { _, _ -> throw IOException("replacement failed") }

        assertThrows(IOException::class.java) { exporter.write(target, PROFILE_JSON) }

        assertEquals("previous profile", Files.readString(target))
        assertEquals(listOf(target), Files.list(temp).use { it.toList() })
    }

    @Test
    fun `rejects a symbolic link export target without touching its destination`() {
        val existing = temp.resolve("existing.json")
        val link = temp.resolve("profile.json")
        Files.writeString(existing, "prior data")
        assumeTrue(runCatching { Files.createSymbolicLink(link, existing.fileName) }.isSuccess)

        assertThrows(IOException::class.java) { DesktopSingboxProfileExport().write(link, PROFILE_JSON) }

        assertEquals("prior data", Files.readString(existing))
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test
    fun `missing parent and unavailable atomic moves never publish a partial export`() {
        val target = temp.resolve("profile.json")
        val missing = temp.resolve("absent/profile.json")
        val failure =
            assertThrows(IOException::class.java) { DesktopSingboxProfileExport().write(missing, PROFILE_JSON) }
        assertEquals("Profile export directory is not available", failure.message)
        assertTrue(Files.notExists(missing.parent))

        Files.writeString(target, "original")
        val exporter = DesktopSingboxProfileExport { source, destination ->
            assertEquals(PROFILE_JSON, Files.readString(source))
            assertEquals(target, destination)
            throw java.nio.file.AtomicMoveNotSupportedException(source.toString(), destination.toString(), null)
        }
        val unsupported = assertThrows(IOException::class.java) { exporter.write(target, PROFILE_JSON) }
        assertEquals("Filesystem does not support atomic profile replacement", unsupported.message)
        assertTrue(unsupported.cause is java.nio.file.AtomicMoveNotSupportedException)
        assertEquals("original", Files.readString(target))
        assertEquals(listOf(target), Files.list(temp).use { it.toList() })
    }

    private companion object {
        val PROFILE_JSON = """
            {"log":{"level":"warn"},"inbounds":[{"type":"socks","listen":"127.0.0.1",
             "listen_port":10818}],"outbounds":[{"type":"vless","tag":"proxy","server":"node.example",
             "server_port":443,"uuid":"00000000-0000-4000-8000-000000000000"}]}
        """.trimIndent()
    }
}
