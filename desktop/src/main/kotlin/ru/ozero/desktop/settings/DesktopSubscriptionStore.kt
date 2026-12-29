package ru.ozero.desktop.settings

import java.io.IOException
import java.math.BigDecimal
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
import java.util.HexFormat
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
    val unavailableChainNames: Map<String, String> = emptyMap(),
) {
    /** Android local catalogues have no subscription URL and never fetch remotely. */
    val local: Boolean get() = url.isEmpty()
}

/** Stores subscription URLs and generated proxy credentials in a private, atomic file. */
class DesktopSubscriptionStore internal constructor(
    file: Path,
    private val codec: DesktopProtectedStoreCodec,
) {
    constructor(file: Path = defaultDesktopSubscriptionFile()) : this(file, DesktopProtectedStoreCodec.current())
    private val path = file.toAbsolutePath().normalize()
    private val directory = path.parent ?: throw IllegalArgumentException("Subscription file requires a parent")

    /** Validates in-memory subscription data without reading or writing the store. */
    fun validateForBackup(groups: List<DesktopSubscriptionGroup>) {
        validateGroups(groups)
    }

    /** Capture the exact bounded file, even when an earlier load could not decode it. */
    internal fun snapshot(): ByteArray? {
        val stored = readStored() ?: return null
        return try {
            codec.encode(stored).also {
                if (it.size > MAX_STORED_BYTES) throw IOException("Desktop subscription store exceeds the size limit")
            }
        } finally {
            stored.fill(0)
        }
    }

    private fun readStored(): ByteArray? {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Desktop subscription path is not a regular file")
        }
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(MAX_STORED_BYTES + 1)
        }
        if (bytes.size > MAX_STORED_BYTES || (!codec.isProtected(bytes) && bytes.size > MAX_STORE_BYTES)) {
            bytes.fill(0)
            throw IOException("Desktop subscription store exceeds the size limit")
        }
        return bytes
    }

    @Throws(IOException::class)
    fun load(): List<DesktopSubscriptionGroup> = loadCatalog().first

    internal fun loadPresetKeys(): Set<String> = loadCatalog().second

    private fun loadCatalog(migrate: Boolean = true): Pair<List<DesktopSubscriptionGroup>, Set<String>> {
        val stored = readStored() ?: return emptyList<DesktopSubscriptionGroup>() to emptySet()
        val wasProtected = codec.isProtected(stored)
        val bytes = try {
            codec.decode(stored)
        } finally {
            stored.fill(0)
        }
        if (bytes.size > MAX_STORE_BYTES) {
            bytes.fill(0)
            throw IOException("Desktop subscription store exceeds the size limit")
        }
        try {
            val catalog = decodeCatalog(bytes)
            if (migrate && codec.enabled && !wasProtected) restore(bytes)
            return catalog
        } finally {
            bytes.fill(0)
        }
    }

    private fun decodeCatalog(bytes: ByteArray): Pair<List<DesktopSubscriptionGroup>, Set<String>> {
        val root = try {
            JSONObject(bytes.toString(Charsets.UTF_8))
        } catch (_: JSONException) {
            throw IOException("Desktop subscription store is malformed")
        }
        if (root.keys().asSequence().toSet() !in setOf(
                setOf("version", "groups"), setOf("version", "groups", "presetKeys"),
            ) || requiredInt(root, "version") != VERSION
        ) {
            throw IOException("Desktop subscription store format is not supported")
        }
        return decodeGroups(root) to decodePresetKeys(root)
    }

    private fun decodeGroups(root: JSONObject): List<DesktopSubscriptionGroup> {
        val groupsJson = root.optJSONArray("groups") ?: throw IOException("Desktop subscription list is invalid")
        if (groupsJson.length() > MAX_GROUPS) throw IOException("Too many desktop subscriptions")
        return try {
            buildList {
                for (index in 0 until groupsJson.length()) add(decodeGroup(groupsJson.optJSONObject(index)))
            }.sortedBy(DesktopSubscriptionGroup::userOrder).also(::validateGroups)
        } catch (failure: IllegalArgumentException) {
            throw IOException("Desktop subscription store contains invalid entries", failure)
        }
    }

    private fun decodePresetKeys(root: JSONObject): Set<String> {
        if (!root.has("presetKeys")) return emptySet()
        val array = root.optJSONArray("presetKeys") ?: throw IOException("Invalid preset markers")
        if (array.length() > 1024) throw IOException("Too many preset markers")
        return buildSet {
            for (index in 0 until array.length()) {
                if (!add(decodePresetKey(array.opt(index)))) throw IOException("Invalid preset marker")
            }
        }
    }

    private fun decodePresetKey(value: Any?): String {
        val key = value as? String ?: throw IOException("Invalid preset marker")
        if (!key.matches(Regex("[0-9a-f]{64}"))) throw IOException("Invalid preset marker")
        return key
    }

    @Throws(IOException::class)
    fun save(groups: List<DesktopSubscriptionGroup>) = saveWithCatalog(groups, loadCatalog())

    /** Explicit backup recovery may replace a store that could not be decoded. */
    internal fun saveForRestore(groups: List<DesktopSubscriptionGroup>) =
        saveWithCatalog(
            groups,
            runCatching { loadCatalog() }.getOrDefault(emptyList<DesktopSubscriptionGroup>() to emptySet()),
        )

    private fun saveWithCatalog(
        groups: List<DesktopSubscriptionGroup>,
        previous: Pair<List<DesktopSubscriptionGroup>, Set<String>>,
    ) {
        validateGroups(groups)
        val keys = previous.second + DesktopSingboxPresets.keys(previous.first + groups)
        val contents = encode(groups, keys)
        try {
            restore(contents)
        } finally {
            contents.fill(0)
        }
    }

    /** Check the exact encoded size without creating or replacing a file. */
    internal fun canStore(groups: List<DesktopSubscriptionGroup>): Boolean = try {
        sizeChecker()(groups)
    } catch (_: IOException) {
        false
    }

    /** Capture the current markers once for a batch of candidate size checks. */
    internal fun sizeChecker(): (List<DesktopSubscriptionGroup>) -> Boolean {
        val previous = loadCatalog(migrate = false)
        val previousKeys = previous.second + DesktopSingboxPresets.keys(previous.first)
        return { groups -> canStore(groups, previousKeys) }
    }

    private fun canStore(groups: List<DesktopSubscriptionGroup>, previousKeys: Set<String>): Boolean {
        try {
            validateGroups(groups)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val keys = previousKeys + DesktopSingboxPresets.keys(groups)
        val contents = encode(groups, keys)
        return try {
            contents.size <= MAX_STORE_BYTES
        } finally {
            contents.fill(0)
        }
    }

    private fun encode(groups: List<DesktopSubscriptionGroup>, presetKeys: Set<String> = emptySet()): ByteArray {
        val groupArray = JSONArray()
        groups.sortedBy(DesktopSubscriptionGroup::userOrder).forEach { group ->
            val profileArray = JSONArray()
            val names = group.unavailableChainNames.takeIf { it.isNotEmpty() }?.let { JSONObject(it) }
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
                    .put("profiles", profileArray)
                    .putOpt("unavailableChainNames", names),
            )
        }
        val root = JSONObject().put("version", VERSION).put("groups", groupArray)
        if (presetKeys.isNotEmpty()) root.put("presetKeys", JSONArray(presetKeys.sorted()))
        return root
            .toString().toByteArray(Charsets.UTF_8)
    }

    /** Restores a bounded snapshot or the original absence of the store. */
    internal fun restore(contents: ByteArray?) {
        if (contents == null) {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Desktop subscription path is not a regular file")
            }
            Files.delete(path)
            return
        }
        if (contents.size > MAX_STORED_BYTES || (!codec.isProtected(contents) && contents.size > MAX_STORE_BYTES)) {
            throw IOException("Desktop subscription store exceeds the size limit")
        }
        codec.requireWritableOver(path, contents)
        val encoded = codec.encode(contents)
        try {
            if (encoded.size > MAX_STORED_BYTES) throw IOException("Desktop subscription store exceeds the size limit")
            writeStored(encoded)
        } finally {
            encoded.fill(0)
        }
    }

    private fun writeStored(contents: ByteArray) {
        Files.createDirectories(directory)
        setPrivateDirectoryPermissions(directory)
        val temp = createPrivateTempFile(directory)
        try {
            DesktopPrivateFiles.secureOwnedFile(temp)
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
                unavailableChainNames = decodeChainNames(value),
            )
        } catch (_: IllegalArgumentException) {
            throw IOException("Desktop subscription entry is invalid")
        }
        return group
    }

    private fun validateGroups(groups: List<DesktopSubscriptionGroup>) {
        require(groups.size <= MAX_GROUPS) { "Too many desktop subscriptions" }
        // Preserve the specific per-entry diagnostic before aggregate order admission,
        // while validating each profile only once (not both in decode and here).
        groups.forEach(::validateGroup)
        require(groups.map(DesktopSubscriptionGroup::id).distinct().size == groups.size) {
            "Subscription IDs must be unique"
        }
        require(groups.map(DesktopSubscriptionGroup::userOrder).sorted() == groups.indices.toList()) {
            "Subscription order must be contiguous"
        }
    }

    private fun validateGroup(group: DesktopSubscriptionGroup) {
        require(ID.matches(group.id)) { "Subscription ID is invalid" }
        require(group.name.isNotBlank() && group.name.length <= MAX_NAME_LENGTH) { "Subscription name is invalid" }
        require(group.local || group.url.length <= MAX_URL_LENGTH && isSupportedSubscriptionUrl(group.url)) {
            "Subscription URL must be a valid HTTP or HTTPS URL"
        }
        require(!group.local || !group.autoUpdate && !group.allowInsecureTls) { "Local catalogue cannot refresh" }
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
        require(group.unavailableChainNames.size <= MAX_SINGBOX_CHAIN_PROFILES)
        group.unavailableChainNames.forEach { (id, name) ->
            require(HEX_256.matches(id) && name.isNotBlank() && name.length <= MAX_PROFILE_NAME_LENGTH)
        }
        require(group.profiles.map(DesktopSubscriptionProfile::id).distinct().size == group.profiles.size) {
            "Subscription profile IDs must be unique"
        }
        group.profiles.forEach { profile -> validateProfile(group, profile) }
    }

    private fun validateProfile(group: DesktopSubscriptionGroup, profile: DesktopSubscriptionProfile) {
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
        val parsed = SingboxDesktopProfile.parse(profile.profileJson)
        require(group.local || !parsed.manualOnly) { "Remote subscriptions cannot contain manual profiles" }
    }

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

    companion object {
        const val VERSION = 1
        const val MAX_STORE_BYTES = 12L * 1024 * 1024
        private const val MAX_STORED_BYTES = 12 * 1024 * 1024 + DesktopProtectedStoreCodec.OVERHEAD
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
            "userOrder", "profiles", "unavailableChainNames",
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

        fun profileId(groupId: String, profileJson: String): String = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest("$groupId\n$profileJson".toByteArray(Charsets.UTF_8))
        )

        fun newGroupId(): String = UUID.randomUUID().toString().replace("-", "")
    }
}

private fun requiredBoolean(value: JSONObject, key: String): Boolean = value.opt(key) as? Boolean
    ?: throw IOException("Desktop subscription boolean is invalid")

private fun requiredInt(value: JSONObject, key: String): Int = try {
    requiredNumber(value, key).intValueExact()
} catch (_: ArithmeticException) {
    throw IOException("Desktop subscription number is invalid")
}

private fun requiredLong(value: JSONObject, key: String): Long = try {
    requiredNumber(value, key).longValueExact()
} catch (_: ArithmeticException) {
    throw IOException("Desktop subscription number is invalid")
}

private fun requiredNumber(value: JSONObject, key: String): BigDecimal {
    val number = value.opt(key) as? Number ?: throw IOException("Desktop subscription number is invalid")
    return try {
        BigDecimal(number.toString())
    } catch (_: NumberFormatException) {
        throw IOException("Desktop subscription number is invalid")
    }
}

private fun decodeChainNames(group: JSONObject): Map<String, String> {
    if (!group.has("unavailableChainNames")) return emptyMap()
    val names = group.optJSONObject("unavailableChainNames") ?: throw IOException("Invalid chain names")
    if (names.length() > MAX_SINGBOX_CHAIN_PROFILES) throw IOException("Too many chain names")
    return names.keys().asSequence().associateWith { names.opt(it) as? String ?: throw IOException("Invalid name") }
}

private const val DEFAULT_SUBSCRIPTION_UPDATE_MINUTES = 360

internal fun isSupportedSubscriptionUrl(value: String): Boolean = try {
    val url = value.trim().toHttpUrl()
    url.host.isNotBlank() && url.scheme in setOf("http", "https")
} catch (_: IllegalArgumentException) {
    false
}
