package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopBackupSubscriptionFields.requiredBoolean
import ru.ozero.desktop.settings.DesktopBackupSubscriptionFields.requiredInt
import ru.ozero.desktop.settings.DesktopBackupSubscriptionFields.requiredLong
import ru.ozero.desktop.settings.DesktopBackupSubscriptionFields.requiredString

internal object DesktopBackupSubscriptionSections {
    fun encode(groups: List<DesktopSubscriptionGroup>): JSONArray {
        val profileBytes = groups.sumOf { group ->
            group.profiles.sumOf { (it.importedXhttpJson ?: it.profileJson).toByteArray(Charsets.UTF_8).size.toLong() }
        }
        require(profileBytes <= MAX_BACKUP_SUBSCRIPTION_BYTES) {
            "Subscription profiles exceed the backup size limit"
        }
        val result = JSONArray()
        groups.sortedBy(DesktopSubscriptionGroup::userOrder).forEach { group ->
            val profiles = JSONArray()
            group.profiles.forEach { profile ->
                profiles.put(
                    JSONObject()
                        .put("id", profile.id)
                        .put("name", profile.name)
                        .put("profileJson", profile.profileJson)
                        .also { json ->
                            profile.importedXhttpJson?.let { json.put("importedXhttpJson", it) }
                            profile.localOccurrence?.let { json.put("localOccurrence", it) }
                        },
                )
            }
            result.put(
                JSONObject()
                    .put("id", group.id)
                    .put("name", group.name)
                    .put("url", group.url)
                    .put("allowInsecureTls", group.allowInsecureTls)
                    .put("autoUpdate", group.autoUpdate)
                    .putRefreshRestriction(group)
                    .put("autoUpdateDelayMinutes", group.autoUpdateDelayMinutes)
                    .put("lastUpdated", group.lastUpdated)
                    .put("lastAttemptAt", group.lastAttemptAt)
                    .put("lastRefreshErrorCode", group.lastRefreshErrorCode ?: JSONObject.NULL)
                    .put("serverCount", group.serverCount)
                    .put("bytesUsed", group.bytesUsed)
                    .put("bytesRemaining", group.bytesRemaining)
                    .put("expiryDate", group.expiryDate)
                    .put("userOrder", group.userOrder)
                    .put("profiles", profiles),
            )
        }
        require(result.toString().toByteArray(Charsets.UTF_8).size <= MAX_BACKUP_SUBSCRIPTION_BYTES) {
            "Subscription data exceeds the backup size limit"
        }
        return result
    }

    fun decode(array: JSONArray): List<DesktopSubscriptionGroup> {
        validateArray(array)
        val groups = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: throw IOException("Backup subscription group is invalid")
                add(decodeGroup(item))
            }
        }
        try {
            DesktopSubscriptionStore().validateForBackup(groups)
        } catch (_: IllegalArgumentException) {
            throw IOException("Backup subscription data is invalid")
        }
        return groups
    }

    private fun validateArray(array: JSONArray) {
        if (array.length() > DesktopSubscriptionStore.MAX_GROUPS) {
            throw IOException("Backup has too many subscription groups")
        }
        if (array.toString().toByteArray(Charsets.UTF_8).size > MAX_BACKUP_SUBSCRIPTION_BYTES) {
            throw IOException("Backup subscription data exceeds the size limit")
        }
    }

    private fun decodeGroup(item: JSONObject): DesktopSubscriptionGroup {
        if (item.keys().asSequence().toSet() - "updateWhenConnectedOnly" != SUBSCRIPTION_GROUP_FIELDS) {
            throw IOException("Backup subscription group format is not supported")
        }
        val profilesJson = item.optJSONArray("profiles")
            ?: throw IOException("Backup subscription profiles are invalid")
        val url = requiredString(item, "url")
        val profiles = decodeProfiles(profilesJson, url.isEmpty())
        return DesktopSubscriptionGroup(
            id = requiredString(item, "id"),
            name = requiredString(item, "name"),
            url = url,
            allowInsecureTls = requiredBoolean(item, "allowInsecureTls"),
            autoUpdate = requiredBoolean(item, "autoUpdate"),
            updateWhenConnectedOnly = item.connectedOnlyRefresh(),
            autoUpdateDelayMinutes = requiredInt(item, "autoUpdateDelayMinutes"),
            lastUpdated = requiredLong(item, "lastUpdated"),
            lastAttemptAt = requiredLong(item, "lastAttemptAt"),
            lastRefreshErrorCode = when (val value = item.opt("lastRefreshErrorCode")) {
                JSONObject.NULL -> null
                is String -> value
                else -> throw IOException("Backup subscription error code is invalid")
            },
            serverCount = requiredInt(item, "serverCount"),
            bytesUsed = requiredLong(item, "bytesUsed"),
            bytesRemaining = requiredLong(item, "bytesRemaining"),
            expiryDate = requiredLong(item, "expiryDate"),
            userOrder = requiredInt(item, "userOrder"),
            profiles = profiles,
        )
    }

    private fun decodeProfiles(profilesJson: JSONArray, local: Boolean): List<DesktopSubscriptionProfile> {
        val limit = if (local) {
            DesktopSubscriptionStore.MAX_LOCAL_PROFILES_PER_GROUP
        } else {
            DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP
        }
        if (profilesJson.length() > limit) {
            throw IOException("Backup has too many profiles in a subscription group")
        }
        return buildList {
            for (index in 0 until profilesJson.length()) {
                val profile = profilesJson.optJSONObject(index)
                    ?: throw IOException("Backup subscription profile is invalid")
                validateProfile(profile)
                add(
                    DesktopSubscriptionProfile(
                        id = profile.getString("id"),
                        name = profile.getString("name"),
                        profileJson = profile.getString("profileJson"),
                        importedXhttpJson = profile.opt("importedXhttpJson") as? String,
                        localOccurrence = if (profile.has("localOccurrence")) {
                            requiredInt(profile, "localOccurrence")
                        } else {
                            null
                        },
                    ),
                )
            }
        }
    }

    private fun validateProfile(profile: JSONObject) {
        val fields = profile.keys().asSequence().toSet()
        if (
            !fields.containsAll(SUBSCRIPTION_PROFILE_FIELDS) ||
            (fields - SUBSCRIPTION_PROFILE_FIELDS - setOf("importedXhttpJson", "localOccurrence")).isNotEmpty()
        ) {
            throw IOException("Backup subscription profile format is not supported")
        }
        val invalidXhttp = profile.has("importedXhttpJson") && profile.opt("importedXhttpJson") !is String
        val invalidRequiredFields = profile.opt("id") !is String || profile.opt("name") !is String
        if (
            invalidRequiredFields ||
            profile.opt("profileJson") !is String ||
            invalidXhttp
        ) {
            throw IOException("Backup subscription profile format is not supported")
        }
    }

    private const val MAX_BACKUP_SUBSCRIPTION_BYTES = 4 * 1024 * 1024
    private val SUBSCRIPTION_GROUP_FIELDS = setOf(
        "id", "name", "url", "allowInsecureTls", "autoUpdate", "autoUpdateDelayMinutes", "lastUpdated",
        "lastAttemptAt", "lastRefreshErrorCode", "serverCount", "bytesUsed", "bytesRemaining", "expiryDate",
        "userOrder", "profiles",
    )
    private val SUBSCRIPTION_PROFILE_FIELDS = setOf("id", "name", "profileJson")
}
