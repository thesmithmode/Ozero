package ru.ozero.desktop.settings

internal enum class DesktopTrafficSessionPhase {
    STARTING,
    ACTIVE,
    STOPPING,
    STOPPED,
    FAILED,
}

internal data class DesktopTrafficSessionObservation(
    val sourceId: String,
    val engineId: String,
    val phase: DesktopTrafficSessionPhase,
    val receivedBytes: Long? = null,
    val sentBytes: Long? = null,
)

internal class DesktopTrafficSessionRecorder(
    private val store: DesktopTrafficStatsStore,
    private val checkpointIntervalMs: Long = 15_000L,
) {
    private data class SessionEnd(val at: Long, val failed: Boolean, val elapsedAt: Long?)

    private data class ActiveSession(
        val id: String,
        val engineId: String,
        var lastCheckpointAt: Long,
        var pendingReceivedBytes: Long? = null,
        var pendingSentBytes: Long? = null,
        var persistedReceivedBytes: Long? = null,
        var persistedSentBytes: Long? = null,
        var end: SessionEnd? = null,
    )

    private val sessions = mutableMapOf<String, ActiveSession>()

    @Synchronized
    fun observe(
        observations: List<DesktopTrafficSessionObservation>,
        now: Long,
        elapsedNow: Long? = null,
    ): Boolean {
        require(now >= 0L) { "Invalid desktop traffic session timestamp" }
        validateObservations(observations)
        observations.forEach { observeExistingSession(it, now, elapsedNow) }
        val finished = finishPendingSessions()
        startNewSessions(observations, now, elapsedNow)
        checkpointSessionsIfDue(now)
        return finished
    }

    @Synchronized
    fun finishAllSessions(endedAt: Long, failed: Boolean, elapsedEndedAt: Long? = null) {
        require(endedAt >= 0L) { "Invalid desktop traffic session timestamp" }
        sessions.values.forEach { if (it.end == null) it.end = SessionEnd(endedAt, failed, elapsedEndedAt) }
        finishPendingSessions()
    }

    private fun validateObservations(observations: List<DesktopTrafficSessionObservation>) {
        observations.forEach(::validateObservation)
    }

    private fun validateObservation(observation: DesktopTrafficSessionObservation) {
        require((observation.receivedBytes == null) == (observation.sentBytes == null)) {
            "Both traffic counters must be present together"
        }
        require(observation.receivedBytes == null || observation.receivedBytes >= 0L) {
            "Received traffic counter must be nonnegative"
        }
        require(observation.sentBytes == null || observation.sentBytes >= 0L) {
            "Sent traffic counter must be nonnegative"
        }
    }

    // Latch the observed boundary before any disk write. A reconnect of the same engine
    // must not overwrite the old counters, failure status, or disconnection time on retry.
    private fun observeExistingSession(observation: DesktopTrafficSessionObservation, now: Long, elapsedNow: Long?) {
        val session = sessions[observation.sourceId] ?: return
        if (session.end != null) return
        val phase = observation.phase
        val replaced = phase == DesktopTrafficSessionPhase.ACTIVE && session.engineId != observation.engineId
        if (replaced || phase == DesktopTrafficSessionPhase.STOPPED || phase == DesktopTrafficSessionPhase.FAILED) {
            session.end = SessionEnd(now, phase == DesktopTrafficSessionPhase.FAILED, elapsedNow)
        } else if (phase == DesktopTrafficSessionPhase.ACTIVE) {
            cacheTraffic(session, observation.receivedBytes, observation.sentBytes)
        }
    }

    private fun finishPendingSessions(): Boolean {
        var finished = false
        val iterator = sessions.values.iterator()
        while (iterator.hasNext()) {
            val session = iterator.next()
            val end = session.end ?: continue
            flushTraffic(session)
            store.finishSession(session.id, endedAt = end.at, failed = end.failed, elapsedEndedAt = end.elapsedAt)
            iterator.remove()
            finished = true
        }
        return finished
    }

    private fun startNewSessions(observations: List<DesktopTrafficSessionObservation>, now: Long, elapsedNow: Long?) {
        observations.forEach { startNewSession(it, now, elapsedNow) }
    }

    private fun startNewSession(observation: DesktopTrafficSessionObservation, now: Long, elapsedNow: Long?) {
        if (observation.phase != DesktopTrafficSessionPhase.ACTIVE || observation.sourceId in sessions) return
        val session = ActiveSession(
            id = store.startSession(observation.engineId, now, elapsedStartedAt = elapsedNow),
            engineId = observation.engineId,
            lastCheckpointAt = now,
        )
        sessions[observation.sourceId] = session
        cacheTraffic(session, observation.receivedBytes, observation.sentBytes)
    }

    private fun cacheTraffic(session: ActiveSession, received: Long?, sent: Long?) {
        if (received == null || sent == null) return
        if (received == session.persistedReceivedBytes && sent == session.persistedSentBytes) return
        session.pendingReceivedBytes = received
        session.pendingSentBytes = sent
    }

    private fun checkpointSessionsIfDue(now: Long) {
        if (sessions.values.none { now - it.lastCheckpointAt >= checkpointIntervalMs }) return
        // flushTraffic persists changed counters. Rewriting the entire history again also writes on idle ticks.
        sessions.values.forEach(::flushTraffic)
        sessions.values.forEach { it.lastCheckpointAt = now }
    }

    private fun flushTraffic(session: ActiveSession) {
        val received = session.pendingReceivedBytes ?: return
        val sent = session.pendingSentBytes ?: return
        store.updateTraffic(session.id, received, sent)
        session.persistedReceivedBytes = received
        session.persistedSentBytes = sent
        session.pendingReceivedBytes = null
        session.pendingSentBytes = null
    }
}
