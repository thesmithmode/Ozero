package ru.ozero.app.ui.settings.engines

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SingboxChainPresentationTest {
    @Test
    fun `move rejects stale and forged actions and moves the requested visible id`() {
        fun move(actual: List<String>, snapshot: List<String>, id: String, delta: Int) =
            singboxMoveChain(actual, snapshot, listOf("a", "b", "selected"), { it }, "selected", id, delta)
        assertEquals(null, move(listOf("a", "selected", "b"), listOf("a", "selected", "b"), "a", 1))
        assertEquals(null, move(listOf("b", "a"), listOf("a", "b"), "a", 1))
        assertEquals(null, move(listOf("a", "b"), listOf("a", "b"), "a", 2))
        assertEquals(null, move(listOf("a", "b"), listOf("a", "b"), "missing", 1))
        assertEquals(listOf("b", "a"), move(listOf("a", "b"), listOf("a", "b"), "a", 1))
    }

    @Test
    fun `reordering is unavailable when a saved id is hidden from the chain`() {
        val result = singboxChainPresentation(
            profiles = listOf("a", "b", "selected"), profileId = { it },
            selectedProfileId = "selected", chainProfileIds = listOf("a", "selected", "b"),
        )
        assertEquals(listOf("a", "b"), result.chain.map { it.id })
        assertEquals(false, result.canReorder)
    }

    @Test
    fun `reordering is available when every saved id is visible`() {
        val result = singboxChainPresentation(
            profiles = listOf("a", "b"), profileId = { it }, selectedProfileId = null,
            chainProfileIds = listOf("a", "b"),
        )
        assertEquals(true, result.canReorder)
    }

    @Test
    fun `visible chain follows saved order and excludes missing and selected profiles`() {
        val result = singboxChainPresentation(
            profiles = listOf("a", "b", "c"),
            profileId = { it },
            selectedProfileId = "b",
            chainProfileIds = listOf("missing", "c", "b", "a"),
        )
        assertEquals(listOf("c", "a"), result.chain.map { it.profile })
        assertEquals(emptyList<String>(), result.addable)
    }

    @Test
    fun `addable profiles keep source order and exclude selected and saved chain`() {
        val result = singboxChainPresentation(
            profiles = listOf("a", "b", "c", "d"),
            profileId = { it },
            selectedProfileId = "b",
            chainProfileIds = listOf("missing", "c"),
        )
        assertEquals(listOf("c"), result.chain.map { it.profile })
        assertEquals(listOf("a", "d"), result.addable)
    }

    @Test
    fun `confirmed blocking missing references remain ordered and removable while unresolved references stay hidden`() {
        val result = singboxChainPresentation(
            profiles = listOf("a", "b"),
            profileId = { it },
            selectedProfileId = "a",
            chainProfileIds = listOf("unresolved", "missing", "a", "b"),
            blockingMissingIds = setOf("missing"),
        )
        assertEquals(listOf("missing", "b"), result.chain.map { it.id })
        assertEquals(listOf(null, "b"), result.chain.map { it.profile })
        assertEquals(emptyList<String>(), result.addable)
    }
}
