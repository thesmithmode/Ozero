package ru.ozero.desktop.vpn.windows

internal interface WindowsPreparedScopedPermit : AutoCloseable {
    fun install()
}

internal class WindowsScopedFlowLeaseRegistry<Flow, Resource : AutoCloseable>(
    private val resourceFactory: () -> Resource,
    private val installResource: (Resource, Flow) -> Unit,
    private val pendingCleanupFailureMessage: String,
) {
    private val activeLeases = mutableMapOf<Flow, AutoCloseable>()
    private val pendingResourceCleanup = mutableSetOf<Resource>()

    @Synchronized
    fun acquire(flow: Flow, validate: (Flow) -> Unit = {}): AutoCloseable {
        closePendingResources()
        validate(flow)
        check(flow !in activeLeases) { "This scoped socket tuple already has a live WFP lease" }
        val resource = resourceFactory()
        try {
            installResource(resource, flow)
        } catch (failure: Throwable) {
            try {
                resource.close()
            } catch (cleanupFailure: Throwable) {
                pendingResourceCleanup += resource
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
        return ResourceLease(resource) {
            synchronized(this) { activeLeases.remove(flow) }
        }.also { activeLeases[flow] = it }
    }

    /** Retains ownership before installation so a partially installed filter is always releasable. */
    @Synchronized
    fun prepare(flow: Flow, validate: (Flow) -> Unit = {}): PreparedLease {
        closePendingResources()
        validate(flow)
        check(flow !in activeLeases) { "This scoped socket tuple already has a live WFP lease" }
        val resource = resourceFactory()
        return PreparedLease(resource, flow) {
            synchronized(this) { activeLeases.remove(flow) }
        }.also { activeLeases[flow] = it }
    }

    @Synchronized
    fun closePendingResources() {
        val failures = mutableListOf<Throwable>()
        pendingResourceCleanup.toList().forEach { resource ->
            try {
                resource.close()
                pendingResourceCleanup.remove(resource)
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        if (failures.isNotEmpty()) {
            throw WindowsEgressGuardException(
                pendingCleanupFailureMessage,
                failures.first().also { first -> failures.drop(1).forEach(first::addSuppressed) },
            )
        }
    }

    @Synchronized
    fun requireNoLiveLeases() {
        check(activeLeases.isEmpty()) { "Windows WFP guard cannot close while scoped socket flows are active" }
    }

    internal inner class PreparedLease(
        private val resource: Resource,
        private val flow: Flow,
        private val onClose: () -> Unit,
    ) : WindowsPreparedScopedPermit {
        private var attempted = false
        private var closed = false

        @Synchronized
        override fun install() {
            check(!closed && !attempted) { "A prepared WFP lease can be installed only once" }
            attempted = true
            installResource(resource, flow)
        }

        @Synchronized
        override fun close() {
            if (closed) return
            resource.close()
            closed = true
            onClose()
        }
    }

    private inner class ResourceLease(
        private val resource: Resource,
        private val onClose: () -> Unit,
    ) : AutoCloseable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            resource.close()
            closed = true
            onClose()
        }
    }
}
