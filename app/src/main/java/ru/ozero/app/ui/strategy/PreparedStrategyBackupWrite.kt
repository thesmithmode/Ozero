package ru.ozero.app.ui.strategy

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** A selected local metadata write. It captures its own prior state before any write begins. */
class PreparedStrategyBackupWrite internal constructor(
    internal val write: () -> Unit,
    internal val rollback: () -> Unit,
)

/**
 * File replacement for backup transactions and owning interactive edits.
 * Standalone best-effort interactive saves retain their existing API.
 * The owner is the same monitor used by the interactive store. Never restore over an
 * intervening write, including one that happens while the backup commit callback suspends.
 */
internal class StrategyBackupFile(private val file: File, private val owner: Any) {
    private var generation = 0L

    fun markInteractiveWrite() {
        synchronized(owner) { generation++ }
    }

    fun prepare(replacement: ByteArray): PreparedStrategyBackupWrite = synchronized(owner) {
        val before = snapshot()
        val originalGeneration = generation
        var appliedGeneration: Long? = null
        PreparedStrategyBackupWrite(
            write = {
                synchronized(owner) {
                    requireCurrent(originalGeneration, before)
                    replace(replacement) { appliedGeneration = ++generation }
                }
            },
            rollback = {
                synchronized(owner) {
                    appliedGeneration?.let { applied ->
                        requireCurrent(applied, replacement)
                        replace(before) { generation++ }
                        appliedGeneration = null
                    }
                }
            },
        )
    }

    /** Commit one owning interactive edit from the same exact source used for its receipt. */
    fun <T> writeCommitted(transform: (ByteArray?) -> Pair<ByteArray, T>): T =
        readOrWriteCommitted { before -> transform(before) }

    /** A null replacement is an owned read; every non-null replacement publishes a new generation. */
    fun <T> readOrWriteCommitted(transform: (ByteArray?) -> Pair<ByteArray?, T>): T = synchronized(owner) {
        val before = snapshot()
        val originalGeneration = generation
        val (replacement, receipt) = transform(before?.copyOf())
        requireCurrent(originalGeneration, before)
        if (replacement != null) replace(replacement) { generation++ }
        receipt
    }

    private fun snapshot(): ByteArray? {
        if (!file.exists()) {
            // Existence alone cannot distinguish an inaccessible path from a missing entry.
            val entries = file.parentFile?.list() ?: throw IOException("Cannot read local strategy backup snapshot")
            if (file.name !in entries) return null
        }
        if (!file.isFile) throw IOException("Cannot read local strategy backup snapshot")
        return try {
            file.readBytes()
        } catch (_: IOException) {
            throw IOException("Cannot read local strategy backup snapshot")
        }
    }

    private fun requireCurrent(expectedGeneration: Long, expected: ByteArray?) {
        if (generation != expectedGeneration || !sameBytes(snapshot(), expected)) {
            throw IOException("Local strategy data changed during backup restore")
        }
    }

    private fun replace(bytes: ByteArray?, onPublished: () -> Unit) {
        try {
            if (bytes == null) {
                if (!file.delete() && file.exists()) throw IOException("Cannot restore absent local strategy data")
                onPublished()
            } else {
                publishFile(bytes, onPublished)
            }
        } catch (_: IOException) {
            throw IOException("Cannot replace local strategy backup data")
        }
        if (!sameBytes(snapshot(), bytes)) throw IOException("Cannot verify local strategy backup data")
    }

    private fun publishFile(bytes: ByteArray, onPublished: () -> Unit) {
        val temporary = File.createTempFile(".strategy-backup-", ".tmp", file.parentFile)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            // Same-directory rename on Android replaces the previous file in one step.
            if (!temporary.renameTo(file)) throw IOException("Cannot replace local strategy backup data")
            onPublished()
        } finally {
            temporary.delete()
        }
    }

    private fun sameBytes(first: ByteArray?, second: ByteArray?): Boolean =
        if (first == null || second == null) first == null && second == null else first.contentEquals(second)
}
