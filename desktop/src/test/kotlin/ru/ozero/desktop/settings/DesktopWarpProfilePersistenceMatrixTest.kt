package ru.ozero.desktop.settings

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class DesktopWarpProfilePersistenceMatrixTest {
    @Test
    fun `every persistence exception reports the same failure and skips state callbacks`() {
        val failures = listOf(
            IOException("disk unavailable"),
            IllegalArgumentException("invalid profile list"),
            SecurityException("write denied"),
        )

        failures.forEach { failure ->
            val events = mutableListOf<String>()
            var reported: Exception? = null

            val saved = persistDesktopWarpProfiles(
                profiles = emptyList(),
                persist = { throw failure },
                commit = { events += "commit" },
                afterPersist = { events += "afterPersist" },
                onFailure = {
                    reported = it
                    events += "failure"
                },
            )

            assertFalse(saved, failure.javaClass.simpleName)
            assertSame(failure, reported)
            assertEquals(listOf("failure"), events)
        }
    }

    @Test
    fun `successful persistence commits before running selection callback`() {
        val events = mutableListOf<String>()
        var committed: List<DesktopWarpProfileSlot>? = null

        val saved = persistDesktopWarpProfiles(
            profiles = emptyList(),
            persist = { events += "persist" },
            commit = {
                committed = it
                events += "commit"
            },
            afterPersist = { events += "afterPersist" },
            onFailure = { error("No failure expected: ${it.message}") },
        )

        assertEquals(true, saved)
        assertEquals(emptyList<DesktopWarpProfileSlot>(), committed)
        assertEquals(listOf("persist", "commit", "afterPersist"), events)
    }
}
