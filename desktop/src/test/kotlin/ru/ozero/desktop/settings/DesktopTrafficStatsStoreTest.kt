package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopTrafficStatsStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `persists measured session and reloads it as completed`() {
        val store = DesktopTrafficStatsStore(directory.resolve("history.json")) { 2_000L }
        val id = store.startSession("WARP", startedAt = 1_000L)
        store.updateTraffic(id, rxBytes = 500L, txBytes = 200L)
        store.finishSession(id, endedAt = 2_000L)

        val loaded = DesktopTrafficStatsStore(directory.resolve("history.json")) { 3_000L }.load()

        assertEquals(1, loaded.size)
        assertEquals(id, loaded.single().id)
        assertEquals(500L, loaded.single().rxBytes)
        assertEquals(200L, loaded.single().txBytes)
        assertEquals(1_000L, loaded.single().durationMs)
        assertEquals(DesktopSessionStatus.DISCONNECTED, loaded.single().status)
    }

    @Test
    fun `traffic counters never decrease and late updates cannot change a completed session`() {
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        val id = store.startSession("WARP", startedAt = 1_000L)
        store.updateTraffic(id, rxBytes = 500L, txBytes = 200L)
        store.updateTraffic(id, rxBytes = 100L, txBytes = 300L)
        store.finishSession(id, endedAt = 2_000L)
        store.updateTraffic(id, rxBytes = 900L, txBytes = 800L)

        val saved = DesktopTrafficStatsStore(file).load().single()

        assertEquals(500L, saved.rxBytes)
        assertEquals(300L, saved.txBytes)
        assertEquals(DesktopSessionStatus.DISCONNECTED, saved.status)
    }

    @Test
    fun `unchanged traffic counters do not persist history again`() {
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        val id = store.startSession("WARP", startedAt = 1_000L)
        store.updateTraffic(id, rxBytes = 500L, txBytes = 200L)
        val contents = Files.readString(file)
        val modifiedAt = Files.getLastModifiedTime(file)

        store.updateTraffic(id, rxBytes = 400L, txBytes = 100L)

        assertEquals(contents, Files.readString(file))
        assertEquals(modifiedAt, Files.getLastModifiedTime(file))
        assertEquals(500L, store.load().single().rxBytes)
        assertEquals(200L, store.load().single().txBytes)
    }

    @Test
    fun `history file and directory use owner-only permissions where supported`() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        val id = store.startSession("WARP", startedAt = 1_000L)
        store.finishSession(id, endedAt = 2_000L)

        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(file),
        )
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
            Files.getPosixFilePermissions(directory),
        )
    }

    @Test
    fun `recovers interrupted sessions as failed without claiming unknown counters`() {
        val file = directory.resolve("history.json")
        val first = DesktopTrafficStatsStore(file) { 2_000L }
        first.startSession("WARP", startedAt = 1_000L)

        val recovered = DesktopTrafficStatsStore(file) { 4_000L }.load().single()

        assertEquals(DesktopSessionStatus.FAILED, recovered.status)
        assertEquals(4_000L, recovered.endedAt)
        assertEquals(3_000L, recovered.durationMs)
        assertEquals(null, recovered.rxBytes)
        assertEquals(null, recovered.txBytes)
    }

    @Test
    fun `loading after starting a session keeps the live session running`() {
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file) { 4_000L }
        val id = store.startSession("WARP", startedAt = 1_000L)

        val loaded = store.load().single()

        assertEquals(id, loaded.id)
        assertEquals(DesktopSessionStatus.RUNNING, loaded.status)
        assertEquals(null, loaded.endedAt)
        assertEquals(0L, loaded.durationMs)
    }

    @Test
    fun `starting after reload recovers prior interrupted sessions but keeps new one live`() {
        val file = directory.resolve("history.json")
        DesktopTrafficStatsStore(file).startSession("WARP", startedAt = 1_000L)
        val restartedStore = DesktopTrafficStatsStore(file) { 4_000L }

        val newId = restartedStore.startSession("FPTN", startedAt = 3_000L)
        val loaded = restartedStore.load().associateBy { it.id }

        assertEquals(DesktopSessionStatus.FAILED, loaded.values.single { it.engineId == "WARP" }.status)
        assertEquals(DesktopSessionStatus.RUNNING, loaded.getValue(newId).status)
        assertEquals(null, loaded.getValue(newId).endedAt)
    }

    @Test
    fun `starting validates identifiers and timestamps before writing`() {
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)

        assertThrows(IllegalArgumentException::class.java) { store.startSession("bad engine", 1L) }
        assertThrows(IllegalArgumentException::class.java) { store.startSession("WARP", -1L) }
        assertFalse(Files.exists(file))
        val id = store.startSession("A:_-9", 0L)
        assertEquals(id, UUID.fromString(id).toString())
        assertEquals(1, store.load().size)
    }

    @Test
    fun `load rejects empty non regular malformed and oversized history files`() {
        val empty = directory.resolve("empty.json")
        Files.createFile(empty)
        assertThrows(IOException::class.java) { DesktopTrafficStatsStore(empty).load() }

        val folder = directory.resolve("folder.json")
        Files.createDirectory(folder)
        assertThrows(IOException::class.java) { DesktopTrafficStatsStore(folder).load() }

        val malformed = directory.resolve("malformed.json")
        Files.write(malformed, byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(IOException::class.java) { DesktopTrafficStatsStore(malformed).load() }

        val oversized = directory.resolve("oversized.json")
        Files.write(oversized, ByteArray(2_097_153) { 0x20 })
        assertThrows(IOException::class.java) { DesktopTrafficStatsStore(oversized).load() }
    }

    @Test
    fun `rejects invalid session field combinations and non integral numbers`() {
        fun base() = JSONObject()
            .put("id", UUID(0L, 3L).toString())
            .put("engineId", "WARP")
            .put("startedAt", 100L)
            .put("endedAt", 100L)
            .put("rxBytes", JSONObject.NULL)
            .put("txBytes", JSONObject.NULL)
            .put("durationMs", 0L)
            .put("status", "DISCONNECTED")
        val invalidSessions = listOf(
            base().put("engineId", "bad engine"),
            base().put("startedAt", -1L),
            base().put("startedAt", JSONObject.NULL),
            base().put("endedAt", 99L),
            base().put("durationMs", -1L),
            base().put("rxBytes", -1L).put("txBytes", -1L),
            base().put("rxBytes", 1L).put("txBytes", -1L),
            base().put("rxBytes", 1L),
            base().apply { remove("rxBytes") },
            base().put("endedAt", JSONObject.NULL).put("status", "DISCONNECTED"),
            base().put("endedAt", 100L).put("status", "RUNNING"),
            base().put("endedAt", JSONObject.NULL).put("status", "RUNNING").put("durationMs", 1L),
        )

        invalidSessions.forEachIndexed { index, session ->
            val file = directory.resolve("invalid-session-$index.json")
            Files.writeString(
                file,
                JSONObject().put("version", 1)
                    .put("sessions", JSONArray().put(JSONObject(session.toString())))
                    .toString(),
            )
            assertThrows(IOException::class.java) { DesktopTrafficStatsStore(file).load() }
        }

        val decimal = directory.resolve("decimal.json")
        Files.writeString(
            decimal,
            """
                {"version":1,"sessions":[{"id":"${UUID(0L, 4L)}","engineId":"WARP","startedAt":100,"endedAt":100,
                "rxBytes":1.5,"txBytes":2,"durationMs":0,"status":"DISCONNECTED"}]}
            """.trimIndent(),
        )
        assertThrows(IOException::class.java) { DesktopTrafficStatsStore(decimal).load() }
    }

    @Test
    fun `completed records are trimmed while running records remain and cleanup is idempotent`() {
        val file = directory.resolve("history.json")
        val sessions = JSONArray()
        repeat(2_000) { index ->
            val id = UUID(1L, index.toLong() + 1L).toString()
            sessions.put(
                JSONObject()
                    .put("id", id)
                    .put("engineId", "WARP")
                    .put("startedAt", index.toLong() + 1L)
                    .put("endedAt", index.toLong() + 1L)
                    .put("rxBytes", JSONObject.NULL)
                    .put("txBytes", JSONObject.NULL)
                    .put("durationMs", 0L)
                    .put("status", "DISCONNECTED"),
            )
        }
        Files.writeString(file, JSONObject().put("version", 1).put("sessions", sessions).toString())
        val store = DesktopTrafficStatsStore(file)
        val latest = store.startSession("FPTN", 3_000L)

        assertEquals(2_000, store.load().size)
        assertEquals(UUID(1L, 2L).toString(), store.load().first().id)
        store.deleteSession(latest)
        store.deleteSession("missing")
        store.clearCompleted()
        store.clearCompleted()

        assertEquals(latest, DesktopTrafficStatsStore(file).load().single().id)
    }

    @Test
    fun `trimming preserves first running record and evicts the next completed record`() {
        val file = directory.resolve("history.json")
        val runningId = UUID(2L, 1L).toString()
        val evictedId = UUID(2L, 2L).toString()
        val sessions = JSONArray()
        repeat(2_000) { index ->
            val isRunning = index == 0
            sessions.put(
                JSONObject()
                    .put("id", UUID(2L, index.toLong() + 1L).toString())
                    .put("engineId", "WARP")
                    .put("startedAt", index.toLong() + 1L)
                    .put("endedAt", if (isRunning) JSONObject.NULL else index.toLong() + 1L)
                    .put("rxBytes", JSONObject.NULL)
                    .put("txBytes", JSONObject.NULL)
                    .put("durationMs", 0L)
                    .put("status", if (isRunning) "RUNNING" else "DISCONNECTED"),
            )
        }
        Files.writeString(file, JSONObject().put("version", 1).put("sessions", sessions).toString())

        DesktopTrafficStatsStore(file).startSession("FPTN", 3_000L)

        val persisted = JSONObject(Files.readString(file)).getJSONArray("sessions")
        assertEquals(2_000, persisted.length())
        assertEquals(runningId, persisted.getJSONObject(0).getString("id"))
        assertEquals("RUNNING", persisted.getJSONObject(0).getString("status"))
        assertFalse((0 until persisted.length()).any { persisted.getJSONObject(it).getString("id") == evictedId })
    }

    @Test
    fun `missing file starts empty and checkpoint persists an empty history`() {
        val file = directory.resolve("nested/history.json")
        val store = DesktopTrafficStatsStore(file)

        assertTrue(store.load().isEmpty())
        store.checkpoint()

        assertTrue(Files.exists(file))
        assertTrue(DesktopTrafficStatsStore(file).load().isEmpty())
    }

    @Test
    fun `finish operations clamp earlier times and reject negative bulk timestamp`() {
        val store = DesktopTrafficStatsStore(directory.resolve("history.json"))
        val first = store.startSession("WARP", 1_000L)
        val second = store.startSession("FPTN", 2_000L)

        assertThrows(IllegalArgumentException::class.java) { store.finishRunningSessions(-1L) }
        store.finishSession(first, endedAt = 0L, failed = true)
        store.finishRunningSessions(endedAt = 1_000L)

        val sessions = store.load().associateBy { it.id }
        assertEquals(1_000L, sessions.getValue(first).endedAt)
        assertEquals(0L, sessions.getValue(first).durationMs)
        assertEquals(DesktopSessionStatus.FAILED, sessions.getValue(first).status)
        assertEquals(2_000L, sessions.getValue(second).endedAt)
        assertEquals(0L, sessions.getValue(second).durationMs)
    }

    @Test
    fun `updates and finishes ignore unknown or completed sessions but reject either negative counter`() {
        val store = DesktopTrafficStatsStore(directory.resolve("history.json"))
        val id = store.startSession("WARP", 1_000L)

        assertThrows(IllegalArgumentException::class.java) { store.updateTraffic(id, -1L, 0L) }
        assertThrows(IllegalArgumentException::class.java) { store.updateTraffic(id, 0L, -1L) }
        store.updateTraffic("unknown", 1L, 2L)
        store.finishSession("unknown", endedAt = 2_000L)
        store.finishRunningSessions(endedAt = 2_000L)
        store.finishRunningSessions(endedAt = 3_000L)
        store.updateTraffic(id, 10L, 20L)
        store.finishSession(id, endedAt = 4_000L)

        assertEquals(DesktopSessionStatus.DISCONNECTED, store.load().single().status)
        assertEquals(null, store.load().single().rxBytes)
    }

    @Test
    fun `deleting a completed session removes it while running records stay protected`() {
        val store = DesktopTrafficStatsStore(directory.resolve("history.json"))
        val running = store.startSession("WARP", 1_000L)
        val completed = store.startSession("FPTN", 2_000L)
        store.finishSession(completed, 3_000L)

        store.deleteSession(running)
        store.deleteSession(completed)

        assertEquals(listOf(running), store.load().map { it.id })
    }

    @Test
    fun `shutdown finalizes running sessions with outcome of engine cleanup`() {
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        store.startSession("WARP", startedAt = 1_000L)
        store.startSession("MASTERDNS", startedAt = 1_500L)

        store.finishRunningSessions(endedAt = 2_000L, failed = false)

        val completed = DesktopTrafficStatsStore(file).load()
        assertEquals(setOf(DesktopSessionStatus.DISCONNECTED), completed.map { it.status }.toSet())
        assertEquals(setOf(1_000L, 500L), completed.map { it.durationMs }.toSet())
        assertTrue(completed.all { it.endedAt == 2_000L && it.rxBytes == null && it.txBytes == null })
    }

    @Test
    fun `shutdown marks sessions failed when an engine cleanup is incomplete`() {
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        store.startSession("FPTN", startedAt = 1_000L)

        store.finishRunningSessions(endedAt = 2_000L, failed = true)

        val completed = DesktopTrafficStatsStore(file).load().single()
        assertEquals(DesktopSessionStatus.FAILED, completed.status)
        assertEquals(1_000L, completed.durationMs)
        assertEquals(null, completed.rxBytes)
        assertEquals(null, completed.txBytes)
    }

    @Test
    fun `rejects symbolic link history without overwriting its target`() {
        val target = directory.resolve("other.json")
        val file = directory.resolve("history.json")
        Files.writeString(target, "preserve")
        try {
            Files.createSymbolicLink(file, target.fileName)
        } catch (_: Exception) {
            assumeTrue(false, "Symbolic links are unavailable on this runner")
        }
        val store = DesktopTrafficStatsStore(file)

        val failure = assertThrows(java.io.IOException::class.java) {
            store.startSession("WARP", startedAt = 1_000L)
        }

        assertEquals("Desktop traffic history file is invalid", failure.message)
        assertEquals("preserve", Files.readString(target))
        assertTrue(Files.isSymbolicLink(file))
        assertFalse(Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `does not write more running sessions than a later load can accept`() {
        val file = directory.resolve("history.json")
        val sessions = JSONArray()
        repeat(MAX_STORED_SESSIONS) { index ->
            sessions.put(
                JSONObject()
                    .put("id", UUID(0L, index.toLong() + 1L).toString())
                    .put("engineId", "WARP")
                    .put("startedAt", 1_000L + index)
                    .put("endedAt", JSONObject.NULL)
                    .put("rxBytes", JSONObject.NULL)
                    .put("txBytes", JSONObject.NULL)
                    .put("durationMs", 0L)
                    .put("status", DesktopSessionStatus.RUNNING.name),
            )
        }
        Files.writeString(file, JSONObject().put("version", 1).put("sessions", sessions).toString())
        val original = Files.readString(file)
        val store = DesktopTrafficStatsStore(file) { 5_000L }

        assertThrows(IOException::class.java) {
            store.startSession("SINGBOX", startedAt = 6_000L)
        }

        assertEquals(original, Files.readString(file))
        assertEquals(MAX_STORED_SESSIONS, DesktopTrafficStatsStore(file) { 5_000L }.load().size)
    }

    @Test
    fun `rejects session counters that cannot be represented as exact longs`() {
        val file = directory.resolve("history.json")
        Files.writeString(
            file,
            """
                {
                  "version": 1,
                  "sessions": [{
                    "id": "${UUID(0L, 1L)}",
                    "engineId": "WARP",
                    "startedAt": 1000,
                    "endedAt": 1000,
                    "rxBytes": 9223372036854775807.25,
                    "txBytes": 0,
                    "durationMs": 0,
                    "status": "DISCONNECTED"
                  }]
                }
            """.trimIndent(),
        )

        val failure = assertThrows(IOException::class.java) {
            DesktopTrafficStatsStore(file).load()
        }

        assertEquals("Desktop traffic history number is invalid", failure.message)
    }

    @Test
    fun `accepts the largest exact long counter`() {
        val file = directory.resolve("history.json")
        Files.writeString(
            file,
            """
                {
                  "version": 1,
                  "sessions": [{
                    "id": "${UUID(0L, 1L)}",
                    "engineId": "WARP",
                    "startedAt": 1000,
                    "endedAt": 1000,
                    "rxBytes": 9223372036854775807,
                    "txBytes": 0,
                    "durationMs": 0,
                    "status": "DISCONNECTED"
                  }]
                }
            """.trimIndent(),
        )

        val loaded = DesktopTrafficStatsStore(file).load().single()

        assertEquals(Long.MAX_VALUE, loaded.rxBytes)
    }

    @Test
    fun `failed persistence restores in-memory session history`() {
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        val existingId = store.startSession("WARP", startedAt = 1_000L)
        store.finishSession(existingId, endedAt = 2_000L)
        assertEquals(1, store.load().size)

        Files.delete(file)
        Files.createDirectory(file)
        assertThrows(IOException::class.java) { store.startSession("SING_BOX", startedAt = 3_000L) }

        assertEquals(listOf(existingId), store.load().map { it.id })
    }

    @Test
    fun `delete and clear leave running sessions intact and tolerate missing ids`() {
        val store = DesktopTrafficStatsStore(directory.resolve("history.json"))
        val running = store.startSession("WARP", startedAt = 1_000L)
        store.deleteSession("missing")
        store.clearCompleted()

        assertEquals(listOf(running), store.load().map { it.id })
    }

    @Test
    fun `rejects unsupported and structurally invalid history documents`() {
        val validId = UUID(0L, 1L).toString()
        fun session(id: String = validId, startedAt: Long = 1_000L, endedAt: Long? = 1_000L) =
            JSONObject()
                .put("id", id)
                .put("engineId", "WARP")
                .put("startedAt", startedAt)
                .put("endedAt", endedAt ?: JSONObject.NULL)
                .put("rxBytes", JSONObject.NULL)
                .put("txBytes", JSONObject.NULL)
                .put("durationMs", 0L)
                .put("status", if (endedAt == null) "RUNNING" else "DISCONNECTED")

        val documents = listOf(
            """{"version":2,"sessions":[]}""",
            """{"version":1}""",
            """{"version":1,"sessions":{}}""",
            """{"version":1,"sessions":[null]}""",
            JSONObject().put("version", 1).put(
                "sessions",
                JSONArray().put(session("not-a-uuid").put("rxBytes", 1L).put("txBytes", 2L)),
            ).toString(),
            JSONObject().put("version", 1).put("sessions", JSONArray().put(session("-".repeat(36)))).toString(),
            JSONObject().put("version", 1).put("sessions", JSONArray().put(session()).put(session())).toString(),
            JSONObject().put("version", 1).put("sessions", JSONArray().put(session(startedAt = 2_000L))).toString(),
            JSONObject().put("version", 1).put(
                "sessions",
                JSONArray().put(session().put("status", "UNKNOWN")),
            ).toString(),
            JSONObject().put("version", 1).put(
                "sessions",
                JSONArray().put(session().put("txBytes", 10L)),
            ).toString(),
            JSONObject().put("version", 1).put(
                "sessions",
                JSONArray().put(session().put("rxBytes", 1L).put("txBytes", -1L)),
            ).toString(),
            JSONObject().put("version", 1).put(
                "sessions",
                JSONArray().put(session().put("id", UUID(0xabcL, 0xdefL).toString().uppercase())),
            ).toString(),
            JSONObject().put("version", 1).put(
                "sessions",
                JSONArray().put(session().put("engineId", "WARP.")),
            ).toString(),
            JSONObject().put("version", 1).put(
                "sessions",
                JSONArray().put(session().put("startedAt", "1000")),
            ).toString(),
            JSONObject().put("version", 1).put(
                "sessions",
                JSONArray().put(session().put("durationMs", JSONObject.NULL)),
            ).toString(),
        )

        documents.forEachIndexed { index, contents ->
            val file = directory.resolve("invalid-$index.json")
            Files.writeString(file, contents)

            assertThrows(
                IOException::class.java,
                { DesktopTrafficStatsStore(file).load() },
                "invalid document $index",
            )
        }

        val tooManySessions = JSONArray()
        repeat(MAX_STORED_SESSIONS + 1) { tooManySessions.put(JSONObject()) }
        val oversizedHistory = directory.resolve("too-many-sessions.json")
        Files.writeString(oversizedHistory, JSONObject().put("version", 1).put("sessions", tooManySessions).toString())
        assertThrows(IOException::class.java) { DesktopTrafficStatsStore(oversizedHistory).load() }
    }

    private companion object {
        const val MAX_STORED_SESSIONS = 2_000
    }
}
