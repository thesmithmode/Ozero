package ru.ozero.app.urnetwork

import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkSharedTrafficHistoryRecordMatrixTest {
    private val today = LocalDate.of(2026, 7, 7)

    @Test
    fun `record applies baseline increase reset and invalid counter matrix`() {
        val cases = listOf(
            RecordCase("first sample establishes baseline", null, 100L, 7L, 7L),
            RecordCase("unchanged sample adds nothing", 100L, 100L, 7L, 7L),
            RecordCase("increased counter adds only delta", 100L, 145L, 7L, 52L),
            RecordCase("counter reset adds current value", 500L, 120L, 7L, 127L),
            RecordCase("negative reset contributes zero", 500L, -10L, 7L, 7L),
            RecordCase("negative first sample establishes no traffic", null, -10L, 7L, 7L),
            RecordCase("zero reset contributes zero", 500L, 0L, 7L, 7L),
        )

        cases.forEach { case ->
            val prefs = InMemorySharedPreferences().apply {
                putRaw("daily_v1", "{\"${today}\":${case.existingBytes}}")
                case.previousCumulative?.let { edit().putLong("last_cumulative_v1", it).apply() }
            }
            val history = RealUrnetworkSharedTrafficHistory(mockUrnetworkContext(prefs))

            history.record(case.currentCumulative, today)

            val todayBytes = history.loadLast30Days(today).last().bytes
            assertEquals(case.expectedBytes, todayBytes, case.name)
            assertEquals(case.currentCumulative, prefs.getLong("last_cumulative_v1", Long.MIN_VALUE), case.name)
        }
    }

    @Test
    fun `retention matrix keeps cutoff date and later values while dropping older valid dates`() {
        val cutoff = today.minusDays(35)
        val beforeCutoff = cutoff.minusDays(1)
        val afterCutoff = cutoff.plusDays(1)
        val prefs = InMemorySharedPreferences().apply {
            putRaw(
                "daily_v1",
                """{"$beforeCutoff":1,"$cutoff":2,"$afterCutoff":3,"bad-date":4}""",
            )
        }
        val history = RealUrnetworkSharedTrafficHistory(mockUrnetworkContext(prefs))

        history.record(0L, today)

        val persisted = prefs.rawString("daily_v1").orEmpty()
        assertFalse(persisted.contains("$beforeCutoff"))
        assertTrue(persisted.contains("$cutoff"))
        assertTrue(persisted.contains("$afterCutoff"))
        assertTrue(persisted.contains("bad-date"))
    }

    @Test
    fun `daily history parsing matrix recovers malformed json and malformed values`() {
        val cases = listOf(
            "broken JSON" to "{broken",
            "non-object JSON" to "[]",
            "non-numeric daily value" to "{\"$today\":\"not-a-number\"}",
        )

        cases.forEach { (name, raw) ->
            val prefs = InMemorySharedPreferences().apply { putRaw("daily_v1", raw) }
            val history = RealUrnetworkSharedTrafficHistory(mockUrnetworkContext(prefs))

            val result = history.loadLast30Days(today)

            assertEquals(30, result.size, name)
            assertEquals(0L, result.last().bytes, name)
        }
    }

    private data class RecordCase(
        val name: String,
        val previousCumulative: Long?,
        val currentCumulative: Long,
        val existingBytes: Long,
        val expectedBytes: Long,
    )
}
