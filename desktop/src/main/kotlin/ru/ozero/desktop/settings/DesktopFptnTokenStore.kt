package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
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
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import org.json.JSONObject

data class FptnStoredToken internal constructor(
    val rawToken: String,
    val token: FptnDesktopToken,
) {
    override fun toString(): String = "FptnStoredToken(token=redacted)"
}

/** Private, bounded persistence for FPTN credentials. Token values are never included in errors. */
class DesktopFptnTokenStore(
    file: Path = defaultFptnTokenFile(),
) {
    private val tokenFile = file.toAbsolutePath().normalize()
    private val directory = tokenFile.parent
        ?: throw IllegalArgumentException("FPTN token file must have a parent directory")

    @Synchronized
    @Throws(IOException::class)
    fun load(): FptnStoredToken? {
        validateRegularFile()
        if (!Files.exists(tokenFile, LinkOption.NOFOLLOW_LINKS)) return null
        val bytes = try {
            Files.newInputStream(tokenFile).use { it.readNBytes(MAX_FILE_BYTES + 1) }
        } catch (_: Exception) {
            throw IOException("FPTN token file is invalid")
        }
        if (bytes.size > MAX_FILE_BYTES) {
            java.util.Arrays.fill(bytes, 0.toByte())
            throw IOException("FPTN token file exceeds the size limit")
        }
        val root = try {
            val text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
            JSONObject(text)
        } catch (_: Exception) {
            throw IOException("FPTN token file is invalid")
        } finally {
            java.util.Arrays.fill(bytes, 0.toByte())
        }
        if (root.keys().asSequence().toSet() != ROOT_FIELDS ||
            root.opt("version") !is Number ||
            root.optInt("version", -1) != FORMAT_VERSION ||
            root.opt("token") !is String
        ) {
            throw IOException("FPTN token file has an unsupported format")
        }
        return parseToken(root.getString("token"))
    }

    @Synchronized
    @Throws(IOException::class)
    fun save(rawToken: String): FptnStoredToken {
        val parsed = parseToken(rawToken)
        val bytes = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("token", parsed.rawToken)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) throw IOException("FPTN token file exceeds the size limit")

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
                Files.move(temporary, tokenFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic FPTN token replacement", unsupported)
            }
            setPrivateFilePermissions(tokenFile)
        } finally {
            Files.deleteIfExists(temporary)
            java.util.Arrays.fill(bytes, 0.toByte())
        }
        return parsed
    }

    @Synchronized
    @Throws(IOException::class)
    fun clear() {
        validateRegularFile()
        Files.deleteIfExists(tokenFile)
    }

    private fun parseToken(rawToken: String): FptnStoredToken {
        if (rawToken.toByteArray(Charsets.UTF_8).size > MAX_TOKEN_BYTES) {
            throw IOException("FPTN token exceeds the size limit")
        }
        return when (val result = FptnDesktopTokenParser.parse(rawToken)) {
            is FptnTokenParseResult.Parsed -> FptnStoredToken(rawToken, result.token)
            FptnTokenParseResult.InvalidToken,
            FptnTokenParseResult.UnsupportedScheme -> throw IOException("FPTN token is invalid")
        }
    }

    private fun validateRegularFile() {
        if (Files.exists(tokenFile, LinkOption.NOFOLLOW_LINKS) &&
            (!Files.isRegularFile(tokenFile, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(tokenFile))
        ) {
            throw IOException("FPTN token path is not a regular file")
        }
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

    private fun setPrivateDirectoryPermissions(path: Path) {
        if (supportsPosixPermissions()) Files.setPosixFilePermissions(path, DIRECTORY_PERMISSIONS)
    }

    private fun setPrivateFilePermissions(path: Path) {
        if (supportsPosixPermissions()) Files.setPosixFilePermissions(path, FILE_PERMISSIONS)
    }

    private fun supportsPosixPermissions(): Boolean =
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    companion object {
        private const val FORMAT_VERSION = 1
        private const val MAX_TOKEN_BYTES = 2 * 1024 * 1024
        private const val MAX_FILE_BYTES = MAX_TOKEN_BYTES + 256
        private const val TEMP_FILE_PREFIX = ".ozero-fptn-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private const val WINDOWS_CONFIG = "AppData/Roaming"
        private val ROOT_FIELDS = setOf("version", "token")
        private val FILE_PERMISSIONS = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        private val DIRECTORY_PERMISSIONS = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )

        private fun defaultFptnTokenFile(): Path {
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
                else -> throw UnsupportedOperationException("Desktop FPTN tokens support Windows and Linux only")
            }
            return configRoot.resolve("desktop").resolve("fptn-token.json")
        }
    }
}
