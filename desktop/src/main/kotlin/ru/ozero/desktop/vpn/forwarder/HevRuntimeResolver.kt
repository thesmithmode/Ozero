package ru.ozero.desktop.vpn.forwarder

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Locale

internal data class HevRuntimeFiles(
    val executable: Path,
    val wintunDll: Path?,
)

internal object HevRuntimeResolver {
    private const val VERSION = "2.20.0"
    private const val LINUX_RESOURCE = "/native/linux-x86_64/hev-socks5-tunnel"
    private const val WINDOWS_EXE_RESOURCE = "/native/windows-x86_64/hev-socks5-tunnel.exe"
    private const val WINDOWS_DLL_RESOURCE = "/native/windows-x86_64/wintun.dll"

    private const val LINUX_SHA256 = "e41895a668b2c1d3f80d3e84ea4f1280cd2c54dd8adfadc59d29351d1a76c528"
    private const val WINDOWS_EXE_SHA256 = "b7baaaa87de590ec169808e5aba1fc40ebbd47baaaa870b5e8dbac52cf71edfc"
    private const val WINDOWS_DLL_SHA256 = "e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce"

    fun resolve(): HevRuntimeFiles {
        val (platform, executableResource, executableHash) = when {
            isLinux() && isX64() -> Triple("linux-x86_64", LINUX_RESOURCE, LINUX_SHA256)
            isWindows() && isX64() -> Triple("windows-x64", WINDOWS_EXE_RESOURCE, WINDOWS_EXE_SHA256)
            else -> throw UnsupportedOperationException(
                "HEV 2.20.0 runtime is packaged only for Linux x86_64 and Windows x64"
            )
        }
        val directory = appDataDirectory().resolve("runtime").resolve("hev").resolve(VERSION).resolve(platform)
        createPrivateDirectories(directory)

        val executable = installResource(executableResource, executableHash, directory.resolve(
            if (isWindows()) "hev-socks5-tunnel.exe" else "hev-socks5-tunnel"
        ), executable = isLinux())
        val dll = if (isWindows()) {
            installResource(WINDOWS_DLL_RESOURCE, WINDOWS_DLL_SHA256, directory.resolve("wintun.dll"), executable = false)
        } else {
            null
        }
        return HevRuntimeFiles(executable, dll)
    }

    fun sessionDirectory(): Path {
        val directory = appDataDirectory().resolve("runtime").resolve("hev").resolve("sessions")
        createPrivateDirectories(directory)
        return Files.createTempDirectory(directory, "session-").also(::setPrivateDirectory)
    }

    private fun appDataDirectory(): Path {
        val home = Path.of(System.getProperty("user.home")).toAbsolutePath()
        return if (isWindows()) {
            val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            (localAppData ?: home.resolve("AppData").resolve("Local")).resolve("Ozero").toAbsolutePath()
        } else {
            val xdg = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            (xdg ?: home.resolve(".local").resolve("share")).resolve("Ozero").toAbsolutePath()
        }
    }

    private fun installResource(resource: String, expectedHash: String, destination: Path, executable: Boolean): Path {
        val bytes = HevRuntimeResolver::class.java.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: throw IllegalStateException("Packaged HEV runtime resource is missing: " + resource)
        check(sha256(bytes) == expectedHash) { "Packaged HEV runtime failed SHA-256 verification: " + resource }

        if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS) &&
            runCatching { sha256(Files.readAllBytes(destination)) == expectedHash }.getOrDefault(false)
        ) {
            setRuntimeFilePermissions(destination, executable)
            return destination
        }

        val temporary = Files.createTempFile(destination.parent, ".hev-", ".tmp")
        try {
            Files.write(temporary, bytes)
            setRuntimeFilePermissions(temporary, executable)
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            }
            setRuntimeFilePermissions(destination, executable)
            return destination
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    internal fun createPrivateDirectories(directory: Path) {
        Files.createDirectories(directory)
        val root = appDataDirectory()
        var current: Path? = directory.toAbsolutePath()
        while (current != null && current.startsWith(root)) {
            setPrivateDirectory(current)
            if (current == root) break
            current = current.parent
        }
    }

    internal fun setPrivateDirectory(path: Path) {
        if (!isLinux()) return
        Files.setPosixFilePermissions(
            path,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
    }

    internal fun setPrivateFile(path: Path) {
        if (!isLinux()) return
        Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
    }

    private fun setRuntimeFilePermissions(path: Path, executable: Boolean) {
        if (!isLinux()) return
        val permissions = if (executable) {
            setOf(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE,
            )
        } else {
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        }
        Files.setPosixFilePermissions(path, permissions)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }

    private fun isLinux(): Boolean = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
    private fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    private fun isX64(): Boolean =
        System.getProperty("os.arch").lowercase(Locale.ROOT) in setOf("amd64", "x86_64")
}
