package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.prefs.Preferences

class DesktopFirstRunStoreTest {
    @Test
    fun `first run is incomplete until explicitly completed and completion persists`() {
        val node = Preferences.userRoot().node("ru/ozero/test/${UUID.randomUUID()}")
        try {
            val store = DesktopFirstRunStore(node)

            assertFalse(store.isComplete())
            store.markComplete()

            assertTrue(DesktopFirstRunStore(node).isComplete())
        } finally {
            node.removeNode()
            Preferences.userRoot().flush()
        }
    }
}
