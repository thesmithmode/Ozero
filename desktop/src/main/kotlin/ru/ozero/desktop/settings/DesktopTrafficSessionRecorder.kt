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
    private data class ActiveSession(
        val id: String,
        val engineId: String,
        var lastCheckpointAt: Long,
        var pendingReceivedBytes: Long? = null,
        var pendingSentBytes: Long? = null,
        var persistedReceivedBytes: Long? = null,
        var persistedSentBytes: Long? = null,
    )

    private val sessions = mutableMapOf<String, ActiveSession>()

    @Synchronized
    fun observe(observations: List<DesktopTrafficSessionObservation>, now: Long): Boolean {
        require(now >= 0L) { "Invalid desktop traffic session timestamp" }
        val bySource = observations.associateBy(DesktopTrafficSessionObservation::sourceId)
        validateObservations(observations)
        val engineChanged = replaceChangedEngineSessions(observations, now)
        recordActiveObservations(observations, now)
        val sessionFinished = finishTerminalSessions(bySource, now)
        checkpointSessionsIfDue(now)
        return engineChanged || sessionFinished
    }

    @Synchronized
    fun finishAllSessions(endedAt: Long, failed: Boolean) {
        require(endedAt >= 0L) { "Invalid desktop traffic session timestamp" }
        sessions.values.toList().forEach { session ->
            flushTraffic(session)
            store.finishSession(session.id, endedAt = endedAt, failed = failed)
        }
        sessions.clear()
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

    private fun replaceChangedEngineSessions(
        observations: List<DesktopTrafficSessionObservation>,
        now: Long,
    ): Boolean {
        var changed = false
        observations.forEach { if (replaceChangedEngineSession(it, now)) changed = true }
        return changed
    }

    private fun replaceChangedEngineSession(
        observation: DesktopTrafficSessionObservation,
        now: Long,
    ): Boolean {
        if (observation.phase != DesktopTrafficSessionPhase.ACTIVE) return false
        val existing = sessions[observation.sourceId] ?: return false
        if (existing.engineId == observation.engineId) return false
        flushTraffic(existing)
        store.finishSession(existing.id, endedAt = now)
        sessions.remove(observation.sourceId)
        return true
    }

    private fun recordActiveObservations(observations: List<DesktopTrafficSessionObservation>, now: Long) {
        observations.forEach { recordActiveObservation(it, now) }
    }

    private fun recordActiveObservation(observation: DesktopTrafficSessionObservation, now: Long) {
        if (observation.phase != DesktopTrafficSessionPhase.ACTIVE) return
        val session = sessions.getOrPut(observation.sourceId) {
            ActiveSession(
                id = store.startSession(observation.engineId, now),
                engineId = observation.engineId,
                lastCheckpointAt = now,
            )
        }
        cacheTraffic(session, observation.receivedBytes, observation.sentBytes)
    }

    private fun cacheTraffic(session: ActiveSession, received: Long?, sent: Long?) {
        if (received == null || sent == null) return
        if (received == session.persistedReceivedBytes && sent == session.persistedSentBytes) return
        session.pendingReceivedBytes = received
        session.pendingSentBytes = sent
    }

    private fun finishTerminalSessions(
        observations: Map<String, DesktopTrafficSessionObservation>,
        now: Long,
    ): Boolean {
        var finished = false
        sessions.toMap().forEach { (sourceId, session) ->
            if (finishTerminalSession(sourceId, session, observations[sourceId], now)) finished = true
        }
        return finished
    }

    private fun finishTerminalSession(
        sourceId: String,
        session: ActiveSession,
        observation: DesktopTrafficSessionObservation?,
        now: Long,
    ): Boolean {
        val phase = observation?.phase
        if (phase != DesktopTrafficSessionPhase.STOPPED && phase != DesktopTrafficSessionPhase.FAILED) return false
        flushTraffic(session)
        store.finishSession(session.id, endedAt = now, failed = phase == DesktopTrafficSessionPhase.FAILED)
        sessions.remove(sourceId)
        return true
    }

    private fun checkpointSessionsIfDue(now: Long) {
        if (sessions.values.none { now - it.lastCheckpointAt >= checkpointIntervalMs }) return
        sessions.values.forEach(::flushTraffic)
        store.checkpoint()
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
