package ru.ozero.desktop.engines.singbox

internal fun policyRevisionProof(targets: List<PolicyTunTarget>, engineId: String?): PolicyRevisionProof {
    val revisions = targets.mapNotNull { target -> target.revisionReader()?.let { target.engineId to it } }
    return PolicyRevisionProof(revisions.map { it.second }, revisions.all { it.first.equals(engineId, ignoreCase = true) })
}

/** Local evidence for one policy session. Access is serialized by the runtime lock. */
internal class PolicyRevisionProof(
    private val readers: List<() -> String?>,
    val coversAll: Boolean,
) {
    private var captured: List<String?>? = null
    private val recheckTimes = ArrayDeque<Long>()
    var started = false

    private fun revisions(): List<String?> = readers.map { read -> runCatching { read() }.getOrNull() }

    fun capture() {
        captured = revisions()
    }

    fun matches(): Boolean {
        val revision = revisions()
        if (revision.any { it == null }) {
            captured = null
            return false
        }
        return revision == captured
    }

    fun startupCurrent(): Boolean = coversAll && (readers.isEmpty() || matches())

    fun hasReaders(): Boolean = readers.isNotEmpty()

    fun claimable(now: Long): Boolean {
        if (!coversAll || !started || readers.isEmpty()) return false
        val revision = revisions()
        if (revision.any { it == null }) {
            captured = null
            return false
        }
        if (revision == captured) return false
        while (recheckTimes.isNotEmpty() && now - recheckTimes.first() >= RECHECK_WINDOW_NANOS) {
            recheckTimes.removeFirst()
        }
        return recheckTimes.size < MAX_RECHECKS_PER_WINDOW
    }

    fun claim(now: Long) {
        recheckTimes.addLast(now)
    }

    private companion object {
        const val MAX_RECHECKS_PER_WINDOW = 3
        const val RECHECK_WINDOW_NANOS = 60_000_000_000L
    }
}
