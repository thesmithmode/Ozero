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
        assertTrue(idle.isEmpty())

        val current = tracker.begin(1L)
        tracker.finish(1L, old)
        assertTrue(idle.isEmpty())
        assertTrue(tracker.owns(1L, current))

        tracker.finish(1L, current)
        assertEquals(listOf(1L), idle)
    }
}
