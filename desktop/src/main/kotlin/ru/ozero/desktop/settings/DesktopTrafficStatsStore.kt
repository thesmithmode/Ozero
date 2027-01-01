package ru.ozero.desktop.settings

import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.charset.CodingErrorAction
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class DesktopTrafficHistoryRead(val sessions: List<DesktopTrafficSession>, val revision: Long)

/** One pending WARP boundary, serialized with every mutation of its owning store. */
internal class DesktopWarpTerminal(private val store: DesktopTrafficStatsStore) {
    private data class Finish(val id: String, val endedAt: Long, val failed: Boolean, val elapsedEndedAt: Long?)

    private var pending: Finish? = null

    fun remember(id: String, endedAt: Long, failed: Boolean, elapsedEndedAt: Long? = null) = synchronized(store) {
        check(pending == null) { "A WARP session already awaits finalization" }
        pending = Finish(id, endedAt, failed, elapsedEndedAt)
    }

    fun flush() = synchronized(store) {
        val finish = pending ?: return@synchronized
        store.finishSession(finish.id, finish.endedAt, finish.failed, finish.elapsedEndedAt)
        pending = null
    }
}

internal class DesktopTrafficStatsStore(
    private val file: Path = DesktopPaths.current.trafficHistory(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal val warpTerminal = DesktopWarpTerminal(this)

    private val trafficSessionRecorder by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DesktopTrafficSessionRecorder(this)
    }

    private val normalizedFile = file.toAbsolutePath().normalize()
    private var sessions: MutableList<DesktopTrafficSession>? = null
    private var historyReadRevision = 0L
    private var recoveryChecked = false
    private val interruptedSessionIds = mutableSetOf<String>()
    private val measuredRuns = DesktopMeasuredTrafficRuns()

    internal fun sessionRecorder(): DesktopTrafficSessionRecorder = trafficSessionRecorder

    @Synchronized
    fun load(): List<DesktopTrafficSession> {
        val current = ensureLoaded()
        if (recoveryChecked) return current.toList()
        recoveryChecked = true
        val before = current.toList()
        var recovered = false
        val timestamp = now()
        current.indices.forEach { index ->
            val session = current[index]
            if (session.status == DesktopSessionStatus.RUNNING && session.id in interruptedSessionIds) {
                current[index] = session.copy(
                    endedAt = timestamp.coerceAtLeast(session.startedAt),
                    durationMs = (timestamp - session.startedAt).coerceAtLeast(0L),
                    status = DesktopSessionStatus.FAILED,
                )
                recovered = true
            }
        }
        if (recovered) {
            try {
                persistOrRestore(current, before)
            } catch (failure: Exception) {
                recoveryChecked = false
                throw failure
            }
        }
        interruptedSessionIds.clear()
        return current.toList()
    }

    /** Stamp the actual snapshot while it still owns the same monitor as every mutation. */
    @Synchronized
    fun loadForPublication(): DesktopTrafficHistoryRead = DesktopTrafficHistoryRead(load(), ++historyReadRevision)

    @Synchronized
    fun startSession(engineId: String, startedAt: Long = now(), elapsedStartedAt: Long? = null): String {
        require(ENGINE_ID.matches(engineId)) { "Invalid desktop traffic engine id" }
        require(startedAt >= 0L) { "Invalid desktop traffic session timestamp" }
        val current = ensureLoaded()
        if (current.size >= MAX_SESSIONS && current.none { it.status != DesktopSessionStatus.RUNNING }) {
            throw IOException("Desktop traffic history exceeds its entry limit")
        }
        val before = current.toList()
        val id = UUID.randomUUID().toString()
        current += DesktopTrafficSession(
            id = id,
            engineId = engineId,
            startedAt = startedAt,
            endedAt = null,
            rxBytes = null,
            txBytes = null,
            durationMs = 0L,
            status = DesktopSessionStatus.RUNNING,
        )
        trimSessions(current)
        persistOrRestore(current, before)
        measuredRuns.started(id, elapsedStartedAt)
        return id
    }

    @Synchronized
    fun updateTraffic(id: String, rxBytes: Long, txBytes: Long, persistNow: Boolean = true) {
        require(rxBytes >= 0L && txBytes >= 0L) { "Traffic counters must be nonnegative" }
        val current = ensureLoaded()
        val index = current.indexOfFirst { it.id == id && it.status == DesktopSessionStatus.RUNNING }
        if (index < 0) return
        val session = current[index]
        val updated = session.copy(
            rxBytes = maxOf(session.rxBytes ?: 0L, rxBytes),
            txBytes = maxOf(session.txBytes ?: 0L, txBytes),
        )
        if (updated == session) return
        if (!persistNow) {
            // High-frequency samples are flushed by the next checkpoint or session finalization.
            current[index] = updated
            return
        }
        val before = current.toList()
        current[index] = updated
        persistOrRestore(current, before)
    }

    @Synchronized
    fun checkpoint() = persist(ensureLoaded())

    @Synchronized
    fun finishSession(id: String, endedAt: Long = now(), failed: Boolean = false, elapsedEndedAt: Long? = null) {
        val current = ensureLoaded()
        val index = current.indexOfFirst { it.id == id && it.status == DesktopSessionStatus.RUNNING }
        if (index < 0) return
        val before = current.toList()
        val session = current[index]
        val terminal = measuredRuns.terminal(id, DesktopTrafficFinish(endedAt, failed, elapsedEndedAt))
        current[index] = measuredRuns.completedSession(session, terminal)
        persistOrRestore(current, before)
        measuredRuns.finished(id)
    }

    @Synchronized
    fun finishRunningSessions(endedAt: Long = now(), failed: Boolean = false, elapsedEndedAt: Long? = null) {
        require(endedAt >= 0L) { "Invalid desktop traffic session timestamp" }
        val observed = DesktopTrafficFinish(endedAt, failed, elapsedEndedAt)
        measuredRuns.rememberShutdown(observed)
        // Retry an already known boundary before assigning a shutdown time to other running rows.
        warpTerminal.flush()
        val current = ensureLoaded()
        val before = current.toList()
        var changed = false
        current.indices.forEach { index ->
            val session = current[index]
            if (session.status == DesktopSessionStatus.RUNNING) {
                val terminal = measuredRuns.shutdownTerminal(session.id, observed)
                current[index] = measuredRuns.completedSession(session, terminal)
                changed = true
            }
        }
        if (changed) {
            persistOrRestore(current, before)
            before.filter { it.status == DesktopSessionStatus.RUNNING }.forEach { measuredRuns.finished(it.id) }
        }
    }

    internal fun finishOnShutdown(
        failed: Boolean,
        endedAt: Long = now(),
        elapsedEndedAt: Long = DesktopTrafficElapsedClock.now(),
    ) {
        require(endedAt >= 0L) { "Invalid desktop traffic session timestamp" }
        synchronized(this) { measuredRuns.rememberShutdown(DesktopTrafficFinish(endedAt, failed, elapsedEndedAt)) }
        sessionRecorder().finishAllSessions(endedAt, failed, elapsedEndedAt)
        finishRunningSessions(endedAt, failed, elapsedEndedAt)
    }

    @Synchronized
    fun deleteSession(id: String) {
        val current = ensureLoaded()
        val before = current.toList()
        if (current.removeAll { it.id == id && it.status != DesktopSessionStatus.RUNNING }) {
            persistOrRestore(current, before)
        }
    }

    @Synchronized
    fun clearCompleted() {
        val current = ensureLoaded()
        val before = current.toList()
        if (current.removeAll { it.status != DesktopSessionStatus.RUNNING }) persistOrRestore(current, before)
    }

    private fun persistOrRestore(current: MutableList<DesktopTrafficSession>, previous: List<DesktopTrafficSession>) {
        try {
            persist(current)
        } catch (failure: Exception) {
            current.clear()
            current.addAll(previous)
            throw failure
        }
    }

    private fun ensureLoaded(): MutableList<DesktopTrafficSession> {
        sessions?.let { return it }
        if (Files.notExists(normalizedFile, LinkOption.NOFOLLOW_LINKS)) {
            return mutableListOf<DesktopTrafficSession>().also { sessions = it }
        }
        if (!Files.isRegularFile(normalizedFile, LinkOption.NOFOLLOW_LINKS) ||
            Files.size(normalizedFile) !in 1L..MAX_FILE_BYTES
        ) {
            throw IOException("Desktop traffic history file is invalid")
        }
        val root = try {
            val bytes = Files.newInputStream(normalizedFile).use { it.readNBytes((MAX_FILE_BYTES + 1L).toInt()) }
            if (bytes.size.toLong() >
                MAX_FILE_BYTES
            ) {
                throw IOException("Desktop traffic history exceeds its size limit")
            }
            val decoded = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
            JSONObject(decoded)
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Traffic history", "Decode traffic history", failure)
            throw IOException("Desktop traffic history file is malformed")
        }
        if (root.optInt("version", -1) != FILE_VERSION) {
            throw IOException("Desktop traffic history version is unsupported")
        }
        val array = root.optJSONArray("sessions") ?: throw IOException("Desktop traffic history is malformed")
        if (array.length() > MAX_SESSIONS) throw IOException("Desktop traffic history exceeds its entry limit")
        val parsed = ArrayList<DesktopTrafficSession>(array.length())
        repeat(array.length()) { index ->
            parsed +=
                parseSession(array.optJSONObject(index) ?: throw IOException("Desktop traffic session is malformed"))
        }
        if (parsed.map { it.id }.distinct().size !=
            parsed.size
        ) {
            throw IOException("Desktop traffic history has duplicate entries")
        }
        interruptedSessionIds += parsed.filter { it.status == DesktopSessionStatus.RUNNING }.map { it.id }
        return parsed.also { sessions = it }
    }

    private fun parseSession(value: JSONObject): DesktopTrafficSession {
        val id = value.optString("id", "")
        val engineId = value.optString("engineId", "")
        val startedAt =
            value.longOrNull("startedAt") ?: throw IOException("Desktop traffic session timestamp is invalid")
        val endedAt = value.optionalLong("endedAt")
        val rx = value.optionalLong("rxBytes")
        val tx = value.optionalLong("txBytes")
        val duration =
            value.longOrNull("durationMs") ?: throw IOException("Desktop traffic session duration is invalid")
        val status = runCatching { DesktopSessionStatus.valueOf(value.optString("status")) }
            .getOrElse { throw IOException("Desktop traffic session state is invalid") }
        if (!SESSION_ID.matches(id) ||
            !ENGINE_ID.matches(engineId) ||
            startedAt < 0L ||
            endedAt?.let { it < startedAt } == true ||
            duration < 0L ||
            (rx == null) != (tx == null) ||
            rx?.let { it < 0L } == true ||
            tx?.let { it < 0L } == true ||
            (status == DesktopSessionStatus.RUNNING) != (endedAt == null) ||
            (status == DesktopSessionStatus.RUNNING && duration != 0L) ||
            runCatching { UUID.fromString(id).toString() != id }.getOrDefault(true)
        ) {
            throw IOException("Desktop traffic session data is invalid")
        }
        return DesktopTrafficSession(id, engineId, startedAt, endedAt, rx, tx, duration, status)
    }

    private fun JSONObject.longOrNull(key: String): Long? = optionalLong(key)

    private fun JSONObject.optionalLong(key: String): Long? {
        if (!has(key)) throw IOException("Desktop traffic history number is missing")
        val value = opt(key)
        if (value == null || value == JSONObject.NULL) return null
        if (value !is Number) throw IOException("Desktop traffic history number is invalid")
        return try {
            BigDecimal(value.toString()).longValueExact()
        } catch (_: ArithmeticException) {
            throw IOException("Desktop traffic history number is invalid")
        } catch (_: NumberFormatException) {
            throw IOException("Desktop traffic history number is invalid")
        }
    }

    private fun trimSessions(values: MutableList<DesktopTrafficSession>) {
        while (values.size > MAX_SESSIONS) {
            val removable = values.indexOfFirst { it.status != DesktopSessionStatus.RUNNING }
            if (removable < 0) break
            values.removeAt(removable)
        }
    }

    private fun persist(values: List<DesktopTrafficSession>) {
        val parent = normalizedFile.parent ?: throw IOException("Desktop traffic history has no parent directory")
        Files.createDirectories(parent)
        DesktopPrivateFiles.restrictDirectory(parent)
        validateTarget(normalizedFile)
        val root = JSONObject().put("version", FILE_VERSION).put(
            "sessions",
            JSONArray().apply {
                values.forEach { session ->
                    put(
                        JSONObject()
                            .put("id", session.id)
                            .put("engineId", session.engineId)
                            .put("startedAt", session.startedAt)
                            .put("endedAt", session.endedAt ?: JSONObject.NULL)
                            .put("rxBytes", session.rxBytes ?: JSONObject.NULL)
                            .put("txBytes", session.txBytes ?: JSONObject.NULL)
                            .put("durationMs", session.durationMs)
                            .put("status", session.status.name),
                    )
                }
            },
        )
        val contents = root.toString().toByteArray(Charsets.UTF_8)
        if (contents.size > MAX_FILE_BYTES) throw IOException("Desktop traffic history exceeds its size limit")
        val temporary = DesktopPrivateFiles.temporary(parent, ".ozero-traffic-", ".tmp")
        try {
            Files.write(temporary, contents)
            Files.move(temporary, normalizedFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun validateTarget(target: Path) {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw IOException("Desktop traffic history path is not a regular file")
        }
    }

    private companion object {
        const val FILE_VERSION = 1
        const val MAX_SESSIONS = 2_000
        const val MAX_FILE_BYTES = 2_097_152L
        val SESSION_ID = Regex("[0-9a-fA-F-]{36}")
        val ENGINE_ID = Regex("[A-Za-z0-9:_-]{1,64}")
    }
}

private data class DesktopTrafficFinish(val endedAt: Long, val failed: Boolean, val elapsedEndedAt: Long?)

private class DesktopMeasuredTrafficRuns {
    private data class Run(val elapsedStartedAt: Long, var shutdown: DesktopTrafficFinish? = null)

    private val active = mutableMapOf<String, Run>()

    fun started(id: String, elapsedStartedAt: Long?) {
        elapsedStartedAt?.let { active[id] = Run(it) }
    }

    fun finished(id: String) {
        active.remove(id)
    }

    fun rememberShutdown(observed: DesktopTrafficFinish) {
        if (observed.elapsedEndedAt == null) return
        active.values.forEach { run ->
            if (run.shutdown == null) run.shutdown = observed
        }
    }

    fun terminal(id: String, observed: DesktopTrafficFinish): DesktopTrafficFinish {
        val shutdown = active[id]?.shutdown ?: return observed
        val shutdownElapsed = shutdown.elapsedEndedAt ?: return observed
        val observedElapsed = observed.elapsedEndedAt
        return if (observedElapsed == null || shutdownElapsed < observedElapsed) shutdown else observed
    }

    fun shutdownTerminal(id: String, observed: DesktopTrafficFinish): DesktopTrafficFinish =
        active[id]?.shutdown ?: observed

    fun completedSession(session: DesktopTrafficSession, terminal: DesktopTrafficFinish): DesktopTrafficSession {
        val end = terminal.endedAt.coerceAtLeast(session.startedAt)
        val elapsedStart = active[session.id]?.elapsedStartedAt
        val elapsedEnd = terminal.elapsedEndedAt
        val duration = if (elapsedStart != null && elapsedEnd != null) {
            (elapsedEnd - elapsedStart).coerceAtLeast(0L)
        } else {
            (end - session.startedAt).coerceAtLeast(0L)
        }
        return session.copy(
            endedAt = end,
            durationMs = duration,
            status = if (terminal.failed) DesktopSessionStatus.FAILED else DesktopSessionStatus.DISCONNECTED,
        )
    }
}
