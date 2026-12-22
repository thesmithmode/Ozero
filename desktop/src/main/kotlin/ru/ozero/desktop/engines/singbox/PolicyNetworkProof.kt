package ru.ozero.desktop.engines.singbox

import java.util.concurrent.TimeUnit

/** Wall time also advances during system suspend on platforms where nanoTime does not. */
internal data class PolicyTime(val nano: Long, val wallMillis: Long) {
    fun elapsedSince(previous: PolicyTime): Long = maxOf(
        nano - previous.nano,
        TimeUnit.MILLISECONDS.toNanos((wallMillis - previous.wallMillis).coerceAtLeast(0)),
    )

    companion object {
        fun now() = PolicyTime(System.nanoTime(), System.currentTimeMillis())
    }
}

/** Detect long gaps in the existing monitor, including suspend on a stopped monotonic clock. */
internal class PolicyWakeDetector {
    private var previous: PolicyTime? = null

    fun observe(now: PolicyTime): Boolean {
        val last = previous
        previous = now
        return last != null && (now.wallMillis < last.wallMillis || now.elapsedSince(last) >= WAKE_GAP)
    }

    private companion object {
        const val WAKE_GAP = 15_000_000_000L
    }
}

/** Event-driven, bounded traffic revalidation for one policy session. Serialized by the runtime lock. */
internal class PolicyNetworkProof {
    var generation = 0L
        private set
    private var changedAt = PolicyTime(0, 0)
    private var failedAt: PolicyTime? = null
    private var retryDelay = 0L
    private var pending = false
    private var attempts = 0
    private val claims = ArrayDeque<PolicyTime>()

    fun changed(now: PolicyTime) {
        generation++
        changedAt = now
        failedAt = null
        retryDelay = 0
        pending = true
        attempts = 0
    }

    fun claimable(now: PolicyTime): Boolean {
        if (!pending) return false
        if (expired(now) || attempts >= MAX_ATTEMPTS) {
            pending = false
            return false
        }
        while (claims.isNotEmpty() && now.elapsedSince(claims.first()) >= EVIDENCE_TTL) claims.removeFirst()
        return (failedAt?.let { now.elapsedSince(it) >= retryDelay } ?: true) && claims.size < MAX_ATTEMPTS
    }

    fun claim(now: PolicyTime) {
        claims.addLast(now)
        attempts++
    }

    fun current(ticket: Long, now: PolicyTime, requireFresh: Boolean): Boolean =
        ticket == generation && (!requireFresh || !expired(now))

    fun finish(ticket: Long, now: PolicyTime, success: Boolean) {
        if (ticket != generation) return
        if (success || attempts >= MAX_ATTEMPTS || expired(now)) {
            pending = false
        } else {
            failedAt = now
            retryDelay = if (attempts == 1) FIRST_RETRY else SECOND_RETRY
        }
    }

    private fun expired(now: PolicyTime): Boolean =
        now.wallMillis < changedAt.wallMillis || now.elapsedSince(changedAt) >= EVIDENCE_TTL

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val EVIDENCE_TTL = 60_000_000_000L
        const val FIRST_RETRY = 2_000_000_000L
        const val SECOND_RETRY = 5_000_000_000L
    }
}
