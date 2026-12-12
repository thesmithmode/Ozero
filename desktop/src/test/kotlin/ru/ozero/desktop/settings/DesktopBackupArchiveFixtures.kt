package ru.ozero.desktop.settings

import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

internal fun versionSixDocument(warpProfiles: JSONArray = JSONArray()): JSONObject = JSONObject()
    .put("version", 6)
    .put("appMode", "SIMPLE")
    .put("preferences", JSONObject().put("autoConnect", false))
    .put("warpProfiles", warpProfiles)
    .put("singboxProfile", JSONObject.NULL)
    .put("masqueProfile", JSONObject.NULL)
    .put("fptnToken", JSONObject.NULL)
    .put("masterDns", JSONObject().put("configToml", "").put("resolvers", JSONArray()))
    .put("subscriptionGroups", JSONArray())
    .put(
        "byeDpiSettings",
        JSONObject()
            .put("args", DesktopByeDpiSettings.DEFAULT_ARGS)
            .put("hostsMode", DesktopByeDpiHostsMode.DISABLED.name)
            .put("hosts", JSONArray()),
    )

internal fun subscriptionGroupJson(): JSONObject = JSONObject()
    .put("id", "group-1")
    .put("name", "Group")
    .put("url", "https://example.com/subscription")
    .put("allowInsecureTls", false)
    .put("autoUpdate", false)
    .put("autoUpdateDelayMinutes", 360)
    .put("lastUpdated", 0)
    .put("lastAttemptAt", 0)
    .put("lastRefreshErrorCode", JSONObject.NULL)
    .put("serverCount", 0)
    .put("bytesUsed", 0)
    .put("bytesRemaining", 0)
    .put("expiryDate", 0)
    .put("userOrder", 0)
    .put("profiles", JSONArray())

internal fun legacyArchive(json: String, version: Int, password: CharArray): ByteArray {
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
