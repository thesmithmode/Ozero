package ru.ozero.singboxfmt

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingboxCandidateHistoryTest {
    private data class Candidate(val group: String, val version: String)

    @Test
    fun `confirmed failure supersedes success until retry or expiry and rejects late results`() {
        var now = 0L
        val history = SingboxCandidateHistory(clock = { now })
        val session = history.begin("wifi", 1, false)
        val other = history.begin("wifi", 1, false)
        val a = Candidate("g", "a")
        val b = Candidate("g", "b")
        fun probe(owner: SingboxCandidateHistory.Session = session, candidate: Candidate = b) =
            requireNotNull(history.startProbe(owner, candidate.group, candidate.version))
        fun select(owner: SingboxCandidateHistory.Session = session, last: Candidate = b) =
            history.prioritize(owner, listOf(a, last), 2, Candidate::group, Candidate::version)
        assertTrue(history.success(probe(), "wifi", 1, false, "g", "b"))
        val cancelled = probe(other)
        history.cancel(other)
        assertFalse(history.failure(cancelled, "wifi", 1, false, "g", "b"))
        assertFalse(history.failure(probe(), "wifi", 1, false, "g", "changed"))
        assertEquals(listOf(b, a), select())
        val late = probe(history.begin("wifi", 1, false))
        assertTrue(history.failure(probe(), "wifi", 1, false, "g", "b"))
        assertFalse(history.success(late, "wifi", 1, false, "g", "b"))
        assertEquals(listOf(a), select())
        assertEquals(listOf(a, b), select(history.begin("mobile", 2, false)))
        assertEquals(listOf(a, b), select(history.begin("wifi", 1, true)))
        val changed = b.copy(version = "new")
        assertEquals(listOf(a, changed), select(last = changed))
        assertTrue(history.failure(probe(candidate = a), "wifi", 1, false, "g", "a"))
        assertEquals(listOf(a, b), select())
        assertTrue(history.success(probe(), "wifi", 1, false, "g", "b"))
        assertEquals(listOf(b), select())
        now = 600_000_000_000L
        assertEquals(listOf(a, b), select())
    }

    @Test
    fun `individual success is scoped bounded expiring and ignores stale results`() {
        var now = 0L
        val history = SingboxCandidateHistory(clock = { now }, capacity = 2)
        val a = Candidate("g", "a-v1")
        val b = Candidate("g", "b-v1")
        val c = Candidate("g", "c-v1")
        val candidates = listOf(a, b, c)
        fun select(session: SingboxCandidateHistory.Session, items: List<Candidate> = candidates) =
            history.prioritize(session, items, 2, Candidate::group, Candidate::version)
        val session = history.begin("network", 1, false)
        val probe = requireNotNull(history.startProbe(session, b.group, b.version))
        val parallel = history.begin("network", 1, false)
        assertEquals(listOf(a, b), select(parallel))
        history.cancel(parallel)
        assertTrue(history.success(probe, "network", 1, false, b.group, b.version))
        assertFalse(history.success(probe, "network", 1, false, b.group, b.version))
        assertEquals(listOf(b, a), select(session))
        assertEquals(listOf(a, c), select(session, listOf(a, c)))
        assertEquals(listOf(a, b), select(history.begin("network", 2, true)))
        assertEquals(listOf(a, b), select(history.begin("other", 3, false)))
        val resumed = history.begin("network", 4, false)
        assertEquals(listOf(b, a), select(resumed))
        val changed = listOf(a, Candidate("g", "b-v2"), c)
        assertEquals(changed.take(2), select(resumed, changed))
        assertEquals(listOf(a, b.copy(group = "other")), select(resumed, listOf(a, b.copy(group = "other"))))
        val stale = requireNotNull(history.startProbe(resumed, c.group, c.version))
        assertFalse(history.success(stale, "network", 5, false, c.group, c.version))
        val current = history.begin("network", 4, false)
        val cancelled = requireNotNull(history.startProbe(current, c.group, c.version))
        history.cancel(current)
        assertFalse(history.success(cancelled, "network", 4, false, c.group, c.version))
        val unknown = history.begin(null, 6, false)
        assertEquals(null, history.startProbe(unknown, c.group, c.version))
        assertEquals(listOf(a, b), select(unknown))
        val active = history.begin("network", 7, false)
        val old = requireNotNull(history.startProbe(active, c.group, c.version))
        val newer = requireNotNull(history.startProbe(active, c.group, c.version))
        assertFalse(history.success(old, "network", 7, false, c.group, c.version))
        assertFalse(history.success(newer, "network", 7, false, c.group, null))
        assertEquals(listOf(b, a), select(active))
        for (candidate in listOf(a, c)) {
            val ticket = requireNotNull(history.startProbe(active, candidate.group, candidate.version))
            assertTrue(history.success(ticket, "network", 7, false, candidate.group, candidate.version))
        }
        assertEquals(listOf(a, c), select(active))
        now = 600_000_000_000L
        assertEquals(listOf(a, b), select(active))
        assertEquals(emptyList(), history.prioritize(active, candidates, 0, Candidate::group, Candidate::version))
    }
}
