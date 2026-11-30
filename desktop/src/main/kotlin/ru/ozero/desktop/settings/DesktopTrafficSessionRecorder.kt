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
)

internal class DesktopTrafficSessionRecorder(
    private val store: DesktopTrafficStatsStore,
    private val checkpointIntervalMs: Long = 15_000L,
) {
    private data class ActiveSession(
        val id: String,
        var lastCheckpointAt: Long,
    )

    private val sessions = mutableMapOf<String, ActiveSession>()

    @Synchronized
    fun observe(observations: List<DesktopTrafficSessionObservation>, now: Long): Boolean {
        require(now >= 0L) { "Invalid desktop traffic session timestamp" }
        val bySource = observations.associateBy(DesktopTrafficSessionObservation::sourceId)
        var finishedSession = false

        sessions.toMap().forEach { (sourceId, session) ->
            val observation = bySource[sourceId] ?: return@forEach
            when (observation.phase) {
                DesktopTrafficSessionPhase.STOPPED,
                DesktopTrafficSessionPhase.FAILED -> {
                    store.finishSession(
                        id = session.id,
                        endedAt = now,
                        failed = observation.phase == DesktopTrafficSessionPhase.FAILED,
                    )
                    sessions.remove(sourceId)
                    finishedSession = true
                }
                DesktopTrafficSessionPhase.STARTING,
                DesktopTrafficSessionPhase.ACTIVE,
                DesktopTrafficSessionPhase.STOPPING -> {
                    if (now - session.lastCheckpointAt >= checkpointIntervalMs) {
                        store.checkpoint()
                        session.lastCheckpointAt = now
                    }
                }
            }
        }

        observations.forEach { observation ->
            if (observation.phase == DesktopTrafficSessionPhase.ACTIVE && observation.sourceId !in sessions) {
                sessions[observation.sourceId] = ActiveSession(
                    id = store.startSession(observation.engineId, now),
                    lastCheckpointAt = now,
                )
            }
        }
        return finishedSession
    }
}
