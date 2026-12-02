package ru.ozero.desktop.settings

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
import org.json.JSONObject
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport

data class DesktopMasqueSettings(
    val profile: MasqueProfile? = null,
    val transport: MasqueTransport = MasqueTransport.AUTO,
) {
    fun engineConfigJson(): String {
        val configuredProfile = profile ?: throw IllegalStateException("MASQUE profile is not configured")
        return JSONObject()
            .put("profileJson", configuredProfile.exportJson())
            .put("transport", transport.name)
            .put("ipv6Enabled", true)
            .toString()
    }
}

/** Keeps MASQUE credentials in a private per-user file and never includes them in log text. */
class DesktopMasqueProfileStore(
    file: Path = defaultMasqueProfileFile(),
) {
    private val profileFile = file.toAbsolutePath().normalize()
    private val directory = profileFile.parent
        ?: throw IllegalArgumentException("MASQUE profile file must have a parent directory")

    @Synchronized
    fun load(): DesktopMasqueSettings {
        if (!Files.exists(profileFile, LinkOption.NOFOLLOW_LINKS)) return DesktopMasqueSettings()
        validateRegularFile()
        if (Files.size(profileFile) > MAX_FILE_BYTES) throw IOException("MASQUE profile file exceeds the size limit")
        val root = try {
            JSONObject(Files.readString(profileFile, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IOException("MASQUE profile file is invalid")
        }
        if (root.keys().asSequence().toSet() != ROOT_FIELDS || root.optInt("version", -1) != FORMAT_VERSION) {
            throw IOException("MASQUE profile file has an unsupported format")
        }
        val transport = runCatching { MasqueTransport.valueOf(root.getString("transport")) }
            .getOrElse { throw IOException("MASQUE transport setting is invalid") }
        val profile = if (root.isNull("profile")) {
            null
        } else {
            try {
                MasqueProfile.parse(root.getString("profile"))
            } catch (_: Exception) {
                throw IOException("MASQUE profile data is invalid")
            }
        }
        return DesktopMasqueSettings(profile, transport)
    }

    @Synchronized
    @Throws(IOException::class)
    fun save(settings: DesktopMasqueSettings) {
        val serialized = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("profile", settings.profile?.exportJson() ?: JSONObject.NULL)
            .put("transport", settings.transport.name)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (serialized.size > MAX_FILE_BYTES) throw IOException("MASQUE profile file exceeds the size limit")

        Files.createDirectories(directory)
        setPrivateDirectoryPermissions(directory)
        validateRegularFile()
        val temporary = createPrivateTempFile()
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(serialized)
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
                throw IOException("Filesystem does not support atomic MASQUE profile replacement", unsupported)
            }
            setPrivateFilePermissions(profileFile)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    @Synchronized
    fun clear() {
        Files.deleteIfExists(profileFile)
    }

    private fun validateRegularFile() {
        if (Files.exists(profileFile, LinkOption.NOFOLLOW_LINKS) &&
            (!Files.isRegularFile(profileFile, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(profileFile))
        ) {
            throw IOException("MASQUE profile path is not a regular file")
        }
    }

    private fun setPrivateDirectoryPermissions(path: Path) {
        if (supportsPosixPermissions()) Files.setPosixFilePermissions(path, DIRECTORY_PERMISSIONS)
    }

    private fun setPrivateFilePermissions(path: Path) {
        if (supportsPosixPermissions()) Files.setPosixFilePermissions(path, FILE_PERMISSIONS)
    }

    private fun createPrivateTempFile(): Path = if (supportsPosixPermissions()) {
        Files.createTempFile(
            directory,
            TEMP_FILE_PREFIX,
            TEMP_FILE_SUFFIX,
            PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS),
        )
    } else {
        Files.createTempFile(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
    }

    private fun supportsPosixPermissions(): Boolean =
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    companion object {
        private const val FORMAT_VERSION = 1
        private const val MAX_FILE_BYTES = 70_000
        private const val TEMP_FILE_PREFIX = ".ozero-masque-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private const val WINDOWS_CONFIG = "AppData/Roaming"
        private val ROOT_FIELDS = setOf("version", "profile", "transport")
        private val FILE_PERMISSIONS = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        private val DIRECTORY_PERMISSIONS = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )

        private fun defaultMasqueProfileFile(): Path {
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
                        ?: home.resolve(WINDOWS_CONFIG)
                    appData.resolve("Ozero")
                }
                osName.startsWith("linux") -> {
                    val xdg = System.getenv("XDG_CONFIG_HOME")
                        ?.takeIf(String::isNotBlank)
                        ?.let { Paths.get(it) }
                        ?.takeIf { it.isAbsolute }
                    (xdg ?: home.resolve(".config")).resolve("ozero")
                }
                else -> throw UnsupportedOperationException("Desktop MASQUE profiles support Windows and Linux only")
            }
            return configRoot.resolve("desktop").resolve("masque-profile.json")
        }
    }
}
