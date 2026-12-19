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

    private fun creationAttributes(path: Path) =
        if (path.supportsPosix()) arrayOf(PosixFilePermissions.asFileAttribute(fileMode)) else emptyArray()

    fun temporary(parent: Path, prefix: String, suffix: String): Path =
        Files.createTempFile(parent, prefix, suffix, *creationAttributes(parent))

    fun create(path: Path): Path = Files.createFile(path, *creationAttributes(path))

    fun restrictDirectory(path: Path) = restrict(path, directoryMode)

    fun restrictFile(path: Path) = restrict(path, fileMode)

    private fun restrict(path: Path, mode: Set<PosixFilePermission>) {
        if (path.supportsPosix()) Files.setPosixFilePermissions(path, mode)
    }
}
