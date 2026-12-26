package ru.ozero.desktop.settings

import java.io.IOException
import java.util.UUID
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.enginewarp.DoHProvider

class DesktopWarpMetadataArchiveTest {
    @Test
    fun `encrypted archive preserves WARP metadata with full and partial selections`() {
        val profile = profile()
        val publicValue = "public-metadata-fixture"
        val license = "license-metadata-fixture"
        val updated = profile.withConfig(
            profile.config.copy(
                publicKey = publicValue,
                accountLicense = license,
                doHProvider = DoHProvider.GOOGLE_8888,
            ),
        )
        val slot = DesktopWarpProfileSlot(UUID.randomUUID().toString(), "Fixture", updated)
        val password = "fixture password".toCharArray()
        for (categories in listOf(BackupCategory.standard, setOf(BackupCategory.CORE))) {
            val data = DesktopBackupData(DesktopUserPreferences(), listOf(slot), categories = categories)
            val archive = DesktopBackupArchive.encrypt(data, password)
            assertEquals(16, archive[4].toInt() and 0xff)
            val restored = DesktopBackupArchive.decrypt(archive, password).warpProfiles.single().profile
            assertTrue(restored.config.publicKey == publicValue)
            assertTrue(restored.config.accountLicense == license)
            assertEquals(DoHProvider.GOOGLE_8888, restored.config.doHProvider)
            assertFalse(restored.runtimeConfig().contains(publicValue))
            assertFalse(restored.runtimeConfig().contains(license))
        }
    }

    @Test
    fun `metadata refuses unexpected fields types providers and control characters`() {
        val profile = profile()
        fun valid() = DesktopWarpProfileMetadata.encode(profile)
        val invalid = listOf(
            valid().put("extra", "value"),
            valid().put("publicKey", 1),
            valid().put("accountLicense", "bad\n"),
            valid().put("doHProvider", "unknown"),
            JSONObject(),
        )
        invalid.forEach { metadata ->
            val error = assertThrows(IOException::class.java) { DesktopWarpProfileMetadata.apply(profile, metadata) }
            assertEquals("Invalid WARP profile metadata", error.message)
        }
    }

    private fun profile(): DesktopWarpProfile {
        val result = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
        return (result as DesktopWarpProfileResult.Parsed).profile
    }
}
