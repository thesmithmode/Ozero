package ru.ozero.desktop

import java.security.MessageDigest
import java.security.SecureRandom
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineId

internal class DesktopAutoHistory(private val history: EngineAttemptHistory = EngineAttemptHistory()) {
    private var generation = 0L
    private val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }

    @Synchronized
    fun configurationChanged() {
        generation++
        history.clearAll()
    }

    @Synchronized
    fun selectionChanged() {
        generation++
    }

    @Synchronized
    fun clearFailures() = history.clearAll()

    @Synchronized
    fun revision(): Long = generation

    @Synchronized
    fun isCurrent(revision: Long): Boolean = revision == generation

    @Synchronized
    fun selection(fingerprint: List<String>?, priority: List<String>): Selection {
        val network = identity(fingerprint)
        val ids = priority.mapNotNull { name -> EngineId.entries.firstOrNull { it.name == name } }
        val allowed = network?.let { history.candidates(it, ids).map(EngineId::name).toSet() }
        return Selection(
            network,
            priority.filter { it !in ids.map(EngineId::name) || allowed == null || it in allowed },
            generation,
        )
    }

    internal fun identity(fingerprint: List<String>?): List<Byte>? {
        if (fingerprint.isNullOrEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        fingerprint.forEach {
            val bytes = it.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().toList()
    }

    inner class Selection(private val network: List<Byte>?, val candidates: List<String>, private val version: Long) {
        val knownNetwork: Boolean get() = network != null
        fun isCurrent(): Boolean = synchronized(this@DesktopAutoHistory) { version == generation }
        fun sameNetwork(fingerprint: List<String>?): Boolean = network == null || network == identity(fingerprint)
        fun matchesKnownNetwork(fingerprint: List<String>?): Boolean = network != null && sameNetwork(fingerprint)

        fun record(engine: String, outcome: DesktopEngineStartOutcome, verified: Boolean = false) =
            synchronized(this@DesktopAutoHistory) {
                if (version != generation) return@synchronized
                val key = network ?: return@synchronized
                val id = EngineId.entries.firstOrNull { it.name == engine } ?: return@synchronized
                if (outcome == DesktopEngineStartOutcome.Started && verified) {
                    history.succeeded(key, id)
                } else if (outcome is DesktopEngineStartOutcome.Failed &&
                    outcome.cleanupComplete &&
                    outcome.errorCode == "EGRESS_UNREACHABLE"
                ) {
                    history.failed(key, id)
                }
                Unit
            }
    }
}

internal fun desktopAutoConfigurationChanged(old: DesktopUserPreferences, updated: DesktopUserPreferences): Boolean =
    old.copy(
        manualEngineId = updated.manualEngineId,
        engineAutoPriority = updated.engineAutoPriority,
        languageTag = updated.languageTag,
        lastTabId = updated.lastTabId,
        colorMode = updated.colorMode,
        autoConnect = updated.autoConnect,
        singboxSortByName = updated.singboxSortByName,
        singboxProbeTimeoutSeconds = updated.singboxProbeTimeoutSeconds,
    ) != updated
