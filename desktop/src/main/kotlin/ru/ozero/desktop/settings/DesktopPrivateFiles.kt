package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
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

    /** The caller owns the returned bytes and must clear them after commit or rollback. */
    fun snapshot(path: Path, limit: Int, label: String): ByteArray? {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("$label is not a regular file")
        if (Files.size(path) > limit) throw IOException("$label exceeds the size limit")
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        if (bytes.size > limit) {
            bytes.fill(0)
            throw IOException("$label exceeds the size limit")
        }
        return bytes
    }

    fun restrictDirectory(path: Path) = restrict(path, directoryMode)

    fun restrictFile(path: Path) = restrict(path, fileMode)

    fun restrictOwnedDirectory(path: Path) {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("Private directory is invalid")
        requireCurrentOwner(path)
        restrictDirectory(path)
    }

    fun secureOwnedFile(path: Path) {
        requireCurrentOwner(path)
        if (path.supportsPosix()) {
            Files.setPosixFilePermissions(path, fileMode)
        } else {
            setOwnerOnlyAcl(path)
        }
        requirePrivateOwnedFile(path)
    }

    fun requirePrivateOwnedFile(path: Path) {
        val owner = requireCurrentOwner(path)
        if (path.supportsPosix()) {
            if (!fileMode.containsAll(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))) {
                throw IOException("Private file permissions are too broad")
            }
        } else {
            val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                ?: throw IOException("Private file ACL is unavailable")
            if (acl.acl.any {
                    it.type() == AclEntryType.ALLOW &&
                        it.principal() != owner &&
                        it.principal().name.uppercase(java.util.Locale.ROOT) !in trustedWindowsPrincipals
                }
            ) {
                throw IOException("Private file ACL grants access to other principals")
            }
        }
    }

    private fun requireCurrentOwner(path: Path): java.nio.file.attribute.UserPrincipal {
        val current = path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
        val owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)
        if (owner != current) throw IOException("Private file owner does not match the current user")
        return owner
    }

    private val trustedWindowsPrincipals = setOf(
        "NT AUTHORITY\\SYSTEM",
        "BUILTIN\\ADMINISTRATORS",
        "S-1-5-18",
        "S-1-5-32-544",
    )

    private fun restrict(path: Path, mode: Set<PosixFilePermission>) {
        if (path.supportsPosix()) Files.setPosixFilePermissions(path, mode)
    }
}
