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
    fun `invalid restore sections fail before defaults can replace user settings`() {
        reject("preferences", JSONArray(), "Backup preferences are invalid")
        reject("preferences", JSONObject().put("unexpected", true), "Backup preferences contain unsupported fields")
        reject("warpProfiles", JSONObject(), "Backup WARP profile list is invalid")
        reject("subscriptionGroups", JSONObject(), "Backup subscription list is invalid")
        reject("byeDpiSettings", JSONArray(), "Backup ByeDPI settings are invalid")
        val dns = JSONObject().put("configToml", "").put("resolvers", JSONArray().put(17))
        reject("masterDns", dns, "Backup MasterDNS resolver is invalid")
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
}
