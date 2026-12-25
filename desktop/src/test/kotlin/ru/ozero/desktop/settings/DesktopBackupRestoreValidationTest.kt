package ru.ozero.desktop.settings

import java.io.IOException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopBackupRestoreValidationTest {
    private fun reject(key: String, value: Any, expected: String) {
        val password = "archive test password".toCharArray()
        val document = versionSixDocument().put(key, value)
        val bytes = legacyArchive(document.toString(), 6, password)
        val error = assertThrows(IOException::class.java) { DesktopBackupArchive.decrypt(bytes, password) }
        assertEquals(expected, error.message, key)
    }

    @Test
    fun `standalone transport requires MASQUE to be selected and a valid preference only`() {
        val password = "file-test-password".toCharArray()
        fun payload() = versionSixDocument().apply {
            remove("appMode")
            put("version", 11)
            put("localSingboxProfile", JSONObject.NULL)
            put("masqueProfile", JSONObject.NULL)
            put("categories", JSONArray().put("MASQUE"))
            put("masqueTransport", "H2")
        }
        val invalid = listOf(
            payload().put("masqueTransport", "QUIC"),
            payload().put("masqueTransport", 2),
            payload().put("categories", JSONArray().put("CORE")),
            payload().apply { remove("masqueTransport") },
        )
        for (document in invalid) {
            assertThrows(java.io.IOException::class.java) {
                DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 11, password), password)
            }
        }
    }

    @Test
    fun `invalid restore sections fail before defaults can replace user settings`() {
        reject("preferences", JSONArray(), "Backup preferences are invalid")
        reject("preferences", JSONObject().put("unexpected", true), "Backup preferences contain unsupported fields")
        reject("warpProfiles", JSONObject(), "Backup WARP profile list is invalid")
        reject("subscriptionGroups", JSONObject(), "Backup subscription list is invalid")
        reject("byeDpiSettings", JSONArray(), "Backup ByeDPI settings are invalid")
        val dns = JSONObject().put("configToml", "").put("resolvers", JSONArray().put(17))
        reject("masterDns", dns, "Backup legacy settings are invalid")
    }

    @Test
    fun `invalid profiles report their own section despite a valid archive password`() {
        val warp = JSONObject().put("id", UUID.randomUUID().toString()).put("name", "Local").put("config", "[Peer]")
        reject("warpProfiles", JSONArray().put(warp), "Backup WARP profile is invalid")
        reject("singboxProfile", JSONObject(), "Backup sing-box profile is invalid")
        reject("singboxProfile", "{}", "Backup sing-box profile is invalid")
        reject("masqueProfile", false, "Backup MASQUE profile is invalid")
        reject("masqueProfile", JSONObject(), "Backup MASQUE profile is invalid")
        val masque = JSONObject().put("profileJson", "{}").put("transport", "AUTO")
        reject("masqueProfile", masque, "Backup MASQUE profile is invalid")
        reject("fptnToken", JSONArray(), "Backup FPTN token is invalid")
    }

    @Test
    fun `profile limits count encoded bytes for multibyte data`() {
        val oversized = "Я".repeat(1024 * 1024) + "a"
        reject("singboxProfile", oversized, "Backup sing-box profile exceeds the size limit")
        reject("fptnToken", oversized, "Backup FPTN token exceeds the size limit")
    }

    @Test
    fun `restore refuses inconsistent subscription data even when each field has the expected type`() {
        val duplicate = subscriptionGroupJson()
        reject("subscriptionGroups", JSONArray().put(duplicate).put(duplicate), "Backup subscription data is invalid")
        val group = subscriptionGroupJson().put("profiles", JSONObject())
        reject("subscriptionGroups", JSONArray().put(group), "Backup subscription profiles are invalid")
        val profiles = JSONArray()
        repeat(DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP + 1) { profiles.put(JSONObject()) }
        group.put("profiles", profiles)
        reject("subscriptionGroups", JSONArray().put(group), "Backup has too many profiles in a subscription group")
    }

    @Test
    fun `restore rejects wrong MASQUE field types before attempting profile parsing`() {
        val fields = listOf(
            JSONObject().put("profileJson", false).put("transport", "AUTO"),
            JSONObject().put("profileJson", "{}").put("transport", JSONArray()),
        )
        fields.forEach { reject("masqueProfile", it, "Backup MASQUE profile is invalid") }
    }

    @Test
    fun `subscription profile shape errors stay distinct from a mismatched content identifier`() {
        fun entry() = JSONObject().put("id", "a".repeat(64)).put("name", "Node").put("profileJson", "{}")
        val entries = listOf(
            entry().put("unexpected", true),
            entry().put("name", false),
            entry().put("profileJson", JSONObject()),
        )
        entries.forEach { profile ->
            val group = subscriptionGroupJson().put("profiles", JSONArray().put(profile))
            reject("subscriptionGroups", JSONArray().put(group), "Backup subscription profile format is not supported")
        }
        val wrongId = subscriptionGroupJson().put("profiles", JSONArray().put(entry()))
        reject("subscriptionGroups", JSONArray().put(wrongId), "Backup subscription data is invalid")
    }

    @Test
    fun `restore rejects out of range counters before validating subscription metadata`() {
        val cases = listOf(
            subscriptionGroupJson().put("serverCount", Int.MIN_VALUE.toLong() - 1),
            subscriptionGroupJson().put("bytesUsed", "0"),
        )
        cases.forEach { reject("subscriptionGroups", JSONArray().put(it), "Backup subscription number is invalid") }
    }

    @Test
    fun `restore rejects version and app mode coercion even with an authenticated header`() {
        listOf(
            "version" to "6",
            "version" to 6.5,
            "version" to 7,
            "appMode" to false,
            "appMode" to "UNKNOWN",
        ).forEach { (key, value) -> reject(key, value, "Backup data format is not supported") }
        reject("subscriptionGroups", JSONArray().put(false), "Backup subscription group is invalid")
        reject("preferences", JSONObject().put("engineAutoPriority", "WARP,WARP"), "Backup preferences are invalid")
        reject("preferences", JSONObject().put("lastTabId", false), "Backup preferences are invalid")
    }

    @Test
    fun `retired backup priorities preserve only the intended engine and still reject unknown entries`() {
        val password = "archive test password".toCharArray()
        val preferences = JSONObject().put("autoConnect", true).put("engineAutoPriority", "TGWSS, FPTN")
        val document = versionSixDocument().put("preferences", preferences)
        val restored = DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)
        assertEquals(listOf("FPTN"), restored.preferences.engineAutoPriority)
        assertEquals(true, restored.preferences.autoConnect)
        reject(
            "preferences",
            preferences.put("engineAutoPriority", "TGWSS,FPTN,UNKNOWN"),
            "Backup preferences are invalid",
        )
    }

    @Test
    fun `legacy priority containing only unavailable engines falls back without dropping the selected tab`() {
        val password = "archive test password".toCharArray()
        val preferences = JSONObject().put("lastTabId", "servers").put("engineAutoPriority", "TGWSS")
        val document = versionSixDocument().put("preferences", preferences)
        val restored = DesktopBackupArchive.decrypt(legacyArchive(document.toString(), 6, password), password)
        assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, restored.preferences.engineAutoPriority)
        assertEquals("servers", restored.preferences.lastTabId)
    }

    @Test
    fun `partial archive rejects invalid category lists and accepts a legacy DNS category`() {
        val password = "archive test password".toCharArray()
        fun document(version: Int, categories: JSONArray): JSONObject = versionSixDocument().apply {
            put("version", version)
            remove("appMode")
            put("categories", categories)
            if (version == 10) put("localSingboxProfile", JSONObject.NULL)
        }
        fun restore(version: Int, categories: JSONArray) = DesktopBackupArchive.decrypt(
            legacyArchive(document(version, categories).toString(), version, password),
            password,
        )

        val invalid = listOf(
            JSONArray(),
            JSONArray().put("CORE").put("CORE"),
            JSONArray().put("UNKNOWN"),
            JSONArray().put(17),
            JSONArray().put("MASTER_DNS"),
            JSONArray().apply { repeat(BackupCategory.entries.size + 2) { put("CORE") } },
        )
        invalid.forEach { categories ->
            assertThrows(IOException::class.java) { restore(10, categories) }
        }
        val malformed = document(10, JSONArray().put("CORE")).put("categories", "CORE")
        assertThrows(IOException::class.java) {
            DesktopBackupArchive.decrypt(legacyArchive(malformed.toString(), 10, password), password)
        }
        val restored = restore(8, JSONArray().put("CORE").put("MASTER_DNS"))
        assertEquals(setOf(BackupCategory.CORE), restored.categories)
    }

    @Test
    fun `local sing-box profile in a restored archive must be valid and within its byte limit`() {
        val password = "archive test password".toCharArray()
        val document = versionSixDocument().apply {
            put("version", 9)
            remove("appMode")
        }
        val invalid = listOf(
            "{}" to "Backup sing-box profile is invalid",
            "Я".repeat(1024 * 1024) + "a" to "Backup sing-box profile exceeds the size limit",
        )
        invalid.forEach { (profile, expected) ->
            document.put("localSingboxProfile", profile)
            val archive = legacyArchive(document.toString(), 9, password)
            val error = assertThrows(IOException::class.java) { DesktopBackupArchive.decrypt(archive, password) }
            assertEquals(expected, error.message)
        }
    }
}
