package ru.ozero.desktop.settings

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopBackupArchiveTest {
    @Test
    fun `encrypted backup round trips settings and warp profile without exposing key`() {
        val password = "correct horse battery staple".toCharArray()
        val data = DesktopBackupData(
            preferences = DesktopUserPreferences(
                languageTag = "ru-RU",
                lastEngineId = "warp",
                selectedServerId = "warp-profile-id",
                autoConnect = true,
            ),
            warpProfiles = listOf(warpSlot()),
            appMode = "EXPERT",
        )

        val archive = DesktopBackupArchive.encrypt(data, password)
        val restored = DesktopBackupArchive.decrypt(archive, password)

        assertTrue(archive.isNotEmpty())
        assertFalse(archive.toString(Charsets.ISO_8859_1).contains(PRIVATE_KEY))
        assertEquals(data.preferences, restored.preferences)
        assertEquals(data.warpProfiles.single().id, restored.warpProfiles.single().id)
        assertEquals(data.warpProfiles.single().name, restored.warpProfiles.single().name)
        assertEquals(data.appMode, restored.appMode)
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

    private fun warpSlot(): DesktopWarpProfileSlot {
        val profile = when (val parsed = ru.ozero.desktop.engines.warp.DesktopWarpProfile.parse(WARP_CONFIG)) {
            is ru.ozero.desktop.engines.warp.DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("Test WARP profile must parse")
        }
        return DesktopWarpProfileSlot(UUID.randomUUID().toString(), "Main", profile)
    }

    private companion object {
        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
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
    }
}
