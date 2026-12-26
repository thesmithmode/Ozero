package ru.ozero.desktop.settings

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

internal class DesktopWarpProfileStore(
    file: Path = DesktopPaths.current.warpProfiles(),
) {
    private val profileFile = file.toAbsolutePath().normalize()
    private val directory = profileFile.parent
        ?: throw IllegalArgumentException("Profile file must have a parent directory")

    @Throws(IOException::class)
    fun load(): List<DesktopWarpProfileSlot> = synchronized(FILE_LOCK) {
        validateRegularFile()
        if (!Files.exists(profileFile, LinkOption.NOFOLLOW_LINKS)) return@synchronized emptyList()
        if (Files.size(profileFile) > MAX_FILE_SIZE_BYTES) {
            throw IOException("Desktop WARP profile file exceeds the size limit")
        }
        val root = try {
            JSONObject(Files.readString(profileFile, Charsets.UTF_8))
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("WARP", "Parse stored WARP profile", failure)
            throw IOException("Desktop WARP profile file is invalid")
        }
        val version = root.opt("version") as? Int
        if (root.keys().asSequence().toSet() != ROOT_FIELDS ||
            (version != LEGACY_VERSION && version != FORMAT_VERSION)
        ) {
            throw IOException("Desktop WARP profile file has an unsupported format")
        }
        val profiles = root.optJSONArray("profiles")
            ?: throw IOException("Desktop WARP profile list is invalid")
        if (profiles.length() > MAX_PROFILES) throw IOException("Desktop WARP profile list exceeds the size limit")
        val seenIds = mutableSetOf<String>()
        buildList {
            for (index in 0 until profiles.length()) {
                val item = profiles.optJSONObject(index)
                    ?: throw IOException("Desktop WARP profile entry is invalid")
                add(decodeProfile(item, version, seenIds))
            }
        }
    }

    private fun decodeProfile(item: JSONObject, version: Int?, seenIds: MutableSet<String>): DesktopWarpProfileSlot {
        val expectedFields = if (version == LEGACY_VERSION) PROFILE_FIELDS else PROFILE_FIELDS + "metadata"
        if (item.keys().asSequence().toSet() != expectedFields) {
            throw IOException("Desktop WARP profile entry has an unsupported format")
        }
        val id = item.optString("id")
        val name = item.optString("name")
        val config = item.optString("config")
        if (item.opt("id") !is String ||
            item.opt("name") !is String ||
            item.opt("config") !is String ||
            !isUuid(id) ||
            !seenIds.add(id) ||
            !isProfileName(name) ||
            config.isBlank() ||
            config.toByteArray(Charsets.UTF_8).size > MAX_PROFILE_BYTES
        ) {
            throw IOException("Desktop WARP profile entry is invalid")
        }
        val profile = when (val parsed = DesktopWarpProfile.parse(config)) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            DesktopWarpProfileResult.InvalidProfile,
            DesktopWarpProfileResult.UnsupportedPeerConfiguration,
            DesktopWarpProfileResult.TooLarge -> throw IOException("Desktop WARP profile entry is invalid")
        }
        val restored = restoreProfileMetadata(profile, item, version)
        return DesktopWarpProfileSlot(id = id, name = name, profile = restored)
    }

    private fun restoreProfileMetadata(
        profile: DesktopWarpProfile,
        item: JSONObject,
        version: Int?,
    ): DesktopWarpProfile {
        if (version != FORMAT_VERSION) return profile
        val metadata = item.optJSONObject("metadata") ?: throw IOException("Invalid WARP profile metadata")
        return DesktopWarpProfileMetadata.apply(profile, metadata)
    }

    @Throws(IOException::class)
    fun save(profiles: List<DesktopWarpProfileSlot>) {
        require(profiles.size <= MAX_PROFILES) { "Too many desktop WARP profiles" }
        val seenIds = mutableSetOf<String>()
        val serializedProfiles = JSONArray()
        profiles.forEach { slot ->
            require(isUuid(slot.id) && seenIds.add(slot.id)) { "WARP profile IDs must be unique UUIDs" }
            require(isProfileName(slot.name)) { "WARP profile names must be short and printable" }
            val config = slot.profile.runtimeConfig()
            require(config.toByteArray(Charsets.UTF_8).size <= MAX_PROFILE_BYTES) {
                "Desktop WARP profile exceeds the size limit"
            }
            serializedProfiles.put(
                JSONObject()
                    .put("id", slot.id)
                    .put("name", slot.name)
                    .put("config", config)
                    .put("metadata", DesktopWarpProfileMetadata.encode(slot.profile)),
            )
        }
        val bytes = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("profiles", serializedProfiles)
            .toString()
            .toByteArray(Charsets.UTF_8)
        try {
            restore(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /** Rollback must preserve even an unreadable original, and distinguish absence from an empty list. */
    fun snapshot(): ByteArray? = synchronized(FILE_LOCK) {
        validateRegularFile()
        if (Files.notExists(profileFile, LinkOption.NOFOLLOW_LINKS)) return@synchronized null
        if (Files.size(profileFile) > MAX_FILE_SIZE_BYTES) {
            throw IOException("Desktop WARP profile file exceeds the size limit")
        }
        val bytes = Files.newInputStream(profileFile, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(MAX_FILE_SIZE_BYTES.toInt() + 1)
        }
        if (bytes.size > MAX_FILE_SIZE_BYTES) {
            bytes.fill(0)
            throw IOException("Desktop WARP profile file exceeds the size limit")
        }
        bytes
    }

    fun restore(bytes: ByteArray?) {
        synchronized(FILE_LOCK) {
            validateRegularFile()
            if (bytes == null) {
                Files.deleteIfExists(profileFile)
                return
            }
            if (bytes.size > MAX_FILE_SIZE_BYTES) throw IOException("Desktop WARP profile file exceeds the size limit")
            Files.createDirectories(directory)
            DesktopPrivateFiles.restrictDirectory(directory)
            val temporary = DesktopPrivateFiles.temporary(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
            try {
                FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
                try {
                    Files.move(
                        temporary,
                        profileFile,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (unsupported: AtomicMoveNotSupportedException) {
                    throw IOException("Filesystem does not support atomic WARP profile replacement", unsupported)
                }
                DesktopPrivateFiles.restrictFile(profileFile)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    private fun validateRegularFile() {
        if (Files.exists(profileFile, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(profileFile, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Desktop WARP profile path is not a regular file")
        }
    }

    private fun isUuid(value: String): Boolean = runCatching {
        UUID.fromString(value).toString() == value
    }.getOrDefault(false)

    private fun isProfileName(value: String): Boolean =
        isSafeDesktopWarpProfileName(value)

    private companion object {
        private const val LEGACY_VERSION = 1
        private const val FORMAT_VERSION = 2
        private const val MAX_PROFILES = 50
        private const val MAX_PROFILE_BYTES = 65_536
        private const val MAX_FILE_SIZE_BYTES = 4_194_304L
        private const val TEMP_FILE_PREFIX = ".ozero-warp-profiles-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private val FILE_LOCK = Any()
        private val ROOT_FIELDS = setOf("version", "profiles")
        private val PROFILE_FIELDS = setOf("id", "name", "config")
    }
}
