package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/** Use the destination provider's capabilities. Windows files inherit the profile ACL. */
internal object DesktopPrivateFiles {
    private val fileMode = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
    private val directoryMode = fileMode + PosixFilePermission.OWNER_EXECUTE

    private fun Path.supportsPosix() = "posix" in fileSystem.supportedFileAttributeViews()

    private val privateMode = PosixFilePermissions.asFileAttribute(fileMode)

    fun temporary(parent: Path, prefix: String, suffix: String): Path =
        if (parent.supportsPosix()) {
            Files.createTempFile(parent, prefix, suffix, privateMode)
        } else {
            Files.createTempFile(parent, prefix, suffix)
        }

    fun create(path: Path): Path =
        if (path.supportsPosix()) Files.createFile(path, privateMode) else Files.createFile(path)

    fun restrictDirectory(path: Path) = restrict(path, directoryMode)

    fun restrictFile(path: Path) = restrict(path, fileMode)

    private fun restrict(path: Path, mode: Set<PosixFilePermission>) {
        if (path.supportsPosix()) Files.setPosixFilePermissions(path, mode)
    }
}
