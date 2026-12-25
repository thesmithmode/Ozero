package ru.ozero.desktop

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopByeDpiSettingsStore
import ru.ozero.desktop.settings.DesktopFptnTokenStore
import ru.ozero.desktop.settings.DesktopGfVpnSettingsStore
import ru.ozero.desktop.settings.DesktopMasqueProfileStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopPrivateFiles
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopSingboxProfileStore
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopWarpProfileStore
import ru.ozero.desktop.settings.restoreWindowsBackupRegistration
import ru.ozero.desktop.settings.restoreXdgBackupSnapshot

/** Only these fixed destinations can ever be written by startup recovery, never a path from the journal. */
internal enum class DesktopBackupStoreKey {
    GFVPN,
    ROUTING,
    WARP,
    SUBSCRIPTIONS,
    SINGBOX,
    MASQUE,
    FPTN,
    PREFERENCES,
    BYEDPI,
    LOGIN_XDG,
    LOGIN_WINDOWS;

    fun restore(bytes: ByteArray?) {
        when (this) {
            GFVPN -> DesktopGfVpnSettingsStore().restoreSnapshot(bytes)
            ROUTING -> DesktopRoutingPolicyStore().restoreSnapshot(bytes)
            WARP -> DesktopWarpProfileStore().restore(bytes)
            SUBSCRIPTIONS -> DesktopSubscriptionStore().restore(bytes)
            SINGBOX -> DesktopSingboxProfileStore().restore(bytes)
            MASQUE -> DesktopMasqueProfileStore().restore(bytes)
            FPTN -> DesktopFptnTokenStore().restore(bytes)
            PREFERENCES -> DesktopPreferencesStore().restoreSnapshot(bytes)
            BYEDPI -> DesktopByeDpiSettingsStore().restore(bytes)
            LOGIN_XDG -> DesktopAutoStartManager().restoreXdgBackupSnapshot(bytes)
            LOGIN_WINDOWS -> DesktopAutoStartManager().restoreWindowsBackupRegistration(bytes)
        }
    }
}

internal class DesktopBackupRecoveryJournal(
    private val pending: Path = DesktopPaths.current.backupRollbackJournal(),
    private val restoreStore: (DesktopBackupStoreKey, ByteArray?) -> Unit = DesktopBackupStoreKey::restore,
) {
    internal class Snapshot(val key: DesktopBackupStoreKey, val original: ByteArray?)

    private val parent = checkNotNull(pending.parent)
    private val staged = pending.resolveSibling(".${pending.fileName}.stage")

    fun begin() {
        cleanupStage()
        if (!Files.notExists(pending, NOFOLLOW_LINKS)) {
            throw IOException("A previous interrupted settings change must be recovered at startup")
        }
    }

    /** Replace the whole WAL atomically before invoking the next actual destination write. */
    fun record(snapshots: List<Snapshot>) {
        require(snapshots.isNotEmpty() && snapshots.map { it.key }.distinct().size == snapshots.size)
        require(snapshots.sumOf { it.original?.size?.toLong() ?: 0L } <= MAX_TOTAL_BYTES)
        Files.createDirectories(parent)
        DesktopPrivateFiles.restrictOwnedDirectory(parent)
        cleanupStage()
        DesktopPrivateFiles.create(staged)
        try {
            DesktopPrivateFiles.secureOwnedFile(staged)
            FileChannel.open(staged, WRITE, NOFOLLOW_LINKS).use { channel ->
                writePayload(channel, snapshots)
                channel.force(true)
            }
            Files.move(staged, pending, ATOMIC_MOVE, REPLACE_EXISTING)
            forceDirectory()
        } finally {
            cleanupStage()
        }
    }

    private fun writePayload(channel: FileChannel, snapshots: List<Snapshot>) {
        val output = DataOutputStream(Channels.newOutputStream(channel))
        output.writeInt(MAGIC)
        output.writeInt(VERSION)
        output.writeInt(snapshots.size)
        snapshots.forEach { snapshot ->
            output.writeUTF(snapshot.key.name)
            val original = snapshot.original
            output.writeInt(original?.size ?: -1)
            if (original != null) {
                require(original.size <= MAX_ENTRY_BYTES)
                output.write(original)
            }
            output.write(snapshotChecksum(snapshot.key, original))
        }
        output.flush()
    }

    private fun snapshotChecksum(key: DesktopBackupStoreKey, original: ByteArray?): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(key.name.toByteArray(Charsets.UTF_8))
        digest.update(ByteBuffer.allocate(4).putInt(original?.size ?: -1).array())
        original?.let(digest::update)
        return digest.digest()
    }

    /** Idempotent on interruption: all original bytes stay recorded until every restore succeeds. */
    fun recoverIfPresent() {
        cleanupStage()
        if (Files.notExists(pending, NOFOLLOW_LINKS)) return
        val snapshots = readSnapshots()
        try {
            val failures = snapshots.asReversed().mapNotNull { snapshot ->
                runCatching { restoreStore(snapshot.key, snapshot.original) }.exceptionOrNull()
            }
            if (failures.isNotEmpty()) {
                val failure = IOException("Interrupted settings could not be fully restored")
                failures.forEach(failure::addSuppressed)
                throw DesktopBackupRollbackException(failure, failures.size)
            }
            clear()
        } finally {
            snapshots.forEach { it.original?.fill(0) }
        }
    }

    /** Deletion is the commit point. Directory fsync makes the decision durable on Linux. */
    fun clear() {
        cleanupStage()
        if (!Files.notExists(pending, NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(pending, NOFOLLOW_LINKS)) throw IOException("Invalid backup rollback journal")
            DesktopPrivateFiles.requirePrivateOwnedFile(pending)
            Files.delete(pending)
            // If the filesystem refuses fsync after commit, a crash may reappear as the whole old
            // generation. Never start a second rollback after the journal was already deleted.
            runCatching { forceDirectory() }
        }
    }

    private fun cleanupStage() {
        if (!Files.notExists(staged, NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(staged, NOFOLLOW_LINKS)) throw IOException("Invalid staged backup journal")
            DesktopPrivateFiles.requirePrivateOwnedFile(staged)
            Files.delete(staged)
        }
    }

    private fun readSnapshots(): List<Snapshot> {
        DesktopPrivateFiles.requirePrivateOwnedFile(pending)
        if (!Files.isRegularFile(pending, NOFOLLOW_LINKS) || Files.size(pending) > MAX_TOTAL_BYTES + HEADER_ALLOWANCE) {
            throw IOException("Backup rollback journal is invalid")
        }
        val snapshots = mutableListOf<Snapshot>()
        try {
            DataInputStream(Files.newInputStream(pending, NOFOLLOW_LINKS)).use { input ->
                require(input.readInt() == MAGIC && input.readInt() == VERSION) { "Invalid rollback header" }
                val count = input.readInt()
                require(count in 1..DesktopBackupStoreKey.entries.size) { "Invalid rollback count" }
                repeat(count) { readSnapshot(input, snapshots) }
                require(input.read() == -1) { "Unexpected trailing rollback data" }
            }
            return snapshots
        } catch (failure: Exception) {
            snapshots.forEach { it.original?.fill(0) }
            throw IOException("Backup rollback journal could not be read", failure)
        }
    }

    private fun readSnapshot(input: DataInputStream, snapshots: MutableList<Snapshot>) {
        val key = DesktopBackupStoreKey.valueOf(input.readUTF())
        require(snapshots.none { it.key == key }) { "Duplicate rollback destination" }
        val length = input.readInt()
        require(length in -1..MAX_ENTRY_BYTES) { "Invalid rollback snapshot length" }
        require(snapshots.sumOf { it.original?.size?.toLong() ?: 0L } + maxOf(length, 0) <= MAX_TOTAL_BYTES)
        val original = if (length < 0) null else ByteArray(length)
        // Own the allocation before reading so malformed/truncated data is wiped too.
        snapshots += Snapshot(key, original)
        original?.let(input::readFully)
        val checksum = ByteArray(32).also(input::readFully)
        require(MessageDigest.isEqual(checksum, snapshotChecksum(key, original))) { "Invalid rollback checksum" }
    }

    private fun forceDirectory() {
        if ("posix" in parent.fileSystem.supportedFileAttributeViews()) {
            FileChannel.open(parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
        }
    }

    private companion object {
        const val MAGIC = 0x4f5a4252
        const val VERSION = 1
        const val MAX_ENTRY_BYTES = 16 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 40L * 1024 * 1024
        const val HEADER_ALLOWANCE = 4096L
    }
}
