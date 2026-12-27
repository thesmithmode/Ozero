package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.platform.win32.Crypt32Util
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import ru.ozero.desktop.settings.DesktopPrivateFiles

/** An absent item is distinct from an unavailable operating-system credential store. */
internal interface UrnetworkCredentialVault {
    fun load(): ByteArray?
    fun save(value: ByteArray)
    fun clear()
}

internal class UrnetworkVaultUnavailable : IllegalStateException("URnetwork credential store is unavailable")

internal interface UrnetworkDataProtector {
    fun protect(value: ByteArray): ByteArray
    fun unprotect(value: ByteArray): ByteArray
}

internal object WindowsUserDataProtector : UrnetworkDataProtector {
    // UI_FORBIDDEN only: omitting LOCAL_MACHINE binds the data to the current user.
    override fun protect(value: ByteArray) = Crypt32Util.cryptProtectData(value, 1)
    override fun unprotect(value: ByteArray) = Crypt32Util.cryptUnprotectData(value, 1)
}

internal class WindowsUrnetworkCredentialVault(
    private val directory: Path,
    private val protector: UrnetworkDataProtector = WindowsUserDataProtector,
) : UrnetworkCredentialVault {
    private val file = directory.resolve("urnetwork-credentials.dpapi")

    override fun load(): ByteArray? = guarded {
        DesktopPrivateFiles.snapshot(file, MAX_BYTES, "URnetwork credentials")?.let(protector::unprotect)
    }

    override fun save(value: ByteArray) = guarded {
        require(value.size <= MAX_BYTES)
        val encrypted = protector.protect(value)
        require(encrypted.size <= MAX_BYTES)
        Files.createDirectories(directory)
        DesktopPrivateFiles.restrictOwnedDirectory(directory)
        val temp = DesktopPrivateFiles.temporary(directory, ".urnetwork-vault-", ".tmp")
        try {
            DesktopPrivateFiles.secureOwnedFile(temp)
            Files.write(temp, encrypted)
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            encrypted.fill(0)
            Files.deleteIfExists(temp)
        }
        Unit
    }

    override fun clear() = guarded {
        Files.deleteIfExists(file)
        Unit
    }
}

internal class LinuxUrnetworkCredentialVault(private val directory: Path) : UrnetworkCredentialVault {
    private val file = directory.resolve("urnetwork-identity.json")

    override fun load(): ByteArray? = guarded {
        if (Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            DesktopPrivateFiles.requirePrivateOwnedFile(file)
        }
        DesktopPrivateFiles.snapshot(file, MAX_BYTES, "URnetwork identity")
    }

    override fun save(value: ByteArray) = guarded {
        require(value.size <= MAX_BYTES)
        Files.createDirectories(directory)
        DesktopPrivateFiles.restrictOwnedDirectory(directory)
        val temp = DesktopPrivateFiles.temporary(directory, ".urnetwork-identity-", ".tmp")
        try {
            DesktopPrivateFiles.secureOwnedFile(temp)
            Files.write(temp, value)
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        Unit
    }

    override fun clear() = guarded {
        Files.deleteIfExists(file)
        Unit
    }
}

internal fun urnetworkCredentialVault(directory: Path): UrnetworkCredentialVault = when {
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> WindowsUrnetworkCredentialVault(directory)
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> LinuxUrnetworkCredentialVault(directory)
    else -> throw UrnetworkVaultUnavailable()
}

private const val MAX_BYTES = 65536

private inline fun <T> guarded(block: () -> T): T = try {
    block()
} catch (_: Exception) {
    throw UrnetworkVaultUnavailable()
} catch (_: LinkageError) {
    throw UrnetworkVaultUnavailable()
}
