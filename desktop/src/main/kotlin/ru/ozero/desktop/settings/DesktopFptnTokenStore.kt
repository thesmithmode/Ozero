package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import org.json.JSONObject

@ConsistentCopyVisibility
data class FptnStoredToken internal constructor(
    val rawToken: String,
    val token: FptnDesktopToken,
) {
    override fun toString(): String = "FptnStoredToken(token=redacted)"
}

/** Private, bounded persistence for FPTN credentials. Token values are never included in errors. */
class DesktopFptnTokenStore(
    file: Path = DesktopPaths.current.fptnToken(),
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
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("FPTN", "Read stored FPTN token", failure)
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
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("FPTN", "Read FPTN token settings", failure)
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
        try {
            restore(bytes)
        } finally {
            bytes.fill(0)
        }
        return load()?.takeIf { it.rawToken == parsed.rawToken }
            ?: throw IOException("FPTN token could not be verified after saving")
    }

    @Synchronized
    internal fun snapshot(): ByteArray? = DesktopPrivateFiles.snapshot(tokenFile, MAX_FILE_BYTES, "FPTN token file")

    @Synchronized
    internal fun restore(bytes: ByteArray?) {
        if (bytes == null) {
            clear()
            return
        }
        if (bytes.size > MAX_FILE_BYTES) throw IOException("FPTN token file exceeds the size limit")
        Files.createDirectories(directory)
        DesktopPrivateFiles.restrictDirectory(directory)
        validateRegularFile()
        val temporary = DesktopPrivateFiles.temporary(directory, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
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
            DesktopPrivateFiles.restrictFile(tokenFile)
        } finally {
            Files.deleteIfExists(temporary)
        }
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

    companion object {
        private const val FORMAT_VERSION = 1
        private const val MAX_TOKEN_BYTES = 2 * 1024 * 1024
        private const val MAX_FILE_BYTES = MAX_TOKEN_BYTES + 256
        private const val TEMP_FILE_PREFIX = ".ozero-fptn-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private const val WINDOWS_CONFIG = "AppData/Roaming"
        private val ROOT_FIELDS = setOf("version", "token")
    }
}
