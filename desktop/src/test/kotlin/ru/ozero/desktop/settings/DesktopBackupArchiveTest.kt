package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import java.nio.ByteBuffer
import java.security.spec.PBEKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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
            fptnToken = FPTN_TOKEN,
            masterDnsConfigToml = MASTER_DNS_TOML,
            masterDnsResolvers = listOf("1.1.1.1", "8.8.8.8"),
        )

        val archive = DesktopBackupArchive.encrypt(data, password)
        val restored = DesktopBackupArchive.decrypt(archive, password)

        assertTrue(archive.isNotEmpty())
        assertEquals(4, archive[4].toInt() and 0xff)
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(PRIVATE_KEY))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(SINGBOX_UUID))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("masque-secret-token"))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(FPTN_USERNAME))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(FPTN_PASSWORD))
        assertFalse(data.toString().contains(FPTN_TOKEN))
        assertFalse(data.toString().contains(FPTN_PASSWORD))
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains("masterdns-encryption-secret"))
        assertEquals(data.preferences, restored.preferences)
        assertEquals(data.warpProfiles.single().id, restored.warpProfiles.single().id)
        assertEquals(data.warpProfiles.single().name, restored.warpProfiles.single().name)
        assertEquals(data.appMode, restored.appMode)
        assertEquals(data.singboxProfileJson, restored.singboxProfileJson)
        assertEquals(data.masqueProfileJson, restored.masqueProfileJson)
        assertEquals(data.masqueTransport, restored.masqueTransport)
        assertEquals(data.fptnToken, restored.fptnToken)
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
    fun `encrypted backup rejects malformed FPTN token`() {
        assertThrows(java.io.IOException::class.java) {
            DesktopBackupArchive.encrypt(
                DesktopBackupData(DesktopUserPreferences(), emptyList(), fptnToken = "fptn:invalid"),
                "correct horse battery staple".toCharArray(),
            )
        }
    }

    @Test
    fun `version one two and both version three archives remain readable`() {
        val password = "correct horse battery staple".toCharArray()
        val common = JSONObject()
            .put("appMode", "SIMPLE")
            .put("preferences", JSONObject().put("autoConnect", false).put("engineAutoPriority", ""))
            .put("warpProfiles", JSONArray())
            .put("singboxProfile", JSONObject.NULL)
        val versionOne = JSONObject(common.toString()).put("version", 1)
        val versionTwo = JSONObject(common.toString())
            .put("version", 2)
            .put("masqueProfile", JSONObject.NULL)
        val versionThreeFptn = JSONObject(versionTwo.toString())
            .put("version", 3)
            .put("fptnToken", FPTN_TOKEN)
        val versionThreeMasterDns = JSONObject(versionTwo.toString())
            .put("version", 3)
            .put("masterDns", JSONObject()
                .put("configToml", MASTER_DNS_TOML)
                .put("resolvers", JSONArray().put("1.1.1.1")))

        val restoredV1 = DesktopBackupArchive.decrypt(legacyArchive(versionOne.toString(), 1, password), password)
        val restoredV2 = DesktopBackupArchive.decrypt(legacyArchive(versionTwo.toString(), 2, password), password)
        val restoredV3Fptn = DesktopBackupArchive.decrypt(
            legacyArchive(versionThreeFptn.toString(), 3, password), password,
        )
        val restoredV3MasterDns = DesktopBackupArchive.decrypt(
            legacyArchive(versionThreeMasterDns.toString(), 3, password), password,
        )

        assertNull(restoredV1.fptnToken)
        assertNull(restoredV2.fptnToken)
        assertEquals(null, restoredV1.masqueProfileJson)
        assertEquals(null, restoredV2.masqueProfileJson)
        assertEquals(FPTN_TOKEN, restoredV3Fptn.fptnToken)
        assertEquals("", restoredV3Fptn.masterDnsConfigToml)
        assertEquals(MASTER_DNS_TOML, restoredV3MasterDns.masterDnsConfigToml)
        assertEquals(listOf("1.1.1.1"), restoredV3MasterDns.masterDnsResolvers)
        assertNull(restoredV3MasterDns.fptnToken)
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

    private fun legacyArchive(json: String, version: Int, password: CharArray): ByteArray {
        val salt = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 16).toByte() }
        val header = ByteBuffer.allocate(33)
            .put(byteArrayOf('O'.code.toByte(), 'Z'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte()))
            .put(version.toByte())
            .put(salt)
            .put(nonce)
            .array()
        val spec = PBEKeySpec(password, salt, 310_000, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            header + cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        } finally {
            java.util.Arrays.fill(key, 0)
        }
    }

    private companion object {
        private fun fptnToken(username: String, password: String): String {
            val json = JSONObject()
                .put("username", username)
                .put("password", password)
                .put(
                    "servers",
                    JSONArray().put(JSONObject().put("name", "Test").put("host", "198.51.100.8").put("port", 443)),
                )
                .toString()
            return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        }

        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        const val SINGBOX_UUID = "123e4567-e89b-12d3-a456-426614174000"
        const val FPTN_USERNAME = "fptn-user-secret"
        const val FPTN_PASSWORD = "fptn-password-secret"
        val FPTN_TOKEN = fptnToken(FPTN_USERNAME, FPTN_PASSWORD)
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
