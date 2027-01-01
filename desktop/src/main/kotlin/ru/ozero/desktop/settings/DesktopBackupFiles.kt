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
import java.util.Arrays

internal object DesktopBackupFiles {
    fun write(path: Path, data: DesktopBackupData, password: CharArray) {
        val target = path.toAbsolutePath().normalize()
        val parent = target.parent ?: throw IOException("Backup file must have a parent directory")
        Files.createDirectories(parent)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Backup destination is not a regular file")
        }
        val archive = DesktopBackupArchive.encrypt(data, password)
        val temporary = DesktopPrivateFiles.temporary(parent, ".ozero-backup-", ".tmp")
        var published = false
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(archive)
                while (buffer.hasRemaining()) channel.write(buffer)
                DesktopPrivateFiles.restrictFile(temporary)
                channel.force(true)
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic backup replacement", unsupported)
            }
            published = true
        } finally {
            Arrays.fill(archive, 0)
            if (!published) Files.deleteIfExists(temporary)
        }
    }

    fun read(path: Path, password: CharArray, requested: Set<BackupCategory>, maxArchiveBytes: Int): DesktopBackupData {
        val source = path.toAbsolutePath().normalize()
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Backup file is not a regular file")
        }
        if (Files.size(source) > maxArchiveBytes) throw IOException("Backup archive exceeds the size limit")
        val bytes = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(maxArchiveBytes + 1)
        }
        if (bytes.size > maxArchiveBytes) throw IOException("Backup archive exceeds the size limit")
        return try {
            DesktopBackupArchive.decrypt(bytes, password, requested)
        } finally {
            Arrays.fill(bytes, 0)
        }
    }
}
