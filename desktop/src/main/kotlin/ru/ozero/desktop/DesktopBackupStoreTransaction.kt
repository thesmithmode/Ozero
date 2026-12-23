package ru.ozero.desktop

import java.io.IOException
import ru.ozero.desktop.settings.DesktopBackupRollbackException

/** Take the original bytes only when a destination is reached, before a possibly partial write. */
internal class DesktopBackupStoreTransaction private constructor() {
    private class Entry(val original: ByteArray?, val restore: (ByteArray?) -> Unit)

    private val entries = mutableListOf<Entry>()

    fun replace(snapshot: () -> ByteArray?, restore: (ByteArray?) -> Unit, write: () -> Unit) {
        entries += Entry(snapshot(), restore)
        write()
    }

    companion object {
        fun run(block: DesktopBackupStoreTransaction.() -> Unit) {
            val transaction = DesktopBackupStoreTransaction()
            try {
                transaction.block()
            } catch (failure: Exception) {
                val rollbackFailures = transaction.entries.asReversed().mapNotNull { entry ->
                    runCatching { entry.restore(entry.original) }.exceptionOrNull()
                }
                if (rollbackFailures.isNotEmpty()) {
                    rollbackFailures.forEach(failure::addSuppressed)
                    throw DesktopBackupRollbackException(failure, rollbackFailures.size)
                }
                throw DesktopBackupStoreWriteException(failure)
            } finally {
                transaction.entries.forEach { it.original?.fill(0) }
            }
        }
    }
}

internal class DesktopBackupStoreWriteException(cause: Exception) :
    IOException("Could not write backup settings", cause)
