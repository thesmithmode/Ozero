package ru.ozero.corebackup

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.BackupSerializerFixtures.fullBackupData
import ru.ozero.corebackup.BackupSerializerFixtures.minimalBackupData

class AppBackupSerializerTest {

    @Test
    fun `MASQUE backup round trips and is a separate category`() {
        val masque = BackupMasque("profile-fixture", "H2", false)
        val data = minimalBackupData.copy(masque = masque)
        assertEquals(data, AppBackupSerializer.deserializeAuto(AppBackupSerializer.serializeEncrypted(data)))
        assertTrue(BackupCategory.MASQUE in BackupCategory.availableIn(data))
        assertFalse(BackupCategory.MASQUE in BackupCategory.availableIn(minimalBackupData))
        assertFalse(masque.toString().contains("profile-fixture"))
    }

    @Test
    fun `serialize and deserialize preserve nested backup data`() {
        assertEquals(fullBackupData, AppBackupSerializer.deserialize(AppBackupSerializer.serialize(fullBackupData)))
    }

    @Test
    fun `deserializeAuto reads encrypted and plain backups`() {
        val encrypted = AppBackupSerializer.serializeEncrypted(minimalBackupData)
        val plain = AppBackupSerializer.serialize(minimalBackupData).toByteArray(Charsets.UTF_8)

        assertEquals(minimalBackupData, AppBackupSerializer.deserializeAuto(encrypted))
        assertEquals(minimalBackupData, AppBackupSerializer.deserializeAuto(plain))
    }

    @Test
    fun `base64 text handles padding whitespace and invalid input`() {
        assertEquals("", Base64Text.encode(byteArrayOf()))
        assertEquals("AQ==", Base64Text.encode(byteArrayOf(1)))
        assertEquals("AQI=", Base64Text.encode(byteArrayOf(1, 2)))
        assertEquals("AQID", Base64Text.encode(byteArrayOf(1, 2, 3)))
        assertEquals(listOf(1, 2), Base64Text.decode("AQ\nI=").map { it.toInt() })

        val badLength = assertFailsWith<IllegalArgumentException> { Base64Text.decode("A") }
        val badChar = assertFailsWith<IllegalArgumentException> { Base64Text.decode("????") }
        assertTrue(badLength.message.orEmpty().contains("bad base64 length"))
        assertTrue(badChar.message.orEmpty().contains("bad base64 char"))
    }

    @Test
    fun `json extension helpers keep optional primitives nullable`() {
        val json = JSONObject()
            .put("int", 7)
            .put("float", 1.5)
            .put("bool", true)

        assertEquals(7, json.intOrNull("int"))
        assertEquals(1.5f, json.floatOrNull("float"))
        assertEquals(true, json.booleanOrNull("bool"))
        assertEquals(false, JSONObject().put("bool", false).booleanOrNull("bool"))
        assertEquals(null, json.intOrNull("missing"))
        assertEquals(null, JSONObject().floatOrNull("missing"))
        assertEquals(null, JSONObject().booleanOrNull("missing"))
    }

    @Test
    fun `deserialize uses defaults when optional sections are absent`() {
        val data = AppBackupSerializer.deserialize("""{"version":${AppBackupData.CURRENT_VERSION}}""")

        assertEquals(AppBackupData.CURRENT_VERSION, data.version)
        assertEquals("", data.exportedAt)
        assertEquals(BackupUrnetwork(), data.urnetwork)
        assertEquals(emptyList(), data.warpSlots)
        assertEquals(emptyList(), data.splitRules)
        assertEquals(null, data.strategy)
    }

    @Test
    fun `deserialize split rule defaults isExcluded to false`() {
        val data = AppBackupSerializer.deserialize(
            """
            {
              "version": ${AppBackupData.CURRENT_VERSION},
              "splitRules": [
                {"packageName": "com.example.default"},
                {"packageName": "com.example.excluded", "isExcluded": true}
              ]
            }
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                BackupSplitRule("com.example.default", isExcluded = false),
                BackupSplitRule("com.example.excluded", isExcluded = true),
            ),
            data.splitRules,
        )
    }

    @Test
    fun `deserialize rejects unsupported versions and malformed json`() {
        val tooOld = assertFailsWith<AppBackupSerializer.BackupParseException> {
            AppBackupSerializer.deserialize("""{"version":0}""")
        }
        val tooNew = assertFailsWith<AppBackupSerializer.BackupParseException> {
            AppBackupSerializer.deserialize("""{"version":999}""")
        }
        val malformed = assertFailsWith<AppBackupSerializer.BackupParseException> {
            AppBackupSerializer.deserialize("{")
        }

        assertTrue(tooOld.message.orEmpty().contains("Unsupported backup version"))
        assertTrue(tooNew.message.orEmpty().contains("Unsupported backup version"))
        assertTrue(malformed.message.orEmpty().contains("Malformed backup JSON"))
    }

    @Test
    fun `export rejects an archive that this app could not read back`() {
        val data = minimalBackupData.copy(
            settings = minimalBackupData.settings.copy(hostsList = "x".repeat(AppBackupSerializer.MAX_BACKUP_BYTES)),
        )
        val error = assertFailsWith<IllegalArgumentException> { AppBackupSerializer.serializeEncrypted(data) }
        assertTrue(error.message.orEmpty().contains("Select fewer categories"))
    }

    @Test
    fun `deserializeAuto rejects oversized and unreadable payloads`() {
        val oversized = ByteArray(10 * 1024 * 1024 + 1)
        val encrypted = AppBackupSerializer.serializeEncrypted(minimalBackupData)
        encrypted[encrypted.lastIndex] = encrypted.last().inc()

        val tooLarge = assertFailsWith<AppBackupSerializer.BackupParseException> {
            AppBackupSerializer.deserializeAuto(oversized)
        }
        val unreadable = assertFailsWith<AppBackupSerializer.BackupParseException> {
            AppBackupSerializer.deserializeAuto(encrypted)
        }

        assertTrue(tooLarge.message.orEmpty().contains("Backup file too large"))
        assertTrue(unreadable.message.orEmpty().contains("Failed to read backup payload"))
    }
}
