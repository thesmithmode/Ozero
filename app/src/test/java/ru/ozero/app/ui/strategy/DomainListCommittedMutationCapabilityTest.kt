package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path

internal class DomainListCommittedMutationCapabilityTest {
    @Test
    fun `legacy store without owning mutation cannot advertise a committed edit receipt`() {
        var invoked = false
        val store = object : DomainListStore {
            override fun load(): List<DomainList> {
                invoked = true
                return emptyList()
            }

            override fun save(lists: List<DomainList>) {
                invoked = true
            }
        }

        assertThrows(IOException::class.java) {
            DomainListManager(store, emptyList()).update { it }
        }
        assertThrows(IOException::class.java) {
            DomainListManager(store, emptyList()).readCommitted()
        }
        assertFalse(invoked, "unsupported capability must not fall back to an unchecked load/save")
    }

    @Test
    fun `confirmed absent committed read does not seed defaults`(@TempDir directory: Path) {
        val builtIn = DomainList("default", "Default", listOf("example.invalid"), isBuiltIn = true)
        val manager = DomainListManager(FileDomainListStore(directory.toFile()), listOf(builtIn))
        assertNull(manager.readCommitted())
        assertFalse(directory.resolve("domain_lists.json").toFile().exists())
    }
}
