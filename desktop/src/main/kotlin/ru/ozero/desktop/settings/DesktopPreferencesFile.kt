package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Properties

internal object DesktopPreferencesFile {
    private const val HEADER = "Ozero desktop user preferences v2"
    private const val END = "# End of Ozero desktop user preferences"

    class Malformed(cause: IllegalArgumentException) :
        IOException("Desktop preferences contain invalid properties", cause)

    // Properties accepts an incomplete final key. Frame new files with comments so old readers
    // still see exactly the same keys and legacy files remain readable without a final newline.
    fun encode(properties: Properties): ByteArray = ByteArrayOutputStream().also {
        properties.store(it, HEADER)
        it.write("$END\n".toByteArray(Charsets.ISO_8859_1))
    }.toByteArray()

    private fun checkComplete(bytes: ByteArray) {
        val lines = bytes.toString(Charsets.ISO_8859_1).lineSequence()
        if (lines.first() == "#$HEADER") {
            require(lines.any { it == END }) { "Incomplete desktop preferences" }
        }
    }

    fun read(path: Path, maxSize: Long, rejectMalformed: Boolean, requireKnownPresence: Boolean): Properties? {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (requireKnownPresence && !Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Cannot establish desktop preferences availability")
            }
            return null
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Desktop preferences path is not a regular file")
        }
        checkSize(Files.size(path), maxSize)
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(maxSize.toInt() + 1)
        }
        checkSize(bytes.size.toLong(), maxSize)
        return decode(bytes, rejectMalformed)
    }

    fun decode(bytes: ByteArray, rejectMalformed: Boolean = true): Properties? {
        val properties = Properties()
        try {
            checkComplete(bytes)
            properties.load(ByteArrayInputStream(bytes))
            require(properties.values.any { it.toString().isNotBlank() }) { "Missing desktop preference values" }
        } catch (failure: IllegalArgumentException) {
            if (rejectMalformed) throw Malformed(failure)
            // A malformed Properties escape should not prevent the desktop app from starting.
            return null
        }
        return properties
    }

    fun writeLocal(destination: Path, contents: ByteArray, maxSize: Long, prefix: String, suffix: String) {
        checkSize(contents.size.toLong(), maxSize)
        val parent = requireNotNull(destination.parent)
        Files.createDirectories(parent)
        DesktopPrivateFiles.restrictDirectory(parent)
        replace(destination, contents, prefix, suffix, "preference")
    }

    fun replace(destination: Path, contents: ByteArray, prefix: String, suffix: String, label: String) {
        val parent = requireNotNull(destination.parent)
        val temporaryFile = DesktopPrivateFiles.temporary(parent, prefix, suffix)
        try {
            FileChannel.open(temporaryFile, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(contents)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(
                    temporaryFile,
                    destination,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic $label replacement", unsupported)
            }
        } finally {
            Files.deleteIfExists(temporaryFile)
        }
    }

    private fun checkSize(bytes: Long, maxSize: Long) {
        if (bytes > maxSize) throw IOException("Desktop preferences file exceeds the size limit")
    }
}
