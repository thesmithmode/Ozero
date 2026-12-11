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
            JSONObject().put("version", 1).put("sessions", JSONArray().put(session("not-a-uuid"))).toString(),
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
        )

        documents.forEachIndexed { index, contents ->
            val file = directory.resolve("invalid-$index.json")
            Files.writeString(file, contents)

            assertThrows(IOException::class.java) {
                DesktopTrafficStatsStore(file).load()
            }
        }
    }

    private companion object {
        const val MAX_STORED_SESSIONS = 2_000
    }
}
