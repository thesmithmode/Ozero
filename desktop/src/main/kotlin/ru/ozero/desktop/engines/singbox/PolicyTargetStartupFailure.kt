package ru.ozero.desktop.engines.singbox

/** Transfers only failed startup resources to the policy runtime for explicit Stop/retry. */
internal class PolicyTargetStartupFailure(
    val primaryFailure: Throwable,
    val pendingCleanup: AutoCloseable,
) : IllegalStateException("Policy target startup cleanup remains pending", primaryFailure)

/** A reserved primary can be cancelled before its factory runs. */
internal class UnstartedPolicyProxyOwner(owner: AutoCloseable?) : AutoCloseable {
    private var remaining = owner

    @Synchronized
    fun transfer() {
        remaining = null
    }

    @Synchronized
    override fun close() {
        remaining?.close()
        remaining = null
    }
}

/** Resources that have already closed successfully must not be closed again. */
private class RetainedPolicyStartupResources(resources: List<AutoCloseable>) : AutoCloseable {
    private var remaining = resources

    @Synchronized
    fun attemptCleanup(): List<Throwable> {
        val failedResources = mutableListOf<AutoCloseable>()
        val failures = mutableListOf<Throwable>()
        for (resource in remaining) {
            try {
                resource.close()
            } catch (error: Throwable) {
                failedResources += resource
                failures += error
            }
        }
        remaining = failedResources
        return failures
    }

    override fun close() {
        val failures = attemptCleanup()
        val first = failures.firstOrNull() ?: return
        failures.drop(1).forEach { addSuppressedFailure(first, it) }
        throw first
    }
}

/** Preserve the original startup diagnostic, plus ownership if rollback did not finish. */
internal fun failPolicyTargetStartup(failure: Throwable, resources: List<AutoCloseable>): Nothing {
    val retained = RetainedPolicyStartupResources(resources)
    val cleanupFailures = retained.attemptCleanup()
    cleanupFailures.forEach { addSuppressedFailure(failure, it) }
    if (cleanupFailures.isNotEmpty()) throw PolicyTargetStartupFailure(failure, retained)
    throw failure
}
