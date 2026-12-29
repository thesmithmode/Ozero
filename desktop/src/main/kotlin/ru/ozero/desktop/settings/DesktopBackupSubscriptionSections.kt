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
            group.profiles.sumOf { it.profileJson.toByteArray(Charsets.UTF_8).size.toLong() }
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
                        .put("profileJson", profile.profileJson),
                )
            }
            result.put(
                JSONObject()
                    .put("id", group.id)
                    .put("name", group.name)
                    .put("url", group.url)
                    .put("allowInsecureTls", group.allowInsecureTls)
                    .put("autoUpdate", group.autoUpdate)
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
        if (array.length() > DesktopSubscriptionStore.MAX_GROUPS) {
            throw IOException("Backup has too many subscription groups")
        }
        if (array.toString().toByteArray(Charsets.UTF_8).size > MAX_BACKUP_SUBSCRIPTION_BYTES) {
            throw IOException("Backup subscription data exceeds the size limit")
        }
        val groups = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: throw IOException("Backup subscription group is invalid")
                if (item.keys().asSequence().toSet() != SUBSCRIPTION_GROUP_FIELDS) {
                    throw IOException("Backup subscription group format is not supported")
                }
                val profilesJson = item.optJSONArray("profiles")
                    ?: throw IOException("Backup subscription profiles are invalid")
                if (profilesJson.length() > DesktopSubscriptionStore.MAX_PROFILES_PER_GROUP) {
                    throw IOException("Backup has too many profiles in a subscription group")
                }
                val profiles = buildList {
                    for (profileIndex in 0 until profilesJson.length()) {
                        val profile = profilesJson.optJSONObject(profileIndex)
                            ?: throw IOException("Backup subscription profile is invalid")
                        if (profile.keys().asSequence().toSet() != SUBSCRIPTION_PROFILE_FIELDS ||
                            profile.opt("id") !is String ||
                            profile.opt("name") !is String ||
                            profile.opt("profileJson") !is String
                        ) {
                            throw IOException("Backup subscription profile format is not supported")
                        }
                        add(
                            DesktopSubscriptionProfile(
                                id = profile.getString("id"),
                                name = profile.getString("name"),
                                profileJson = profile.getString("profileJson"),
                            ),
                        )
                    }
                }
                add(
                    DesktopSubscriptionGroup(
                        id = requiredString(item, "id"),
                        name = requiredString(item, "name"),
                        url = requiredString(item, "url"),
                        allowInsecureTls = requiredBoolean(item, "allowInsecureTls"),
                        autoUpdate = requiredBoolean(item, "autoUpdate"),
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
                    ),
                )
            }
        }
        try {
            DesktopSubscriptionStore().validateForBackup(groups)
        } catch (_: IllegalArgumentException) {
            throw IOException("Backup subscription data is invalid")
        }
        return groups
    }

    private const val MAX_BACKUP_SUBSCRIPTION_BYTES = 4 * 1024 * 1024
    private val SUBSCRIPTION_GROUP_FIELDS = setOf(
        "id", "name", "url", "allowInsecureTls", "autoUpdate", "autoUpdateDelayMinutes", "lastUpdated",
        "lastAttemptAt", "lastRefreshErrorCode", "serverCount", "bytesUsed", "bytesRemaining", "expiryDate",
        "userOrder", "profiles",
    )
    private val SUBSCRIPTION_PROFILE_FIELDS = setOf("id", "name", "profileJson")
}
