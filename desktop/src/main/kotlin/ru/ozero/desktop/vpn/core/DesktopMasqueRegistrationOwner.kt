package ru.ozero.desktop.vpn.core

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.engines.masque.MasqueProfile

/** Retains the precise adapter that could not stop its registration child. */
internal class MasqueRegistrationCleanupPending(
    val registrationFailure: Throwable,
    val retryCleanup: () -> Unit,
) : IllegalStateException("MASQUE registration cleanup is incomplete.", registrationFailure)

/** One registration at a time, including exact child and workspace retirement. */
internal class DesktopMasqueRegistrationOwner(private val deleteTree: (Path) -> Unit) {
    private class Flight(val worker: Thread) {
        val completed = CountDownLatch(1)
        var cancellationRequested = false
    }

    private class Pending(val workspace: Path, var retireChild: (() -> Unit)? = null)

    private val flightLock = Any()
    private val cleanupLock = Any()
    private var flight: Flight? = null
    private var closing = false
    private var pending: Pending? = null

    fun register(createWorkspace: () -> Path, operation: (Path) -> MasqueProfile): MasqueProfile {
        val owned = synchronized(flightLock) {
            check(!closing) { "MASQUE registration is shutting down." }
            check(flight == null) { "MASQUE registration is already in progress." }
            Flight(Thread.currentThread()).also { flight = it }
        }
        try {
            retryPendingCleanup()
            checkInterrupted()
            return registerInWorkspace(createWorkspace(), operation)
        } finally {
            synchronized(flightLock) {
                check(flight === owned)
                flight = null
                owned.completed.countDown()
            }
        }
    }

    private fun registerInWorkspace(workspace: Path, operation: (Path) -> MasqueProfile): MasqueProfile {
        val result = runCatching {
            checkInterrupted()
            operation(workspace).also { checkInterrupted() }
        }
        val registrationFailure = result.exceptionOrNull()
        if (registrationFailure is MasqueRegistrationCleanupPending) {
            retain(Pending(workspace, registrationFailure.retryCleanup))
            throw registrationFailure.registrationFailure
        }
        val retirementFailure = runCatching { deleteTree(workspace) }.exceptionOrNull()
        if (retirementFailure != null) {
            retain(Pending(workspace))
            val original = registrationFailure ?: throw retirementFailure
            if (original !== retirementFailure) original.addSuppressed(retirementFailure)
        }
        return result.getOrThrow()
    }

    private fun retain(owner: Pending) = synchronized(cleanupLock) {
        check(pending == null)
        pending = owner
    }

    private fun retryPendingCleanup() = synchronized(cleanupLock) {
        val owner = pending ?: return@synchronized
        owner.retireChild?.invoke()
        owner.retireChild = null
        deleteTree(owner.workspace)
        pending = null
    }

    fun stopAndClose(): Boolean {
        val active = synchronized(flightLock) {
            closing = true
            flight?.also { owner ->
                // Interrupt only while this exact flight is still owned.
                // The IO thread may return to a pool immediately afterward.
                if (!owner.cancellationRequested) {
                    owner.cancellationRequested = true
                    owner.worker.interrupt()
                }
            }
        }
        if (active != null) {
            if (active.worker === Thread.currentThread()) return false
            if (!active.completed.await(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) return false
        }
        retryPendingCleanup()
        return true
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private companion object {
        const val SHUTDOWN_WAIT_SECONDS = 10L
    }
}
