package ru.ozero.desktop

import java.io.IOException
import ru.ozero.desktop.settings.DesktopBackupRollbackException

/** Take the original bytes only when a destination is reached, before a possibly partial write. */
internal class DesktopBackupStoreTransaction private constructor(private val journal: DesktopBackupRecoveryJournal?) {
    private class Entry(val key: DesktopBackupStoreKey?, val original: ByteArray?, val restore: (ByteArray?) -> Unit)

    private val entries = mutableListOf<Entry>()

    fun replace(snapshot: () -> ByteArray?, restore: (ByteArray?) -> Unit, write: () -> Unit) =
        replaceInternal(null, snapshot, restore, write)

    fun replace(
        key: DesktopBackupStoreKey,
        snapshot: () -> ByteArray?,
        restore: (ByteArray?) -> Unit,
        write: () -> Unit,
    ) =
        replaceInternal(key, snapshot, restore, write)

    private fun replaceInternal(
        key: DesktopBackupStoreKey?,
        snapshot: () -> ByteArray?,
        restore: (ByteArray?) -> Unit,
        write: () -> Unit,
    ) {
        val entry = Entry(key, snapshot(), restore)
        entries += entry
        journal?.record(entries.map { DesktopBackupRecoveryJournal.Snapshot(checkNotNull(it.key), it.original) })
        write()
    }

    private fun rollbackAndThrow(failure: Exception): Nothing {
        val rollbackFailures = entries.asReversed().mapNotNull { entry ->
            runCatching { entry.restore(entry.original) }.exceptionOrNull()
        }
        if (rollbackFailures.isNotEmpty()) {
            rollbackFailures.forEach(failure::addSuppressed)
            throw DesktopBackupRollbackException(failure, rollbackFailures.size)
        }
        if (entries.isNotEmpty()) {
            try {
                journal?.clear()
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
                throw DesktopBackupRollbackException(failure, 1)
            }
        }
        throw DesktopBackupStoreWriteException(failure)
    }

    companion object {
        fun run(block: DesktopBackupStoreTransaction.() -> Unit) = runTransaction(null, block)

        fun runDurable(
            journal: DesktopBackupRecoveryJournal = DesktopBackupRecoveryJournal(),
            block: DesktopBackupStoreTransaction.() -> Unit,
        ) = runTransaction(journal, block)

        private fun beginJournal(journal: DesktopBackupRecoveryJournal?) {
            try {
                journal?.begin()
            } catch (failure: Exception) {
                throw DesktopBackupRollbackException(failure, 1)
            }
        }

        private fun runTransaction(
            journal: DesktopBackupRecoveryJournal?,
            block: DesktopBackupStoreTransaction.() -> Unit,
        ) {
            val transaction = DesktopBackupStoreTransaction(journal)
            beginJournal(journal)
            try {
                transaction.block()
                journal?.clear()
            } catch (failure: Exception) {
                transaction.rollbackAndThrow(failure)
            } finally {
                transaction.entries.forEach { it.original?.fill(0) }
            }
        }
    }
}

internal class DesktopBackupStoreWriteException(cause: Exception) :
    IOException("Could not write backup settings", cause)
