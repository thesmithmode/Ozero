package ru.ozero.app.ui.strategy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

internal class SavedStrategyEditorEmptyReceiptTest {
    @Test
    fun `edit fails when committed collection does not contain edited row`() = runTest {
        val initial = SavedStrategy("fixture", "old command", name = "Old", addedAt = 1)
        val store = object : SavedStrategyStore {
            override fun load() = listOf(initial)
            override fun save(strategies: List<SavedStrategy>) = Unit
            override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> {
                assertEquals(listOf(initial.copy(name = "Draft", command = "new command")), transform(listOf(initial)))
                return emptyList()
            }
        }
        val rows = MutableStateFlow(listOf(initial))
        val editor = SavedStrategyEditorWrites(store, rows)

        assertFalse(editor.write(initial.id, "Draft", "new command", Dispatchers.IO))
        assertEquals(emptyList(), rows.value)
    }
}
