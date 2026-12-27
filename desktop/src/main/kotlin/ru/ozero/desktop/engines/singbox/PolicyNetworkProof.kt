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

internal enum class PolicyNetworkRecovery { NONE, RECOVERING, EXHAUSTED }

/** Event-driven, bounded traffic revalidation for one policy session. Serialized by the runtime lock. */
internal class PolicyNetworkProof {
    var generation = 0L
        private set
    private var changedAt = PolicyTime(0, 0)
    private var failedAt: PolicyTime? = null
    private var retryDelay = 0L
    private var pending = false
    private var succeeded = false
    private var attempts = 0
    private val claims = ArrayDeque<PolicyTime>()

    fun changed(now: PolicyTime) {
        generation++
        changedAt = now
        failedAt = null
        retryDelay = 0
        pending = true
        succeeded = false
        attempts = 0
    }

    fun claimable(now: PolicyTime): Boolean {
        if (!pending) return false
        if (expired(now) || attempts >= MAX_ATTEMPTS) {
            pending = false
            return false
        }
        return (failedAt?.let { now.elapsedSince(it) >= retryDelay } ?: true) && hasCapacity(now)
    }

    fun hasCapacity(now: PolicyTime): Boolean {
        while (claims.isNotEmpty() && now.elapsedSince(claims.first()) >= EVIDENCE_TTL) claims.removeFirst()
        return claims.size < MAX_ATTEMPTS
    }

    fun claim(now: PolicyTime) {
        claims.addLast(now)
        attempts++
    }

    fun current(ticket: Long, now: PolicyTime, requireFresh: Boolean): Boolean =
        ticket == generation && (!requireFresh || !expired(now))

    fun finish(ticket: Long, now: PolicyTime, success: Boolean) {
        if (ticket != generation) return
        succeeded = success && !expired(now)
        if (success || attempts >= MAX_ATTEMPTS || expired(now)) {
            pending = false
        } else {
            failedAt = now
            retryDelay = if (attempts == 1) FIRST_RETRY else SECOND_RETRY
        }
    }

    fun recovery(now: PolicyTime): PolicyNetworkRecovery = when {
        generation == 0L || succeeded -> PolicyNetworkRecovery.NONE
        pending && !expired(now) -> PolicyNetworkRecovery.RECOVERING
        else -> PolicyNetworkRecovery.EXHAUSTED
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

/** Three attempts per failure episode, rearmed only by continuously observed verified traffic. */
internal class PolicyClassifierRecoveryBudget {
    var inFlight = false
        private set
    private var attempts = 0
    private var lastAttempt: PolicyTime? = null
    private var healthySince: Long? = null
    private var lastHealthyObservation: Long? = null

    fun observeHealthy(nowNanos: Long, healthy: Boolean) {
        if (!healthy || inFlight) {
            invalidateHealth()
            return
        }
        val previous = lastHealthyObservation
        if (previous == null || nowNanos - previous !in 0..MAX_OBSERVATION_GAP) {
            healthySince = nowNanos
        }
        lastHealthyObservation = nowNanos
        val since = checkNotNull(healthySince)
        // Monotonic ticks, not a wall-clock jump or merely a READY process,
        // establish a genuinely separate, stable recovery episode.
        if (attempts > 0 && nowNanos - since >= STABLE_ACTIVE) {
            attempts = 0
            lastAttempt = null
        }
    }

    fun invalidateHealth() {
        healthySince = null
        lastHealthyObservation = null
    }

    fun claim(now: PolicyTime): Boolean {
        invalidateHealth()
        if (inFlight || attempts >= MAX_ATTEMPTS) return false
        val delay = if (attempts == 1) FIRST_DELAY else SECOND_DELAY
        if (lastAttempt?.let { now.elapsedSince(it) < delay } == true) return false
        attempts++
        inFlight = true
        return true
    }

    fun finish(now: PolicyTime) {
        inFlight = false
        lastAttempt = now
    }

    fun reset() {
        attempts = 0
        inFlight = false
        lastAttempt = null
        invalidateHealth()
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val FIRST_DELAY = 2_000_000_000L
        const val SECOND_DELAY = 5_000_000_000L
        const val STABLE_ACTIVE = 60_000_000_000L
        const val MAX_OBSERVATION_GAP = 15_000_000_000L
    }
}
