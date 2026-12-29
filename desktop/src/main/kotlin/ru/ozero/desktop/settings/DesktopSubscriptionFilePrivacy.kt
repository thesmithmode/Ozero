package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path

internal fun createPrivateTempFile(parent: Path): Path = try {
    Files.createTempFile(parent, ".ozero-subscriptions-", ".tmp", DesktopSubscriptionStore.PRIVATE_FILE_ATTRIBUTES)
} catch (_: UnsupportedOperationException) {
    Files.createTempFile(parent, ".ozero-subscriptions-", ".tmp")
}

internal fun setPrivateDirectoryPermissions(path: Path) {
    try {
        Files.setPosixFilePermissions(path, DesktopSubscriptionStore.PRIVATE_DIRECTORY)
    } catch (_: UnsupportedOperationException) {
        // Windows inherits the current user's ACL on this per-user directory.
    }
}
