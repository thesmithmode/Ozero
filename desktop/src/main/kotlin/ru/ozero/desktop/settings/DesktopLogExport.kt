package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal object DesktopLogExport {
    /** Re-sanitize cached/legacy log text at the final copy/export boundary. */
    fun sanitize(contents: String): String {
        val hasTrailingNewline = contents.endsWith('\n')
        val lines = contents.split('\n').let { parts ->
            if (hasTrailingNewline) parts.dropLast(1) else parts
        }
        val safe = lines.joinToString("\n") { DesktopLogStore.sanitizeForDisplay(it) }
        return if (hasTrailingNewline) "$safe\n" else safe
    }

    @Throws(IOException::class)
    fun write(target: Path, contents: String) {
        val destination = target.toAbsolutePath().normalize()
        val parent = destination.parent ?: throw IOException("Log export path has no parent directory")
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Log export directory is not a regular directory")
        }
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Log export path is not a regular file")
        }

        val temporary = DesktopPrivateFiles.temporary(parent, ".ozero-log-", ".tmp")
        try {
            Files.writeString(temporary, sanitize(contents), Charsets.UTF_8)
            Files.move(
                temporary,
                destination,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
