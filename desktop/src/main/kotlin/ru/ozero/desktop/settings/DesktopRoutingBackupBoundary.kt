package ru.ozero.desktop.settings

import java.io.IOException
import ru.ozero.shared.routingui.RoutingConfig

/** Rule-set refreshes may only observe a whole committed routing generation, not a WAL intermediate. */
internal class DesktopRoutingBackupBoundary(private val store: DesktopRoutingPolicyStore) {
    private var recoveryRequired = false

    fun <T> restore(block: () -> T): T = synchronized(store) {
        if (recoveryRequired) throw DesktopBackupRollbackException(IOException("Pending backup recovery"), 1)
        try {
            block()
        } catch (failure: DesktopBackupRollbackException) {
            recoveryRequired = true
            throw failure
        }
    }

    /** This wait is on the IO refresh worker, never a network operation while the transaction lock is held. */
    fun committedConfig(): RoutingConfig? = synchronized(store) {
        if (recoveryRequired) null else store.loadConfig()
    }
}
