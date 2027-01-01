package ru.ozero.app.ui.settings.engines.singbox

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingboxRefreshOwnershipTest {
    @Test
    fun `only the last owner makes each independent group idle`() {
        val idle = mutableListOf<Long>()
        val tracker = SingboxRefreshOwnership { idle += it }
        val first = tracker.begin(1L)
        val second = tracker.begin(1L)
        val other = tracker.begin(2L)
        assertTrue(tracker.owns(1L, first))
        assertTrue(tracker.owns(1L, second))
        assertFalse(tracker.owns(2L, first))

        tracker.finish(1L, first)
        tracker.finish(1L, first)
        assertTrue(idle.isEmpty())
        assertFalse(tracker.owns(1L, first))
        assertTrue(tracker.owns(1L, second))

        tracker.finish(2L, other)
        tracker.finish(1L, second)
        tracker.finish(1L, second)
        assertEquals(listOf(2L, 1L), idle)
    }

    @Test
    fun `cancellation invalidates prior owners without completing a new refresh`() {
        val idle = mutableListOf<Long>()
        val tracker = SingboxRefreshOwnership { idle += it }
        val old = tracker.begin(1L)
        tracker.cancelAll()
        assertFalse(tracker.owns(1L, old))
        tracker.resultReady(1L, old)
        assertFalse(tracker.claimPublication(1L, old))
        assertTrue(idle.isEmpty())

        val current = tracker.begin(1L)
        tracker.finish(1L, old)
        assertTrue(idle.isEmpty())
        assertTrue(tracker.owns(1L, current))

        tracker.finish(1L, current)
        assertEquals(listOf(1L), idle)
    }

    @Test
    fun `newer publication supersedes older snapshot without ending its busy ownership`() {
        val idle = mutableListOf<Long>()
        val tracker = SingboxRefreshOwnership { idle += it }
        val older = tracker.begin(1L)
        val newer = tracker.begin(1L)
        val other = tracker.begin(2L)

        assertFalse(tracker.claimPublication(1L, older))
        tracker.resultReady(1L, older)
        tracker.resultReady(2L, other)
        tracker.resultReady(1L, newer)
        assertTrue(tracker.claimPublication(1L, older))
        assertTrue(tracker.claimPublication(2L, other))
        assertTrue(tracker.claimPublication(1L, newer))
        tracker.finish(1L, newer)
        assertFalse(tracker.claimPublication(1L, older))
        assertFalse(tracker.claimPublication(1L, newer))
        assertTrue(tracker.owns(1L, older))
        assertTrue(idle.isEmpty())
        tracker.finish(1L, older)
        tracker.finish(2L, other)
        assertEquals(listOf(1L, 2L), idle)
    }

    @Test
    fun `new refresh that never published cannot suppress an older valid result`() {
        val tracker = SingboxRefreshOwnership {}
        val older = tracker.begin(1L)
        val discarded = tracker.begin(1L)
        tracker.resultReady(1L, older)
        tracker.resultReady(1L, discarded)
        tracker.finish(1L, discarded)
        assertTrue(tracker.claimPublication(1L, older))
        tracker.cancelAll()
        val current = tracker.begin(1L)
        tracker.resultReady(1L, older)
        tracker.resultReady(1L, current)
        assertFalse(tracker.claimPublication(1L, older))
        assertTrue(tracker.claimPublication(1L, current))
    }

    @Test
    fun `three overlapping owners publish according to observed results not request order`() {
        val tracker = SingboxRefreshOwnership {}
        val firstRequest = tracker.begin(1L)
        val secondRequest = tracker.begin(1L)
        val thirdRequest = tracker.begin(1L)

        tracker.resultReady(1L, secondRequest)
        tracker.resultReady(1L, thirdRequest)
        assertTrue(tracker.claimPublication(1L, thirdRequest))
        assertFalse(tracker.claimPublication(1L, secondRequest))

        tracker.resultReady(1L, firstRequest)
        assertTrue(tracker.claimPublication(1L, firstRequest))
        tracker.resultReady(1L, secondRequest)
        assertFalse(tracker.claimPublication(1L, secondRequest))
    }
}
