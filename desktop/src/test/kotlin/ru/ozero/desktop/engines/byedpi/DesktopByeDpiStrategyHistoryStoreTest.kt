package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class DesktopByeDpiStrategyHistoryStoreTest {
    @TempDir
    lateinit var directory: Path
    private val file get() = directory.resolve("history.json")
    private val good = DesktopByeDpiStrategyCandidate("-s1", "-s1")
    private val failed = DesktopByeDpiStrategyCandidate("-d1", "-d1")
    private val unsupported = DesktopByeDpiStrategyCandidate("--unknown", null)
    private val candidates = listOf(good, failed, unsupported)
    private val group = DesktopByeDpiProbeDomainList("sample", "Sample", listOf("one.example", "two.example"))
    private val results = listOf(
        DesktopByeDpiStrategyResult(
            good,
            listOf(
                DesktopByeDpiSiteResult("one.example", 83, 206),
                DesktopByeDpiSiteResult("two.example", 21, 403, DesktopByeDpiProbeFailure.HTTP),
            ),
        ),
        DesktopByeDpiStrategyResult(failed, startFailed = true),
        DesktopByeDpiStrategyResult(unsupported),
    )
    private val history = DesktopByeDpiStrategyHistory(group.id, 1_764_000_000_000, results)

    private fun store(
        current: List<DesktopByeDpiStrategyCandidate> = candidates,
        groups: List<DesktopByeDpiProbeDomainList> = listOf(group),
    ) = DesktopByeDpiStrategyHistoryStore(file, { current }, { groups })

    @Test
    fun `complete scans persist exact results and partial successors preserve previous measurements`() {
        assertNull(store().load())
        store().save(history)
        assertEquals(history, store().load())
        assertEquals(1, store().load()?.results?.first()?.successfulSites)
        assertEquals(83L, store().load()?.results?.first()?.meanLatencyMillis)
        val partial = history.copy(results = results.dropLast(1))
        assertThrows(IllegalArgumentException::class.java) { store().save(partial) }
        val missingMeasurement = history.copy(results = listOf(DesktopByeDpiStrategyResult(good)) + results.drop(1))
        assertThrows(IllegalArgumentException::class.java) { store().save(missingMeasurement) }
        assertEquals(history, store().load())
        assertEquals(
            listOf("history.json"),
            Files.list(directory).use {
                it.map { path -> path.fileName.toString() }.toList()
            }
        )
    }

    @Test
    fun `combined group history preserves canonical domain identity`() {
        val second = DesktopByeDpiProbeDomainList("second", "Second", listOf("two.example", "three.example"))
        val groups = listOf(group, second)
        val combined = history.copy(
            groupId = "${group.id}+second",
            results = listOf(
                results.first().copy(sites = results.first().sites + DesktopByeDpiSiteResult("three.example", 71, 204)),
            ) + results.drop(1),
        )
        store(groups = groups).save(combined)
        assertEquals(combined, store(groups = groups).load())
        assertNull(store(groups = groups.reversed()).load())
        assertNull(store(groups = listOf(group, second.copy(domains = listOf("different.example")))).load())
    }

    @Test
    fun `changed commands or website catalogue invalidate previous comparison without changing stored settings`() {
        store().save(history)
        val changed = good.copy(arguments = "-s2")
        assertNull(store(current = listOf(changed, failed, unsupported)).load())
        assertNull(store(current = candidates.dropLast(1)).load())
        assertNull(store(groups = listOf(group.copy(domains = group.domains.reversed()))).load())
        assertNull(store(groups = emptyList()).load())
        assertEquals(history, store().load())
        // A persisted command cannot become a new executable strategy.
        val root = JSONObject(Files.readString(file))
        root.getJSONArray("results").getJSONObject(0).put("args", "--ip")
        Files.writeString(file, root.toString())
        assertNull(store().load())
    }

    @Test
    fun `malformed measurements cannot claim a successful result`() {
        store().save(history)
        val root = JSONObject(Files.readString(file))
        val row = root.getJSONArray("results").getJSONObject(0).getJSONArray("sites").getJSONObject(0)
        row.put("status", "206")
        Files.writeString(file, root.toString())
        assertThrows(IllegalStateException::class.java) { store().load() }
        row.put("status", 206).put("failure", "HTTP")
        Files.writeString(file, root.toString())
        assertThrows(IllegalArgumentException::class.java) { store().load() }
        row.put("failure", JSONObject.NULL).put("elapsed", -1)
        Files.writeString(file, root.toString())
        assertThrows(IllegalArgumentException::class.java) { store().load() }
        row.put("elapsed", 83).put("host", "different.example")
        Files.writeString(file, root.toString())
        assertThrows(IllegalArgumentException::class.java) { store().load() }
    }

    @Test
    fun `history roundtrips transport failures without invented HTTP statuses or successful sites`() {
        val failureResults = listOf(
            DesktopByeDpiSiteResult("one.example", 0, failure = DesktopByeDpiProbeFailure.DNS),
            DesktopByeDpiSiteResult("two.example", 1000, failure = DesktopByeDpiProbeFailure.TIMEOUT),
        )
        val failedHistory = history.copy(
            results = listOf(results.first().copy(sites = failureResults)) + results.drop(1),
        )
        store().save(failedHistory)
        val loaded = store().load()
        assertEquals(failedHistory, loaded)
        assertEquals(0, loaded?.results?.first()?.successfulSites)
        assertNull(loaded?.results?.first()?.meanLatencyMillis)
        val resultJson = JSONObject(Files.readString(file)).getJSONArray("results").getJSONObject(0)
        val json = resultJson.getJSONArray("sites")
        assertTrue(json.getJSONObject(0).isNull("status"))
        assertEquals("DNS", json.getJSONObject(0).getString("failure"))
        assertTrue(json.getJSONObject(1).isNull("status"))
        assertEquals("TIMEOUT", json.getJSONObject(1).getString("failure"))
    }

    @Test
    fun `invalid complete history cannot replace the last valid measurement`() {
        store().save(history)
        val previous = Files.readString(file)
        val invalidSites = listOf(
            DesktopByeDpiSiteResult("one.example", 1),
            DesktopByeDpiSiteResult("one.example", 86_400_001, 200),
            DesktopByeDpiSiteResult("one.example", 1, 99),
            DesktopByeDpiSiteResult("one.example", 1, 600, DesktopByeDpiProbeFailure.HTTP),
            DesktopByeDpiSiteResult("one.example", 1, 200, DesktopByeDpiProbeFailure.TLS),
            DesktopByeDpiSiteResult("one.example", 1, 500),
        )
        for (site in invalidSites) {
            val changedSites = listOf(site, results.first().sites[1])
            val invalid = history.copy(
                results = listOf(results.first().copy(sites = changedSites)) + results.drop(1),
            )
            assertThrows(IllegalArgumentException::class.java) { store().save(invalid) }
            assertEquals(previous, Files.readString(file))
        }
        val invalidRows = listOf(
            history.copy(completedAtMillis = 0),
            history.copy(groupId = "removed-group"),
            history.copy(results = listOf(results.first().copy(startFailed = true)) + results.drop(1)),
            history.copy(results = results.dropLast(1) + results.last().copy(startFailed = true)),
            history.copy(results = results.dropLast(1) + results.last().copy(sites = results.first().sites)),
        )
        for (invalid in invalidRows) {
            assertThrows(IllegalArgumentException::class.java) { store().save(invalid) }
            assertEquals(previous, Files.readString(file))
        }
        val oversizedCatalogue = (0..DesktopByeDpiStrategyScan.MAX_STRATEGIES).map {
            DesktopByeDpiStrategyCandidate("-s$it", "-s$it")
        }
        for (changed in listOf(emptyList(), oversizedCatalogue)) {
            assertThrows(IllegalArgumentException::class.java) { store(current = changed).save(history) }
            assertEquals(previous, Files.readString(file))
        }
        val successor = history.copy(completedAtMillis = history.completedAtMillis + 1000L)
        store().save(successor)
        assertEquals(successor, store().load())
        assertEquals(listOf(file), Files.list(directory).use { it.toList() })
    }

    @Test
    fun `edited history may be stale or invalid but cannot alter commands or escape schema limits`() {
        store().save(history)
        val previous = Files.readString(file)
        fun document() = JSONObject(previous)
        fun row(root: JSONObject) = root.getJSONArray("results").getJSONObject(0)
        val stale = listOf(
            document().apply { getJSONArray("hosts").remove(1) },
            document().apply { row(this).put("original", "--forged") },
        )
        for (changed in stale) {
            Files.writeString(file, changed.toString())
            assertNull(store().load())
        }
        val invalid = listOf(
            document().apply { put("version", 2) },
            document().apply { put("unexpected", true) },
            document().apply {
                val sites = row(this).getJSONArray("sites")
                repeat(DesktopByeDpiStrategyScan.MAX_HOSTS) { sites.put(sites.getJSONObject(0)) }
            },
            document().apply { row(this).getJSONArray("sites").getJSONObject(0).put("status", 600) },
            document().apply { row(this).getJSONArray("sites").getJSONObject(0).put("status", JSONObject.NULL) },
            document().apply {
                row(this).getJSONArray("sites").getJSONObject(0).put("unexpected", "invalid")
            },
        )
        for (changed in invalid) {
            Files.writeString(file, changed.toString())
            assertThrows(IllegalArgumentException::class.java) { store().load() }
            assertEquals(changed.toString(), Files.readString(file))
        }
        val wrongStatus = document().apply { row(this).put("startFailed", "false") }
        Files.writeString(file, wrongStatus.toString())
        assertThrows(IllegalStateException::class.java) { store().load() }
        assertEquals(wrongStatus.toString(), Files.readString(file))
        Files.writeString(file, previous)
        assertEquals(history, store().load())
    }

    @Test
    fun `history size and filesystem identity are bounded`() {
        Files.write(file, ByteArray(1_048_577))
        assertThrows(IOException::class.java) { store().load() }
        Files.delete(file)
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val target = directory.resolve("target")
        Files.writeString(target, "must remain intact")
        Files.createSymbolicLink(file, target)
        assertThrows(IOException::class.java) { store().load() }
        assertThrows(IOException::class.java) { store().save(history) }
        assertEquals("must remain intact", Files.readString(target))
        assertTrue(Files.isSymbolicLink(file))
        Files.delete(file)
        store().save(history)
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
        assertFalse(Files.isSymbolicLink(file))
    }

    @Test
    fun `the shipped catalogue fits the private bounded history and roundtrips exact commands`() {
        val actual = DesktopByeDpiStrategyCatalog.candidates()
        val largest = DesktopByeDpiStrategyCatalog.domainLists().maxBy { it.domains.size }
        val complete = DesktopByeDpiStrategyHistory(
            largest.id, history.completedAtMillis,
            actual.map { candidate ->
                DesktopByeDpiStrategyResult(
                    candidate,
                    if (candidate.arguments == null) {
                        emptyList()
                    } else {
                        largest.domains.map { host ->
                            DesktopByeDpiSiteResult(host, 62, 204)
                        }
                    },
                )
            },
        )
        DesktopByeDpiStrategyHistoryStore(file).save(complete)
        assertEquals(complete, DesktopByeDpiStrategyHistoryStore(file).load())
    }
}
