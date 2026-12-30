package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals

class SavedStrategyMetadataStoreTest : SavedStrategyStoreFixture() {
    @Test
    fun `lastVerifiedAtMs round-trips`() {
        store.save(listOf(SavedStrategy(id = "v", command = "-v", addedAt = 1L, lastVerifiedAtMs = 42L)))
        assertEquals(42L, store.load()[0].lastVerifiedAtMs)
    }

    @Test
    fun `lastVerifiedAtMs defaults to 0 when missing in stored file`() {
        File(tempDir, "saved_strategies.json").writeText(
            """[{"id":"x","command":"-x","name":"","isPinned":false,"addedAt":1}]""",
        )
        assertEquals(0L, store.load()[0].lastVerifiedAtMs)
    }

    @Test
    fun `markVerified updates lastVerifiedAtMs for matching commands only`() {
        store.save(
            listOf(
                SavedStrategy(id = "a", command = "-cmdA", addedAt = 1L),
                SavedStrategy(id = "b", command = "-cmdB", addedAt = 2L),
            ),
        )
        store.markVerified(setOf("-cmdA"), 999L)
        val loaded = store.load().associateBy { it.id }
        assertEquals(999L, loaded["a"]!!.lastVerifiedAtMs)
        assertEquals(0L, loaded["b"]!!.lastVerifiedAtMs)
    }

    @Test
    fun `markVerified with empty set is no-op`() {
        store.save(listOf(SavedStrategy(id = "a", command = "-c", addedAt = 1L, lastVerifiedAtMs = 50L)))
        store.markVerified(emptySet(), 999L)
        assertEquals(50L, store.load()[0].lastVerifiedAtMs)
    }

    @Test
    fun `bestNetworks round-trips`() {
        store.save(
            listOf(
                SavedStrategy(
                    id = "n",
                    command = "-n",
                    addedAt = 1L,
                    bestNetworks = setOf("net-a", "net-b"),
                ),
            ),
        )
        val loaded = store.load()
        assertEquals(setOf("net-a", "net-b"), loaded[0].bestNetworks)
    }

    @Test
    fun `bestNetworks defaults to empty when missing in stored file`() {
        File(tempDir, "saved_strategies.json").writeText(
            """[{"id":"x","command":"-x","name":"","isPinned":false,"addedAt":1}]""",
        )
        assertEquals(emptySet<String>(), store.load()[0].bestNetworks)
    }

    @Test
    fun `markBestOnNetwork adds networkId only to matching commands`() {
        store.save(
            listOf(
                SavedStrategy(id = "a", command = "-cmdA", addedAt = 1L),
                SavedStrategy(id = "b", command = "-cmdB", addedAt = 2L),
            ),
        )
        store.markBestOnNetwork(setOf("-cmdA"), "net-wifi")
        val loaded = store.load().associateBy { it.id }
        assertEquals(setOf("net-wifi"), loaded["a"]!!.bestNetworks)
        assertEquals(emptySet<String>(), loaded["b"]!!.bestNetworks)
    }

    @Test
    fun `markBestOnNetwork accumulates multiple networks`() {
        store.save(listOf(SavedStrategy(id = "a", command = "-a", addedAt = 1L)))
        store.markBestOnNetwork(setOf("-a"), "net-1")
        store.markBestOnNetwork(setOf("-a"), "net-2")
        assertEquals(setOf("net-1", "net-2"), store.load()[0].bestNetworks)
    }

    @Test
    fun `markBestOnNetwork with empty commands is no-op`() {
        store.save(
            listOf(SavedStrategy(id = "a", command = "-a", addedAt = 1L, bestNetworks = setOf("net-x"))),
        )
        store.markBestOnNetwork(emptySet(), "net-y")
        assertEquals(setOf("net-x"), store.load()[0].bestNetworks)
    }
}
