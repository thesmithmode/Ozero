package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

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

/** Local Linux disable intent only; opaque digests, never part of portable preferences. */
internal data class DesktopAutoStartDisableReceipt(
    val target: String,
    val fileIdentity: String,
    val content: String,
) {
    fun encode(): String = "$target:$fileIdentity:$content"

    companion object {
        private val digest = Regex("[0-9a-f]{64}")

        fun decode(value: String?): DesktopAutoStartDisableReceipt? {
            val fields = value?.split(':', limit = 4) ?: return null
            if (fields.size != 3 || fields.any { !digest.matches(it) }) return null
            return DesktopAutoStartDisableReceipt(fields[0], fields[1], fields[2])
        }
    }
}

/** Reads and clears only the local receipt, sharing the preference file's atomic writer. */
internal class DesktopAutoStartDisableReceiptStore(
    private val directory: java.nio.file.Path,
    private val autoConnectKey: String,
    private val readProperties: (rejectMalformed: Boolean) -> Properties?,
    private val writeProperties: (Properties) -> Unit,
) {
    fun read(): DesktopAutoStartDisableReceipt? = decode(readProperties(true))

    fun preserveForSave(
        autoConnect: Boolean,
        osName: String = System.getProperty("os.name").orEmpty(),
    ): DesktopAutoStartDisableReceipt? {
        if (autoConnect || !osName.startsWith("Linux", ignoreCase = true)) return null
        // Missing/malformed legacy settings are still repairable. Actual read failure
        // must not erase an explicit pending disable just because its receipt is unreadable.
        return decode(readProperties(false))
    }

    private fun decode(properties: Properties?): DesktopAutoStartDisableReceipt? {
        if (properties?.getProperty(autoConnectKey) != "false") return null
        return DesktopAutoStartDisableReceipt.decode(properties.getProperty(KEY))
    }

    fun confirmDurable(receipt: DesktopAutoStartDisableReceipt) {
        requirePending(receipt)
        FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
        requirePending(receipt)
    }

    private fun requirePending(receipt: DesktopAutoStartDisableReceipt) {
        if (read() != receipt) throw IOException("Намерение отключить автозапуск изменилось.")
    }

    fun clear(receipt: DesktopAutoStartDisableReceipt) {
        val properties = readProperties(true) ?: return
        if (properties.getProperty(autoConnectKey) != "false") return
        if (DesktopAutoStartDisableReceipt.decode(properties.getProperty(KEY)) != receipt) return
        properties.remove(KEY)
        writeProperties(properties)
    }

    companion object {
        const val KEY = "pendingAutostartDisable"
    }
}

internal enum class PendingXdgDisableResult { REMOVED, ABSENT, CHANGED }

internal fun DesktopAutoStartManager.captureXdgDisableReceipt(): DesktopAutoStartDisableReceipt? {
    if (!isLinux()) return null
    val path = xdgDesktopEntryPath().toAbsolutePath().normalize()
    val before = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: java.nio.file.NoSuchFileException) {
        return null
    }
    if (!before.isRegularFile || !isManagedXdgEntry(path)) return null
    val identity = before.fileKey() ?: return null
    val bytes = snapshotXdgRegistration() ?: return null
    return try {
        val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (after.fileKey() != identity || after.size() != bytes.size.toLong() || !isManagedXdgEntry(path)) {
            throw IOException("Запись автозапуска Ozero изменилась. Она не была удалена.")
        }
        DesktopAutoStartDisableReceipt(
            target = autoStartDigest(path.toString().toByteArray(Charsets.UTF_8)),
            fileIdentity = autoStartDigest(identity.toString().toByteArray(Charsets.UTF_8)),
            content = autoStartDigest(bytes),
        )
    } finally {
        bytes.fill(0)
    }
}

/** Re-check exact existing registration before retry; never infer intent from a false preference. */
internal fun DesktopAutoStartManager.retirePendingXdgDisable(
    receipt: DesktopAutoStartDisableReceipt,
): PendingXdgDisableResult {
    if (!isLinux()) return PendingXdgDisableResult.CHANGED
    val current = captureXdgDisableReceipt()
    if (current == null && Files.notExists(xdgDesktopEntryPath(), LinkOption.NOFOLLOW_LINKS)) {
        return PendingXdgDisableResult.ABSENT
    }
    if (current != receipt) return PendingXdgDisableResult.CHANGED
    // Use the existing managed-entry removal checks. There is no portable conditional
    // unlink against a simultaneous external replacement. File keys may also be
    // reused after deletion, so an indistinguishable recreation cannot be detected.
    disable()
    return PendingXdgDisableResult.REMOVED
}

internal fun DesktopAutoStartManager.finishPendingXdgDisable(
    store: DesktopPreferencesStore,
    receipt: DesktopAutoStartDisableReceipt,
) {
    syncXdgRegistrationDirectory()
    store.pendingAutoStartDisable.clear(receipt)
}

internal fun DesktopAutoStartManager.recoverPendingXdgDisable(store: DesktopPreferencesStore): String? {
    if (!isLinux()) return null
    // Invalid/missing preferences cannot authorize entry removal; keep ordinary startup behavior.
    val receipt = runCatching { store.pendingAutoStartDisable.read() }.getOrNull() ?: return null
    store.pendingAutoStartDisable.confirmDurable(receipt)
    return when (retirePendingXdgDisable(receipt)) {
        PendingXdgDisableResult.ABSENT, PendingXdgDisableResult.REMOVED -> {
            finishPendingXdgDisable(store, receipt)
            null
        }
        PendingXdgDisableResult.CHANGED -> {
            store.pendingAutoStartDisable.clear(receipt)
            "Запись автозапуска Ozero изменилась. Она не была удалена автоматически."
        }
    }
}

private fun autoStartDigest(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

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
    syncXdgRegistrationDirectory()
}

private fun DesktopAutoStartManager.syncXdgRegistrationDirectory() {
    val directory = xdgDesktopEntryPath().parent
    if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
        FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
    }
}
