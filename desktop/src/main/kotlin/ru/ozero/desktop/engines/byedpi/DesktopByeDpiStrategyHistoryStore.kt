package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPrivateFiles

/** A previous complete scan, never evidence that the present network is reachable. */
internal data class DesktopByeDpiStrategyHistory(
    val groupId: String,
    val completedAtMillis: Long,
    val results: List<DesktopByeDpiStrategyResult>,
)

/** Store only complete scans; a cancelled or unsuccessful cleanup never overwrites the previous one. */
internal class DesktopByeDpiStrategyHistoryStore(
    file: Path = DesktopPaths.current.byeDpiStrategyHistory(),
    private val candidates: () -> List<DesktopByeDpiStrategyCandidate> = DesktopByeDpiStrategyCatalog::candidates,
    private val groups: () -> List<DesktopByeDpiProbeDomainList> = DesktopByeDpiStrategyCatalog::domainLists,
) {
    private val path = file.toAbsolutePath().normalize()

    @Synchronized
    fun load(): DesktopByeDpiStrategyHistory? {
        val bytes = DesktopPrivateFiles.snapshot(path, MAX_BYTES, "ByeDPI strategy history") ?: return null
        try {
            val root = JSONObject(bytes.decodeToString())
            root.requireFields("version", "group", "hosts", "completedAt", "results")
            require(root.integer("version") == 1L)
            val group = root.getString("group")
            val timestamp = root.integer("completedAt")
            val hosts = DesktopByeDpiStrategyCatalog.selectedGroup(group, groups())?.domains ?: return null
            val recordedHosts = root.getJSONArray("hosts")
            if (recordedHosts.length() != hosts.size) return null
            if (hosts.indices.any { recordedHosts.getString(it) != hosts[it] }) return null
            val current = candidates()
            val entries = root.getJSONArray("results")
            // The original and normalized command must still match the shipped
            // catalogue. Never reconstruct executable commands from persisted data.
            if (entries.length() != current.size) return null
            val measured = current.mapIndexed { index, candidate ->
                val row = entries.getJSONObject(index)
                row.requireFields("original", "args", "startFailed", "sites")
                val recordedArgs = if (row.isNull("args")) null else row.getString("args")
                if (row.getString("original") != candidate.original || recordedArgs != candidate.arguments) return null
                val sites = row.getJSONArray("sites")
                require(sites.length() <= DesktopByeDpiStrategyScan.MAX_HOSTS)
                DesktopByeDpiStrategyResult(
                    candidate,
                    (0 until sites.length()).map { decodeSite(sites.getJSONObject(it)) },
                    row.get("startFailed") as? Boolean ?: error("Invalid strategy status"),
                )
            }
            val history = DesktopByeDpiStrategyHistory(group, timestamp, measured)
            // If the bundled website list changed, the old comparison is no
            // longer comparable. Discard only the cached result, not settings.
            validate(history, current, hosts)
            return history
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    fun save(history: DesktopByeDpiStrategyHistory) {
        val hosts = DesktopByeDpiStrategyCatalog.selectedGroup(history.groupId, groups())?.domains
            ?: throw IllegalArgumentException("Unknown ByeDPI domain group")
        validate(history, candidates(), hosts)
        val root = JSONObject().put("version", 1).put("group", history.groupId)
            .put("hosts", JSONArray(hosts)).put("completedAt", history.completedAtMillis)
            .put("results", JSONArray(history.results.map(::encodeResult)))
        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        try {
            replaceHistoryFile(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun replaceHistoryFile(bytes: ByteArray) {
        require(bytes.size <= MAX_BYTES)
        val directory = checkNotNull(path.parent)
        Files.createDirectories(directory)
        DesktopPrivateFiles.restrictOwnedDirectory(directory)
        if (Files.exists(path, NOFOLLOW_LINKS) && !Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            throw IOException("ByeDPI strategy history is not a regular file")
        }
        val temporary = DesktopPrivateFiles.temporary(directory, ".byedpi-strategy-", ".tmp")
        try {
            FileChannel.open(temporary, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun validate(
        history: DesktopByeDpiStrategyHistory,
        current: List<DesktopByeDpiStrategyCandidate>,
        hosts: List<String>,
    ) {
        require(history.completedAtMillis > 0 && current.isNotEmpty())
        require(current.size <= DesktopByeDpiStrategyScan.MAX_STRATEGIES)
        require(hosts.isNotEmpty() && hosts.size <= DesktopByeDpiStrategyScan.MAX_HOSTS)
        require(history.results.map { it.candidate } == current)
        history.results.forEach { result ->
            if (result.candidate.arguments == null) {
                require(!result.startFailed && result.sites.isEmpty())
            } else if (result.startFailed) {
                require(result.sites.isEmpty())
            } else {
                require(result.sites.map { it.host } == hosts)
                result.sites.forEach(::validateSite)
            }
        }
    }

    private fun validateSite(site: DesktopByeDpiSiteResult) {
        require(site.elapsedMillis in 0..86_400_000L)
        val status = site.status
        if (status == null) {
            require(site.failure != null)
        } else {
            require(status in 100..599)
            val expectedFailure = if (status in 200..399) null else DesktopByeDpiProbeFailure.HTTP
            require(site.failure == expectedFailure)
        }
    }

    private fun encodeResult(result: DesktopByeDpiStrategyResult): JSONObject =
        JSONObject().put("original", result.candidate.original)
            .put("args", result.candidate.arguments ?: JSONObject.NULL)
            .put("startFailed", result.startFailed)
            .put(
                "sites",
                JSONArray(
                    result.sites.map { site ->
                        JSONObject().put("host", site.host).put("elapsed", site.elapsedMillis)
                            .put("status", site.status ?: JSONObject.NULL)
                            .put("failure", site.failure?.name ?: JSONObject.NULL)
                    }
                )
            )

    private fun decodeSite(site: JSONObject): DesktopByeDpiSiteResult {
        site.requireFields("host", "elapsed", "status", "failure")
        val status = if (site.isNull("status")) {
            null
        } else {
            site.integer("status").also {
                require(it in 100..599)
            }.toInt()
        }
        val failure = if (site.isNull("failure")) null else DesktopByeDpiProbeFailure.valueOf(site.getString("failure"))
        return DesktopByeDpiSiteResult(site.getString("host"), site.integer("elapsed"), status, failure)
    }

    private fun JSONObject.requireFields(vararg fields: String) {
        require(keys().asSequence().toSet() == fields.toSet())
    }

    private fun JSONObject.integer(key: String): Long = when (val value = get(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> error("Invalid strategy history integer")
    }

    companion object {
        private const val MAX_BYTES = 1_048_576
    }
}
