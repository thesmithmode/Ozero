package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Properties

internal object DesktopPreferencesFile {
    class Malformed(cause: IllegalArgumentException) :
        IOException("Desktop preferences contain invalid properties", cause)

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
        val properties = Properties()
        try {
            properties.load(ByteArrayInputStream(bytes))
        } catch (failure: IllegalArgumentException) {
            if (rejectMalformed) throw Malformed(failure)
            // A malformed Properties escape should not prevent the desktop app from starting.
            return null
        }
        return properties
    }

    private fun checkSize(bytes: Long, maxSize: Long) {
        if (bytes > maxSize) throw IOException("Desktop preferences file exceeds the size limit")
    }
}
