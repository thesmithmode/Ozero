package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import ru.ozero.desktop.settings.DesktopPrivateFiles

internal fun replaceStrategyFile(path: Path, bytes: ByteArray) {
    val directory = checkNotNull(path.parent)
    Files.createDirectories(directory)
    DesktopPrivateFiles.restrictOwnedDirectory(directory)
    if (Files.exists(path, NOFOLLOW_LINKS) && !Files.isRegularFile(path, NOFOLLOW_LINKS)) {
        throw IOException("ByeDPI strategy file is not a regular file")
    }
    val temporary = DesktopPrivateFiles.temporary(directory, ".byedpi-strategy-", ".tmp")
    try {
        FileChannel.open(temporary, WRITE).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}
