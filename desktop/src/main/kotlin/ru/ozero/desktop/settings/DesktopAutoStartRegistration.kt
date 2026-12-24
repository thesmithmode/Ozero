package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Explicit user enable/restore must not report success for a preserved custom entry. */
internal fun DesktopAutoStartManager.enableVerified() {
    enable()
    if (!isRegisteredForCurrentLauncher()) throw IOException(DesktopAutoStartManager.REGISTRATION_MISMATCH)
}

/** Report externally disabled, moved or malformed managed entries without silently replacing them. */
internal fun DesktopAutoStartManager.checkSavedRegistrationAtLaunch(): String? {
    availabilityError()?.let { return it }
    if (!isEnabled()) enableVerified()
    return if (isRegisteredForCurrentLauncher()) null else DesktopAutoStartManager.REGISTRATION_MISMATCH
}

internal fun DesktopAutoStartManager.canJournalXdgRegistration(enabled: Boolean): Boolean {
    val standard = DesktopPaths.current.configHome.resolve("autostart")
        .resolve(DesktopAutoStartManager.DESKTOP_FILE_NAME)
    if (!isLinux() || xdgDesktopEntryPath().toAbsolutePath().normalize() != standard.toAbsolutePath().normalize()) {
        return false
    }
    val target = xdgDesktopEntryPath()
    return if (enabled) {
        availabilityError() == null &&
            !isRegisteredForCurrentLauncher() &&
            (!Files.exists(target, LinkOption.NOFOLLOW_LINKS) || isManagedXdgEntry(target))
    } else {
        isManagedXdgEntry(target)
    }
}

internal fun DesktopAutoStartManager.snapshotXdgRegistration(): ByteArray? =
    DesktopPrivateFiles.snapshot(xdgDesktopEntryPath(), 65_536, "Ozero XDG autostart entry")

internal fun DesktopAutoStartManager.restoreXdgBackupSnapshot(bytes: ByteArray?) {
    check(isLinux()) { "XDG backup recovery requires Linux" }
    val target = xdgDesktopEntryPath()
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !isManagedXdgEntry(target)) {
        throw IOException("Unmanaged XDG autostart entry cannot be restored automatically")
    }
    if (bytes == null) {
        Files.deleteIfExists(target)
        syncXdgBackupRegistration()
        return
    }
    require(bytes.size <= 65_536)
    Files.createDirectories(target.parent)
    val temporary = DesktopPrivateFiles.temporary(target.parent, ".ozero-autostart-", ".rollback")
    try {
        Files.write(temporary, bytes)
        FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncXdgBackupRegistration()
    } finally {
        Files.deleteIfExists(temporary)
    }
}

/** The journal lives in the settings directory, so flush the separate Linux autostart directory too. */
internal fun DesktopAutoStartManager.syncXdgBackupRegistration() {
    val path = xdgDesktopEntryPath()
    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
    }
    if (Files.isDirectory(path.parent, LinkOption.NOFOLLOW_LINKS)) {
        FileChannel.open(path.parent, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
    }
}
