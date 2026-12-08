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
        var finishedSession = false

        observations.forEach { observation ->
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

        observations.forEach { observation ->
            val existing = sessions[observation.sourceId] ?: return@forEach
            if (observation.phase == DesktopTrafficSessionPhase.ACTIVE && existing.engineId != observation.engineId) {
                flushTraffic(existing)
                store.finishSession(existing.id, endedAt = now)
                sessions.remove(observation.sourceId)
                finishedSession = true
            }
        }

        observations.forEach { observation ->
            if (observation.phase == DesktopTrafficSessionPhase.ACTIVE && observation.sourceId !in sessions) {
                sessions[observation.sourceId] = ActiveSession(
                    id = store.startSession(observation.engineId, now),
                    engineId = observation.engineId,
                    lastCheckpointAt = now,
                )
            }
            val session = sessions[observation.sourceId]
            if (observation.phase == DesktopTrafficSessionPhase.ACTIVE && session != null) {
                val received = observation.receivedBytes
                val sent = observation.sentBytes
                if (received != null && sent != null) {
                    if (received != session.persistedReceivedBytes || sent != session.persistedSentBytes) {
                        session.pendingReceivedBytes = received
                        session.pendingSentBytes = sent
                    }
                }
            }
        }

        sessions.toMap().forEach { (sourceId, session) ->
            when (bySource[sourceId]?.phase) {
                DesktopTrafficSessionPhase.STOPPED,
                DesktopTrafficSessionPhase.FAILED -> {
                    flushTraffic(session)
                    store.finishSession(
                        id = session.id,
                        endedAt = now,
                        failed = bySource[sourceId]?.phase == DesktopTrafficSessionPhase.FAILED,
                    )
                    sessions.remove(sourceId)
                    finishedSession = true
                }
                DesktopTrafficSessionPhase.STARTING,
                DesktopTrafficSessionPhase.ACTIVE,
                DesktopTrafficSessionPhase.STOPPING,
                null -> Unit
            }
        }

        val checkpointDue = sessions.values.any { now - it.lastCheckpointAt >= checkpointIntervalMs }
        if (checkpointDue) {
            sessions.values.forEach(::flushTraffic)
            store.checkpoint()
            sessions.values.forEach { it.lastCheckpointAt = now }
        }
        return finishedSession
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
