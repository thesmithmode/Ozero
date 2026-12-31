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
import okhttp3.HttpUrl.Companion.toHttpUrl
import ru.ozero.singboxfmt.VLESSBean

data class DesktopSubscriptionProfile(
    val id: String,
    val name: String,
    val profileJson: String,
    val importedXhttpJson: String? = null,
    val localOccurrence: Int? = null,
) {
    internal fun importedXhttpBean(): VLESSBean? = importedXhttpJson?.let(ImportedXhttpProfileCodec::decode)

    override fun toString(): String = "DesktopSubscriptionProfile(id=$id, name=$name)"

    companion object {
        internal fun importedXhttp(groupId: String, name: String, bean: VLESSBean): DesktopSubscriptionProfile {
            val encoded = ImportedXhttpProfileCodec.encode(bean)
            return DesktopSubscriptionProfile(
                DesktopSubscriptionStore.xhttpProfileId(groupId, encoded), name, "", encoded,
            )
        }
    }
}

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
    val builtinPresetKey: String? = null,
    val updateWhenConnectedOnly: Boolean = false,
) {
    /** Android local catalogues have no subscription URL and never fetch remotely. */
    val local: Boolean get() = url.isEmpty()
}

/** Stores subscription URLs and generated proxy credentials in a private, atomic file. */
class DesktopSubscriptionStore internal constructor(
    file: Path,
    private val codec: DesktopProtectedStoreCodec,
    private val writeContents: (FileChannel, ByteArray) -> Unit = { channel, contents ->
        val buffer = ByteBuffer.wrap(contents)
        while (buffer.hasRemaining()) channel.write(buffer)
    },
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
        val bytes =
            try {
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
            val keys = if (migrate) {
                DesktopSingboxPresets.migrateKeys(catalog.second)
            } else {
                catalog.second
            }
            if (migrate && keys != catalog.second) {
                val migrated = encode(catalog.first, keys)
                try {
                    restore(migrated)
                } finally {
                    migrated.fill(0)
                }
            } else if (migrate && codec.enabled && !wasProtected) {
                restore(bytes)
            }
            return catalog.first to keys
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
            ) ||
            requiredInt(root, "version") != VERSION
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
            group.builtinPresetKey?.let { require(decodePresetKey(it).startsWith("builtin:")) }
            val profileArray = JSONArray()
            val names = group.unavailableChainNames.takeIf { it.isNotEmpty() }?.let { JSONObject(it) }
            group.profiles.forEach { profile ->
                profileArray.put(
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
            groupArray.put(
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
                    .put("profiles", profileArray)
                    .putOpt("unavailableChainNames", names)
                    .putOpt("builtinPresetKey", group.builtinPresetKey),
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
                writeContents(channel, contents)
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
        val profileLimit = if (value.opt("url") == "") MAX_LOCAL_PROFILES_PER_GROUP else MAX_PROFILES_PER_GROUP
        if (profilesJson.length() > profileLimit) throw IOException("Too many profiles in subscription")
        val profiles = buildList {
            for (index in 0 until profilesJson.length()) {
                val item = profilesJson.optJSONObject(index) ?: throw IOException("Subscription profile is invalid")
                val fields = item.keys().asSequence().toSet()
                val validFields = fields.containsAll(PROFILE_FIELDS) &&
                    (PROFILE_FIELDS + setOf("importedXhttpJson", "localOccurrence")).containsAll(fields)
                val invalidRequiredFields = !validFields || PROFILE_FIELDS.any { item.opt(it) !is String }
                if (
                    invalidRequiredFields ||
                    (item.has("importedXhttpJson") && item.opt("importedXhttpJson") !is String)
                ) {
                    throw IOException("Subscription profile has unsupported fields")
                }
                add(
                    DesktopSubscriptionProfile(
                        id = item.optString("id"),
                        name = item.optString("name"),
                        profileJson = item.optString("profileJson"),
                        importedXhttpJson = item.opt("importedXhttpJson") as? String,
                        localOccurrence = if (item.has("localOccurrence")) {
                            requiredInt(item, "localOccurrence")
                        } else {
                            null
                        },
                    ),
                )
            }
        }
        val group =
            try {
                DesktopSubscriptionGroup(
                    id = value.optString("id"),
                    name = value.optString("name"),
                    url = value.optString("url"),
                    allowInsecureTls = requiredBoolean(value, "allowInsecureTls"),
                    autoUpdate = requiredBoolean(value, "autoUpdate"),
                    updateWhenConnectedOnly = value.connectedOnlyRefresh(),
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
                    builtinPresetKey = if (value.has("builtinPresetKey")) {
                        decodePresetKey(value.opt("builtinPresetKey")).also {
                            if (!it.startsWith("builtin:")) {
                                throw IOException("Invalid built-in preset identity")
                            }
                        }
                    } else {
                        null
                    },
                )
            } catch (_: IllegalArgumentException) {
                throw IOException("Desktop subscription entry is invalid")
            }
        return group
    }

    companion object {
        const val VERSION = 1
        const val MAX_STORE_BYTES = 12L * 1024 * 1024
        private const val MAX_STORED_BYTES = 12 * 1024 * 1024 + DesktopProtectedStoreCodec.OVERHEAD
        const val MAX_GROUPS = 50
        const val MAX_PROFILES_PER_GROUP = 50
        const val MAX_LOCAL_PROFILES_PER_GROUP = 2_000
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
            "userOrder", "profiles", "unavailableChainNames", "builtinPresetKey", "updateWhenConnectedOnly",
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

        internal fun xhttpProfileId(groupId: String, encoded: String): String =
            profileId(groupId, "xhttp\n${ImportedXhttpProfileCodec.identity(encoded)}")

        internal fun localDuplicateProfileId(baseId: String, occurrence: Int): String {
            require(occurrence in 1 until MAX_LOCAL_PROFILES_PER_GROUP)
            return profileId("local-duplicate", "$baseId\n$occurrence")
        }

        fun newGroupId(): String = UUID.randomUUID().toString().replace("-", "")
    }
}

// Keep legacy files compatible while requiring an actual boolean whenever the restriction is present.
internal fun JSONObject.connectedOnlyRefresh(): Boolean =
    has("updateWhenConnectedOnly") && requiredBoolean(this, "updateWhenConnectedOnly")

internal fun JSONObject.putRefreshRestriction(group: DesktopSubscriptionGroup): JSONObject =
    if (group.updateWhenConnectedOnly) put("updateWhenConnectedOnly", true) else this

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
