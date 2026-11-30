package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopBackupArchiveTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `encrypted backup round trips profiles without exposing credentials`() {
        val password = "correct horse battery staple".toCharArray()
        val data = DesktopBackupData(
            preferences = DesktopUserPreferences(
                languageTag = "ru-RU",
                lastEngineId = "warp",
                selectedServerId = "warp-profile-id",
                autoConnect = true,
                manualEngineId = DesktopEngineOption.OPERA.name,
                engineAutoPriority = listOf(DesktopEngineOption.MASQUE.name, DesktopEngineOption.WARP.name),
                operaRegion = "AS",
                operaSelection = "RANDOM",
                operaServerAddress = "vpn.example,198.51.100.8:443",
            ),
            warpProfiles = listOf(warpSlot()),
            appMode = "EXPERT",
            singboxProfileJson = SINGBOX_JSON,
            masqueProfileJson = MASQUE_PROFILE_JSON,
            masqueTransport = "H3",
            masterDnsConfigToml = MASTER_DNS_TOML,
            masterDnsResolvers = listOf("1.1.1.1", "8.8.8.8"),
        )

        val archive = DesktopBackupArchive.encrypt(data, password)
        val restored = DesktopBackupArchive.decrypt(archive, password)

        assertTrue(archive.isNotEmpty())
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(PRIVATE_KEY))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(SINGBOX_UUID))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("masque-secret-token"))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("masterdns-encryption-secret"))
        assertEquals(data.preferences, restored.preferences)
        assertEquals(data.warpProfiles.single().id, restored.warpProfiles.single().id)
        assertEquals(data.warpProfiles.single().name, restored.warpProfiles.single().name)
        assertEquals(data.appMode, restored.appMode)
        assertEquals(data.singboxProfileJson, restored.singboxProfileJson)
        assertEquals(data.masqueProfileJson, restored.masqueProfileJson)
        assertEquals(data.masqueTransport, restored.masqueTransport)
        assertEquals(data.masterDnsConfigToml, restored.masterDnsConfigToml)
        assertEquals(data.masterDnsResolvers, restored.masterDnsResolvers)
        assertEquals(
            data.warpProfiles.single().profile.runtimeConfig(),
            restored.warpProfiles.single().profile.runtimeConfig(),
        )
    }

    @Test
    fun `decrypt rejects wrong password and modified archive`() {
        val archive = DesktopBackupArchive.encrypt(
            DesktopBackupData(DesktopUserPreferences(), listOf(warpSlot())),
            "correct horse battery staple".toCharArray(),
        )

        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(archive, "different password value".toCharArray())
        }
        val modified = archive.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.decrypt(modified, "correct horse battery staple".toCharArray())
        }
    }

    @Test
    fun `encrypt rejects short passwords`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupArchive.encrypt(DesktopBackupData(DesktopUserPreferences(), emptyList()), "short".toCharArray())
        }
    }

    @Test
    fun `write and read use a private encrypted archive`() {
        val target = directory.resolve("backup.ozbk")
        val password = "correct horse battery staple".toCharArray()
        val data = DesktopBackupData(DesktopUserPreferences(languageTag = "en"), listOf(warpSlot()))

        DesktopBackupArchive.write(target, data, password)
        val restored = DesktopBackupArchive.read(target, password)

        assertEquals(data.preferences, restored.preferences)
        assertEquals(data.warpProfiles.single().id, restored.warpProfiles.single().id)
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(target),
            )
        }
    }

    private fun warpSlot(): DesktopWarpProfileSlot {
        val profile = when (val parsed = ru.ozero.desktop.engines.warp.DesktopWarpProfile.parse(WARP_CONFIG)) {
            is ru.ozero.desktop.engines.warp.DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test WARP profile must parse")
        }
        return DesktopWarpProfileSlot(UUID.randomUUID().toString(), "Main", profile)
    }

    private companion object {
        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        const val SINGBOX_UUID = "123e4567-e89b-12d3-a456-426614174000"
        const val MASQUE_PROFILE_JSON = """{"private_key":"private","endpoint_pub_key":"public","endpoint_v4":"192.0.2.1","ipv4":"172.16.0.2","ipv6":"2001:db8::2","id":"account-id","access_token":"masque-secret-token"}"""
        const val MASTER_DNS_TOML = "ENCRYPTION_KEY = \"masterdns-encryption-secret\"\nDOMAINS = [\"example.com\"]"
        const val WARP_CONFIG = """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            PersistentKeepalive = 25
        """
        const val SINGBOX_JSON = """
            {
              "inbounds": [{"type": "socks", "listen": "127.0.0.1", "listen_port": 1080}],
              "outbounds": [{"type": "vless", "server": "proxy.example.com", "server_port": 443,
                "uuid": "$SINGBOX_UUID"}]
            }
        """
    }
}
