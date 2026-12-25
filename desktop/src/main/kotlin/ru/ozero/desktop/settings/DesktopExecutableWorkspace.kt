package ru.ozero.desktop.settings

import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal

/** Native ELF executables and libraries must not be staged on a potentially noexec temporary mount. */
internal object DesktopExecutableWorkspace {
    private const val STICKY_BIT = 0x200
    private val permissions = PosixFilePermissions.fromString("rwx------")
    private val attributes = PosixFilePermissions.asFileAttribute(permissions)

    fun directory(linux: Boolean = System.getProperty("os.name").startsWith("Linux", true)): Path =
        if (linux && "posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            DesktopPaths.current.runtimeCache()
        } else {
            Path.of(System.getProperty("java.io.tmpdir"))
        }

    fun create(prefix: String, linux: Boolean = System.getProperty("os.name").startsWith("Linux", true)): Path =
        if (linux && "posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            createInCache(directory(linux), prefix)
        } else {
            try {
                Files.createTempDirectory(prefix, attributes)
            } catch (_: UnsupportedOperationException) {
                Files.createTempDirectory(prefix)
            }
        }

    fun createInCache(root: Path, prefix: String): Path {
        require(root.isAbsolute && root.normalize() == root && root.parent != null)
        val principals = root.fileSystem.userPrincipalLookupService
        val owner = principals.lookupPrincipalByName(System.getProperty("user.name"))
        val trustedRoot = principals.lookupPrincipalByName("root")
        require(!Files.isSymbolicLink(root.parent)) { "Runtime cache parent must not be a symbolic link" }
        val canonicalParent = ensureAncestors(root.parent, owner, trustedRoot)
        val parent = Files.readAttributes(canonicalParent, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
        require(parent.owner() == owner && !writableByOthers(parent)) { "Runtime cache parent is not private" }
        val canonicalRoot = canonicalParent.resolve(root.fileName)
        createDirectory(canonicalRoot)
        val existing = Files.readAttributes(canonicalRoot, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
        require(existing.isDirectory && existing.owner() == owner && existing.permissions() == permissions) {
            "Runtime cache is not private"
        }
        return Files.createTempDirectory(canonicalRoot, prefix, attributes)
    }

    private fun ensureAncestors(path: Path, owner: UserPrincipal, trustedRoot: UserPrincipal): Path {
        val location = path.parent?.let { ensureAncestors(it, owner, trustedRoot).resolve(path.fileName) } ?: path
        createDirectory(location)
        val canonical = location.toRealPath()
        // Validate the resolved hierarchy too, since an existing cache ancestor may be a symlink.
        generateSequence(canonical) { it.parent }.forEach { ancestor ->
            val state = Files.readAttributes(ancestor, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
            val sticky = (Files.getAttribute(ancestor, "unix:mode", NOFOLLOW_LINKS) as Int) and STICKY_BIT != 0
            require(
                state.isDirectory &&
                    state.owner() in setOf(owner, trustedRoot) &&
                    (!writableByOthers(state) || sticky),
            ) { "Runtime cache has an untrusted ancestor" }
        }
        return canonical
    }

    private fun createDirectory(path: Path) {
        try {
            Files.createDirectory(path, attributes)
        } catch (_: FileAlreadyExistsException) {
            // Concurrent app instances use unique child directories; never change existing permissions.
        }
    }

    private fun writableByOthers(state: PosixFileAttributes): Boolean =
        PosixFilePermission.GROUP_WRITE in state.permissions() ||
            PosixFilePermission.OTHERS_WRITE in state.permissions()
}
