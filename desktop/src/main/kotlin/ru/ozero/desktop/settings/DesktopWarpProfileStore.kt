package ru.ozero.desktop.settings

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

internal class DesktopWarpProfileStore(
    file: Path = defaultProfileFile(),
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
        } catch (_: Exception) {
            throw IOException("Desktop WARP profile file is invalid")
        }
        if (root.keys().asSequence().toSet() != ROOT_FIELDS ||
            root.optInt("version", -1) != FORMAT_VERSION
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
                if (item.keys().asSequence().toSet() != PROFILE_FIELDS) {
                    throw IOException("Desktop WARP profile entry has an unsupported format")
                }
                val id = item.optString("id")
                val name = item.optString("name")
                val config = item.optString("config")
                if (item.opt("id") !is String || item.opt("name") !is String ||
                    item.opt("config") !is String ||
                    !isUuid(id) || !seenIds.add(id) || !isProfileName(name) ||
                    config.isBlank() || config.toByteArray(Charsets.UTF_8).size > MAX_PROFILE_BYTES
                ) {
                    throw IOException("Desktop WARP profile entry is invalid")
                }
                val profile = when (val parsed = DesktopWarpProfile.parse(config)) {
                    is DesktopWarpProfileResult.Parsed -> parsed.profile
                    DesktopWarpProfileResult.InvalidProfile,
                    DesktopWarpProfileResult.TooLarge -> throw IOException("Desktop WARP profile entry is invalid")
                }
                add(DesktopWarpProfileSlot(id = id, name = name, profile = profile))
            }
        }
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
                    .put("config", config),
            )
        }
        val bytes = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("profiles", serializedProfiles)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_SIZE_BYTES) throw IOException("Desktop WARP profile file exceeds the size limit")

        synchronized(FILE_LOCK) {
            Files.createDirectories(directory)
            setPrivateDirectoryPermissions(directory)
            validateRegularFile()
            val temporary = createPrivateTempFile()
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
                setPrivateFilePermissions(profileFile)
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

    private fun createPrivateTempFile(): Path = if (supportsPosixPermissions()) {
        Files.createTempFile(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX, PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS))
    } else {
        Files.createTempFile(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
    }

    private fun setPrivateDirectoryPermissions(path: Path) {
        if (supportsPosixPermissions()) Files.setPosixFilePermissions(path, DIRECTORY_PERMISSIONS)
    }

    private fun setPrivateFilePermissions(path: Path) {
        if (supportsPosixPermissions()) Files.setPosixFilePermissions(path, FILE_PERMISSIONS)
    }

    private fun supportsPosixPermissions(): Boolean =
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    private fun isUuid(value: String): Boolean = runCatching {
        UUID.fromString(value).toString() == value
    }.getOrDefault(false)

    private fun isProfileName(value: String): Boolean =
        value.isNotBlank() && value.length <= MAX_NAME_LENGTH && value.none { Character.isISOControl(it) }

    private fun defaultProfileFile(): Path {
        val osName = System.getProperty("os.name", "").lowercase()
        val home = System.getProperty("user.home")
            ?.takeIf(String::isNotBlank)
            ?.let { Paths.get(it).toAbsolutePath().normalize() }
            ?: throw IllegalStateException("The user home directory is not configured")
        val configRoot = when {
            osName.startsWith("windows") -> {
                val appData = System.getenv("APPDATA")
                    ?.takeIf(String::isNotBlank)
                    ?.let { Paths.get(it) }
                    ?.takeIf { it.isAbsolute }
                    ?: home.resolve(WINDOWS_FALLBACK_CONFIG)
                appData.resolve("Ozero")
            }

            osName.startsWith("linux") -> {
                val xdgConfigHome = System.getenv("XDG_CONFIG_HOME")
                    ?.takeIf(String::isNotBlank)
                    ?.let { Paths.get(it) }
                    ?.takeIf { it.isAbsolute }
                (xdgConfigHome ?: home.resolve(".config")).resolve("ozero")
            }

            else -> throw UnsupportedOperationException("Desktop WARP profiles are configured for Windows and Linux only")
        }
        return configRoot.resolve("desktop").resolve(PROFILE_FILE_NAME)
    }

    private companion object {
        private const val FORMAT_VERSION = 1
        private const val MAX_PROFILES = 50
        private const val MAX_NAME_LENGTH = 64
        private const val MAX_PROFILE_BYTES = 65_536
        private const val MAX_FILE_SIZE_BYTES = 4_194_304L
        private const val WINDOWS_FALLBACK_CONFIG = "AppData/Roaming"
        private const val PROFILE_FILE_NAME = "warp-profiles.json"
        private const val TEMP_FILE_PREFIX = ".ozero-warp-profiles-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private val FILE_LOCK = Any()
        private val ROOT_FIELDS = setOf("version", "profiles")
        private val PROFILE_FIELDS = setOf("id", "name", "config")
        private val FILE_PERMISSIONS = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        private val DIRECTORY_PERMISSIONS = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
    }
}
