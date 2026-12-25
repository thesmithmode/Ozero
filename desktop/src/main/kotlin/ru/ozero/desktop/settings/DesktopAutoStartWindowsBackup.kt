package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Capture both sides of a registry change before the backup journal is persisted. */
internal fun DesktopAutoStartManager.prepareWindowsBackupRegistration(enabled: Boolean): ByteArray? {
    check(isWindows())
    if (enabled && availabilityError() != null) return null
    val before = windowsRunRegistry.get(DesktopAutoStartManager.APP_VALUE_NAME)
    val after = if (enabled) {
        quoteWindows(requireNotNull(launcherProvider()).toAbsolutePath().normalize())
    } else {
        null
    }
    if (before == after) return null
    if (before != null && !isGeneratedWindowsCommand(before)) {
        val message = if (enabled) {
            DesktopAutoStartManager.REGISTRATION_MISMATCH
        } else {
            "The Windows Run entry for Ozero is not managed by this application."
        }
        throw IOException(message)
    }
    if (after != null && !isGeneratedWindowsCommand(after)) {
        throw IOException("The Windows launcher cannot be safely journaled.")
    }
    return ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(WINDOWS_SNAPSHOT_VERSION)
            output.writeBoolean(before != null)
            if (before != null) output.writeUTF(before)
            output.writeBoolean(after != null)
            if (after != null) output.writeUTF(after)
        }
        bytes.toByteArray()
    }
}

internal fun DesktopAutoStartManager.applyWindowsBackupRegistration(snapshot: ByteArray) {
    val (before, after) = readWindowsBackupRegistration(snapshot)
    if (windowsRunRegistry.get(DesktopAutoStartManager.APP_VALUE_NAME) != before) {
        throw IOException("The Windows Run entry changed during backup restore.")
    }
    writeWindowsBackupRegistration(after)
}

internal fun DesktopAutoStartManager.restoreWindowsBackupRegistration(snapshot: ByteArray?) {
    val (before, after) = readWindowsBackupRegistration(snapshot)
    val current = windowsRunRegistry.get(DesktopAutoStartManager.APP_VALUE_NAME)
    if (current == before) return
    if (current != after) throw IOException("The Windows Run entry changed since backup restore.")
    writeWindowsBackupRegistration(before)
}

private fun DesktopAutoStartManager.writeWindowsBackupRegistration(command: String?) {
    if (command == null) {
        windowsRunRegistry.remove(DesktopAutoStartManager.APP_VALUE_NAME)
    } else {
        windowsRunRegistry.put(DesktopAutoStartManager.APP_VALUE_NAME, command)
    }
    if (windowsRunRegistry.get(DesktopAutoStartManager.APP_VALUE_NAME) != command) {
        throw IOException("The Windows Run entry could not be verified.")
    }
}

private fun DesktopAutoStartManager.readWindowsBackupRegistration(snapshot: ByteArray?): Pair<String?, String?> {
    if (!isWindows() || snapshot == null || snapshot.size > WINDOWS_SNAPSHOT_MAX_BYTES) {
        throw IOException("Invalid Windows Run rollback snapshot.")
    }
    try {
        DataInputStream(ByteArrayInputStream(snapshot)).use { input ->
            require(input.readInt() == WINDOWS_SNAPSHOT_VERSION)
            val before = if (input.readBoolean()) input.readUTF() else null
            val after = if (input.readBoolean()) input.readUTF() else null
            require(input.read() == -1 && before != after)
            require(before == null || isGeneratedWindowsCommand(before))
            require(after == null || isGeneratedWindowsCommand(after))
            return before to after
        }
    } catch (failure: Exception) {
        throw IOException("Invalid Windows Run rollback snapshot.", failure)
    }
}

private const val WINDOWS_SNAPSHOT_VERSION = 1
private const val WINDOWS_SNAPSHOT_MAX_BYTES = 131_083
