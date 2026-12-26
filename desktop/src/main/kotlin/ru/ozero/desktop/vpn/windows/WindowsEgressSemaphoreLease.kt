package ru.ozero.desktop.vpn.windows

/** Owns the process-wide Windows guard semaphore handle and its single release attempt. */
internal open class WindowsEgressSemaphoreLease(
    private val releaseSemaphore: () -> Int,
    private val closeHandle: () -> Int,
) : WindowsGuardSemaphore {
    private enum class ReleaseState { NOT_ATTEMPTED, RELEASED, FAILED }

    private var releaseState = ReleaseState.NOT_ATTEMPTED
    private var closed = false

    override val isClosed: Boolean
        @Synchronized get() = closed

    @Synchronized
    override fun close() {
        if (closed) return
        if (releaseState == ReleaseState.NOT_ATTEMPTED) {
            // Mark before native code so retrying cannot increment the shared semaphore twice.
            releaseState = ReleaseState.FAILED
            if (releaseSemaphore() != 0) {
                releaseState = ReleaseState.RELEASED
            } else {
                val failure = WindowsEgressGuardException(
                    "ReleaseSemaphore failed while releasing the WFP guard lease",
                )
                try {
                    closeSemaphoreHandle()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                }
                throw failure
            }
        }
        closeSemaphoreHandle()
    }

    private fun closeSemaphoreHandle() {
        if (closeHandle() == 0) {
            throw WindowsEgressGuardException("CloseHandle failed while releasing the WFP guard lease")
        }
        closed = true
    }
}
