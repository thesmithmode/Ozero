package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

internal class DesktopSingboxProfileExport(
    private val atomicReplace: (Path, Path) -> Unit = { source, destination ->
        Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
) {
    @Throws(IOException::class)
    fun write(target: Path, profileJson: String) {
        try {
            SingboxDesktopProfile.parse(profileJson)
        } catch (failure: IllegalArgumentException) {
            throw IOException("The sing-box profile is invalid and cannot be exported", failure)
        }

        val destination = target.toAbsolutePath().normalize()
        val parent = destination.parent ?: throw IOException("Profile export path has no parent directory")
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Profile export directory is not available")
        }
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Profile export path is not a regular file")
        }

        val temporary = createPrivateTempFile(parent)
        try {
            setPrivatePermissions(temporary)
            Files.writeString(temporary, profileJson, Charsets.UTF_8)
            try {
                atomicReplace(temporary, destination)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                throw IOException("Filesystem does not support atomic profile replacement", unsupported)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun createPrivateTempFile(parent: Path): Path = try {
        Files.createTempFile(parent, ".ozero-singbox-profile-", ".tmp", PRIVATE_FILE_ATTRIBUTES)
    } catch (_: UnsupportedOperationException) {
        Files.createTempFile(parent, ".ozero-singbox-profile-", ".tmp")
    }

    private fun setPrivatePermissions(path: Path) {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PRIVATE_FILE_PERMISSIONS)
        }
    }

    private companion object {
        val PRIVATE_FILE_PERMISSIONS = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
        )
        val PRIVATE_FILE_ATTRIBUTES = PosixFilePermissions.asFileAttribute(PRIVATE_FILE_PERMISSIONS)
    }
}
