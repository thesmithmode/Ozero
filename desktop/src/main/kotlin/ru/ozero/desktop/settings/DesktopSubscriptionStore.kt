package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import okhttp3.HttpUrl.Companion.toHttpUrl

data class DesktopSubscriptionProfile(
    val id: String,
    val name: String,
    val profileJson: String,
)

data class DesktopSubscriptionGroup(
    val id: String,
    val name: String,
    val url: String,
    val allowInsecureTls: Boolean = false,
    val autoUpdate: Boolean = true,
    val autoUpdateDelayMinutes: Int = DEFAULT_SUBSCRIPTION_UPDATE_MINUTES,
    val lastUpdated: Long = 0,
    val lastAttemptAt: Long = 0,
    val lastRefreshErrorCode: String? = null,
    val serverCount: Int = 0,
    val bytesUsed: Long = 0,
    val bytesRemaining: Long = 0,
    val expiryDate: Long = 0,
    val userOrder: Int = 0,
    val profiles: List<DesktopSubscriptionProfile> = emptyList(),
)

/** Stores subscription URLs and generated proxy credentials in a private, atomic file. */
class DesktopSubscriptionStore(
    file: Path = defaultDesktopSubscriptionFile(),
) {
    private val path = file.toAbsolutePath().normalize()
    private val directory = path.parent ?: throw IllegalArgumentException("Subscription file requires a parent")

    /** Validates in-memory subscription data without reading or writing the store. */
    fun validateForBackup(groups: List<DesktopSubscriptionGroup>) {
        validateGroups(groups)
    }

    internal fun loadWithPresets(): List<DesktopSubscriptionGroup> {
        val existing = load()
        return runCatching {
            val presetJson = DesktopSubscriptionStore::class.java.getResourceAsStream("/singbox/preset_groups.json")
                ?.bufferedReader()?.use { it.readText() }
                ?: throw IOException("Built-in sing-box subscription list is unavailable")
            val merged = mergeDesktopSubscriptionPresets(existing, presetJson)
            if (merged != existing) save(merged)
            merged
        }.getOrElse { failure ->
            DesktopApplicationExceptionLogging.recordCaught("sing-box", "Seed built-in subscriptions", failure)
            existing
        }
    }

    @Throws(IOException::class)
    fun load(): List<DesktopSubscriptionGroup> {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Desktop subscription path is not a regular file")
        }
        if (Files.size(path) > MAX_STORE_BYTES) throw IOException("Desktop subscription store exceeds the size limit")
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(MAX_STORE_BYTES.toInt() + 1)
        }
        if (bytes.size > MAX_STORE_BYTES) throw IOException("Desktop subscription store exceeds the size limit")
        val root = try {
            JSONObject(bytes.toString(Charsets.UTF_8))
        } catch (_: JSONException) {
            throw IOException("Desktop subscription store is malformed")
        }
        if (root.keys().asSequence().toSet() != setOf("version", "groups") || root.optInt("version", -1) != VERSION) {
            throw IOException("Desktop subscription store format is not supported")
        }
        val groupsJson = root.optJSONArray("groups") ?: throw IOException("Desktop subscription list is invalid")
        if (groupsJson.length() > MAX_GROUPS) throw IOException("Too many desktop subscriptions")
        val groups = buildList {
            for (index in 0 until groupsJson.length()) add(decodeGroup(groupsJson.optJSONObject(index)))
        }.sortedBy(DesktopSubscriptionGroup::userOrder)
        validateGroups(groups)
        return groups
    }

    @Throws(IOException::class)
    fun save(groups: List<DesktopSubscriptionGroup>) {
        validateGroups(groups)
        val groupArray = JSONArray()
        groups.sortedBy(DesktopSubscriptionGroup::userOrder).forEach { group ->
            val profileArray = JSONArray()
            group.profiles.forEach { profile ->
                profileArray.put(
                    JSONObject()
                        .put("id", profile.id)
                        .put("name", profile.name)
                        .put("profileJson", profile.profileJson),
                )
            }
            groupArray.put(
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
                    .put("profiles", profileArray),
            )
        }
        val contents = JSONObject().put("version", VERSION).put("groups", groupArray)
            .toString().toByteArray(Charsets.UTF_8)
        if (contents.size > MAX_STORE_BYTES) throw IOException("Desktop subscription store exceeds the size limit")
        Files.createDirectories(directory)
        setPrivateDirectoryPermissions(directory)
        val temp = createPrivateTempFile(directory)
        try {
            FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(contents)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic subscription replacement", unsupported)
            }
            setPrivateFilePermissions(path)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun decodeGroup(value: JSONObject?): DesktopSubscriptionGroup {
        value ?: throw IOException("Desktop subscription entry is invalid")
        if (!GROUP_FIELDS.containsAll(value.keys().asSequence().toSet())) {
            throw IOException("Desktop subscription entry has unsupported fields")
        }
        val profilesJson = value.optJSONArray("profiles")
            ?: throw IOException("Desktop subscription profiles are invalid")
        if (profilesJson.length() > MAX_PROFILES_PER_GROUP) throw IOException("Too many profiles in subscription")
        val profiles = buildList {
            for (index in 0 until profilesJson.length()) {
                val item = profilesJson.optJSONObject(index) ?: throw IOException("Subscription profile is invalid")
                if (item.keys().asSequence().toSet() != PROFILE_FIELDS) {
                    throw IOException("Subscription profile has unsupported fields")
                }
                add(
                    DesktopSubscriptionProfile(
                        id = item.optString("id"),
                        name = item.optString("name"),
                        profileJson = item.optString("profileJson"),
                    ),
                )
            }
        }
        val group = try {
            DesktopSubscriptionGroup(
                id = value.optString("id"),
                name = value.optString("name"),
                url = value.optString("url"),
                allowInsecureTls = requiredBoolean(value, "allowInsecureTls"),
                autoUpdate = requiredBoolean(value, "autoUpdate"),
                autoUpdateDelayMinutes = requiredInt(value, "autoUpdateDelayMinutes"),
                lastUpdated = requiredLong(value, "lastUpdated"),
                lastAttemptAt = requiredLong(value, "lastAttemptAt"),
                lastRefreshErrorCode = value.optString("lastRefreshErrorCode")
                    .takeIf { value.opt("lastRefreshErrorCode") is String },
                serverCount = requiredInt(value, "serverCount"),
                bytesUsed = requiredLong(value, "bytesUsed"),
                bytesRemaining = requiredLong(value, "bytesRemaining"),
                expiryDate = requiredLong(value, "expiryDate"),
                userOrder = requiredInt(value, "userOrder"),
                profiles = profiles,
            )
        } catch (_: IllegalArgumentException) {
            throw IOException("Desktop subscription entry is invalid")
        }
        validateGroup(group)
        return group
    }

    private fun validateGroups(groups: List<DesktopSubscriptionGroup>) {
        require(groups.size <= MAX_GROUPS) { "Too many desktop subscriptions" }
        require(groups.map(DesktopSubscriptionGroup::id).distinct().size == groups.size) {
            "Subscription IDs must be unique"
        }
        require(groups.map(DesktopSubscriptionGroup::userOrder).sorted() == groups.indices.toList()) {
            "Subscription order must be contiguous"
        }
        groups.forEach(::validateGroup)
    }

    private fun validateGroup(group: DesktopSubscriptionGroup) {
        require(ID.matches(group.id)) { "Subscription ID is invalid" }
        require(group.name.isNotBlank() && group.name.length <= MAX_NAME_LENGTH) { "Subscription name is invalid" }
        require(group.url.length <= MAX_URL_LENGTH && isSupportedSubscriptionUrl(group.url)) {
            "Subscription URL must be a valid HTTP or HTTPS URL"
        }
        require(group.autoUpdateDelayMinutes in MIN_UPDATE_MINUTES..MAX_UPDATE_MINUTES) {
            "Subscription update interval is invalid"
        }
        require(group.lastUpdated >= 0 && group.lastAttemptAt >= 0 && group.userOrder >= 0) {
            "Subscription timestamps or order are invalid"
        }
        require(group.lastRefreshErrorCode == null || group.lastRefreshErrorCode in ERROR_CODES) {
            "Subscription refresh error code is invalid"
        }
        require(group.serverCount >= 0 && group.bytesUsed >= 0 && group.bytesRemaining >= 0 && group.expiryDate >= 0) {
            "Subscription metadata is invalid"
        }
        require(group.profiles.size <= MAX_PROFILES_PER_GROUP) { "Too many profiles in subscription" }
        require(group.profiles.map(DesktopSubscriptionProfile::id).distinct().size == group.profiles.size) {
            "Subscription profile IDs must be unique"
        }
        group.profiles.forEach { profile ->
            require(HEX_256.matches(profile.id)) { "Subscription profile ID is invalid" }
            require(profile.id == profileId(group.id, profile.profileJson)) {
                "Subscription profile ID does not match its data"
            }
            require(profile.name.isNotBlank() && profile.name.length <= MAX_PROFILE_NAME_LENGTH) {
                "Subscription profile name is invalid"
            }
            require(profile.profileJson.toByteArray(Charsets.UTF_8).size <= MAX_PROFILE_BYTES) {
                "Subscription profile exceeds the size limit"
            }
            SingboxDesktopProfile.parse(profile.profileJson)
        }
    }

    private fun requiredBoolean(value: JSONObject, key: String): Boolean = value.opt(key) as? Boolean
        ?: throw IOException("Desktop subscription boolean is invalid")

    private fun requiredInt(value: JSONObject, key: String): Int = (value.opt(key) as? Number)?.toInt()
        ?: throw IOException("Desktop subscription number is invalid")

    private fun requiredLong(value: JSONObject, key: String): Long = (value.opt(key) as? Number)?.toLong()
        ?: throw IOException("Desktop subscription number is invalid")

    private fun createPrivateTempFile(parent: Path): Path = try {
        Files.createTempFile(parent, ".ozero-subscriptions-", ".tmp", PRIVATE_FILE_ATTRIBUTES)
    } catch (_: UnsupportedOperationException) {
        Files.createTempFile(parent, ".ozero-subscriptions-", ".tmp")
    }

    private fun setPrivateDirectoryPermissions(path: Path) {
        try {
            Files.setPosixFilePermissions(path, PRIVATE_DIRECTORY)
        } catch (_: UnsupportedOperationException) {
            // Windows inherits the current user's ACL on this per-user directory.
        }
    }

    private fun setPrivateFilePermissions(path: Path) {
        try {
            Files.setPosixFilePermissions(path, PRIVATE_FILE)
        } catch (_: UnsupportedOperationException) {
            // Windows inherits the current user's ACL on this per-user directory.
        }
    }

    companion object {
        const val VERSION = 1
        const val MAX_STORE_BYTES = 12L * 1024 * 1024
        const val MAX_GROUPS = 50
        const val MAX_PROFILES_PER_GROUP = 50
        const val MAX_PROFILE_BYTES = 2 * 1024 * 1024
        const val MAX_NAME_LENGTH = 128
        const val MAX_PROFILE_NAME_LENGTH = 256
        const val MAX_URL_LENGTH = 4096
        const val MIN_UPDATE_MINUTES = 15
        const val MAX_UPDATE_MINUTES = 7 * 24 * 60
        val ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
        val HEX_256 = Regex("[a-f0-9]{64}")
        val GROUP_FIELDS = setOf(
            "id", "name", "url", "allowInsecureTls", "autoUpdate", "autoUpdateDelayMinutes", "lastUpdated",
            "lastAttemptAt", "lastRefreshErrorCode", "serverCount", "bytesUsed", "bytesRemaining", "expiryDate",
            "userOrder", "profiles",
        )
        val PROFILE_FIELDS = setOf("id", "name", "profileJson")
        val ERROR_CODES = setOf(
            "tls_certificate", "timeout", "dns", "http", "no_profiles", "body_too_large", "invalid_url",
            "network", "unknown",
        )
        val PRIVATE_DIRECTORY = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
        val PRIVATE_FILE = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        val PRIVATE_FILE_ATTRIBUTES = PosixFilePermissions.asFileAttribute(PRIVATE_FILE)

        fun defaultDesktopSubscriptionFile(): Path = DesktopPaths.current.subscriptions()

        fun profileId(groupId: String, profileJson: String): String = MessageDigest.getInstance("SHA-256")
            .digest("$groupId\n$profileJson".toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }

        fun newGroupId(): String = UUID.randomUUID().toString().replace("-", "")
    }
}

private const val DEFAULT_SUBSCRIPTION_UPDATE_MINUTES = 360

private fun isSupportedSubscriptionUrl(value: String): Boolean = try {
    val url = value.trim().toHttpUrl()
    url.host.isNotBlank() && url.scheme in setOf("http", "https")
} catch (_: IllegalArgumentException) {
    false
}

internal fun mergeDesktopSubscriptionPresets(
    existing: List<DesktopSubscriptionGroup>,
    json: String,
): List<DesktopSubscriptionGroup> = buildList {
    addAll(existing)
    val presets = JSONObject(json).getJSONArray("groups")
    val knownUrls = existing.mapTo(mutableSetOf()) { it.url }
    for (index in 0 until presets.length()) {
        if (size >= DesktopSubscriptionStore.MAX_GROUPS) break
        val preset = presets.getJSONObject(index)
        val url = preset.getString("url")
        if (knownUrls.add(url)) {
            add(
                DesktopSubscriptionGroup(
                    id = DesktopSubscriptionStore.newGroupId(),
                    name = preset.getString("name"),
                    url = url,
                    userOrder = (maxOfOrNull { it.userOrder } ?: -1) + 1,
                ),
            )
        }
    }
}
