package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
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

internal object DesktopPreferencesBackupFile {
    fun read(path: Path, maxSize: Long): Properties {
        val source = path.toAbsolutePath().normalize()
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Desktop preferences backup is not a regular file")
        }
        checkSize(Files.size(source), maxSize)
        val bytes = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(maxSize.toInt() + 1)
        }
        checkSize(bytes.size.toLong(), maxSize)
        val properties = Properties()
        try {
            properties.load(ByteArrayInputStream(bytes))
        } catch (_: IllegalArgumentException) {
            throw IOException("Desktop preferences backup is malformed")
        }
        return properties
    }

    fun write(destination: Path, contents: ByteArray, maxSize: Long, prefix: String, suffix: String) {
        checkSize(contents.size.toLong(), maxSize)
        val parent = destination.parent ?: throw IOException("Backup file must have a parent directory")
        Files.createDirectories(parent)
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
                throw IOException("Filesystem does not support atomic backup replacement", unsupported)
            }
        } finally {
            Files.deleteIfExists(temporaryFile)
        }
    }

    private fun checkSize(bytes: Long, maxSize: Long) {
        if (bytes > maxSize) throw IOException("Desktop preferences backup exceeds the size limit")
    }
}
