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
import org.json.JSONObject
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport

data class DesktopMasqueSettings(
    val profile: MasqueProfile? = null,
    val transport: MasqueTransport = MasqueTransport.AUTO,
) {
    fun engineConfigJson(ipv6Enabled: Boolean = true): String {
        val configuredProfile = profile ?: throw IllegalStateException("MASQUE profile is not configured")
        return JSONObject()
            .put("profileJson", configuredProfile.exportJson())
            .put("transport", transport.name)
            .put("ipv6Enabled", ipv6Enabled)
            .toString()
    }
}

/** Keeps MASQUE credentials in a private per-user file and never includes them in log text. */
class DesktopMasqueProfileStore(
    file: Path = DesktopPaths.current.masqueProfile(),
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
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("MASQUE", "Read MASQUE settings", failure)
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
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("MASQUE", "Parse stored MASQUE profile", failure)
                throw IOException("MASQUE profile data is invalid")
            }
        }
        return DesktopMasqueSettings(profile, transport)
    }

    /** A transport change is not authorisation to replace a newer or unreadable account profile. */
    @Synchronized
    internal fun updateTransport(transport: MasqueTransport): DesktopMasqueSettings =
        load().copy(transport = transport).also(::save)

    @Synchronized
    @Throws(IOException::class)
    fun save(settings: DesktopMasqueSettings) {
        val serialized = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("profile", settings.profile?.exportJson() ?: JSONObject.NULL)
            .put("transport", settings.transport.name)
            .toString()
            .toByteArray(Charsets.UTF_8)
        try {
            restore(serialized)
        } finally {
            serialized.fill(0)
        }
    }

    @Synchronized
    internal fun snapshot(): ByteArray? =
        DesktopPrivateFiles.snapshot(profileFile, MAX_FILE_BYTES, "MASQUE profile file")

    @Synchronized
    internal fun restore(serialized: ByteArray?) {
        if (serialized == null) {
            validateRegularFile()
            Files.deleteIfExists(profileFile)
            return
        }
        if (serialized.size > MAX_FILE_BYTES) throw IOException("MASQUE profile file exceeds the size limit")
        Files.createDirectories(directory)
        DesktopPrivateFiles.restrictDirectory(directory)
        validateRegularFile()
        val temporary = DesktopPrivateFiles.temporary(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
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
            DesktopPrivateFiles.restrictFile(profileFile)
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

    companion object {
        private const val FORMAT_VERSION = 1
        private const val MAX_FILE_BYTES = 70_000
        private const val TEMP_FILE_PREFIX = ".ozero-masque-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private const val WINDOWS_CONFIG = "AppData/Roaming"
        private val ROOT_FIELDS = setOf("version", "profile", "transport")
    }
}
